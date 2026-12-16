package com.lightningkite.lightningserver.files

import com.lightningkite.lightningserver.HttpMethod
import com.lightningkite.lightningserver.auth.noAuth
import com.lightningkite.lightningserver.definition.Runtime
import com.lightningkite.lightningserver.definition.builder.ServerBuilder
import com.lightningkite.lightningserver.runtime.Engine
import com.lightningkite.lightningserver.runtime.test.testBlocking
import com.lightningkite.lightningserver.serialization.registerBasicMediaTypeCoders
import com.lightningkite.lightningserver.settings.set
import com.lightningkite.lightningserver.typed.sdk.FetcherSdk
import com.lightningkite.lightningserver.typed.sdk.SDK.writeUsingDefaultSettings
import com.lightningkite.lightningserver.typed.test
import com.lightningkite.lightningserver.http.HttpHandler
import com.lightningkite.lightningserver.http.QueryParameters
import com.lightningkite.lightningserver.http.HttpRequest
import com.lightningkite.lightningserver.http.PathSegments
import com.lightningkite.lightningserver.http.post
import com.lightningkite.lightningserver.pathing.PathSpec0
import com.lightningkite.lightningserver.pathing.RawHttpEndpoint
import com.lightningkite.lightningserver.runtime.handleRoot
import com.lightningkite.lightningserver.runtime.test.TestRunner
import com.lightningkite.lightningserver.runtime.test.test
import com.lightningkite.lightningserver.typed.ApiHttpHandler
import com.lightningkite.services.kfile.KFile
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

private class AcceptingScanner(override val context: SettingContext) : FileScanner {
    override val name: String = "accepting-scanner"
    override suspend fun scan(file: ExternalFile) {}
    override suspend fun healthCheck(): HealthStatus = HealthStatus(HealthStatus.Level.OK)
}

class PathedUploadEndpointsTest {

    object Server : ServerBuilder() {
        val files = setting("files", ExternalFileSystem.Settings())
        val database = setting("database", Database.Settings())
        val media = setting("media", ExternalFileSystem.Settings())
        val uploads = path.path("uploads") include FileUploadBasis(
            fileSystems = Runtime { listOf(files(), media()) },
            database = database,
            fileScanner = Runtime { listOf(AcceptingScanner(contextOf<Engine>())) },
        )
        val fileEndpoints = path.path("files") include FileSystemEndpoints(files)
        val jail = Runtime { files().root.then("upload-jail") }
        val ready = Runtime { files().root.then("uploaded") }
        val avatars = path.path("avatars").path("upload") include UploadEndpoints(uploads, jail, ready, "users/avatars", noAuth)
        val documents = path.path("documents").path("upload") include UploadEndpoints(uploads, jail, ready, "documents", noAuth)
        var nextFolder = "dynamic/first"
        val dynamic = path.path("dynamic").path("upload") include UploadEndpoints(uploads, jail, ready, noAuth) { nextFolder }
        val photos = path.path("photos").path("upload") include UploadEndpoints(
            uploads,
            jail = Runtime { media().root.then("upload-jail") },
            ready = Runtime { media().root.then("uploaded") },
            folder = "photos",
            auth = noAuth,
        )
        val stray = setting("stray", ExternalFileSystem.Settings())
        val strayUpload = path.path("stray").path("upload") include UploadEndpoints(
            uploads,
            jail = Runtime { stray().root.then("upload-jail") },
            ready = Runtime { stray().root.then("uploaded") },
            folder = "stray",
            auth = noAuth,
        )
        // The CMS shape: a private, signed jail feeding a public ready location.
        val publicPhotos = path.path("public-photos").path("upload") include UploadEndpoints(
            uploads,
            jail = jail,
            ready = Runtime { media().root.then("public") },
            folder = "photos",
            auth = noAuth,
        )

        val echo = path.path("echo").post bind ApiHttpHandler(
            summary = "Echo File",
            description = "Echo a ServerFile so it is marked as used and given a real url",
            auth = noAuth,
            implementation = { file: ServerFile ->
                file
            }
        )

