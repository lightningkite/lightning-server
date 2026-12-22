package com.lightningkite.lightningserver.websockets

import com.lightningkite.lightningserver.*
import com.lightningkite.lightningserver.http.*
import com.lightningkite.lightningserver.pathing.*
import com.lightningkite.lightningserver.runtime.*
import com.lightningkite.lightningserver.runtime.Execution
import com.lightningkite.lightningserver.serialization.Serialization
import com.lightningkite.services.data.Unsafe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.*

@Serializable
public data class MultiplexWebSocketHandlerState(
    val map: Map<String, MultiplexWebSocketHandlerConnectionInfo>,
) {
    internal operator fun contains(topic: String): Boolean = map.values.any { info -> info.topics.contains(topic) }
}

@Serializable
public data class MultiplexWebSocketHandlerConnectionInfo(
    val storage: AnonType,
    val topics: Set<String> = setOf(),
    val request: WebSocketConnectRequest<*>,
)

public class MultiplexWebSocketHandler() : WebSocketHandler<PathSpec0, MultiplexWebSocketHandlerState> {
    override val storageSerializer: KSerializer<MultiplexWebSocketHandlerState> get() = serializer()

    private class VirtualConnection<T>(
        val wrapped: WebSocketConnection<PathSpec0, MultiplexWebSocketHandlerState>,
        val channel: String,
        val handler: WebSocketHandler<PathSpec, T>,
        internalSerialization: Serialization,
        val physicalSocketClosing: Boolean,
    ) : WebSocketConnection<PathSpec, T> {
        private inline fun MultiplexWebSocketHandlerState.updateChannel(
            channel: String,
            change: (MultiplexWebSocketHandlerConnectionInfo) -> MultiplexWebSocketHandlerConnectionInfo,
        ): MultiplexWebSocketHandlerState {
            val existing = map[channel] ?: return this
            return copy(map = map + (channel to change(existing)))
        }

        @Suppress("UNCHECKED_CAST")
        override val request: WebSocketConnectRequest<PathSpec> get() = wrapped.currentState.map.getValue(channel).request as WebSocketConnectRequest<PathSpec>
        override var currentState: T = wrapped.currentState.map.getValue(channel).storage.value(
            internalSerialization.kotlinWireFormat,
            handler.storageSerializer
        )
            private set

        var clientKnowsItEnded = false
            private set

        context(server: ServerRuntime)
        override suspend fun close(reason: WebSocketClose) {
            // Sending over a socket that is going away fails, and its state is going with it.
            if (physicalSocketClosing) return
            wrapped.send(
                serverRuntime.externalSerialization.json.encodeToString(
                    MultiplexMessage(
                        channel,
                        end = true,
                        error = reason.cause?.let { reason.message ?: "Unknown Error" }
                    )
                )
            )
            clientKnowsItEnded = true
            // This matches previous behavior.
            if (reason.isExceptional) wrapped.queueStateUpdate { it.copy(map = it.map - channel) }
            else wrapped.updateStateImmediately { it.copy(map = it.map - channel) }
        }

        context(server: ServerRuntime)
        override suspend fun send(frame: WebSocketFrame) = wrapped.send(
            server.externalSerialization.json.encodeToString(
                MultiplexMessage(
                    channel = channel,
                    data = frame.text
                )
            )
        )

        context(server: ServerRuntime)
        override suspend fun repullState(): T {
            val info = wrapped.repullState().map[channel]
                ?: throw IllegalStateException("Multiplex channel $channel was closed while it was being handled.")

            return info.storage.value(
                server.internalSerialization.kotlinWireFormat,
                handler.storageSerializer
            )
        }

        context(server: ServerRuntime)
        override suspend fun subscribe(topic: WebSocketSubscriptionRequest<*, *>) {
            val asString = topic.topicPath()
            if (asString !in wrapped.currentState) wrapped.subscribe(topic)
            wrapped.updateStateImmediately { data ->
                data.updateChannel(channel) { it.copy(topics = it.topics + asString) }
            }
        }

        context(server: ServerRuntime)
        override suspend fun unsubscribe(topic: WebSocketSubscriptionRequest<*, *>) {
            val asString = topic.topicPath()
            val newState = wrapped.updateStateImmediately { data ->
                data.updateChannel(channel) { it.copy(topics = it.topics - asString) }
            }
            // Only detach the underlying subscription once no channel on this socket still wants it.
            if (asString !in newState) wrapped.unsubscribe(topic)
        }

        context(server: ServerRuntime)
        override suspend fun queueStateUpdate(modification: (T) -> T) {
            wrapped.queueStateUpdate { data ->
                data.updateChannel(channel) { info ->
                    val underlying = info.storage.value(
                        server.internalSerialization.kotlinWireFormat,
                        handler.storageSerializer
                    )
                    info.copy(
                        storage = AnonType(
                            server.internalSerialization.kotlinWireFormat,
                            modification(underlying),
                            handler.storageSerializer
                        )
                    )
                }
            }
        }

        context(server: ServerRuntime)
        override suspend fun updateStateImmediately(modification: (T) -> T): T {
            wrapped.updateStateImmediately { data ->
                data.updateChannel(channel) { info ->
                    val underlying = info.storage.value(
                        server.internalSerialization.kotlinWireFormat,
                        handler.storageSerializer
                    )
                    info.copy(
                        storage = AnonType(
                            server.internalSerialization.kotlinWireFormat,
                            modification(underlying).also {
                                currentState = it
                            },
                            handler.storageSerializer
                        )
                    )
                }
            }
            return currentState
        }

        context(server: ServerRuntime)
        suspend fun finalize() {
            // The channel can be ended while this message is still being handled, leaving nothing to write back.
            if (channel !in wrapped.currentState.map) return
            if (!request.cache.updated) return
            wrapped.updateStateImmediately { data ->
                data.updateChannel(channel) { it.copy(request = request) }
            }
        }
    }

