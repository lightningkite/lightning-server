package com.lightningkite.lightningserver.auth

import com.lightningkite.lightningserver.BadRequestException
import com.lightningkite.lightningserver.runtime.Engine
import com.lightningkite.lightningserver.runtime.ServerRuntime
import com.lightningkite.services.database.HasId


context(server: Engine)
public fun <ID : Comparable<ID>> PrincipalType<*, ID>.idString(id: ID): String =
    server.internalSerialization.stringArrayFormat.encodeToString(idSerializer, id)

/**
 * Returns [value] normalized by [PrincipalType.normalizePropertyValue] and, if [property] is the ID, rewritten to the
 * same form as [idString], so that every spelling of an ID (such as an upper-case UUID) gives the same result.
 *
 * @throws BadRequestException if [property] is the ID and [value] isn't one.
 */
context(server: Engine)
public fun <ID : Comparable<ID>> PrincipalType<*, ID>.canonicalPropertyValue(property: String, value: String): String {
    val normalized = normalizePropertyValue(property, value)
    if (property != "$name/_id") return normalized
    val id = try {
        server.internalSerialization.stringArrayFormat.decodeFromString(idSerializer, normalized)
    } catch (e: IllegalArgumentException) {
        throw BadRequestException("Invalid $property", cause = e)
    }
    return idString(id)
}

context(server: ServerRuntime)
public suspend fun <T : HasId<ID>, ID : Comparable<ID>> PrincipalType<T, ID>.fetchUserIdString(
    property: String,
    value: String,
): String? {
    return fetchByProperty(property, value)?.let { idString(it._id) }
}

//@Suppress("UNCHECKED_CAST")
//private fun <T> Json.decodeUnwrappingString(serializer: KSerializer<T>, value: String): T {
//    @Suppress("UNCHECKED_CAST")
//    val fullSerializer =
//        if (serializer.descriptor.kind == SerialKind.CONTEXTUAL) serializersModule.getContextual(serializer.descriptor.capturedKClass!!) as KSerializer<T> else serializer
//    return when {
//        fullSerializer.descriptor.kind == PrimitiveKind.STRING && !fullSerializer.descriptor.isNullable -> decodeFromJsonElement(
//            fullSerializer,
//            JsonPrimitive(value)
//        )
//
//        else -> decodeFromString(serializer, value)
//    }
//}