        init {
            registerBasicMediaTypeCoders()
        }
    }

    @Test
    fun uploadsLandInTheirFolder(): Unit = Server.testBlocking(settings = {
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        media set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/media")
        database set Database.Settings()
    }) {
        val prepare = avatars.upload.test(null, Unit)
        assertTrue(prepare.uploadUrl.contains("upload-jail/users/avatars/"), "Upload should target the folder in jail: ${prepare.uploadUrl}")
        val token = assertIs<UploadToken.Unscanned>(uploads.tokens().parseOrNull(prepare.token.raw))
        assertEquals(files().root.then("upload-jail", "users", "avatars"), token.file.parent)
        assertEquals(files().root.then("uploaded", "users", "avatars"), token.promoteTo)
    }

    @Test
    fun verifyKeepsTheFolderAndTheResultIsUsable(): Unit = Server.testBlocking(settings = {
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        media set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/media")
        database set Database.Settings()
    }) {
        val prepare = avatars.upload.test(null, Unit)
        val jailed = uploads.tokens().parseOrNull(prepare.token.raw)!!.file
        jailed.put(TypedData.text("hello", MediaType.Text.Plain))

        val verified = avatars.verify.test(null, prepare.token)

        val promoted = assertIs<UploadToken.Scanned>(uploads.tokens().parseOrNull(verified.location)).file
        assertEquals(files().root.then("uploaded", "users", "avatars"), promoted.parent, "Promotion must keep the folder")
        assertNotEquals(jailed.name, promoted.name)
        val ser = uploads.serializer()
        val resolved = Json { serializersModule = serializersModuleOf(ser) }.decodeFromJsonElement(ser, JsonPrimitive(verified.location))
        assertEquals("hello", resolved.externalFile.get()!!.text())
    }

    @Test
    fun verifyKeepsTheTokensFolderWhicheverModuleVerifies(): Unit = Server.testBlocking(settings = {
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        media set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/media")
        database set Database.Settings()
    }) {
        val prepare = avatars.upload.test(null, Unit)
        val jailed = uploads.tokens().parseOrNull(prepare.token.raw)!!.file
        jailed.put(TypedData.text("hello", MediaType.Text.Plain))

        val verified = documents.verify.test(null, prepare.token)
        val promoted = uploads.tokens().parseOrNull(verified.location)!!.file
        assertEquals(files().root.then("uploaded", "users", "avatars"), promoted.parent, "The file must stay where it was uploaded")
    }

    @Test
    fun dynamicFolderIsComputedPerUpload(): Unit = Server.testBlocking(settings = {
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        media set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/media")
        database set Database.Settings()
    }) {
        Server.nextFolder = "dynamic/first"
        val first = uploads.tokens().parseOrNull(dynamic.upload.test(null, Unit).token.raw)!!.file
        Server.nextFolder = "dynamic/second"
        val second = uploads.tokens().parseOrNull(dynamic.upload.test(null, Unit).token.raw)!!.file
        assertEquals(files().root.then("upload-jail", "dynamic", "first"), first.parent)
        assertEquals(files().root.then("upload-jail", "dynamic", "second"), second.parent)
    }

    /** The single-use flow end to end over HTTP: one upload lands, a second through the same request is refused. */
    @Test
    fun singleUseUploadCannotBeRepeated(): Unit = Server.testBlocking({
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        media set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/media")
        database set Database.Settings()
    }) {
        val target = avatars.singleUseUpload.test(null, Unit)
        assertEquals("PUT", target.upload.method)
        val url = target.upload.url
        suspend fun put(text: String) = fileEndpoints.upload.test(
            trailingWildcard = PathSegments.parse(url.substringBefore('?').substringAfter("/files/")),
            queryParameters = QueryParameters.parse(url.substringAfter('?')),
            body = TypedData.text(text, MediaType.Text.Plain),
        )
        assertEquals(204, put("first").status.code)
        assertEquals(400, put("second").status.code)

        val verified = avatars.verify.test(null, target.token)
        val ser = uploads.serializer()
        val resolved = Json { serializersModule = serializersModuleOf(ser) }.decodeFromJsonElement(ser, JsonPrimitive(verified.location))
        assertEquals("first", resolved.externalFile.get()!!.text())
    }

