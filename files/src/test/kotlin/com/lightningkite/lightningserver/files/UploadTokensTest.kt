package com.lightningkite.lightningserver.files

import com.lightningkite.lightningserver.encryption.SecretBasis
import com.lightningkite.lightningserver.encryption.signerBlocking
import com.lightningkite.services.TestSettingContext
import com.lightningkite.services.files.KotlinxIoExternalFileSystem
import com.lightningkite.services.kfile.workingDirectory
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

/**
 * The token layer carries no I/O, so its expiry and forgery behavior is testable directly rather than
 * through an endpoint.
 */
class UploadTokensTest {

    private val context = TestSettingContext()
    private val files = KotlinxIoExternalFileSystem("files", context, workingDirectory.then("build/test-files/files"))
    private val media = KotlinxIoExternalFileSystem("media", context, workingDirectory.then("build/test-files/media"))
    private val signer = SecretBasis().signerBlocking("upload-files-v2")
    private val tokens = UploadTokens(signer, Clock.System, listOf(files, media))
    private val other = UploadTokens(SecretBasis().signerBlocking("upload-files-v2"), Clock.System, listOf(files, media))

    private val abc = files.root.then("uploaded", "abc.file")
    private val jailed = files.root.then("upload-jail", "abc.file")
    private val readyFolder = files.root.then("uploaded")

    @Test
    fun scannedRoundTrips() {
        val signed = tokens.sign(UploadToken.Scanned(abc), Clock.System.now() + 1.minutes)
        assertEquals(UploadToken.Scanned(abc), tokens.parseOrNull(signed))
    }

    @Test
    fun unscannedRoundTrips() {
        for (singleUse in listOf(false, true)) {
            val token = UploadToken.Unscanned(jailed, readyFolder, singleUse)
            assertEquals(token, tokens.parseOrNull(tokens.sign(token, Clock.System.now() + 1.minutes)))
        }
    }

    /**
     * A single-use upload is scanned where it lies, skipping the staging copy. Claiming that for an upload
     * made through a reusable URL would let the client swap the bytes after the scan, so the flag must be
     * inside the signature.
     */
    @Test
    fun addingSingleUseIsRejected() {
        val signed = tokens.sign(UploadToken.Unscanned(jailed, readyFolder, singleUse = false), Clock.System.now() + 1.minutes)
        val tampered = signed.replace("&useUntil=", "&singleUse=true&useUntil=")
        assertNotEquals(signed, tampered)
        assertFailsWith<IllegalArgumentException> { tokens.parseOrNull(tampered) }
    }

    @Test
    fun tokensNameFilesOnEitherFileSystem() {
        val photo = media.root.then("uploaded", "photo.file")
        assertEquals(UploadToken.Scanned(photo), tokens.parseOrNull(tokens.sign(UploadToken.Scanned(photo), Clock.System.now() + 1.minutes)))
    }

    /** A token naming a file system this server lacks cannot be resolved, even with a valid signature. */
    @Test
    fun unknownFileSystemIsRejected() {
        val filesOnly = UploadTokens(signer, Clock.System, listOf(files))
        val signed = tokens.sign(UploadToken.Scanned(media.root.then("photo.file")), Clock.System.now() + 1.minutes)
        assertFailsWith<IllegalArgumentException> { filesOnly.parseOrNull(signed) }
    }

    /**
     * The promotion attack: take a legitimately issued unscanned token and rewrite its prefix so it
     * claims the file was scanned. The prefix sits inside the signed body, so this invalidates the
     * signature - but only attempting it proves that.
     */
    @Test
    fun rewritingThePrefixToClaimScannedIsRejected() {
        val unscanned = tokens.sign(UploadToken.Unscanned(jailed, readyFolder, singleUse = false), Clock.System.now() + 1.minutes)
        assertFailsWith<IllegalArgumentException> {
            tokens.parseOrNull(unscanned.replace("future:", "future-prescanned:"))
        }
    }

