package com.lightningkite.lightningserver.benchmark

import com.lightningkite.lightningserver.auth.noAuth
import com.lightningkite.lightningserver.definition.builder.ServerBuilder
import com.lightningkite.lightningserver.definition.generalSettings
import com.lightningkite.lightningserver.definition.loggingSettings
import com.lightningkite.lightningserver.definition.secretBasis
import com.lightningkite.lightningserver.definition.telemetrySettings
import com.lightningkite.lightningserver.engine.jdk.JdkEngine
import com.lightningkite.lightningserver.engine.jdk.JdkRuntimeSettings
import com.lightningkite.lightningserver.engine.jdk.jdkRunConfig
import com.lightningkite.lightningserver.engine.ktor.KtorEngine
import com.lightningkite.lightningserver.engine.ktor.KtorRuntimeSettings
import com.lightningkite.lightningserver.engine.ktor.ktorRunConfig
import com.lightningkite.lightningserver.engine.local.EngineReliabilitySettings
import com.lightningkite.lightningserver.engine.local.LocalEngine
import com.lightningkite.lightningserver.engine.local.engineCache
import com.lightningkite.lightningserver.engine.local.enginePubSub
import com.lightningkite.lightningserver.engine.local.forceWebSocketPubSub
import com.lightningkite.lightningserver.engine.netty.NettyEngine
import com.lightningkite.lightningserver.engine.netty.NettyRuntimeSettings
import com.lightningkite.lightningserver.engine.netty.nettyRunConfig
import com.lightningkite.lightningserver.http.HttpHandler
import com.lightningkite.lightningserver.http.HttpResponse
import com.lightningkite.lightningserver.http.get
import com.lightningkite.lightningserver.http.post
import com.lightningkite.lightningserver.pathing.PathSpec0
import com.lightningkite.lightningserver.plainText
import com.lightningkite.lightningserver.serialization.registerBasicMediaTypeCoders
import com.lightningkite.lightningserver.settings.set
import com.lightningkite.lightningserver.typed.ApiHttpHandler
import com.lightningkite.lightningserver.websockets.WebSocketHandler
import com.lightningkite.lightningserver.websockets.webSocketSettings
import com.lightningkite.services.data.Data
import com.lightningkite.services.data.MediaType
import com.lightningkite.services.data.TypedData
import io.ktor.server.netty.Netty
import kotlinx.io.Buffer
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import java.io.ByteArrayInputStream
import kotlin.time.Duration.Companion.seconds

/** The size of the body each upload and download scenario moves. */
internal const val PAYLOAD_BYTES = 1024 * 1024

/** The size of the pieces the `stream` endpoint writes its body in. */
private const val STREAM_PIECE_BYTES = 64 * 1024

@Serializable
internal data class OrderLine(val sku: String, val quantity: Int, val unitPrice: Double)

@Serializable
internal data class Order(val id: Int, val customer: String, val lines: List<OrderLine>, val note: String? = null)

@Serializable
internal data class Receipt(val orderId: Int, val customer: String, val lineCount: Int, val total: Double)

/**
 * The server every engine is measured with. Its handlers do as little as they can, so what a
 * scenario measures is the engine and the framework around the handler, not the handler.
 */
internal object BenchmarkServer : ServerBuilder() {
    init {
        registerBasicMediaTypeCoders()
    }

    private val payload = ByteArray(PAYLOAD_BYTES) { it.toByte() }
    private val streamPiece = ByteArray(STREAM_PIECE_BYTES) { it.toByte() }

    /** The least a request can cost: no request body, a few bytes of response. */
    val plain = path.path("plain").get bind HttpHandler<PathSpec0> { HttpResponse.plainText("Hello, world!") }

    /** A typed endpoint: a small JSON body decoded, and a small JSON body encoded. */
    val json = path.path("json").post bind ApiHttpHandler(
        summary = "Price an order",
        auth = noAuth,
        implementation = { input: Order ->
            Receipt(
                orderId = input.id,
                customer = input.customer,
                lineCount = input.lines.size,
                total = input.lines.sumOf { it.quantity * it.unitPrice },
            )
        },
    )

