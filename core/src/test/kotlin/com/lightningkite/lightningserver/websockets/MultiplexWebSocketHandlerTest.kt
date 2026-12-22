@file:Suppress("DEPRECATION")

package com.lightningkite.lightningserver.websockets

import com.lightningkite.lightningserver.runtime.ServerRuntime
import com.lightningkite.lightningserver.BadRequestException
import com.lightningkite.lightningserver.MultiplexMessage
import com.lightningkite.lightningserver.definition.builder.ServerBuilder
import com.lightningkite.lightningserver.pathing.PathSpec
import com.lightningkite.lightningserver.runtime.messageFromSubscriptionWithMetrics
import com.lightningkite.lightningserver.runtime.send
import com.lightningkite.lightningserver.runtime.engine
import com.lightningkite.lightningserver.runtime.test.execute
import com.lightningkite.lightningserver.runtime.test.test
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.serializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class MultiplexWebSocketHandlerTest {

    object TestServer : ServerBuilder() {
        val broadcast = path.path("broadcast").topic(String.serializer())
        val mirror = path.path("mirror") bind WebSocketHandler(
            storageSerializer = Unit.serializer(),
            willConnect = { Unit },
            didConnect = { subscribe(broadcast) },
            topicHandlers = {
                broadcast bind { send(WebSocketFrame(it.value)) }
            },
            messageFromClient = { frame -> send(frame) },
            disconnect = {}
        )
        val other = path.path("other") bind WebSocketHandler(
            storageSerializer = Unit.serializer(),
            willConnect = { Unit },
            didConnect = {},
            topicHandlers = {},
            messageFromClient = { frame ->
                if (frame is WebSocketFrame.Text) send(WebSocketFrame("other:" + frame.text))
                else send(frame)
            },
            disconnect = {}
        )
        val toggle = path.path("toggle") bind WebSocketHandler(
            storageSerializer = Unit.serializer(),
            willConnect = { Unit },
            didConnect = { subscribe(broadcast) },
            topicHandlers = {
                broadcast bind { send(WebSocketFrame(it.value)) }
            },
            messageFromClient = { frame ->
                if (frame is WebSocketFrame.Text && frame.text == "off") unsubscribe(broadcast)
                else send(frame)
            },
            disconnect = {}
        )
        val failsOnBroadcast = path.path("fails-on-broadcast") bind WebSocketHandler(
            storageSerializer = Unit.serializer(),
            willConnect = { Unit },
            didConnect = { subscribe(broadcast) },
            topicHandlers = {
                broadcast bind { throw IllegalStateException("broadcast failed") }
            },
        )
        val updatesOnBroadcast = path.path("updates-on-broadcast") bind WebSocketHandler(
            storageSerializer = Unit.serializer(),
            willConnect = { Unit },
            didConnect = { subscribe(broadcast) },
            topicHandlers = {
                broadcast bind { updateStateImmediately { } }
            },
            disconnect = { disconnected.add("/updates-on-broadcast") }
        )
        val disconnected = ArrayList<String>()
        val mirrorRecordsDisconnect = path.path("mirror-records-disconnect") bind WebSocketHandler(
            storageSerializer = Unit.serializer(),
            willConnect = { Unit },
            didConnect = { subscribe(broadcast) },
            topicHandlers = {
                broadcast bind { send(WebSocketFrame(it.value)) }
            },
            disconnect = { disconnected.add("/mirror-records-disconnect") }
        )
        val failsToDisconnect = path.path("fails-to-disconnect") bind WebSocketHandler(
            storageSerializer = Unit.serializer(),
            willConnect = { Unit },
            disconnect = { throw IllegalStateException("disconnect failed") }
        )
        val recordsDisconnect = path.path("records-disconnect") bind WebSocketHandler(
            storageSerializer = Unit.serializer(),
            willConnect = { Unit },
            disconnect = { disconnected.add("/records-disconnect") }
        )
        val multiplex = path.path("multiplex") bind MultiplexWebSocketHandler()
    }

    // On AWS, sending over a socket that is going away throws; each channel's close used to send an
    // "end" message, so the first channel's failure skipped every channel after it.
    @Test
    fun physical_disconnect_disconnects_every_channel_without_sending() = runBlocking {
        TestServer.disconnected.clear()
        TestServer.test(settings = {}) {
            val mux = TestServer.multiplex.test()
            val json = engine.externalSerialization.json
            for ((channel, path) in listOf("f" to "/fails-to-disconnect", "r" to "/records-disconnect")) {
                val start = MultiplexMessage(channel = channel, path = path, start = true)
                mux.send(WebSocketFrame.Text(json.encodeToString(MultiplexMessage.serializer(), start)))
            }

            mux.onMessageSent = { throw IllegalStateException("socket is gone: $it") }
            mux.close()

            assertEquals(listOf("/records-disconnect"), TestServer.disconnected)
        }
    }

    // The decoder's own message can echo the client's input, and a decode failure used to close the
    // physical socket as a server fault.
    @Test
    fun malformed_frame_closes_as_a_policy_violation_with_a_fixed_message() = runBlocking {
        TestServer.test(settings = {}) {
            val mux = TestServer.multiplex.test()
            val thrown = assertFailsWith<BadRequestException> { mux.send(WebSocketFrame.Text("{not json <script>")) }
            val close = WebSocketClose.exceptional(thrown)
            assertEquals(WebSocketClose.Code.VIOLATED_POLICY, close.code)
            assertEquals("Invalid multiplex message", close.message)
        }
    }

    @Test
    fun binary_frames_are_kotlin_wire_format() = runBlocking {
        TestServer.test(settings = {}) {
            val mux = TestServer.multiplex.test()
            val wire = engine.externalSerialization.kotlinWireFormat
            var last: WebSocketFrame? = null
            mux.onMessageSent = { last = it }

            val start = MultiplexMessage(channel = "a", path = "/mirror", start = true)
            mux.send(WebSocketFrame.Binary(wire.encodeToByteArray(MultiplexMessage.serializer(), start)))
            val ack = engine.externalSerialization.json.decodeFromString(MultiplexMessage.serializer(), (last as WebSocketFrame.Text).text)
            assertEquals("a", ack.channel)
            assertEquals(true, ack.start)

            val old = engine.externalSerialization.kotlinBytesFormat
            val oldFrame = WebSocketFrame.Binary(old.encodeToByteArray(MultiplexMessage.serializer(), MultiplexMessage(channel = "a", data = "x")))
            assertFailsWith<BadRequestException> { mux.send(oldFrame) }
        }
    }

    @Test
    fun multiplex_basic_flow() = runBlocking {
        TestServer.test(settings = {}) {
            val mux = TestServer.multiplex.test()
            val json = engine.externalSerialization.json
            var last: WebSocketFrame? = null
            mux.onMessageSent = { last = it }
            // Start channel a -> /mirror
            val startMirror = MultiplexMessage(channel = "a", path = "/mirror", start = true)
            mux.send(WebSocketFrame.Text(json.encodeToString(MultiplexMessage.serializer(), startMirror)))
            // server should acknowledge start
            val ack = last as WebSocketFrame.Text
            val ackMsg = json.decodeFromString(MultiplexMessage.serializer(), ack.text)
            assertEquals("a", ackMsg.channel)
            assertEquals(true, ackMsg.start)

            // Send normal message through channel a, expect mirrored back
            val data = MultiplexMessage(channel = "a", data = "ping")
            mux.send(WebSocketFrame.Text(json.encodeToString(MultiplexMessage.serializer(), data)))
            val echoed = last as WebSocketFrame.Text
            val echoedMsg = json.decodeFromString(MultiplexMessage.serializer(), echoed.text)
            assertEquals("a", echoedMsg.channel)
            assertEquals("ping", echoedMsg.data)

            // Start channel b -> /other
            val startOther = MultiplexMessage(channel = "b", path = "/other", start = true)
            mux.send(WebSocketFrame.Text(json.encodeToString(MultiplexMessage.serializer(), startOther)))
            // acknowledge
            val ack2 = json.decodeFromString(MultiplexMessage.serializer(), (last as WebSocketFrame.Text).text)
            assertEquals("b", ack2.channel)
            assertEquals(true, ack2.start)

            // Send to b and verify handler prefix applied
            val bData = MultiplexMessage(channel = "b", data = "x")
            mux.send(WebSocketFrame.Text(json.encodeToString(MultiplexMessage.serializer(), bData)))
            val bEcho = json.decodeFromString(MultiplexMessage.serializer(), (last as WebSocketFrame.Text).text)
            assertEquals("b", bEcho.channel)
            assertEquals("other:x", bEcho.data)

            // Broadcast topic should hit both mirror subscribers through multiplex wrapper
            execute { TestServer.broadcast.send("topic!") }
            val tEcho = json.decodeFromString(MultiplexMessage.serializer(), (last as WebSocketFrame.Text).text)
            // last received could be either for a or b depending on order; ensure it's one of them and content matches
            assert(listOf("a", "b").contains(tEcho.channel))
            assertEquals("topic!", tEcho.data)

            // End channel a
            val endA = MultiplexMessage(channel = "a", end = true)
            mux.send(WebSocketFrame.Text(json.encodeToString(MultiplexMessage.serializer(), endA)))
            val endAck = json.decodeFromString(MultiplexMessage.serializer(), (last as WebSocketFrame.Text).text)
            assertEquals("a", endAck.channel)
            assertEquals(true, endAck.end)

            mux.close()
        }
    }

    /**
     * Regression test: unsubscribe used to *add* the topic to the channel's set instead of removing it,
     * so a channel could never stop receiving a topic once subscribed, and the underlying subscription
     * was never released. A connection that had ever subscribed broadly kept that firehose for its
     * whole session.
     */
    @Test
    fun unsubscribe_actually_stops_delivery() = runBlocking {
        TestServer.test(settings = {}) {
            val mux = TestServer.multiplex.test()
            val json = engine.externalSerialization.json
            var last: WebSocketFrame? = null
            mux.onMessageSent = { last = it }

            suspend fun send(message: MultiplexMessage) =
                mux.send(WebSocketFrame.Text(json.encodeToString(MultiplexMessage.serializer(), message)))

            send(MultiplexMessage(channel = "t", path = "/toggle", start = true))

            // While subscribed, a broadcast reaches the channel.
            execute { TestServer.broadcast.send("first") }
            val received = json.decodeFromString(MultiplexMessage.serializer(), (last as WebSocketFrame.Text).text)
            assertEquals("t", received.channel)
            assertEquals("first", received.data)

            // Ask the handler to unsubscribe, then broadcast again.
            send(MultiplexMessage(channel = "t", data = "off"))
            last = null
            execute { TestServer.broadcast.send("second") }

            assertNull(last, "Channel kept receiving the topic after unsubscribing")

            mux.close()
        }
    }

    @Test
    fun channel_failing_on_a_broadcast_does_not_stop_the_others() = runBlocking {
        TestServer.test(settings = {}) {
            val mux = TestServer.multiplex.test()
            val json = engine.externalSerialization.json
            for ((channel, path) in listOf("f" to "/fails-on-broadcast", "m" to "/mirror")) {
                val start = MultiplexMessage(channel = channel, path = path, start = true)
                mux.send(WebSocketFrame.Text(json.encodeToString(MultiplexMessage.serializer(), start)))
            }
            val received = ArrayList<MultiplexMessage>()
            mux.onMessageSent = {
                received += json.decodeFromString(MultiplexMessage.serializer(), (it as WebSocketFrame.Text).text)
            }

            execute { TestServer.broadcast.send("first") }
            assertEquals(listOf("first"), received.filter { it.channel == "m" }.map { it.data })
            assertEquals(listOf(true), received.filter { it.channel == "f" }.map { it.end })

            // The failed channel is gone, and the other still works.
            received.clear()
            execute { TestServer.broadcast.send("second") }
            assertEquals(listOf("m" to "second"), received.map { it.channel to it.data })

            mux.close()
        }
    }

    // API Gateway answers 429 when a client reads too slowly.  A channel that can neither get the message nor be told
    // it ended would look healthy to a client that missed something, so the engine has to end the socket.
    @Test
    fun delivery_fails_if_the_client_cannot_be_told_that_a_channel_ended() = runBlocking {
        TestServer.disconnected.clear()
        TestServer.test(settings = {}) {
            val mux = TestServer.multiplex.test()
            val json = engine.externalSerialization.json
            for ((channel, path) in listOf("slow" to "/mirror-records-disconnect", "fine" to "/mirror")) {
                val start = MultiplexMessage(channel = channel, path = path, start = true)
                mux.send(WebSocketFrame.Text(json.encodeToString(MultiplexMessage.serializer(), start)))
            }
            val received = ArrayList<MultiplexMessage>()
            mux.onMessageSent = {
                val message = json.decodeFromString(MultiplexMessage.serializer(), (it as WebSocketFrame.Text).text)
                if (message.channel == "slow") throw IllegalStateException("client buffer full")
                received += message
            }

            assertFailsWith<IllegalStateException> {
                execute {
                    TestServer.multiplex.messageFromSubscriptionWithMetrics(
                        mux.server,
                        WebSocketSubscriptionMessage(TestServer.broadcast, "hello"),
                    )
                }
            }
            assertEquals(listOf("fine" to "hello"), received.map { it.channel to it.data })

            mux.close() // as the engine now does
            assertEquals(listOf("/mirror-records-disconnect"), TestServer.disconnected, "each channel disconnects once")
        }
    }

    /** On AWS, a socket that disconnected during a delivery has no stored state left to read or update. */
    private class GoneConnection<PATH : PathSpec, STORAGE>(
        private val basis: WebSocketConnection<PATH, STORAGE>,
    ) : WebSocketConnection<PATH, STORAGE> by basis {
        class Gone : Exception()

        context(server: ServerRuntime)
        override suspend fun repullState(): STORAGE = throw Gone()

        context(server: ServerRuntime)
        override suspend fun updateStateImmediately(modification: (STORAGE) -> STORAGE): STORAGE = throw Gone()
    }

    @Test
    fun socket_gone_during_a_broadcast_is_not_disconnected_again() = runBlocking {
        TestServer.disconnected.clear()
        TestServer.test(settings = {}) {
            val mux = TestServer.multiplex.test()
            val json = engine.externalSerialization.json
            val start = MultiplexMessage(channel = "u", path = "/updates-on-broadcast", start = true)
            mux.send(WebSocketFrame.Text(json.encodeToString(MultiplexMessage.serializer(), start)))

            assertFailsWith<GoneConnection.Gone> {
                execute {
                    TestServer.multiplex.messageFromSubscriptionWithMetrics(
                        GoneConnection(mux.server),
                        WebSocketSubscriptionMessage(TestServer.broadcast, "hello"),
                    )
                }
            }
            assertEquals(emptyList(), TestServer.disconnected)
        }
    }
}
