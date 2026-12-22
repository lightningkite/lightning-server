package com.lightningkite.lightningserver.sessions.token

import com.lightningkite.lightningserver.auth.Authentication
import com.lightningkite.lightningserver.auth.PrincipalType
import com.lightningkite.lightningserver.definition.*
import com.lightningkite.lightningserver.encryption.*
import com.lightningkite.lightningserver.runtime.ServerRuntime
import com.lightningkite.lightningserver.runtime.now
import com.lightningkite.services.database.HasId
import kotlin.io.encoding.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Signed, unencrypted tokens: `tt/<principal>/v1/<base64 of signature + Authentication in KotlinWireFormat>`.
 *
 * The version names the payload's format; a change old servers can't read gets `v2`.  Tokens of another version
 * read as null.
 */
public class PublicTinyTokenFormat(
    public val hasher: RuntimeDeferred<Signer> = secretBasis.signer("public-tiny-token"),
    public override val expiration: Duration = 5.minutes,
) : TokenFormat {
    public val resultSize: RuntimeDeferred<Int> = hasher.mapSuspending { it.sign(byteArrayOf(1, 2, 3)).size }

    context(server: ServerRuntime)
    override suspend fun <SUBJECT : HasId<ID>, ID : Comparable<ID>> create(
        principal: PrincipalType<SUBJECT, ID>,
        auth: Authentication<SUBJECT>,
    ): String {
        val now = now()
        return prefix(principal) + server.internalSerialization.kotlinWireFormat
            .encodeToByteArray(
                Authentication.serializer(principal.subjectSerializer),
                auth.copy(
                    tokenIssuedAt = now,
                    expiration = now.plus(expiration)
                )
            )
            .let { hasher.await().sign(it) + it }
            .let(Base64.UrlSafe::encode)
    }

    context(server: ServerRuntime)
    override suspend fun <SUBJECT : HasId<ID>, ID : Comparable<ID>> read(
        principal: PrincipalType<SUBJECT, ID>,
        value: String,
    ): Authentication<SUBJECT>? {
        val prefix = prefix(principal)
        if (!value.startsWith(prefix)) return null

        val decoded = try {
            Base64.UrlSafe.decode(value.drop(prefix.length))
        } catch (e: IllegalArgumentException) {
            throw TokenException("Malformed Token", e)
        }
        if (decoded.size < resultSize.await()) throw TokenException("Malformed Token")

        val signature = decoded.sliceArray(0 until resultSize.await())
        val data = decoded.sliceArray(resultSize.await() until decoded.size)

        // Good: Signature verification happens before deserialization, preventing tampering
        if (!hasher.await().verify(data, signature)) throw TokenException("Incorrect signature")

        val auth = try {
            server.internalSerialization.kotlinWireFormat.decodeFromByteArray(
                Authentication.serializer(principal.subjectSerializer),
                data
            )
        } catch (e: Exception) {
            throw TokenException("Invalid Token Data", e)
        }

        // The prefix that chose this principal isn't covered by the signature.
        if (auth.principalName != principal.name) throw TokenException("Token is for another principal type")
        if (auth.expiration != null && now() > auth.expiration!!) throw TokenException("Token has expired")
        return auth
    }

    private fun prefix(principal: PrincipalType<*, *>): String = "tt/${principal.name}/v1/"
}
