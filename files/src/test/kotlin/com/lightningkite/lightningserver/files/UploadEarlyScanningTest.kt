package com.lightningkite.lightningserver.files

import com.lightningkite.lightningserver.BadRequestException
import com.lightningkite.lightningserver.definition.Runtime
import com.lightningkite.lightningserver.definition.builder.ServerBuilder
import com.lightningkite.lightningserver.runtime.Engine
import com.lightningkite.lightningserver.runtime.test.testBlocking
import com.lightningkite.lightningserver.serialization.registerBasicMediaTypeCoders
import com.lightningkite.lightningserver.settings.set
import com.lightningkite.lightningserver.typed.test
import com.lightningkite.services.SettingContext
import com.lightningkite.services.data.HealthStatus
import com.lightningkite.services.data.MediaType
import com.lightningkite.services.data.TypedData
import com.lightningkite.services.database.Database
import com.lightningkite.services.files.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.modules.serializersModuleOf
import kotlin.test.*
import kotlin.uuid.Uuid

/** Per-test control of the scanner mounted in [UploadEarlyScanningTest.Server]. */
private object ScanControl {
    var behavior: suspend (ExternalFile) -> Unit = {}
    val scanned: MutableList<ExternalFile> = mutableListOf()

    fun reset() {
        behavior = {}
        scanned.clear()
    }
}

private class ControlledScanner(override val context: SettingContext) : FileScanner {
    override val name: String = "controlled-scanner"
    override suspend fun scan(file: ExternalFile) {
        ScanControl.scanned.add(file)
        ScanControl.behavior(file)
    }

    override suspend fun healthCheck(): HealthStatus = HealthStatus(HealthStatus.Level.OK)
}


private fun decode(ser: ExternalServerFileSerializer, token: String): ServerFile =
    Json { serializersModule = serializersModuleOf(ser) }.decodeFromJsonElement(ser, JsonPrimitive(token))

/**
 * Covers the upload flow with scanners configured - the configuration where the jail, scanning, and
 * promotion actually do something.
 */
class UploadEarlyScanningTest {

    object Server : ServerBuilder() {
        val files = setting("files", ExternalFileSystem.Settings())
        val database = setting("database", Database.Settings())
        val uploadEarly = path.path("upload") include GlobalUploadEndpoints(
            files = files,
            database = database,
            fileScanner = Runtime { listOf(ControlledScanner(contextOf<Engine>())) },
        )

        init {
            registerBasicMediaTypeCoders()
        }
    }

    @BeforeTest
    fun setUp(): Unit = ScanControl.reset()

    /** With scanners configured, uploads must land in the jail, not somewhere already trusted. */
    @Test
    fun uploadUrlTargetsTheJail(): Unit = Server.testBlocking(settings = {
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        database set Database.Settings()
    }) {
        val prepare = uploadEarly.endpoint.test(null, Unit)
        assertTrue(
            prepare.uploadUrl.contains("upload-jail"),
            "Upload should be directed at the jail: ${prepare.uploadUrl}"
        )
        assertIs<UploadToken.Unscanned>(uploadEarly.tokens().parseOrNull(prepare.token.raw))
    }

    /**
     * The invariant the whole design rests on: a token for an unscanned upload must never resolve to a
     * usable file, so skipping verify fails loudly instead of yielding a reference to unscanned bytes.
     */
    @Test
    fun unscannedTokenIsRejectedOnUse(): Unit = Server.testBlocking(settings = {
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        database set Database.Settings()
    }) {
        val prepare = uploadEarly.endpoint.test(null, Unit)
        val jailed = uploadEarly.tokens().parseOrNull(prepare.token.raw)!!.file
        jailed.put(TypedData.text("hello", MediaType.Text.Plain))

        assertFailsWith<IllegalArgumentException> {
            decode(uploadEarly.serializer(), prepare.token.raw)
        }
    }