    @Test
    fun normalUse(): Unit = Server.testBlocking({
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        media set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/media")
        database set Database.Settings()
    }) {
        val upload = avatars.upload.test(null, Unit)
        val path = PathSegments.parse(upload.uploadUrl.substringBefore('?').substringAfter("/files/"))
        fileEndpoints.upload.test(
            trailingWildcard = path,
            queryParameters = QueryParameters.parse(upload.uploadUrl.substringAfter('?')),
            body = TypedData.text("trogdor", MediaType.Text.Plain)
        )
        val fileToken = avatars.verify.test(null, upload.token)
        // Claude: raw HTTP, because .test(auth, input) encodes the token with the server's outgoing serializer
        val used = (echo as HttpHandler<PathSpec0>)
            .test(
                body = TypedData.text(Json.encodeToString(DirectServerFileSerializer, fileToken), MediaType.Application.Json)
            )
            .let {
                Json.decodeFromString(DirectServerFileSerializer, it.body!!.text())
            }

        println("Unverified Token: ${upload.token}")
        println("Verified Token: $fileToken")
        println("Used File: $used")

        val fetched = fileEndpoints.fetch.test(
            trailingWildcard = PathSegments.parse(used.location.substringBefore('?').substringAfter("/files/")),
            queryParameters = QueryParameters.parse(used.location.substringAfter('?')),
        )
        assertEquals("trogdor", fetched.body!!.text())
    }

    @Test
    fun invalidDynamicFolderFailsTheUpload(): Unit = Server.testBlocking(settings = {
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        media set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/media")
        database set Database.Settings()
    }) {
        for (bad in listOf("../escape", "a/../b", "a//b", "/abs", "trailing/", " ", "./a")) {
            Server.nextFolder = bad
            assertFailsWith<IllegalArgumentException>(bad) { dynamic.upload.test(null, Unit) }
        }
    }

    /** One basis serves endpoints on different file systems; the serializer resolves and signs files on each. */
    @Test
    fun endpointsOnAnotherFileSystemShareTheBasis(): Unit = Server.testBlocking(settings = {
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        media set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/media")
        database set Database.Settings()
    }) {
        val prepare = photos.upload.test(null, Unit)
        val jailed = assertIs<UploadToken.Unscanned>(uploads.tokens().parseOrNull(prepare.token.raw)).file
        assertEquals(media().root.then("upload-jail", "photos"), jailed.parent)
        jailed.put(TypedData.text("photo", MediaType.Text.Plain))

        val verified = photos.verify.test(null, prepare.token)

        val ser = uploads.serializer()
        val json = Json { serializersModule = serializersModuleOf(ser) }
        val resolved = json.decodeFromJsonElement(ser, JsonPrimitive(verified.location))
        assertEquals(media().root.then("uploaded", "photos"), resolved.externalFile.parent)
        assertEquals("photo", resolved.externalFile.get()!!.text())
        val url = (json.encodeToJsonElement(ser, resolved) as JsonPrimitive).content
        assertTrue(url.startsWith("http://localhost:8080/media/"), url)
    }

    @Test
    fun locationOnAFileSystemTheBasisLacksIsRefused(): Unit = Server.testBlocking(settings = {
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        media set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/media")
        stray set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/stray")
        database set Database.Settings()
    }) {
        val failure = assertFailsWith<IllegalArgumentException> { strayUpload.upload.test(null, Unit) }
        assertTrue("missing from this basis" in failure.message!!, failure.message)
    }

