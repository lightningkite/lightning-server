@file:OptIn(InternalLightningServerApi::class, EngineApi::class)

package com.lightningkite.lightningserver.engine.local

import com.lightningkite.lightningserver.EngineApi
import com.lightningkite.lightningserver.InternalLightningServerApi
import com.lightningkite.lightningserver.definition.builder.ServerBuilder
import com.lightningkite.lightningserver.pathing.PathSpec0
import com.lightningkite.lightningserver.runtime.ServerRuntime
import com.lightningkite.lightningserver.runtime.engine
import com.lightningkite.lightningserver.runtime.test.execute
import com.lightningkite.lightningserver.runtime.test.test
import com.lightningkite.lightningserver.websockets.*
import com.lightningkite.services.pubsub.LocalPubSub
import com.lightningkite.services.pubsub.PubSubChannel
import kotlinx.coroutines.*
import kotlinx.serialization.builtins.serializer
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals

class LocalWebSocketConnectionTest {
    object TestServer : ServerBuilder() {
        val topic = path.path("topic").topic(String.serializer())
        val received: MutableList<String> = Collections.synchronizedList(ArrayList())
        val socket = path.path("socket") bind WebSocketHandler<PathSpec0, Int>(
            willConnect = { 0 },
            topicHandlers = { topic bind { received += it.value } },
        )
        val leavesAfterOne = path.path("leaves-after-one") bind WebSocketHandler<PathSpec0, Int>(
            willConnect = { 0 },
            topicHandlers = {
                topic bind {
                    unsubscribe(topic)
                    delay(1)
                    received += it.value
                }
            },
        )
    }

    private class TestConnection(
        scope: CoroutineScope,
        channel: PubSubChannel<Any?>,
        request: WebSocketConnectRequest<PathSpec0>,
        handler: WebSocketHandler<PathSpec0, Int> = TestServer.socket,
    ) : LocalWebSocketConnection<PathSpec0, Int>(0, request, handler, scope, { channel }) {
        context(server: ServerRuntime)
        override suspend fun send(frame: WebSocketFrame) = Unit

        context(server: ServerRuntime)
        override suspend fun close(reason: WebSocketClose) = Unit
    }

    // Each subscription delivers on its own coroutine, so handlers of one socket update its state at the same time.
    @Test
    fun concurrent_state_updates_are_all_kept() = runBlocking {
        TestServer.test(settings = {}) {
            val request = TestServer.socket.test().request
            @Suppress("UNCHECKED_CAST")
            val channel = LocalPubSub("test", engine).string("topic") as PubSubChannel<Any?>
            val connection = TestConnection(this@runBlocking, channel, request)
            execute {
                coroutineScope {
                    repeat(8) {
                        launch(Dispatchers.Default) {
                            repeat(5_000) {
                                connection.updateStateImmediately { it + 1 }
                                connection.queueStateUpdate { it + 1 }
                            }
                        }
                    }
                }
            }
            assertEquals(80_000, connection.currentState)
        }
    }

    @Test
    fun message_published_right_after_subscribing_is_delivered() = runBlocking {
        TestServer.test(settings = {}) {
            TestServer.received.clear()
            val request = TestServer.socket.test().request
            @Suppress("UNCHECKED_CAST")
            val channel = LocalPubSub("test", engine).string("topic") as PubSubChannel<Any?>
            val connection = TestConnection(this@runBlocking, channel, request)
            execute {
                connection.subscribe(TestServer.topic.request())
                channel.emit("right away")
                withTimeoutOrNull(1_000) { while (TestServer.received.isEmpty()) delay(10) }
                connection.unsubscribe(TestServer.topic.request())
            }
            assertEquals(listOf("right away"), TestServer.received.toList())
        }
    }

    // Unsubscribing used to cancel the coroutine the handler itself runs on.
    @Test
    fun handler_that_unsubscribes_finishes_its_message_and_gets_no_more() = runBlocking {
        TestServer.test(settings = {}) {
            TestServer.received.clear()
            val request = TestServer.leavesAfterOne.test().request
            @Suppress("UNCHECKED_CAST")
            val channel = LocalPubSub("test", engine).string("topic") as PubSubChannel<Any?>
            val subscriptions = CoroutineScope(Dispatchers.Default)
            val connection = TestConnection(subscriptions, channel, request, TestServer.leavesAfterOne)
            execute {
                connection.subscribe(TestServer.topic.request())
                channel.emit("first")
                channel.emit("second")
            }
            val ended = withTimeoutOrNull(5_000) { subscriptions.coroutineContext.job.children.toList().joinAll() }
            assertEquals(Unit, ended, "the subscription is still running")
            assertEquals(listOf("first"), TestServer.received.toList())
            subscriptions.cancel()
        }
    }

    @Test
    fun subscribing_twice_at_once_keeps_one_subscription() = runBlocking {
        TestServer.test(settings = {}) {
            val request = TestServer.socket.test().request
            @Suppress("UNCHECKED_CAST")
            val channel = LocalPubSub("test", engine).string("topic") as PubSubChannel<Any?>
            val sockets = CoroutineScope(Dispatchers.Default)
            execute {
                repeat(200) {
                    val connection = TestConnection(sockets, channel, request)
                    coroutineScope {
                        repeat(8) { launch(Dispatchers.Default) { connection.subscribe(TestServer.topic.request()) } }
                    }
                    connection.unsubscribe(TestServer.topic.request())
                }
            }
            val leftOver = withTimeoutOrNull(1_000) { sockets.coroutineContext.job.children.toList().joinAll() }
            assertEquals(Unit, leftOver, "unsubscribing left a subscription running")
            sockets.cancel()
        }
    }
}