    @Test
    fun verifyPromotesAndTheResultIsUsable(): Unit = Server.testBlocking(settings = {
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        database set Database.Settings()
    }) {
        val prepare = uploadEarly.endpoint.test(null, Unit)
        val jailed = uploadEarly.tokens().parseOrNull(prepare.token.raw)!!.file
        jailed.put(TypedData.text("hello", MediaType.Text.Plain))

        val verified = uploadEarly.verify.test(null, prepare.token)

        val promoted = assertIs<UploadToken.Scanned>(uploadEarly.tokens().parseOrNull(verified.location)).file
        assertNotEquals(jailed.name, promoted.name, "Promotion must not reuse the client's jail name")
        assertEquals("hello", promoted.get()!!.text())
        assertEquals(
            promoted.serverFile.location,
            decode(uploadEarly.serializer(), verified.location).location
        )
    }

    @Test
    fun verifyNamesThePromotedFileAfterItsContentType(): Unit = Server.testBlocking(settings = {
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        database set Database.Settings()
    }) {
        val png = uploadEarly.endpoint.test(null, Unit)
        uploadEarly.tokens().parseOrNull(png.token.raw)!!.file
            .put(TypedData.text("not really a png", MediaType.Image.PNG))
        val unmapped = uploadEarly.endpoint.test(null, Unit)
        uploadEarly.tokens().parseOrNull(unmapped.token.raw)!!.file
            .put(TypedData.text("?", MediaType("application/x-made-up")))

        val pngFile = assertIs<UploadToken.Scanned>(uploadEarly.tokens().parseOrNull(uploadEarly.verify.test(null, png.token).location)).file
        val unmappedFile = assertIs<UploadToken.Scanned>(uploadEarly.tokens().parseOrNull(uploadEarly.verify.test(null, unmapped.token).location)).file

        assertTrue(pngFile.name.endsWith(".png"), pngFile.name)
        assertTrue(unmappedFile.name.endsWith(".file"), unmappedFile.name)
        assertEquals(MediaType.Image.PNG, pngFile.head()!!.type)
    }

    /**
     * The scanner must be handed a staging copy, not the jail file: scanning the jail file would leave
     * the client free to swap the bytes afterwards through its still-live presigned upload URL. The
     * copy stays in the jail, because the ready location may be public and must never hold unscanned bytes.
     */
    @Test
    fun scannerReceivesAStagingCopyAndReadyStaysEmptyUntilItPasses(): Unit = Server.testBlocking(settings = {
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        database set Database.Settings()
    }) {
        val prepare = uploadEarly.endpoint.test(null, Unit)
        val jailed = uploadEarly.tokens().parseOrNull(prepare.token.raw)!!.file
        jailed.put(TypedData.text("hello", MediaType.Text.Plain))
        var readyDuringScan: List<ExternalFile>? = null
        ScanControl.behavior = { readyDuringScan = files().root.then("uploaded").list() }

        uploadEarly.verify.test(null, prepare.token)

        val scanned = ScanControl.scanned.single()
        assertNotEquals(jailed, scanned, "Scanner must not see the client-writable jail file")
        assertEquals(jailed.parent, scanned.parent, "The staging copy belongs in the jail")
        assertEquals(emptyList(), readyDuringScan, "Nothing may reach ready before the scan passes")
    }

    /** A single-use upload can't change once it appears, so it is scanned where it lies, with no staging copy. */
    @Test
    fun aSingleUseUploadIsScannedInPlace(): Unit = Server.testBlocking(settings = {
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        database set Database.Settings()
    }) {
        val target = uploadEarly.singleUseUpload.test(null, Unit)
        val jailed = assertIs<UploadToken.Unscanned>(uploadEarly.tokens().parseOrNull(target.token.raw)).file
        (files() as KotlinxIoExternalFileSystem).acceptUpload(target.upload.url, TypedData.text("hello", MediaType.Text.Plain))
        var readyDuringScan: List<ExternalFile>? = null
        ScanControl.behavior = { readyDuringScan = files().root.then("uploaded").list() }

        val verified = uploadEarly.verify.test(null, target.token)

        assertEquals(jailed, ScanControl.scanned.single())
        assertEquals(listOf(jailed), jailed.parent!!.list(), "No staging copy")
        assertEquals(emptyList(), readyDuringScan, "Nothing may reach ready before the scan passes")
        assertEquals("hello", decode(uploadEarly.serializer(), verified.location).externalFile.get()!!.text())
    }

