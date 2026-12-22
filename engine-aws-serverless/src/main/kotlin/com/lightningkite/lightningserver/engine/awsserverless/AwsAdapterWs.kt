@file:OptIn(com.lightningkite.lightningserver.InternalLightningServerApi::class, com.lightningkite.lightningserver.EngineApi::class)

package com.lightningkite.lightningserver.engine.awsserverless

import com.lightningkite.lightningserver.AnonType
import com.lightningkite.lightningserver.HttpStatusException
import com.lightningkite.lightningserver.definition.generalSettings
import com.lightningkite.lightningserver.http.*
import com.lightningkite.lightningserver.pathing.*
import com.lightningkite.lightningserver.runtime.*
import com.lightningkite.lightningserver.runtime.Execution
import com.lightningkite.lightningserver.websockets.*
import com.lightningkite.services.data.Unsafe
import com.lightningkite.services.serializers.KotlinWireFormat
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.http.SdkHttpFullResponse
import software.amazon.awssdk.services.apigatewaymanagementapi.model.*
import software.amazon.awssdk.services.lambda.model.InvocationType
import software.amazon.awssdk.services.lambda.model.InvokeRequest
import java.util.*

/**
 * Thrown when a socket's stored state is no longer in the database, meaning the socket has already
 * disconnected and been cleaned up.  This is a normal race - a disconnect can land while another Lambda
 * invocation is midway through handling a message - and is distinct from a genuine processing failure,
 * so callers discard the work instead of reporting an error and closing an already-dead socket.
 */
internal class WebSocketStateGoneException(socketId: String) :
    Exception("WebSocket $socketId has no stored state; it has already disconnected.")

internal class AwsAdapterWs(val root: AwsAdapter) {
    val wsUrl: String get() = with(root) { generalSettings.invoke().wsUrl }
    val encoding: KotlinWireFormat get() = root.internalSerialization.kotlinWireFormat

    val webSocketDynamo by lazy {
        AwsWebSocketDynamoDb(
            root.dynamo, wsUrl.substringAfter("://")
                .substringBefore('?')
                .filter { it.isLetterOrDigit() || it == '_' || it == '.' || it == '-' },
            encoding
        )
    }

    @Serializable
    data class WebSocketDidConnect(
        val socketId: String,
        val storage: AnonType,
    ) : AwsLambdaInput

    @Serializable
    data class WebSocketPublish(
        val topic: String,
        val data: AnonType,
    ) : AwsLambdaInput

    private suspend inline fun <P : PathSpec, T, R> withMid(
        path: P,
        request: WebSocketConnectRequest<P>,
        handler: WebSocketHandler<P, T>,
        connectionId: String,
        stateString: AnonType,
        action: (WsMid<P, T>) -> R,
    ): R {
        val mid: WsMid<P, T> = WsMid<P, T>(
            request = request,
            path = path,
            handler = handler,
            connectionId = connectionId,
            stateAnonType = stateString
        )
        val r = action(mid)
        mid.commit()
        return r
    }

