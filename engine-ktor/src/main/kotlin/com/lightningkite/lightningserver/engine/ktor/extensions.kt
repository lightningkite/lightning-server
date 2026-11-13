package com.lightningkite.lightningserver.engine.ktor

import com.lightningkite.lightningserver.HttpMethod
import com.lightningkite.lightningserver.engine.local.emptyRequestBody
import com.lightningkite.lightningserver.engine.local.hasRequestBody
import com.lightningkite.lightningserver.http.*
import com.lightningkite.lightningserver.http.HttpHeaders
import com.lightningkite.lightningserver.logger
import com.lightningkite.lightningserver.pathing.*
import com.lightningkite.lightningserver.runtime.*
import com.lightningkite.lightningserver.websockets.WebSocketClose
import com.lightningkite.lightningserver.websockets.WebSocketConnectRequest
import com.lightningkite.services.data.MediaType
import com.lightningkite.services.data.TypedData
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.*
import io.ktor.server.request.*
import io.ktor.util.*
import io.ktor.utils.io.ByteReadChannel
import io.ktor.websocket.*

/**
 * Converts a Ktor ContentType to a Lightning Server MediaType.
 */
internal fun ContentType.adapt(): MediaType =
    MediaType(type = contentType, subtype = contentSubtype, parameters = parameters.associate { it.name to it.value })

/**
 * Converts Ktor Headers to Lightning Server HttpHeaders.
 */
internal fun Headers.adapt(): HttpHeaders = HttpHeaders(flattenEntries())

/**
 * The channel carrying this request's body, or null if the headers rule a body out.
 *
 * HTTP/1.x frames a body in exactly two ways, a positive `Content-Length` or chunked encoding, so
 * there the headers settle it (see [hasRequestBody]). Later versions may also end a body simply by
 * ending the stream, with neither header, so only a declared length of zero rules one out. Such a
 * request is given its channel, which may turn out to hold nothing: whoever reads a body treats an
 * empty one as no body. A declared length of zero gets [emptyRequestBody] instead of a channel.
 */
internal suspend fun ApplicationCall.requestBodyChannelOrNull(declaredLength: Long?): ByteReadChannel? {
    val mayEndWithStream = declaredLength == null && !request.httpVersion.startsWith("HTTP/1")
    val hasBody = mayEndWithStream || hasRequestBody(declaredLength, request.headers.getAll("Transfer-Encoding").orEmpty())
    return if (hasBody) receiveChannel() else null
}

/**
 * Converts a Ktor ApplicationCall to a Lightning Server HttpRequest.
 *
 * Extracts the real client IP from the configured proxy header if available.
 * Falls back to the origin remote address if the header is not present.
 */
context(server: EngineBase)
internal suspend fun ApplicationCall.adaptHttpRequest(bodySource: KtorChannelSuspendingSource?): Pair<HttpRequest<PathSpec>, Execution.ID> {
    val adaptedHeaders = request.headers.adapt()
    val identity = adaptedHeaders.requestIdentity(ktorRunConfig().requestIdHeader) {
        server.logger.warn { "Request ID header for proxy '${ktorRunConfig().requestIdHeader}' was missing from the request." }
    }
    val adapted = HttpRequest(
        path = RawHttpEndpoint(request.path().decodeURLPart(), HttpMethod(request.httpMethod.value)),
        queryParameters = QueryParameters(request.queryParameters.flattenEntries()),
        headers = adaptedHeaders,
        upstreamRequestId = identity.upstreamRequestId,
        domain = request.origin.serverHost,
        protocol = request.origin.scheme,
        sourceIp = ktorRunConfig().realIpHeader?.let { header ->
            adaptedHeaders.getProxiedSourceIp(header).also { realIp ->
                if (realIp == null)
                    server.logger.warn { "Real IP address header for proxy '$header' was missing from request [${identity.requestId}}]." }
            }
        } ?: request.origin.remoteAddress,
        body = bodySource?.let { bodySource ->
            // TODO: Add MultiPart support
            // Cooperative, non-blocking body read: back the body with Ktor's suspending ByteReadChannel so consuming
            // it yields the event loop instead of blocking it (the original receiveStream()+runBlocking path could
            // deadlock the event loop on slow/segmented bodies). maxBody is enforced during the suspending read.
            TypedData.suspendingSource(
                source = bodySource,
                mediaType = request.contentType().adapt(),
                size = request.contentLength(),
            )
        } ?: if (request.contentLength() == 0L) emptyRequestBody(adaptedHeaders.contentType) else null,
    )
    return adapted to identity.requestId
}

