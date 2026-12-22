package com.lightningkite.lightningserver.sessions.token

import com.lightningkite.lightningserver.auth.Authentication
import com.lightningkite.lightningserver.auth.PrincipalType
import com.lightningkite.lightningserver.definition.RuntimeDeferred
import com.lightningkite.lightningserver.definition.secretBasis
import com.lightningkite.lightningserver.encryption.cipher
import com.lightningkite.lightningserver.runtime.ServerRuntime
import com.lightningkite.lightningserver.runtime.now
import com.lightningkite.services.database.HasId
import dev.whyoleg.cryptography.operations.Cipher
import javax.crypto.AEADBadTagException
import kotlin.io.encoding.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Encrypted tokens: `<principal>/v1/<base64 of the encrypted Authentication in KotlinWireFormat>`.
 *
 * The version names the payload's format; a change old servers can't read gets `v2`.  Tokens of another version
 * read as null.
 */
public class PrivateTinyTokenFormat(
    public val cipher: RuntimeDeferred<Cipher> = secretBasis.cipher("tinyToken"),
    public override val expiration: Duration = 5.minutes,
) : TokenFormat {
    context(server: ServerRuntime)
    override suspend fun <SUBJECT : HasId<ID>, ID : Comparable<ID>> create(
        principal: PrincipalType<SUBJECT, ID>,
        auth: Authentication<SUBJECT>,
    ): String {
        val now = now()
        return prefix(principal) + cipher.await().encrypt(
            server.internalSerialization.kotlinWireFormat.encodeToByteArray(
                Authentication.serializer(principal.subjectSerializer),
                auth.copy(
                    tokenIssuedAt = now,
                    expiration = now.plus(expiration),
                )
            )
        ).let(Base64.UrlSafe::encode)
    }

    context(server: ServerRuntime)
    override suspend fun <SUBJECT : HasId<ID>, ID : Comparable<ID>> read(
        principal: PrincipalType<SUBJECT, ID>,
        value: String,
    ): Authentication<SUBJECT>? {
        val prefix = prefix(principal)
        if (!value.startsWith(prefix)) return null
        try {
            val cipher = cipher.await()
            val decrypted = try {
                cipher.decrypt(Base64.UrlSafe.decode(value.drop(prefix.length)))
            } catch (e: IllegalArgumentException) {
                throw TokenException("Malformed Token", e)
            }

            val auth = try {
                server.internalSerialization.kotlinWireFormat.decodeFromByteArray(
                    Authentication.serializer(principal.subjectSerializer),
                    decrypted
                )
            } catch (e: Exception) {
                throw TokenException("Invalid Token Data", e)
            }

            // The prefix that chose this principal isn't covered by the encryption.
            if (auth.principalName != principal.name) throw TokenException("Token is for another principal type")
            if (auth.expiration != null && now() > auth.expiration!!) throw TokenException("Token has expired")
            return auth
        } catch (e: AEADBadTagException) {
            throw TokenException("Invalid Token", e)
        }
    }

    private fun prefix(principal: PrincipalType<*, *>): String = "${principal.name}/v1/"
}