    /** Reads a request body as it arrives and throws it away. */
    val upload = path.path("upload").post bind HttpHandler<PathSpec0> { request ->
        var total = 0L
        request.body?.let { body ->
            val source = body.data.suspendingSource()
            val buffer = Buffer()
            while (true) {
                val read = source.read(buffer)
                if (read < 0) break
                total += read
                buffer.clear()
            }
        }
        HttpResponse.plainText(total.toString())
    }

    /** A response body that is already in memory. */
    val download = path.path("download").get bind HttpHandler<PathSpec0> {
        HttpResponse(body = TypedData(Data.Bytes(payload), MediaType.Application.OctetStream))
    }

    /** A response body of unknown length, written a piece at a time by suspending code. */
    val stream = path.path("stream").get bind HttpHandler<PathSpec0> {
        HttpResponse(body = TypedData.suspendingSink(MediaType.Application.OctetStream) { sink ->
            repeat(PAYLOAD_BYTES / STREAM_PIECE_BYTES) { sink.write(Buffer().apply { write(streamPiece) }) }
        })
    }

    /** A response body read from a blocking source of known length, as a file is. */
    val source = path.path("source").get bind HttpHandler<PathSpec0> {
        HttpResponse(
            body = TypedData.source(
                ByteArrayInputStream(payload).asSource().buffered(),
                MediaType.Application.OctetStream,
                PAYLOAD_BYTES.toLong(),
            )
        )
    }

    /** Sends back every message it is sent. */
    val echo = path.path("echo") bind WebSocketHandler(
        storageSerializer = Unit.serializer(),
        willConnect = { Unit },
        messageFromClient = { frame -> send(frame) },
    )
}

/** Gives the settings every engine has their defaults. */
private fun LocalEngine.useFrameworkDefaults() {
    settings.run {
        generalSettings.useDefault()
        secretBasis.useDefault()
        loggingSettings.useDefault()
        telemetrySettings.useDefault()
        enginePubSub.useDefault()
        engineCache.useDefault()
        forceWebSocketPubSub.useDefault()
        webSocketSettings.useDefault()
    }
}

/**
 * Serves [BenchmarkServer] with one engine until the process is stopped. Run by [main] of the
 * benchmark, once for each engine, in a process of its own.
 *
 * Arguments: the engine (`ktor`, `netty` or `jdk`), the port, and optionally `nettyWorkers=N`, the
 * number of event loop threads the Netty engine is given in place of Netty's default.
 */
internal object BenchmarkServerMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val engine = args[0]
        val port = args[1].toInt()
        val host = "127.0.0.1"
        val nettyWorkers = args.drop(2).firstOrNull { it.startsWith("nettyWorkers=") }?.substringAfter('=')?.toInt()
        // Nothing is in flight when the benchmark stops a server, so there is nothing to wait for.
        val reliability = EngineReliabilitySettings(shutdownDrainTimeout = 1.seconds)
        val definition = BenchmarkServer.build()
        when (engine) {
            "ktor" -> KtorEngine(definition).apply {
                useFrameworkDefaults()
                settings.run { ktorRunConfig set KtorRuntimeSettings(host = host, port = port, reliability = reliability) }
                start(Netty)
            }

            "netty" -> NettyEngine(definition).apply {
                useFrameworkDefaults()
                settings.run {
                    nettyRunConfig set NettyRuntimeSettings(host = host, port = port, workerThreads = nettyWorkers, reliability = reliability)
                }
                start()
            }

            "jdk" -> JdkEngine(definition).apply {
                useFrameworkDefaults()
                settings.run { jdkRunConfig set JdkRuntimeSettings(host = host, port = port, reliability = reliability) }
                start()
            }

            else -> error("Unknown engine '$engine'")
        }
    }
}