    /** Anything without one of our prefixes is not ours to judge - the caller handles it. */
    @Test
    fun foreignStringsAreNotClaimed() {
        assertNull(tokens.parseOrNull("https://example.com/file.txt"))
        assertNull(tokens.parseOrNull("data:text/plain;base64,VEVTVA=="))
        assertNull(tokens.parseOrNull("sf://files/uploaded/abc.file"))
        assertNull(tokens.parseOrNull(""))
    }

    @Test
    fun expiredTokenIsRejected() {
        val signed = tokens.sign(UploadToken.Scanned(abc), Clock.System.now() - 1.minutes)
        assertFailsWith<IllegalArgumentException> { tokens.parseOrNull(signed) }
    }

    @Test
    fun signatureFromAnotherSecretIsRejected() {
        val signed = other.sign(UploadToken.Scanned(abc), Clock.System.now() + 1.minutes)
        assertFailsWith<IllegalArgumentException> { tokens.parseOrNull(signed) }
    }

    /** Repointing a valid token at another file must invalidate it - this is the whole point. */
    @Test
    fun tamperedFileIsRejected() {
        val signed = tokens.sign(UploadToken.Scanned(files.root.then("mine.file")), Clock.System.now() + 1.minutes)
        val tampered = signed.replace("mine.file", "your.file")
        assertFailsWith<IllegalArgumentException> { tokens.parseOrNull(tampered) }
    }

    /** Redirecting where verify promotes to must invalidate the token too. */
    @Test
    fun tamperedPromoteToIsRejected() {
        val signed = tokens.sign(UploadToken.Unscanned(jailed, readyFolder, singleUse = false), Clock.System.now() + 1.minutes)
        val tampered = signed.replace("promoteTo=sf://files/uploaded", "promoteTo=sf://media/uploaded")
        assertNotEquals(signed, tampered)
        assertFailsWith<IllegalArgumentException> { tokens.parseOrNull(tampered) }
    }

    /** Extending a token's life must invalidate it too; the expiry is inside the signed body. */
    @Test
    fun tamperedExpiryIsRejected() {
        val signed = tokens.sign(UploadToken.Scanned(abc), Clock.System.now() + 1.minutes)
        val useUntil = signed.substringAfter("useUntil=").substringBefore('&')
        val tampered = signed.replace(useUntil, (useUntil.toLong() + 60_000).toString())
        assertFailsWith<IllegalArgumentException> { tokens.parseOrNull(tampered) }
    }

    @Test
    fun missingSignatureIsRejected() {
        val signed = tokens.sign(UploadToken.Scanned(abc), Clock.System.now() + 1.minutes)
        assertFailsWith<IllegalArgumentException> { tokens.parseOrNull(signed.substringBefore("&token=")) }
    }

    /** A file system name carrying query syntax could smuggle its own useUntil, so it is refused at signing time. */
    @Test
    fun fileSystemNameWithQuerySyntaxIsRefused() {
        val evil = KotlinxIoExternalFileSystem("x?useUntil=99999999999999", context, workingDirectory.then("build/test-files/evil"))
        val evilTokens = UploadTokens(signer, Clock.System, listOf(evil))
        assertFailsWith<IllegalArgumentException> {
            evilTokens.sign(UploadToken.Scanned(evil.root.then("abc.file")), Clock.System.now() + 1.minutes)
        }
    }

    /** Tokens go in a query parameter, so the signature must not contain '+' or '/'. */
    @Test
    fun signatureIsUrlSafe() {
        repeat(20) {
            val signed = tokens.sign(UploadToken.Scanned(files.root.then("file-$it.file")), Clock.System.now() + 1.minutes)
            val signature = signed.substringAfter("&token=")
            assertFalse('+' in signature || '/' in signature, "Signature must be URL-safe base64: $signature")
        }
    }
}
