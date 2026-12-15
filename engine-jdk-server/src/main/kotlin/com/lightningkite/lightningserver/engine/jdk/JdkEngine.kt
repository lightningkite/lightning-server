@file:OptIn(com.lightningkite.lightningserver.EngineApi::class)

package com.lightningkite.lightningserver.engine.jdk

import com.lightningkite.lightningserver.HttpMethod
import com.lightningkite.lightningserver.definition.ServerDefinition
import com.lightningkite.lightningserver.definition.ServerSetting
import com.lightningkite.lightningserver.engine.local.*
import com.lightningkite.lightningserver.http.*
import com.lightningkite.lightningserver.logger
import com.lightningkite.lightningserver.pathing.PathSpec
import com.lightningkite.lightningserver.pathing.RawHttpEndpoint
import com.lightningkite.lightningserver.runtime.Execution
import com.lightningkite.lightningserver.runtime.handleRoot
import com.lightningkite.lightningserver.settings.ServerSettings
import com.lightningkite.services.data.*
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.io.asSink
import kotlinx.io.buffered
import kotlinx.serialization.Serializable
import java.net.InetSocketAddress
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock

/** The system property that tells the JDK's HTTP server to turn Nagle's algorithm off. */
private const val NODELAY_PROPERTY = "sun.net.httpserver.nodelay"

/**
 * Configuration settings for the JDK HTTP server engine.
 *
 * @property host The host address to bind to (defaults to "0.0.0.0" for all interfaces)
 * @property port The port number to listen on (defaults to 8080)
 * @property realIpHeader Header a trusted reverse proxy stamps with the client IP, such as `X-Forwarded-For`; the right-most entry is used (see [HttpHeaders.getProxiedSourceIp]). Only set it when every request arrives through that proxy.
 * @property requestIdHeader Optional header name carrying a request ID stamped by a **trusted**
 *   reverse proxy, adopted as the authoritative request ID. Leave null (the default) to always
 *   generate one; a client-supplied ID is never trusted. The proxy must stamp version 7 UUIDs
 *   (Envoy's built-in X-Request-ID is version 4); see [requestIdentity].
 * @property reliability Shared engine reliability settings (request timeout, max body size, graceful
 *   shutdown drain, worker-thread pool size). See [EngineReliabilitySettings].
 */
@Serializable
public data class JdkRuntimeSettings(
    val host: String = "0.0.0.0",
    val port: Int = 8080,
    val realIpHeader: String? = null,
    val requestIdHeader: String? = null,
    val reliability: EngineReliabilitySettings = EngineReliabilitySettings(),
)

/**
 * Server setting for configuring the JDK engine runtime parameters.
 */
public val jdkRunConfig: ServerSetting.Direct<JdkRuntimeSettings> = ServerSetting(
    "jdkRunConfig",
    JdkRuntimeSettings(),
    JdkRuntimeSettings.serializer()
)

/**
 * A Lightning Server engine implementation using the JDK's built-in HTTP server.
 *
 * **IMPORTANT: This engine does NOT support WebSockets.** Upgrade requests are refused with
 * 501 Not Implemented.
 *
 * This engine is useful for:
 * - Minimal dependencies (no external server library required)
 * - Simple deployments
 * - Testing environments
 * - Applications that don't need WebSocket support
 *
 * For production use or WebSocket support, consider using KtorEngine instead.
 *
 * @param server The server definition to run
 * @param clock The clock to use for timing operations (defaults to System clock)
 */