    context(runtime: ServerRuntime)
    private suspend inline fun <T> WebSocketConnection<PathSpec0, MultiplexWebSocketHandlerState>.withVirtualConnection(
        handler: WebSocketHandler<PathSpec, T>,
        channel: String,
        crossinline action: suspend (WebSocketConnection<PathSpec, T>) -> Unit,
    ): WebSocketConnection<PathSpec, T> {
        val wrapped = VirtualConnection(
            this,
            channel,
            handler,
            internalSerialization = runtime.internalSerialization,
            physicalSocketClosing = false,
        )
        action(wrapped)
        wrapped.finalize()
        return wrapped
    }

    context(runtime: ServerRuntime)
    private fun MultiplexWebSocketHandlerConnectionInfo.getChannelHandler(): WebSocketHandler<PathSpec, Any?> {
        @Suppress("UNCHECKED_CAST")
        return request.path.resolve().value as WebSocketHandler<PathSpec, Any?>
    }

    @OverrideOnly
    context(serverRuntime: ServerRuntime)
    override suspend fun willConnect(request: WebSocketConnectRequest<PathSpec0>): MultiplexWebSocketHandlerState =
        MultiplexWebSocketHandlerState(map = emptyMap())

    @OverrideOnly
    context(serverRuntime: ServerRuntime)
    override suspend fun didConnect(connection: WebSocketConnection<PathSpec0, MultiplexWebSocketHandlerState>): Unit =
        Unit

    @OverrideOnly
    context(serverRuntime: ServerRuntime)
    override suspend fun messageFromClient(
        connection: WebSocketConnection<PathSpec0, MultiplexWebSocketHandlerState>,
        frame: WebSocketFrame,
    ) {
        if ((frame as? WebSocketFrame.Text)?.content?.isBlank() == true) {
            connection.send(" ")
            return
        }
        val message = try {
            when (frame) {
                is WebSocketFrame.Binary ->
                    serverRuntime.externalSerialization.kotlinWireFormat.decodeFromByteArray<MultiplexMessage>(frame.content)

                is WebSocketFrame.Text ->
                    serverRuntime.externalSerialization.json.decodeFromString<MultiplexMessage>(frame.content)
            }
        } catch (e: IllegalArgumentException) {
            // Not just SerializationException: serializers such as Uuid's reject input with a plain IllegalArgumentException.
            // Claude: the decoder's own message can echo the client's input back; a fixed one cannot.
            throw BadRequestException(message = "Invalid multiplex message", cause = e)
        }
        try {
            when {
                message.start -> {
                    val match = serverRuntime.server.endpoints.match(
                        serverRuntime.externalSerialization.stringArrayFormat,
                        message.path ?: throw BadRequestException("No path provided to start multiplexed socket")
                    ) { it.webSocket } ?: throw NotFoundException()

                    @Suppress("UNCHECKED_CAST")
                    match as PathSpecMap.Match<WebSocketHandler<PathSpec, Any?>>

                    val channelHandler = match.value

                    val request = connection.request.subConnection(
                        // SAFETY: match came from routing, which only pairs a handler with the spec it was registered under
                        path = @OptIn(Unsafe::class) RawWebSocketPath.fromMatch(match),
                        socketId = Execution.ID.generate(),
                        queryParameters = QueryParameters(
                            connection.request.queryParameters + message.queryParams?.entries
                                .orEmpty()
                                .flatMap { it.value.map { v -> it.key to v } }
                        ),
                    )

                    val storage = channelHandler.willConnectWithMetrics(request)
                    connection.updateStateImmediately {
                        it.copy(
                            map = it.map + (message.channel to MultiplexWebSocketHandlerConnectionInfo(
                                request = request,
                                storage = AnonType(
                                    serverRuntime.internalSerialization.kotlinWireFormat,
                                    storage,
                                    channelHandler.storageSerializer
                                ),
                            ))
                        )
                    }

                    connection.withVirtualConnection(channelHandler, message.channel) {
                        channelHandler.didConnectWithMetrics(it)
                    }
                    connection.send(
                        WebSocketFrame(
                            serverRuntime.externalSerialization.json.encodeToString(
                                MultiplexMessage(
                                    channel = message.channel,
                                    start = true
                                )
                            )
                        )
                    )
                }

                message.end -> {
                    val info = connection.currentState.map[message.channel]
                        ?: throw NotFoundException("No open multiplex channel ${message.channel} to end.")

                    val channelHandler = info.getChannelHandler()

                    connection.withVirtualConnection(channelHandler, message.channel) {
                        channelHandler.disconnectAndClose(it, WebSocketClose.NORMAL)
                    }
                }

                message.data != null -> {
                    val info = connection.currentState.map[message.channel]
                        ?: throw NotFoundException("No open multiplex channel ${message.channel} to deliver data to.")

                    val channelHandler = info.getChannelHandler()

                    connection.withVirtualConnection(channelHandler, message.channel) {
                        channelHandler.messageFromClientWithMetrics(
                            it, WebSocketFrame.Text(
                                message.data ?: throw BadRequestException("No data provided")
                            )
                        )
                    }
                }
            }
        } catch (e: Exception) {
            val info = connection.currentState.map[message.channel]
            if (info == null) {
                // no active channel found, just send back an end message to make the client close
                connection.send(
                    WebSocketFrame(
                        serverRuntime.externalSerialization.json.encodeToString(
                            MultiplexMessage(
                                channel = message.channel,
                                end = true,
                                error = WebSocketClose.exceptional(e).message ?: "Unknown Error"
                            )
                        )
                    )
                )
            } else {
                val channelHandler = info.getChannelHandler()
                connection.withVirtualConnection(channelHandler, message.channel) { channelConnection ->
                    channelHandler.disconnectAndClose(
                        channelConnection,
                        WebSocketClose.exceptional(e)
                    )
                }
            }
            // this may have caught a CancellationException, need to check if still active
            currentCoroutineContext().ensureActive()
        }
    }