    /** A signed jail may feed an unsigned, public ready location, and the result is served unsigned from it. */
    @Test
    fun scannedUploadsCanBePromotedToAnUnsignedPublicFileSystem(): Unit = Server.testBlocking(settings = {
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        media set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/media&signedUrlDuration=forever")
        database set Database.Settings()
    }) {
        val prepare = publicPhotos.upload.test(null, Unit)
        uploads.tokens().parseOrNull(prepare.token.raw)!!.file.put(TypedData.text("photo", MediaType.Text.Plain))
        val verified = publicPhotos.verify.test(null, prepare.token)

        val ser = uploads.serializer()
        val json = Json { serializersModule = serializersModuleOf(ser) }
        val resolved = json.decodeFromJsonElement(ser, JsonPrimitive(verified.location))
        assertEquals(media().root.then("public", "photos"), resolved.externalFile.parent)
        val url = (json.encodeToJsonElement(ser, resolved) as JsonPrimitive).content
        assertEquals(url.substringBefore('?'), url, "A public file is served without a signature")
    }

    /**
     * An unsigned file system sharing a jail's storage (two settings on one bucket) would accept the jail
     * file's URL, letting a client submit an unscanned upload as a usable file.
     */
    @Test
    fun aJailReachableThroughAnUnsignedFileSystemIsRefused(): Unit = Server.testBlocking(settings = {
        val shared = "build/testfiles/${Uuid.random()}"
        files set ExternalFileSystem.Settings("file://$shared?serveUrl=http://localhost:8080/files")
        media set ExternalFileSystem.Settings("file://$shared?serveUrl=http://localhost:8080/files&signedUrlDuration=forever")
        database set Database.Settings()
    }) {
        val failure = assertFailsWith<IllegalArgumentException> { avatars.upload.test(null, Unit) }
        assertTrue("Unsigned file system 'media'" in failure.message!!, failure.message)
    }

    @Test
    fun folderMustBeRelative() {
        assertFailsWith<IllegalArgumentException> { UploadEndpoints(Server.uploads, Server.jail, Server.ready, "/avatars", noAuth) }
        assertFailsWith<IllegalArgumentException> { UploadEndpoints(Server.uploads, Server.jail, Server.ready, "avatars/", noAuth) }
        assertFailsWith<IllegalArgumentException> { UploadEndpoints(Server.uploads, Server.jail, Server.ready, " ", noAuth) }
        assertFailsWith<IllegalArgumentException> { UploadEndpoints(Server.uploads, Server.jail, Server.ready, "a/../b", noAuth) }
    }

    @Test
    fun sdkUsesTheUploadClient() {
        val out = "build/testfiles/sdk-${Uuid.random()}"
        FetcherSdk("com.example").writeUsingDefaultSettings(Server, KFile(out))
        val liveApi = java.io.File(out).walk().first { it.name == "LiveApi.kt" }.readText()
        assertTrue("LiveClientFileUploadEndpoints(fetcher, \"avatars/upload\"" in liveApi, liveApi)
    }

    /** The deprecated client methods decode the same JSON, so the typed tokens must not change the wire format. */
    @Suppress("DEPRECATION")
    @Test
    fun uploadTargetKeepsTheOldWireFormat() {
        val target = UploadTarget("https://example.com/put", UnverifiedUploadToken("future:a.file"))
        val old = Json.decodeFromString(UploadInformation.serializer(), Json.encodeToString(UploadTarget.serializer(), target))
        assertEquals(UploadInformation("https://example.com/put", "future:a.file"), old)
    }

    /** Over HTTP, verify must send the scanned token itself; a signed URL would never be claimed, so cleanup would delete the file. */
    @Test
    fun verifySendsTheTokenNotAUrl(): Unit = Server.testBlocking(settings = {
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        media set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/media")
        database set Database.Settings()
    }) {
        val prepare = avatars.upload.test(null, Unit)
        val jailed = uploads.tokens().parseOrNull(prepare.token.raw)!!.file
        jailed.put(TypedData.text("hello", MediaType.Text.Plain))

        val response = (avatars.verify as HttpHandler<PathSpec0>).test(
            body = TypedData.text(Json.encodeToString(UnverifiedUploadToken.serializer(), prepare.token), MediaType.Application.Json)
        )
        val sent = Json.decodeFromString<String>(response.body!!.text())
        assertIs<UploadToken.Scanned>(uploads.tokens().parseOrNull(sent), "Expected a scanned token, got $sent")
    }
}