public class JdkEngine(
    server: ServerDefinition,
    override val clock: Clock = Clock.System,
) : LocalEngine(server) {

    override val settings: ServerSettings = super.settings + jdkRunConfig

    /**
     * The bounded thread pool that runs request handlers, or null before [start] is called.
     * Retained so it can be shut down during graceful shutdown.
     */
    @Volatile
    private var executor: ThreadPoolExecutor? = null

    /**
     * The running HTTP server, or null before [start] is called. Retained so graceful shutdown
     * can stop it.
     */
    @Volatile
    private var httpServer: HttpServer? = null

    /**
     * The port the server is bound to, or null before [start] is called.
     * Useful for finding the actual port when configured with port 0 (OS-chosen).
     */
    public val boundPort: Int? get() = httpServer?.address?.port

    /**
     * Starts the JDK HTTP server.
     *
     * This method:
     * 1. Ensures settings are ready and validated
     * 2. Runs any startup tasks defined in the server
     * 3. Starts the schedule coordinator
     * 4. Creates and starts the HTTP server on a bounded thread pool
     * 5. Registers a SIGTERM/SIGINT shutdown hook for graceful drain
     * 6. Blocks indefinitely (server runs until process termination)
     *
     * **Threading model:** the JDK `HttpServer` is given a bounded [ThreadPoolExecutor] with
     * `reliability.workerThreads ?: availableProcessors() * 2` threads, a bounded backlog queue,
     * and a `CallerRunsPolicy` rejection handler. Each request is still handled synchronously via
     * `runBlocking` on a pool thread (thread-per-request), so handler concurrency is capped by the
     * pool size rather than serialized on the single default executor.
     *
     * Note: This method blocks the calling thread.
     */
    public fun start() {
        // Prepare configuration and lifecycle
        this.settings.ready()
        runBlocking { runStartupTasks() }

        val cfg = jdkRunConfig()
        val reliability = cfg.reliability
        startSchedules(reliability.scheduleLockTtl)
        val maxBody = reliability.maxBodySize.bytes
        // The JDK's server leaves Nagle's algorithm on unless this property says otherwise, and it
        // only reads the property once, as its classes load. It writes a response's head and body
        // separately, so with Nagle on the body waits for the client to acknowledge the head, which
        // a client does about 40 ms later: every response on a kept-alive connection took that long.
        if (System.getProperty(NODELAY_PROPERTY) == null) System.setProperty(NODELAY_PROPERTY, "true")
        val server = HttpServer.create(InetSocketAddress(cfg.host, cfg.port), 0)
        this.httpServer = server

        server.createContext("/") { exchange ->
            try {
                val declaredLength = exchange.requestHeaders.getFirst("Content-Length")?.toLongOrNull()
                if (declaredLength != null && declaredLength > maxBody) {
                    exchange.respondPlain(HttpStatus.PayloadTooLarge.code, "Payload Too Large")
                    return@createContext
                }
                if (exchange.requestHeaders.getFirst("Upgrade").equals("websocket", ignoreCase = true)) {
                    exchange.respondPlain(HttpStatus.NotImplemented.code, "WebSockets are not supported by this server")
                    return@createContext
                }
                val bodyExceeded = AtomicBoolean(false)
                val (request, executionId) = exchange.requestToLightningServer(
                    cfg.realIpHeader, cfg.requestIdHeader, this@JdkEngine, maxBody, bodyExceeded
                )
                // Request timeout is enforced centrally in ServerRuntime.handle (per-handler HttpHandler.timeout).
                runBlocking {
                    val result: HttpResponse = this@JdkEngine.handleRoot(request, executionId)
                    // 2.5: a body that passed the cap mid-read is a 413, whatever the handler made of it.
                    exchange.write(enforceBodyLimit(result, bodyExceeded.get()))
                }
            } catch (e: BodyTooLargeException) {
                // 2.5: streamed body exceeded the cap mid-read.
                try {
                    exchange.respondPlain(HttpStatus.PayloadTooLarge.code, "Payload Too Large")
                } catch (_: Throwable) {
                }
            } catch (e: Throwable) {
                // Ensure we always send some response to avoid client hang
                try {
                    if (exchange.responseBody != null) {
                        exchange.respondPlain(500, "Internal Server Error")
                    }
                } catch (_: Throwable) {
                }
            } finally {
                try {
                    exchange.close()
                } catch (_: Throwable) {
                }
            }
        }

        val threads =
            (reliability.workerThreads ?: (java.lang.Runtime.getRuntime().availableProcessors() * 2)).coerceAtLeast(1)
        val pool = ThreadPoolExecutor(
            threads,
            threads,
            60L,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(threads * 8),
            ThreadPoolExecutor.CallerRunsPolicy(),
        )
        this.executor = pool
        server.executor = pool
        server.start()
        registerShutdownHook { shutdown() }
        logger.info { "JdkEngine started on http://${cfg.host}:${cfg.port}" }
    }

    /**
     * Gracefully shuts the engine down: cancels schedules, stops accepting new connections and
     * waits up to [EngineReliabilitySettings.shutdownDrainTimeout] for in-flight requests to finish,
     * disconnects all services, then shuts down the request thread pool. Idempotent.
     */
    public fun shutdown() {
        val server = httpServer ?: return // never started; nothing to drain
        val drain = jdkRunConfig().reliability.shutdownDrainTimeout
        gracefulShutdown(drain) { timeout ->
            // HttpServer.stop blocks up to `delay` seconds for exchanges to complete, then forces close.
            server.stop(timeout.inWholeSeconds.coerceAtLeast(0).toInt())
            executor?.shutdown()
        }
    }
}


/** Sends a plain-text response with the given status code and message. */
private fun HttpExchange.respondPlain(status: Int, message: String) {
    val bytes = message.toByteArray()
    responseHeaders.add("Content-Type", "text/plain; charset=utf-8")
    sendResponseHeaders(status, bytes.size.toLong())
    responseBody.use { it.write(bytes) }
}

/**
 * Writes a Lightning Server HttpResponse to a JDK HttpExchange.
 * Handles all response types including empty bodies, bytes, text, sinks, and sources.
 */