    @Test
    fun verifyingBeforeUploadingIsRefused(): Unit = Server.testBlocking(settings = {
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        database set Database.Settings()
    }) {
        val target = uploadEarly.singleUseUpload.test(null, Unit)
        assertFailsWith<BadRequestException> { uploadEarly.verify.test(null, target.token) }
        assertEquals(emptyList(), ScanControl.scanned)
    }

    /**
     * Regression for the scan/promote race.
     *
     * The swap has to happen *while the scan is running* to prove anything: that is the window the old
     * scan-then-copy ordering left open, and the scanner callback is the only place a test can stand in
     * it. Swapping after verify returns would pass under either ordering, since the copy is done by
     * then - which is exactly the mistake this test previously made.
     */
    @Test
    fun rewritingTheJailDuringTheScanCannotChangeThePromotedFile(): Unit = Server.testBlocking(settings = {
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        database set Database.Settings()
    }) {
        val prepare = uploadEarly.endpoint.test(null, Unit)
        val jailed = uploadEarly.tokens().parseOrNull(prepare.token.raw)!!.file
        jailed.put(TypedData.text("benign", MediaType.Text.Plain))

        // The client's presigned upload URL stays live for the whole expiration window, so it can
        // rewrite the jail at any moment - including mid-scan.
        ScanControl.behavior = { jailed.put(TypedData.text("malicious", MediaType.Text.Plain)) }

        val verified = uploadEarly.verify.test(null, prepare.token)
        val promoted = uploadEarly.tokens().parseOrNull(verified.location)!!.file

        assertEquals(
            "benign",
            promoted.get()!!.text(),
            "The promoted file must be the bytes that were scanned"
        )
        assertEquals("benign", decode(uploadEarly.serializer(), verified.location).externalFile.get()!!.text())
        assertEquals("malicious", jailed.get()!!.text(), "The mid-scan swap must actually have landed")
    }

    @Test
    fun failedScanRejectsAndLeavesNothingPromoted(): Unit = Server.testBlocking(settings = {
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        database set Database.Settings()
    }) {
        ScanControl.behavior = { throw FileScanException("infected") }
        val prepare = uploadEarly.endpoint.test(null, Unit)
        val jailed = uploadEarly.tokens().parseOrNull(prepare.token.raw)!!.file
        jailed.put(TypedData.text("malicious", MediaType.Text.Plain))

        assertFailsWith<BadRequestException> { uploadEarly.verify.test(null, prepare.token) }

        assertEquals(
            emptyList(),
            files().root.then("uploaded").list(),
            "A file that failed scanning must not remain promoted"
        )
        // Failures are left in the jail deliberately; the expiry cleanup collects them.
        assertNotNull(jailed.get(), "The rejected upload should stay in the jail")
    }

    /**
     * A client that lost verify's response retries it. That must hand back the file already promoted -
     * which it may have stored - without copying or scanning again, even after a re-upload to the
     * still-writable jail.
     */
    @Test
    fun reVerifyingReturnsTheSameFileEvenAfterAReupload(): Unit = Server.testBlocking(settings = {
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        database set Database.Settings()
    }) {
        val prepare = uploadEarly.endpoint.test(null, Unit)
        val jailed = uploadEarly.tokens().parseOrNull(prepare.token.raw)!!.file
        jailed.put(TypedData.text("benign", MediaType.Text.Plain))
        val first = uploadEarly.tokens().parseOrNull(uploadEarly.verify.test(null, prepare.token).location)!!.file

        ScanControl.behavior = { throw FileScanException("must not scan again") }
        jailed.put(TypedData.text("malicious", MediaType.Text.Plain))
        val second = uploadEarly.tokens().parseOrNull(uploadEarly.verify.test(null, prepare.token).location)!!.file

        assertEquals(first, second)
        assertEquals("benign", second.get()!!.text())
        assertEquals(1, ScanControl.scanned.size)
        assertEquals(1, files().root.then("uploaded").list().size, "A retry must not promote a second copy")
    }

