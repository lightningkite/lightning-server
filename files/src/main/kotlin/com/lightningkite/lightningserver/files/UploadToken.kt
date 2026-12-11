package com.lightningkite.lightningserver.files

import com.lightningkite.lightningserver.encryption.Signer
import com.lightningkite.lightningserver.encryption.signBlocking
import com.lightningkite.lightningserver.encryption.verifyBlocking
import com.lightningkite.services.files.ExternalFile
import com.lightningkite.services.files.ExternalFileSystem
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * A reference to a file uploaded through a [FileUploadBasis].
 *
 * Which variant a token carries is the whole of the upload flow's safety: only [Scanned] names a file
 * that may be used, and only verify mints one while scanners are configured.
 */
public sealed interface UploadToken {
    /** The file the token names. */
    public val file: ExternalFile

    /**
     * Names a file in a jail: the client has somewhere to upload, but nothing has scanned it.
     *
     * [promoteTo] is the folder verify moves the scanned copy into. It rides in the signed token so
     * that the destination is the one chosen when the upload was prepared, whichever endpoint verifies it.
     *
     * [singleUse] records that the client was given an [ExternalFileSystem.uploadRequest] rather than a
     * reusable upload URL, so the file cannot change once it appears and verify may scan it where it lies.
     */
    public data class Unscanned(
        override val file: ExternalFile,
        val promoteTo: ExternalFile,
        val singleUse: Boolean,
    ) : UploadToken

    /**
     * Names a file in a ready location, which passed scanning.
     *
     * The file is not the one the matching [Unscanned] carried - verify promotes under a fresh name so
     * that a certified file is never overwritten by a later upload to the same jail path.
     */
    public data class Scanned(override val file: ExternalFile) : UploadToken

    public companion object {
        internal const val UNSCANNED_PREFIX: String = "future:"
        internal const val SCANNED_PREFIX: String = "future-prescanned:"
    }
}

/**
 * Mints and checks the tokens a [FileUploadBasis] hands to clients.
 *
 * A token is `<prefix><file>?[promoteTo=<folder>&][singleUse=true&]useUntil=<epoch millis>&token=<signature>`, with files
 * in their canonical `sf://` form so one set of tokens covers every file system in [fileSystems]. It is
 * signed with a key derived from the server's secret basis. Clients treat it as opaque; the signature is
 * what stops one from naming a file it was not given, or from promoting its own upload to
 * [UploadToken.Scanned].
 *
 * @param signer Signs and verifies tokens. Derive it from the secret basis rather than supplying a
 * bare key - see [FileUploadBasis].
 * @param clock Source of truth for expiration checks.
 * @param fileSystems The file systems a token may name.
 */
public class UploadTokens(
    private val signer: Signer,
    private val clock: Clock,
    fileSystems: List<ExternalFileSystem>,
) {
    private val references = ExternalFile.Parser(fileSystems)

    /**
     * Produces the signed string form of [token], valid until [useUntil].
     */
    public fun sign(token: UploadToken, useUntil: Instant): String {
        val named = when (token) {
            is UploadToken.Unscanned -> listOf(token.file, token.promoteTo)
            is UploadToken.Scanned -> listOf(token.file)
        }
        // Canonical paths are escaped, but a file system's name is not, and query syntax in it could
        // smuggle in a second useUntil.
        for (file in named) require('?' !in file.toString() && '&' !in file.toString()) {
            "An upload token cannot name a file containing query syntax; got '$file'."
        }
        val (prefix, unscannedParams) = when (token) {
            is UploadToken.Unscanned -> UploadToken.UNSCANNED_PREFIX to
                "promoteTo=${token.promoteTo}&" + (if (token.singleUse) "singleUse=true&" else "")
            is UploadToken.Scanned -> UploadToken.SCANNED_PREFIX to ""
        }
        val body = "$prefix${token.file}?${unscannedParams}useUntil=${useUntil.toEpochMilliseconds()}"
        return "$body&token=${Base64.UrlSafe.encode(signer.signBlocking(body.encodeToByteArray()))}"
    }

    /**
     * Recovers the token [signed] carries.
     *
     * @return null if [signed] is not one of our tokens at all, so the caller can go on to treat it as
     * something else
     * @throws IllegalArgumentException if it is one of ours but must not be honored - malformed,
     * expired, carrying a signature we did not produce, or naming a file system this server lacks
     */
    public fun parseOrNull(signed: String): UploadToken? {
        val path = signed.substringBefore('?')
        val isScanned = when {
            path.startsWith(UploadToken.SCANNED_PREFIX) -> true
            path.startsWith(UploadToken.UNSCANNED_PREFIX) -> false
            else -> return null
        }

        // Signed over the token without its signature, exactly as `sign` built it.
        val body = signed.substringBefore("&token=")
        val signature = signed.substringAfter("&token=", "")
        require(signature.isNotEmpty()) { "Upload token has no signature." }
        val params = body.substringAfter('?', "")
            .split('&')
            .associate { it.substringBefore('=') to it.substringAfter('=', "") }
        val useUntil = params["useUntil"]?.toLongOrNull()
            ?: throw IllegalArgumentException("Upload token has no valid 'useUntil'.")

        // Expiry is checked before the signature only because it needs no crypto; a token failing
        // either check is refused just the same.
        if (Instant.fromEpochMilliseconds(useUntil) <= clock.now())
            throw IllegalArgumentException("Upload token has expired.")
        if (!signer.verifyBlocking(body.encodeToByteArray(), Base64.UrlSafe.decode(signature)))
            throw IllegalArgumentException("Upload token signature is not valid.")

        return if (isScanned) {
            UploadToken.Scanned(references.parse(path.removePrefix(UploadToken.SCANNED_PREFIX)))
        } else {
            val promoteTo = params["promoteTo"]
                ?: throw IllegalArgumentException("Unscanned upload token has no 'promoteTo'.")
            UploadToken.Unscanned(
                file = references.parse(path.removePrefix(UploadToken.UNSCANNED_PREFIX)),
                promoteTo = references.parse(promoteTo),
                singleUse = params["singleUse"] == "true",
            )
        }
    }
}
