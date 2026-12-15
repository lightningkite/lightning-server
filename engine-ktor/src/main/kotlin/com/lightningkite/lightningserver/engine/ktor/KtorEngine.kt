@file:OptIn(InternalLightningServerApi::class, EngineApi::class)

package com.lightningkite.lightningserver.engine.ktor

import com.lightningkite.lightningserver.definition.ServerDefinition
import com.lightningkite.lightningserver.definition.ServerSetting
import com.lightningkite.lightningserver.engine.local.enforceBodyLimit
import com.lightningkite.lightningserver.engine.local.EngineReliabilitySettings
import com.lightningkite.lightningserver.engine.local.LocalEngine
import com.lightningkite.lightningserver.engine.local.WsOversizePolicy
import com.lightningkite.lightningserver.engine.local.forceWebSocketPubSub
import com.lightningkite.lightningserver.engine.local.LocalWebSocketConnection
import com.lightningkite.lightningserver.http.*
import com.lightningkite.lightningserver.pathing.PathSpec
import com.lightningkite.lightningserver.EngineApi
import com.lightningkite.lightningserver.InternalLightningServerApi
import com.lightningkite.lightningserver.runtime.didConnectAsRoot
import com.lightningkite.lightningserver.runtime.disconnectAndCloseAsRoot
import com.lightningkite.lightningserver.runtime.handleRoot
import com.lightningkite.lightningserver.runtime.messageFromClientAsRoot
import com.lightningkite.lightningserver.runtime.willConnectAsRoot
import com.lightningkite.lightningserver.runtime.ServerRuntime
import com.lightningkite.lightningserver.runtime.handleDirectAsRoot
import com.lightningkite.lightningserver.settings.ServerSettings
import com.lightningkite.lightningserver.websockets.*
import com.lightningkite.services.data.Data
import com.lightningkite.services.data.use
import io.ktor.http.*
import io.ktor.http.HttpHeaders
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.utils.io.asSink
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.io.buffered
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * Configuration settings for the Ktor HTTP server engine.
 *
 * @property host The host address to bind to (defaults to "0.0.0.0" for all interfaces)
 * @property port The port number to listen on (defaults to 8080)
 * @property realIpHeader Header a trusted reverse proxy stamps with the client IP, such as `X-Forwarded-For`; the right-most entry is used (see [HttpHeaders.getProxiedSourceIp]). Only set it when every request arrives through that proxy.
 *                        Common values: "X-Forwarded-For", "X-Real-IP"
 * @property requestIdHeader Optional header name carrying a request ID stamped by a **trusted**
 *   reverse proxy, adopted as the authoritative request ID. Leave null (the default) to always
 *   generate one; a client-supplied ID is never trusted. The proxy must stamp version 7 UUIDs
 *   (Envoy's built-in X-Request-ID is version 4); see [requestIdentity].
 * @property reliability Shared engine reliability settings (request timeout, max body size, graceful
 *   shutdown drain, WebSocket backpressure). See [EngineReliabilitySettings]. Note that
 *   [EngineReliabilitySettings.idleTimeout] and [EngineReliabilitySettings.workerThreads] are
 *   Netty/JDK-specific and ignored by the Ktor engine.
 */
@Serializable
public data class KtorRuntimeSettings(
    val host: String = "0.0.0.0",
    val port: Int = 8080,
    val realIpHeader: String? = null,
    val requestIdHeader: String? = null,
    val reliability: EngineReliabilitySettings = EngineReliabilitySettings(),
)

/**
 * Server setting for configuring the Ktor engine runtime parameters.
 */
public val ktorRunConfig: ServerSetting.Direct<KtorRuntimeSettings> = ServerSetting(
    "ktorRunConfig",
    KtorRuntimeSettings(),
    KtorRuntimeSettings.serializer()
)

/**
 * A Lightning Server engine implementation using Ktor as the HTTP server.
 *
 * This is the recommended engine for local development and production deployment
 * when running on a dedicated server or container. It provides:
 * - Full HTTP/1.1 and HTTP/2 support (depending on Ktor engine choice)
 * - WebSocket support
 * - Background task execution
 * - Scheduled task coordination
 *
 * The engine can be started with different Ktor engine factories (Netty, CIO, Jetty, etc.)
 * using the `start()` method.
 *
 * Example usage:
 * ```kotlin
 * val engine = KtorEngine(Server.build())
 * engine.settings.loadFromFile(File("settings.json"), internalSerializersModule)
 * engine.start(Netty) // or CIO, Jetty, etc.
 * ```
 *
 * @param server The server definition to run
 * @param clock The clock to use for timing operations (defaults to System clock, overridable for testing)
 * @param disableResponseStreaming A lambda that takes a request and returns a Boolean. A return of true will disable
 *      response streaming, meaning a guaranteed known content length in the response headers. This is useful for
 *      responding to IOT devices that require ContentLength in responses due to memory limitations
 */
public class KtorEngine(
    server: ServerDefinition,
    override val clock: Clock = Clock.System,
    private val disableResponseStreaming: (HttpRequest<*>) -> Boolean = { false },
) : LocalEngine(server) {

    override val settings: ServerSettings = super.settings + ktorRunConfig

    /**
     * Adapts a Ktor Application to handle Lightning Server requests.
     * Sets up routing for both HTTP and WebSocket connections.
     */
    internal fun Application.adapt() {
        val wsSettings = webSocketSettings()
        install(WebSockets) {
            // Ktor disables server-side pings by default, and its pong timeout has no effect without
            // them. That leaves no way to notice a peer that has stopped reading: the ping send itself
            // blocks on the backed-up outgoing channel and the timeout closes the connection, so
            // enabling this is what evicts a stalled consumer instead of holding its buffers forever.
            pingPeriodMillis = wsSettings.ping?.inWholeMilliseconds ?: PINGER_DISABLED
            timeoutMillis = wsSettings.pongTimeout.inWholeMilliseconds
            // Ktor's default is Long.MAX_VALUE, i.e. a peer may ask the server to allocate without limit.
            wsSettings.maxFrameSize?.let { maxFrameSize = it.bytes }
        }

        val runConfig = ktorRunConfig()

        val reliability = runConfig.reliability
        val maxBody = reliability.maxBodySize.bytes

        routing {
            route("{...}") {
                handle {
                    // 2.5: reject oversized bodies by declared Content-Length before reading the body.
                    val declaredLength = call.request.contentLength()
                    if (declaredLength != null && declaredLength > maxBody) {
                        call.respondText("Payload Too Large", status = HttpStatusCode.PayloadTooLarge)
                        return@handle
                    }
                    // A request the headers show to have no body gets a null one.
                    // declaredLength lets the source reject a body that ends before its declared Content-Length (A1).
                    val bodySource = call.requestBodyChannelOrNull(declaredLength)
                        ?.let { KtorChannelSuspendingSource(it, maxBody, declaredLength) }
                    // Everything from here is inside the try, so the finally's cancel runs whichever step throws.
                    try {
                        val (request, executionId) = call.adaptHttpRequest(bodySource)
                        // Request timeout is enforced centrally in ServerRuntime.handle (per-handler HttpHandler.timeout).
                        val handled: HttpResponse = this@KtorEngine.handleRoot(request, executionId)
                        // 2.5: a body that passed the cap mid-read is a 413, whatever the handler made of it.
                        val result = enforceBodyLimit(handled, bodySource?.exceeded == true)

                        for (header in result.headers.normalizedEntries) {
                            for (value in header.value) {
                                call.response.header(header.key, value.toHttpString())
                            }
                        }
                        val code = HttpStatusCode.fromValue(result.status.code)
                        val type = result.body?.mediaType?.toString()?.let { ContentType.parse(it) }

                        val body = result.body?.data
                        if (body == null) {
                            val contentType = call.response.headers[HttpHeaders.ContentType]
                            val contentLength = call.response.headers[HttpHeaders.ContentLength]
                            if (contentType != null && contentLength != null) {
                                call.response.call.respondOutputStream(
                                    ContentType.parse(contentType),
                                    HttpStatusCode.NoContent,
                                    contentLength.toLong()
                                ) { close() }
                            } else
                                call.respondText("", type, code) { }
                        } else if (disableResponseStreaming(request))
                            call.respondBytes(body.bytes(), type, code)
                        else
                            when (body) {
                                is Data.Bytes -> call.respondBytes(body.data, type, code)
                                is Data.Text -> call.respondText(body.data, type, code)
                                is Data.Sink -> call.respondBytesWriter(contentType = type, status = code) {
                                    // emit is a blocking producer — run it on the IO pool (via Ktor's blocking asSink
                                    // bridge) so it streams to the channel without ever stalling the event-loop thread.
                                    val channel = this
                                    withContext(Dispatchers.IO) { channel.asSink().buffered().use { body.emit(it) } }
                                }

                                is Data.Source -> call.respondBytesWriter(contentType = type, status = code) {
                                    // Blocking streaming source: copy it to the channel on the IO pool (no full buffering).
                                    val channel = this
                                    withContext(Dispatchers.IO) {
                                        channel.asSink().buffered().use { sink -> body.source.use { sink.transferFrom(it) } }
                                    }
                                }

                                is Data.SuspendingSource, is Data.SuspendingSink -> call.respondBytesWriter(contentType = type, status = code) {
                                    // Fully cooperative: stream the body into the ByteWriteChannel via a SuspendingSink so
                                    // response writes suspend for backpressure instead of blocking the event loop.
                                    // use() is what turns a mid-body failure into a cancelled channel — without it the
                                    // engine would frame a half-written body as a complete response.
                                    KtorChannelSuspendingSink(this).use { body.writeSuspending(it) }
                                }
                            }
                    } finally {
                        // Only now is it safe to stop reading an over-limit body; see cancelRemaining().
                        bodySource?.cancelRemaining()
                    }
                }
            }
            webSocket("{...}") {
                val request = call.adaptWebSocketConnectRequest()

                val match = server.endpoints.match(
                    externalSerialization.stringArrayFormat,
                    request.path.pathSegments
                ) { it.webSocket } ?: run {
                    this@webSocket.close(
                        CloseReason(
                            CloseReason.Codes.CANNOT_ACCEPT,
                            "No matching path found for ${request.path}"
                        )
                    )
                    return@webSocket
                }
                val socketHandler = server.interceptIncomingSocket(match.value)

                // Check for direct execution capability - bypasses pub/sub overhead
                if (socketHandler is DirectExecutableWebSocketHandler<*, *> && !forceWebSocketPubSub()) {
                    @Suppress("UNCHECKED_CAST")
                    val directHandler = socketHandler as DirectExecutableWebSocketHandler<PathSpec, Any?>

                    // 2.10: bounded inbound channel with backpressure instead of Channel.UNLIMITED.
                    val incomingChannel = newWebSocketInboundChannel<WebSocketFrame>(reliability)

                    // Launch coroutine to pipe Ktor frames to our channel
                    launch {
                        try {
                            for (frame in incoming) {
                                val lkFrame = when (frame) {
                                    is Frame.Binary -> WebSocketFrame(frame.data)
                                    is Frame.Text -> WebSocketFrame(frame.readText())
                                    else -> continue // ignore ping/pong/close
                                }
                                if (reliability.webSocketOversizePolicy == WsOversizePolicy.CLOSE) {
                                    // Non-suspending offer: if the bounded buffer is full, the peer is
                                    // outrunning the handler -> close with 1009 (message too big).
                                    val result = incomingChannel.trySend(lkFrame)
                                    if (result.isFailure && !result.isClosed) {
                                        close(CloseReason(1009.toShort(), "WebSocket inbound buffer overflow"))
                                        break
                                    }
                                } else {
                                    // DROP_OLDEST / SUSPEND are handled by the channel's BufferOverflow policy.
                                    incomingChannel.send(lkFrame)
                                }
                            }
                        } finally {
                            incomingChannel.close()
                        }
                    }

                    directHandler.handleDirectAsRoot(
                        request = request,
                        incoming = incomingChannel,
                        send = { frame ->
                            when (frame) {
                                is WebSocketFrame.Binary -> send(Frame.Binary(true, frame.content))
                                is WebSocketFrame.Text -> send(Frame.Text(frame.content))
                            }
                        },
                        close = { reason ->
                            close(reason.adapt())
                        }
                    )
                } else {
                    // Standard pub/sub-based implementation (for non-direct handlers or when forced)
                    @Suppress("UNCHECKED_CAST")
                    socketHandler as WebSocketHandler<PathSpec, Any?>

                    val storage = socketHandler.willConnectAsRoot(request)

                    val connection = object : LocalWebSocketConnection<PathSpec, Any?>(
                        startingState = storage,
                        request = request,
                        handler = socketHandler,
                        scope = this@webSocket,
                        pubSub = { pubSubChannel(it) }
                    ) {
                        context(server: ServerRuntime)
                        override suspend fun send(frame: WebSocketFrame) {
                            this@webSocket.send(
                                when (frame) {
                                    is WebSocketFrame.Binary -> Frame.Binary(true, frame.content)
                                    is WebSocketFrame.Text -> Frame.Text(frame.content)
                                }
                            )
                        }

                        context(server: ServerRuntime)
                        override suspend fun close(reason: WebSocketClose) {
                            this@webSocket.close(reason.adapt())
                        }
                    }

                    var exception: Throwable? = null
                    try {
                        socketHandler.didConnectAsRoot(connection)

                        for (incoming in this.incoming) {
                            val m = when (incoming) {
                                is Frame.Binary -> WebSocketFrame(incoming.data)
                                is Frame.Text -> WebSocketFrame(incoming.readText())
                                is Frame.Close -> continue
                                is Frame.Ping -> continue
                                is Frame.Pong -> continue
                            }
                            socketHandler.messageFromClientAsRoot(connection, m)
                        }
                    } catch (e: Throwable) {
                        exception = e

                        currentCoroutineContext().ensureActive()
                    } finally {
                        // Read before entering NonCancellable, which would hide it. A socket torn down
                        // by cancellation can still leave the loop above without an exception: Ktor's
                        // reader closes `incoming` normally, and receiving from a closed channel does
                        // not check for cancellation.
                        val cancelled = !currentCoroutineContext().isActive
                        val failure = exception
                        withContext(NonCancellable) {
                            val reason = when {
                                failure != null -> WebSocketClose.exceptional(failure)
                                cancelled -> WebSocketClose.GOING_AWAY
                                // Ktor records the close frame either side sent, or 1006 when the
                                // connection went with none. It finishes recording just after
                                // `incoming` ends, and may be held up sending its own close frame to a
                                // peer that is not reading, so the wait is bounded.
                                else -> withTimeoutOrNull(CLOSE_REASON_WAIT) { closeReason.await() }
                                    ?.adapt()
                                    ?: WebSocketClose.GOING_AWAY
                            }
                            socketHandler.disconnectAndCloseAsRoot(connection, reason = reason)
                        }
                    }
                }
            }
        }
    }

    /**
     * Starts the Ktor server with the specified engine factory.
     *
     * This method:
     * 1. Ensures settings are ready and validated
     * 2. Runs any startup tasks defined in the server
     * 3. Starts the schedule coordinator, unless [schedules] is `false`
     * 4. Starts the HTTP server and blocks until shutdown
     *
     * @param TEngine The type of Ktor engine
     * @param TConfiguration The type of engine configuration
     * @param factory The Ktor engine factory (e.g., Netty, CIO, Jetty)
     * @param schedules Whether this instance runs scheduled tasks. Pass `false` when another instance runs them.
     *
     * Example:
     * ```kotlin
     * engine.start(Netty)
     * ```
     */
    /**
     * The port the server is bound to, or null until it is accepting connections.
     * Useful for finding the actual port when configured with port 0 (OS-chosen).
     */
    @Volatile
    public var boundPort: Int? = null
        private set

    @JvmOverloads
    public fun <TEngine : ApplicationEngine, TConfiguration : ApplicationEngine.Configuration> start(
        factory: ApplicationEngineFactory<TEngine, TConfiguration>,
        schedules: Boolean = true,
    ) {
        this.settings.ready()
        runBlocking { runStartupTasks() }
        val reliability = ktorRunConfig().reliability
        if (schedules) startSchedules(reliability.scheduleLockTtl)
        val drainMillis = reliability.shutdownDrainTimeout.inWholeMilliseconds
        val server = embeddedServer(
            factory = factory,
            port = ktorRunConfig().port,
            host = ktorRunConfig().host,
            module = { adapt() },
            watchPaths = listOf()
        )
        server.monitor.subscribe(ServerReady) {
            boundPort = runBlocking { server.engine.resolvedConnectors().first().port }
        }
        // 2.4: graceful shutdown on SIGTERM/SIGINT — stop accepting + drain in-flight, then
        // disconnect services. We block below to preserve the wait=true contract of the old call.
        registerShutdownHook {
            gracefulShutdown(reliability.shutdownDrainTimeout) {
                server.stop(gracePeriodMillis = drainMillis, timeoutMillis = drainMillis)
            }
        }
        server.start(wait = true)
    }

}

/** How long a socket's disconnect waits for Ktor to finish recording why it closed. */
private val CLOSE_REASON_WAIT = 1.seconds

/**
 * Helper class for type-safe retrieval of values with serializers.
 * Wraps a retrieval function that takes a serializer and returns the corresponding value.
 */
@JvmInline
private value class TypeRetriever(val retriever: (KSerializer<*>) -> Any?) {
    @Suppress("UNCHECKED_CAST")
    operator fun <T> invoke(serializer: KSerializer<T>): T = retriever(serializer) as T

    companion object {
        fun of(retriever: (KSerializer<Nothing>) -> Nothing): TypeRetriever {
            @Suppress("UNCHECKED_CAST")
            return TypeRetriever(retriever as (KSerializer<*>) -> Any?)
        }

        fun literal(value: Any?) = TypeRetriever { value }
    }
}

/*
 * TODO: API Recommendations
 *
 * 1. The start() method uses runBlocking which could block the calling thread unexpectedly.
 *    Consider documenting this behavior or providing a suspending alternative.
 * 2. The watchPaths parameter in embeddedServer is always empty - consider exposing this
 *    for development-time auto-reload functionality.
 * 3. The realIpHeader warning logs but doesn't fail - consider documenting the security
 *    implications of a missing real IP header when behind a proxy.
 * 4. Consider adding a graceful shutdown method that stops schedules and drains connections.
 * 5. The WebSocket path is extracted from query parameter with a "pathHack" - this seems
 *    like a workaround that should be documented or cleaned up.
 */