    /** A verify whose scan failed promoted nothing, so retrying it scans again. */
    @Test
    fun aFailedVerifyCanBeRetried(): Unit = Server.testBlocking(settings = {
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        database set Database.Settings()
    }) {
        val prepare = uploadEarly.endpoint.test(null, Unit)
        val jailed = uploadEarly.tokens().parseOrNull(prepare.token.raw)!!.file
        jailed.put(TypedData.text("benign", MediaType.Text.Plain))
        ScanControl.behavior = { throw java.io.IOException("scanner unavailable") }
        assertFails { uploadEarly.verify.test(null, prepare.token) }

        ScanControl.behavior = {}
        val verified = uploadEarly.tokens().parseOrNull(uploadEarly.verify.test(null, prepare.token).location)!!.file
        assertEquals("benign", verified.get()!!.text())
    }

    /** A scanned token must expire no later than the upload it came from, so it never outlives its file's cleanup row. */
    @Test
    fun theScannedTokenExpiresWithTheUpload(): Unit = Server.testBlocking(settings = {
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        database set Database.Settings()
    }) {
        val prepare = uploadEarly.endpoint.test(null, Unit)
        uploadEarly.tokens().parseOrNull(prepare.token.raw)!!.file.put(TypedData.text("benign", MediaType.Text.Plain))
        val verified = uploadEarly.verify.test(null, prepare.token)
        fun useUntil(token: String) = token.substringAfter("useUntil=").substringBefore('&')
        assertEquals(useUntil(prepare.token.raw), useUntil(verified.location))
    }

    /** Verifying an already-verified token is a no-op so a client can safely retry. */
    @Test
    fun verifyingAScannedTokenIsANoOp(): Unit = Server.testBlocking(settings = {
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        database set Database.Settings()
    }) {
        val prepare = uploadEarly.endpoint.test(null, Unit)
        val jailed = uploadEarly.tokens().parseOrNull(prepare.token.raw)!!.file
        jailed.put(TypedData.text("hello", MediaType.Text.Plain))
        val verified = uploadEarly.verify.test(null, prepare.token)

        assertEquals(verified, uploadEarly.verify.test(null, UnverifiedUploadToken(verified.location)))
        assertEquals(1, ScanControl.scanned.size, "Re-verifying must not scan again")
    }

    @Test
    fun forgedTokenIsRejected(): Unit = Server.testBlocking(settings = {
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        database set Database.Settings()
    }) {
        val prepare = uploadEarly.endpoint.test(null, Unit)
        val jailed = uploadEarly.tokens().parseOrNull(prepare.token.raw)!!.file
        val forged = UnverifiedUploadToken(prepare.token.raw.replace(jailed.name, "someone-elses.file"))
        assertFailsWith<IllegalArgumentException> { uploadEarly.verify.test(null, forged) }
    }
}

/**
 * An unsigned file system makes the jail/ready split theatre: [ExternalFileSystem.parseExternalUrl]
 * accepts any path under its root, so a client can name the unscanned jail file directly instead of
 * verifying it. Configuring scanners against one must fail loudly rather than appear to scan.
 *
 * Its own server object so that it does not share [com.lightningkite.lightningserver.definition.Runtime]
 * caches with the signed-configuration tests above.
 */
class UploadEarlyUnsignedFileSystemTest {

    object Server : ServerBuilder() {
        val files = setting("files", ExternalFileSystem.Settings())
        val database = setting("database", Database.Settings())
        val uploadEarly = path.path("upload") include GlobalUploadEndpoints(
            files = files,
            database = database,
            fileScanner = Runtime { listOf(ControlledScanner(contextOf<Engine>())) },
        )

        init {
            registerBasicMediaTypeCoders()
        }
    }

    @Test
    fun scannersAgainstAnUnsignedFileSystemAreRefused(): Unit = Server.testBlocking(settings = {
        files set ExternalFileSystem.Settings(
            "file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files&signedUrlDuration=forever"
        )
        database set Database.Settings()
    }) {
        val failure = assertFailsWith<IllegalArgumentException> { uploadEarly.endpoint.test(null, Unit) }
        assertTrue(
            failure.message!!.contains("cannot be enforced"),
            "Should name the unenforceable-scanning problem, got: ${failure.message}"
        )
    }
}