private suspend fun HttpExchange.write(response: HttpResponse) {
    // Copy headers from response
    for ((key, values) in response.headers.normalizedEntries) {
        for (value in values) {
            this.responseHeaders.add(key, value.toHttpString())
        }
    }

    val status = response.status.code
    response.body?.mediaType?.let {
        responseHeaders.add(HttpHeader.ContentType, it.toString())
    }
    when (val b = response.body?.data) {
        null -> {
            // Support empty body with optional content headers
            val cl = this.responseHeaders.getFirst("Content-Length")?.toLongOrNull()
            val ct = this.responseHeaders.getFirst("Content-Type")
            if (ct != null && cl != null) {
                sendResponseHeaders(status, cl)
                this.responseBody.use { /* no body */ }
            } else {
                sendResponseHeaders(status, -1)
                this.responseBody.use { /* no body */ }
            }
        }

        is Data.Bytes, is Data.Text -> {
            val bytes = b.bytes()
            sendResponseHeaders(status, bytes.size.toLong())
            this.responseBody.use { os -> os.write(bytes) }
        }

        is Data.Sink -> {
            // Unknown length; use chunked
            sendResponseHeaders(status, b.size ?: 0)
            this.responseBody.asSink().buffered().use { sink -> b.emit(sink) }
        }

        is Data.Source -> {
            sendResponseHeaders(status, b.size ?: 0)
            this.responseBody.asSink().buffered().use { sink -> b.source.transferTo(sink) }
        }

        is Data.SuspendingSource, is Data.SuspendingSink -> {
            // A known size is sent as the exact content length; 0 tells the JDK server to use chunked encoding.
            // Data.write streams every variant (blocking ones self-offload to the IO dispatcher).
            sendResponseHeaders(status, b.size ?: 0)
            this.responseBody.asSink().buffered().use { sink -> b.write(sink) }
        }
    }
}

/**
 * Converts a JDK HttpExchange to a Lightning Server HttpRequest.
 *
 * @param realIpHeader Optional header name to extract the real client IP from
 * @param requestIdHeader Optional header name carrying a trusted proxy's request ID
 * @param engine The JdkEngine instance (used for logging)
 * @return The converted HttpRequest
 */
private fun HttpExchange.requestToLightningServer(
    realIpHeader: String?,
    requestIdHeader: String?,
    engine: JdkEngine,
    maxBody: Long,
    bodyExceeded: AtomicBoolean,
): Pair<HttpRequest<PathSpec>, Execution.ID> {
    val method = this.requestMethod
    val uri = this.requestURI
    val queryParams = QueryParameters.parse(uri.rawQuery ?: "")
    val headers = this.requestHeaders.adapt()
    val hostHeader = this.requestHeaders.getFirst("Host") ?: ""
    val domain = hostHeader.substringBefore(":").ifEmpty { this.localAddress.hostString }
    val protocol = if (this.httpContext.server is com.sun.net.httpserver.HttpsServer) "https" else "http"
    val identity = with(engine) {
        headers.requestIdentity(requestIdHeader) {
            engine.logger.warn { "Request ID header for proxy '$requestIdHeader' was missing from the request." }
        }
    }
    val sourceIp = realIpHeader?.let { header ->
        headers.getProxiedSourceIp(header).also { realIp ->
            if (realIp == null)
                engine.logger.warn { "Real IP address header for proxy '$header' was missing from request [${identity.requestId}}]." }
        }
    } ?: this.remoteAddress?.address?.hostAddress ?: ""

    val contentTypeHeader = headers.contentType
    val contentLength = headers.contentLength
    // The JDK server speaks HTTP/1.1 only, so the headers settle whether a body is coming. One that
    // declares `Content-Length: 0` gets an empty body, and one with no framing at all a null one.
    val hasBody = hasRequestBody(contentLength, this.requestHeaders["Transfer-Encoding"].orEmpty())
    val body = if (hasBody && this.requestBody != null) {
        val src = this.requestBody
        TypedData.sink(
            contentTypeHeader ?: headers.contentType ?: MediaType.Application.OctetStream,
            contentLength
        ) { out ->
            try {
                copyLimited(src, maxBody) { b, off, len -> out.write(b, off, len) }
            } catch (e: BodyTooLargeException) {
                bodyExceeded.set(true)
                throw e
            }
        }
    } else if (contentLength == 0L) emptyRequestBody(contentTypeHeader) else null

    val adapted = HttpRequest(
        path = RawHttpEndpoint(uri.path ?: "/", HttpMethod(method)),
        queryParameters = queryParams,
        headers = headers,
        domain = domain,
        protocol = protocol,
        sourceIp = sourceIp,
        upstreamRequestId = identity.upstreamRequestId,
        body = body
    )
    return adapted to identity.requestId
}

/**
 * Converts JDK HTTP Headers to Lightning Server HttpHeaders.
 * Splits comma-separated header values into separate entries.
 */
private fun com.sun.net.httpserver.Headers.adapt(): HttpHeaders = HttpHeaders(
    this.entries.flatMap { (key, values) ->
        values.flatMap { v ->
            v.split(',').map { s -> key to s.trim() }
        }
    }
)

/*
 * TODO: API Recommendations
 *
 * 1. The DEFAULT_BUFFER constant is defined but never used - remove or implement buffering
 * 2. Consider adding graceful shutdown support (currently runs indefinitely)
 * 3. The error handling in start() catches all exceptions and sends generic 500 - consider
 *    more specific error responses based on exception type
 * 4. The adapt() function splits comma-separated headers, but some headers (like Set-Cookie)
 *    shouldn't be split. Consider header-specific handling.
 * 5. WebSocket upgrade requests are refused with 501. Consider also warning at startup if WebSocket
 *    endpoints are registered.
 */