    @OverrideOnly
    context(serverRuntime: ServerRuntime)
    override suspend fun messageFromSubscription(
        connection: WebSocketConnection<PathSpec0, MultiplexWebSocketHandlerState>,
        topic: WebSocketSubscriptionMessage<*, *>,
    ) {
        val endNotSent = HashMap<String, Exception>()
        for (channel in connection.currentState.map.keys) {
            // Handling the message on an earlier channel can end this one.
            val info = connection.currentState.map[channel] ?: continue
            if (!info.topics.contains(topic.topicPath())) continue
            val channelHandler = info.getChannelHandler()
            // One channel failing must not stop the rest from getting the message.
            try {
                connection.withVirtualConnection(channelHandler, channel) {
                    channelHandler.messageFromSubscriptionWithMetrics(it, topic)
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                // On AWS this throws if the whole socket is gone: its channels were already told, so stop here.
                if (channel !in connection.repullState().map) continue
                var virtual: VirtualConnection<Any?>? = null
                try {
                    virtual = VirtualConnection(
                        connection,
                        channel,
                        channelHandler,
                        internalSerialization = serverRuntime.internalSerialization,
                        physicalSocketClosing = false,
                    )
                    channelHandler.disconnectAndClose(virtual, WebSocketClose.exceptional(e))
                    virtual.finalize()
                } catch (closeFailure: Exception) {
                    currentCoroutineContext().ensureActive()
                    serverRuntime.logger.error(closeFailure) { "Multiplex channel $channel failed to close" }
                    if (virtual?.clientKnowsItEnded != true) endNotSent[channel] = closeFailure
                }
            }
        }
        if (endNotSent.isNotEmpty()) {
            // Already disconnected, so the socket's own disconnect must not find them.
            connection.updateStateImmediately { it.copy(map = it.map - endNotSent.keys) }
            // The client would go on trusting channels that missed a message, so let the engine end the whole socket.
            throw endNotSent.values.first()
        }
    }

    @OverrideOnly
    context(serverRuntime: ServerRuntime)
    override suspend fun disconnect(
        connection: WebSocketConnection<PathSpec0, MultiplexWebSocketHandlerState>,
        reason: WebSocketClose,
    ) {
        for ((channel, info) in connection.currentState.map) {
            // One channel failing to disconnect must not stop the rest from disconnecting.
            try {
                val channelHandler = info.getChannelHandler()
                val virtual = VirtualConnection(
                    connection,
                    channel,
                    channelHandler,
                    internalSerialization = serverRuntime.internalSerialization,
                    physicalSocketClosing = true,
                )
                channelHandler.disconnectAndClose(virtual, reason)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                serverRuntime.logger.error(e) { "Multiplex channel $channel failed to disconnect" }
            }
        }
    }
}