    private inner class WsMid<P : PathSpec, T> constructor(
        override val request: WebSocketConnectRequest<P>,
        val path: P,
        val handler: WebSocketHandler<P, T>,
        /** The AWS API Gateway connection id — a wire-level detail, distinct from the request's socket id. */
        val connectionId: String,
        val stateAnonType: AnonType,
    ) : WebSocketConnection<P, T> {
        override var currentState: T = stateAnonType.value(encoding, handler.storageSerializer)

        /**
         * The exact bytes we believe are stored in the database right now, used as the comparison value
         * for the optimistic lock in [AwsWebSocketDynamoDb.updateState].
         *
         * This must advance on every successful write and every re-read.  A handler commonly commits more
         * than once per invocation - the multiplex handler alone commits once to register a channel and
         * again when that channel subscribes - and if this kept pointing at the state the invocation
         * started with, every commit after the first would deterministically lose its own lock.
         *
         * We keep the raw bytes rather than re-serializing [currentState] because serialization is not
         * guaranteed to be byte-for-byte stable, and the lock compares bytes.
         */
        private var committedStateBytes: ByteArray = stateAnonType.serializedBytes()

        context(server: ServerRuntime)
        override suspend fun repullState(): T = fetchStateBytes()
            .let { encoding.decodeFromByteArray(handler.storageSerializer, it) }
            .also { currentState = it }

        /** Reads the socket's stored state, failing with [WebSocketStateGoneException] if the socket is no longer tracked. */
        private suspend fun fetchStateBytes(): ByteArray =
            (webSocketDynamo.statesAlone(listOf(connectionId))[connectionId]
                ?: throw WebSocketStateGoneException(connectionId))
                .also { committedStateBytes = it }

        val queue = ArrayList<(T) -> T>()

        context(server: ServerRuntime)
        override suspend fun queueStateUpdate(modification: (T) -> T) {
            queue.add(modification)
        }

        suspend fun commit(): T {
            if (queue.isEmpty()) return currentState
            var attempts = 0
            val maxAttempts = 50 // Safety limit to prevent infinite loops

            while (true) {
                attempts++
                if (attempts > maxAttempts) {
                    root.logger.error {
                        "Failed to commit WebSocket state for $connectionId after $maxAttempts attempts. " +
                                "This indicates either extreme contention or a serialization issue. Queue size: ${queue.size}"
                    }
                    throw IllegalStateException(
                        "Failed to commit WebSocket state for $connectionId after $maxAttempts attempts"
                    )
                }

                val newState = queue.fold(currentState) { item, apply -> apply(item) }
                val newStateBytes = encoding.encodeToByteArray(handler.storageSerializer, newState)

                if (webSocketDynamo.updateState(connectionId, committedStateBytes, newStateBytes)) {
                    if (attempts > 1) {
                        root.logger.debug { "WebSocket state committed for $connectionId after $attempts attempts" }
                    }
                    committedStateBytes = newStateBytes
                    queue.clear()
                    currentState = newState
                    return newState
                }

                // Another invocation (a didConnect, a publish, or another client message) beat us to it.
                // Re-read the winning state and re-apply our queued modifications on top of it.
                root.logger.debug { "WebSocket state update retry $attempts for $connectionId" }
                currentState = encoding.decodeFromByteArray(handler.storageSerializer, fetchStateBytes())
            }
        }

        context(server: ServerRuntime)
        override suspend fun updateStateImmediately(modification: (T) -> T): T {
            queue.add(modification)
            try {
                return commit()
            } catch (e: Exception) {
                queue.remove(modification) // Or it would fail every later commit too.
                throw e
            }
        }

        context(server: ServerRuntime)
        override suspend fun subscribe(topic: WebSocketSubscriptionRequest<*, *>) {
            webSocketDynamo.subscribe(path.toString(), with(root) { topic.topicPath() }, connectionId)
        }

        context(server: ServerRuntime)
        override suspend fun unsubscribe(topic: WebSocketSubscriptionRequest<*, *>) {
            webSocketDynamo.unsubscribe(with(root) { topic.topicPath() }, connectionId)
        }

        context(server: ServerRuntime)
        override suspend fun send(frame: WebSocketFrame) {
            try {
                val result = root.apiGatewayWsPostToConnection(PostToConnectionRequest.builder().also {
                    it.connectionId(connectionId)
                    it.data(SdkBytes.fromUtf8String(frame.text))
                }.build())
                val r = result.sdkHttpResponse()
                if (!r.isSuccessful) {
                    root.logger.warn { "Socket $connectionId had a send failure." }
                    throw Exception(
                        "Failed to send socket message to $connectionId ${r.statusCode()} - ${
                            try {
                                r.statusText().get()
                            } catch (e: Exception) {
                                "?"
                            }
                        } - ${(r as? SdkHttpFullResponse)?.content()?.get()?.use { it.reader().readText() }}"
                    )
                }
            } catch (e: GoneException) {
                root.logger.warn { "Socket $connectionId is gone, but a send was attempted." }
                webSocketDynamo.clean(connectionId)
            }
        }