context(engine: Engine)
internal fun ApplicationCall.adaptWebSocketConnectRequest(): WebSocketConnectRequest<PathSpec> {
    val runConfig = ktorRunConfig()

    val queryParams = QueryParameters(
        // TODO: Remove this fugly hack. It's around for backwards compatibility.
        request.queryParameters.flattenEntries()
            .flatMap {
                if (it.first == "path" && it.second.contains('?')) {
                    listOf(it.first to it.second.substringBefore('?')) +
                            QueryParameters.parse(
                                it.second.substringAfter('?')
                            ).entries
                } else
                    listOf(it)
            }
    )

    val adaptedHeaders = request.headers.adapt()
    val identity = adaptedHeaders.requestIdentity(runConfig.requestIdHeader) {
        engine.logger.warn { "Request ID header for proxy '${runConfig.requestIdHeader}' was missing from the request." }
    }
    return WebSocketConnectRequest(
        path = RawWebSocketPath(queryParams["path"] ?: request.path().decodeURLPart()),
        socketId = identity.requestId,
        queryParameters = queryParams,
        headers = adaptedHeaders,
        upstreamRequestId = identity.upstreamRequestId,
        domain = request.origin.serverHost,
        protocol = request.origin.scheme,
        sourceIp = runConfig.realIpHeader?.let { header ->
            adaptedHeaders.getProxiedSourceIp(header).also { realIp ->
                if (realIp == null)
                    engine.logger.warn { "Real IP address header for proxy '$header' was missing from request [${identity.requestId}}]." }
            }
        } ?: request.origin.remoteAddress,
    )
}

internal fun WebSocketClose.adapt(): CloseReason = CloseReason(code = code.code, message = truncatedMessage)

/**
 * The code Ktor records when the connection ended with no close frame. Ktor's own constant for it,
 * `CloseReason.Codes.CLOSED_ABNORMALLY`, is internal API.
 */
private const val CLOSED_ABNORMALLY: Short = 1006

/**
 * The [WebSocketClose] for a close Ktor recorded, or null for [CLOSED_ABNORMALLY], which Ktor records
 * when the connection ended with no close frame. A code [WebSocketClose.Code] has no entry for, such
 * as an application's own 4000-4999 code, is reported as [WebSocketClose.Code.NORMAL] with the message
 * kept: there was a close frame, so the socket still closed cleanly. The Netty engine maps codes the
 * same way.
 */
internal fun CloseReason.adapt(): WebSocketClose? {
    if (code == CLOSED_ABNORMALLY) return null
    val known = WebSocketClose.Code.entries.find { it.code == code } ?: WebSocketClose.Code.NORMAL
    return WebSocketClose(known, message.takeIf { it.isNotEmpty() })
}

// TODO: Implement MultiPart support - the code below is a partial implementation that needs completion

//internal fun MultiPartData.adapt(myType: MediaType):Flow<TypedData> {
//    return flow{
//            this@adapt.forEachPart {
//                emit(
//                    when (it) {
//                        is PartData.FormItem -> HttpContent.Multipart.formItem(
//                            it.name ?: "",
//                            it.value
//                        )
//
//                        is PartData.FileItem -> {
//                            val h = it.headers.adapt()
//                            HttpContent.Multipart.dataItem(
//                                key = it.name ?: "",
//                                filename = it.originalFileName ?: "",
//                                headers = h,
//                                content = HttpContent.LazyStream(
//                                    { it.provider().toInputStream() },
//                                    h.contentLength,
//                                    it.contentType?.adapt()
//                                        ?: com.lightningkite.lightningserver.core.ContentType.Application.OctetStream
//                                )
//                            )
//                        }
//
//                        is PartData.BinaryItem -> {
//                            val h = it.headers.adapt()
//                            HttpContent.Multipart.dataItem(
//                                key = it.name ?: "",
//                                filename = "",
//                                headers = h,
//                                content = HttpContent.LazyStream(
//                                    { it.provider().asStream() },
//                                    h.contentLength,
//                                    it.contentType?.adapt()
//                                        ?: com.lightningkite.lightningserver.core.ContentType.Application.OctetStream
//                                )
//                            )
//                        }
//
//                        is PartData.BinaryChannelItem -> TODO()
//                    }
//                )
//        }
//    }
//}

/*
 * TODO: API Recommendations
 *
 * 1. Complete the MultiPart support implementation or remove the commented code
 * 2. The Headers.adapt() function splits comma-separated values, but some headers
 *    (like Set-Cookie) shouldn't be split this way. Consider header-specific handling.
 * 3. Consider adding error handling for invalid content types in adapt()
 * 4. The typo "MutliPart" appears in comments - should be "MultiPart"
 */