        context(server: ServerRuntime)
        override suspend fun close(reason: WebSocketClose) {
            root.logger.info { "Closing socket $connectionId with reason $reason as requested." }
            webSocketClose(connectionId, reason)
        }

    }

    private suspend fun webSocketClose(socketId: String, reason: WebSocketClose) {
        try {
            val result = root.apiGatewayWsDeleteConnection(DeleteConnectionRequest.builder().also {
                it.connectionId(socketId)
            }.build())
            val r = result.sdkHttpResponse()
            if (!r.isSuccessful) {
                throw Exception(
                    "Failed to close $socketId: ${r.statusCode()} - ${
                        try {
                            r.statusText().get()
                        } catch (e: Exception) {
                            "?"
                        }
                    } - ${(r as? SdkHttpFullResponse)?.content()?.get()?.use { it.reader().readText() }}"
                )
            }
        } catch (_: GoneException) {
        }
    }


    suspend fun publishHandler(event: WebSocketPublish): APIGatewayV2HTTPResponse {
        @Suppress("UNCHECKED_CAST")
        val fullTopicMatch = root.server.webSocketTopics.match(
            root.internalSerialization.stringArrayFormat,
            event.topic
        ) as? PathSpecMap.Match<WebSocketTopic<PathSpec, Any?>> ?: run {
            root.logger.warn { "No topic found for ${event.topic}" }
            return APIGatewayV2HTTPResponse(500, body = "No topic found for ${event.topic}")
        }
        val fullValue = event.data.value(root.internalSerialization.kotlinWireFormat, fullTopicMatch.value.type)
        webSocketDynamo.forSubscribers(event.topic) { path, ids ->
            try {
                // AWS Lambda WebSockets all go through root path "/" with query param routing.
                // When the subscription was stored with path "/", use rootWs (QueryParamWebSocketHandler)
                // directly instead of trying to match from endpoints.
                val p: ResolvedPath<PathSpec>
                val h: WebSocketHandler<PathSpec, Any?>
                if (path == "/" || path.isEmpty()) {
                    @Suppress("UNCHECKED_CAST")
                    p = ResolvedPath(rootPath) as ResolvedPath<PathSpec>
                    @Suppress("UNCHECKED_CAST")
                    h = rootWs as WebSocketHandler<PathSpec, Any?>
                } else {
                    val match =
                        root.server.endpoints.match(root.externalSerialization.stringArrayFormat, path) { it.webSocket }
                            ?: run {
                                root.logger.warn { "No handler found for $path" }
                                return@forSubscribers
                            }
                    p = match.path
                    @Suppress("UNCHECKED_CAST")
                    h =
                        root.server.interceptIncomingSocket(match.value) as WebSocketHandler<PathSpec, Any?>
                }
                // TODO: could retrieve more states at once?
                val states = webSocketDynamo.states(ids)
                for (socketId in ids) {
                    try {
                        // Handled per socket, so one previous-schema row cannot cost the rest of the batch
                        // its push.  Reading these rows as a group used to throw on the first legacy one and
                        // abandon the whole page, healthy sockets included.
                        val s = when (val row = states.getValue(socketId)) {
                            SocketRow.Absent -> continue
                            is SocketRow.Legacy -> {
                                webSocketClose(socketId, WebSocketClose.GOING_AWAY)
                                webSocketDynamo.clean(socketId)
                                continue
                            }

                            is SocketRow.Current -> row
                        }
                        try {
                            @Suppress("UNCHECKED_CAST")
                            withMid<PathSpec, Any?, Unit>(
                                p.pathSpec,
                                s.connectRequest as WebSocketConnectRequest<PathSpec>,
                                h,
                                socketId,
                                AnonType(s.state)
                            ) { mid ->
                                with(root) {
                                    h.messageFromSubscriptionAsRoot(
                                        mid,
                                        // SAFETY: webSocketTopics is keyed by each topic's own location, so the match
                                        // arguments were decoded by that topic's PathSpec serializers
                                        @OptIn(Unsafe::class)
                                        WebSocketSubscriptionMessage.fromRawPathArguments(
                                            fullTopicMatch.value,
                                            fullTopicMatch.path.rawPathArguments,
                                            fullValue
                                        )
                                    )
                                }
                            }
                        } catch (e: WebSocketStateGoneException) {
                            root.logger.debug { "Socket $socketId disconnected while delivering topic '${event.topic}'; skipping." }
                        } catch (e: Exception) {
                            currentCoroutineContext().ensureActive() // Out of time: the other sockets did nothing wrong.
                            // Suppress, already reported inside *Tracked
                            root.logger.error(e) { "Closing socket $socketId because subscription message from topic '${p.pathSpec}' failed to process." }
                            webSocketClose(socketId, WebSocketClose(WebSocketClose.Code.INTERNAL_ERROR, null, e))
                        }
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        root.logger.error(e) { "Could not close socket $socketId; continuing with the other subscribers of topic '${event.topic}'." }
                    }
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                root.logger.warn { "WebSocket subs fail $path: ${e.message}" }
            }
        }

        return APIGatewayV2HTTPResponse(200)
    }

    val rootWs = root.server.interceptIncomingSocket(QueryParamWebSocketHandler())
    val rootPath = PathSpec0(listOf(), PathSpec.Afterwards.None)
    suspend fun <T> publish(topic: String, serializer: KSerializer<T>, output: T) {
        try {
            root.invokeLambda(InvokeRequest.builder().also {
                it.functionName(System.getenv("AWS_LAMBDA_FUNCTION_NAME"))
                it.qualifier(System.getenv("AWS_LAMBDA_FUNCTION_VERSION"))
                it.invocationType(InvocationType.EVENT)

                it.payload(
                    SdkBytes.fromUtf8String(
                        root.internalSerialization.json.encodeToString(
                            WebSocketPublish.serializer(),
                            WebSocketPublish(
                                topic,
                                AnonType(root.internalSerialization.kotlinWireFormat, output, serializer)
                            )
                        )
                    )
                )
            }.build())
        } catch (e: Exception) {
            with(root) {
                logger.error(e) { "Publish failed for $topic" }
            }
        }
    }

    /**
     * Sends a frame directly to a specific WebSocket connection, bypassing pub/sub.
     *
     * @param socketId The AWS API Gateway connection ID
     * @param frame The frame to send
     * @return true if sent successfully, false if the connection is gone
     */
    suspend fun sendDirect(socketId: String, frame: WebSocketFrame): Boolean {
        return try {
            val result = root.apiGatewayWsPostToConnection(PostToConnectionRequest.builder().also {
                it.connectionId(socketId)
                it.data(SdkBytes.fromUtf8String(frame.text))
            }.build())
            result.sdkHttpResponse().isSuccessful
        } catch (e: GoneException) {
            root.logger.warn { "Socket $socketId is gone during direct send." }
            webSocketDynamo.clean(socketId)
            false
        }
    }

    suspend fun handleWebSocketDidConnect(event: WebSocketDidConnect): APIGatewayV2HTTPResponse {
        // The connect request lives in the socket's row, not in this payload, so a row from a previous
        // deployment is caught here exactly as it is in every other phase.
        val row = when (val row = webSocketDynamo.state(event.socketId)) {
            SocketRow.Absent -> {
                root.logger.info { "Socket ${event.socketId} disconnected before didConnect could finish; discarding." }
                return APIGatewayV2HTTPResponse(204)
            }

            is SocketRow.Legacy -> {
                webSocketClose(event.socketId, WebSocketClose.GOING_AWAY)
                webSocketDynamo.clean(event.socketId)
                return APIGatewayV2HTTPResponse(204)
            }

            is SocketRow.Current -> row
        }
        try {
            @Suppress("UNCHECKED_CAST")
            withMid(
                rootPath,
                row.connectRequest as WebSocketConnectRequest<PathSpec0>,
                rootWs,
                event.socketId,
                event.storage
            ) { mid ->
                with(root) { rootWs.didConnectAsRoot(mid) }
                return APIGatewayV2HTTPResponse(200)
            }
        } catch (e: WebSocketStateGoneException) {
            root.logger.info { "Socket ${event.socketId} disconnected before didConnect could finish; discarding." }
            return APIGatewayV2HTTPResponse(204)
        } catch (e: Exception) {
            root.logger.error(e) { "Closing socket ${event.socketId} because didConnect failed." }
            webSocketClose(event.socketId, WebSocketClose(WebSocketClose.Code.INTERNAL_ERROR, null, e))
            return APIGatewayV2HTTPResponse(500, body = e.message ?: "")
        }
    }

    suspend fun handleWebSocket(event: APIGatewayV2WebSocketRequest): APIGatewayV2HTTPResponse {
        val headers =
            HttpHeaders(event.multiValueHeaders?.entries?.flatMap { it.value.map { v -> it.key to v } } ?: listOf())
        val body: WebSocketFrame? = event.body?.let { raw ->
            if (event.isBase64Encoded)
                WebSocketFrame.Binary(
                    Base64.getDecoder().decode(raw)
                )
            else
                WebSocketFrame.Text(raw)
        }

        // Try multiValueQueryStringParameters first, then fall back to queryStringParameters
        var queryParams = event.multiValueQueryStringParameters
            ?.entries?.flatMap { it.value.map { v -> it.key to v } }
            ?: event.queryStringParameters?.entries?.map { it.key to it.value }
            ?: listOf()

        return when (event.requestContext.routeKey) {
            "\$connect" -> {
                queryParams = queryParams.flatMap {
                    if (it.first == "path") listOf(it) + it.second.substringAfter('?').split('&')
                        .map { it.substringBefore('=') to it.substringAfter('=') }
                    else listOf(it)
                }
                val lkEvent = WebSocketConnectRequest(
                    // SAFETY: Empty segments only ever resolve to PathSpec.root, which is a PathSpec0
                    path = @OptIn(Unsafe::class) RawWebSocketPath.fromPathSegments<PathSpec0>(PathSegments.EMPTY),
                    queryParameters = QueryParameters(queryParams),
                    headers = headers,
                    domain = event.requestContext.domainName,
                    protocol = "https",
                    sourceIp = event.requestContext.identity.sourceIp ?: "0.0.0.0",
                    upstreamRequestId = headers[HttpHeader.XRequestId]?.root,
                    engineSocketId = event.requestContext.connectionId,
                    // Minted once here, at $connect, and persisted with the request, so the socket is one
                    // identity across the five separate Lambda invocations its lifetime is made of.
                    // The gateway's connection ID is not a UUID and stays in [engineSocketId], which is
                    // where the join to the gateway's own logs comes from.
                    socketId = with(root) { Execution.ID.generate() },
                )
                try {
                    val storage = with(root) { rootWs.willConnectAsRoot(lkEvent) }
                    val storageBytes = encoding.encodeToByteArray(rootWs.storageSerializer, storage)
                    webSocketDynamo.setState(
                        event.requestContext.connectionId,
                        lkEvent,
                        storageBytes,
                    )
                    try {
                        root.invokeLambda(InvokeRequest.builder().also {
                            it.functionName(System.getenv("AWS_LAMBDA_FUNCTION_NAME"))
                            it.qualifier(System.getenv("AWS_LAMBDA_FUNCTION_VERSION"))
                            it.invocationType(InvocationType.EVENT)

                            @Suppress("UNCHECKED_CAST")
                            it.payload(
                                SdkBytes.fromUtf8String(
                                    root.internalSerialization.json.encodeToString(
                                        WebSocketDidConnect.serializer(),
                                        WebSocketDidConnect(
                                            event.requestContext.connectionId,
                                            AnonType(storageBytes)
                                        )
                                    )
                                )
                            )
                        }.build())
                    } catch (e: Exception) {
                        with(root) {
                            logger.error(e) { "Error invoking didConnect" }
                        }
                    }
                    root.logger.info { "WebSocket ${event.requestContext.connectionId} connected successfully." }
                    APIGatewayV2HTTPResponse(200)
                } catch (http: HttpStatusException) {
                    APIGatewayV2HTTPResponse(http.status.code, body = http.message)
                } catch (e: Exception) {
                    APIGatewayV2HTTPResponse(500, body = e.message ?: "")
                }
            }

            "\$disconnect" -> {
                try {
                    // A previous-schema row cannot have its disconnect attributed to anything, and
                    // recording the phase against a fabricated socket id would put it in the audit trail
                    // under an id that never connected.  The socket is already going away, so there is
                    // nothing to close - just drop the row.  These returns bypass the trailing `also`,
                    // hence the explicit clean.
                    val state = when (val row = webSocketDynamo.state(event.requestContext.connectionId)) {
                        SocketRow.Absent -> return APIGatewayV2HTTPResponse(204)
                        is SocketRow.Legacy -> {
                            webSocketDynamo.clean(event.requestContext.connectionId)
                            return APIGatewayV2HTTPResponse(204)
                        }

                        is SocketRow.Current -> row
                    }
                    @Suppress("UNCHECKED_CAST")
                    withMid(
                        rootPath,
                        state.connectRequest as WebSocketConnectRequest<PathSpec0>,
                        rootWs,
                        event.requestContext.connectionId,
                        AnonType(state.state)
                    ) { mid ->
                        with(root) { rootWs.disconnectAndCloseAsRoot(mid, WebSocketClose.NORMAL) }
                    }
                    APIGatewayV2HTTPResponse(200)
                } catch (e: Exception) {
                    APIGatewayV2HTTPResponse(500, body = e.message ?: "")
                }.also {
                    webSocketDynamo.clean(event.requestContext.connectionId)
                }
            }

            else -> if (body == null || body.isEmpty())
                APIGatewayV2HTTPResponse(200)
            else {
                // A previous-schema row cannot be served or attributed for as long as the socket stays
                // open, so end it: the client reconnects, `${'$'}connect` writes a current row, and
                // everything after that is handled normally.  API Gateway's deleteConnection carries no
                // close code, so the client sees an abrupt close and reconnects on its own.
                val state = when (val row = webSocketDynamo.state(event.requestContext.connectionId)) {
                    SocketRow.Absent -> return APIGatewayV2HTTPResponse(204)
                    is SocketRow.Legacy -> {
                        webSocketClose(event.requestContext.connectionId, WebSocketClose.GOING_AWAY)
                        webSocketDynamo.clean(event.requestContext.connectionId)
                        return APIGatewayV2HTTPResponse(204)
                    }

                    is SocketRow.Current -> row
                }
                try {
                    @Suppress("UNCHECKED_CAST")
                    withMid(
                        rootPath,
                        state.connectRequest as WebSocketConnectRequest<PathSpec0>,
                        rootWs,
                        event.requestContext.connectionId,
                        AnonType(state.state),
                    ) { mid ->
                        try {
                            if (with(root) { generalSettings() }.debug && state.connectRequest.queryParameters["debug"]
                                    ?.toBoolean() == true
                            ) {
                                // A diagnostic send, not part of the real message dispatch, so it mints
                                // its own tiny execution rather than piggybacking on one.
                                with(root) {
                                    root.execute(
                                        "debug",
                                        Invocation.WebSocket(
                                            Execution.WebSocket(
                                                id = Execution.ID.generate(),
                                                socketId = mid.socketId,
                                                path = mid.request.path,
                                                phase = Execution.WebSocket.Phase.ClientMessage,
                                            ),
                                            mid.request,
                                            virtual = false,
                                        ),
                                    ) {
                                        mid.send(WebSocketFrame("!!! DEBUG AWS INFO !!! - ${mid.currentState}"))
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            root.logger.error(e) { "Failed to run debug webSocket processing" }
                        }
                        with(root) { rootWs.messageFromClientAsRoot(mid, WebSocketFrame(event.body)) }
                        APIGatewayV2HTTPResponse(200)
                    }
                } catch (e: WebSocketStateGoneException) {
                    root.logger.info { "Socket ${event.requestContext.connectionId} disconnected while its message was being processed; discarding." }
                    APIGatewayV2HTTPResponse(204)
                } catch (e: Exception) {
                    root.logger.error(e) { "Closing socket ${event.requestContext.connectionId} because message from client failed to process (route key '${event.requestContext.routeKey}')." }
                    webSocketClose(event.requestContext.connectionId, WebSocketClose(WebSocketClose.Code.INTERNAL_ERROR, null, e))
                    APIGatewayV2HTTPResponse(500, body = e.message ?: "")
                }
            }
        }
    }
}