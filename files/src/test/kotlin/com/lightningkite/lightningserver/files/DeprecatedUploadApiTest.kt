@file:Suppress("DEPRECATION")

package com.lightningkite.lightningserver.files

import com.lightningkite.lightningserver.auth.noAuth
import com.lightningkite.lightningserver.definition.Runtime
import com.lightningkite.lightningserver.definition.builder.ServerBuilder
import com.lightningkite.lightningserver.runtime.test.testBlocking
import com.lightningkite.lightningserver.serialization.registerBasicMediaTypeCoders
import com.lightningkite.lightningserver.settings.set
import com.lightningkite.lightningserver.typed.test
import com.lightningkite.services.data.MediaType
import com.lightningkite.services.data.TypedData
import com.lightningkite.services.database.Database
import com.lightningkite.services.files.ExternalFileSystem
import kotlin.test.*
import kotlin.uuid.Uuid

/** The pre-multi-file-system constructors must keep working, using the basis's own jail and ready paths. */
class DeprecatedUploadApiTest {

    object Server : ServerBuilder() {
        val files = setting("files", ExternalFileSystem.Settings())
        val database = setting("database", Database.Settings())
        val uploads = path.path("uploads") include FileUploadBasis(
            files = files,
            database = database,
            fileScanner = Runtime.Constant(listOf()),
            filePath = "custom-ready",
        )
        val fixed = path.path("fixed") include UploadEndpoints(uploads, "docs", noAuth)
        val dynamic = path.path("dynamic") include UploadEndpoints(uploads, noAuth) { "dyn" }

        init {
            registerBasicMediaTypeCoders()
        }
    }

    @Test
    fun deprecatedEndpointsUseTheBasisLocations(): Unit = Server.testBlocking(settings = {
        files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost:8080/files")
        database set Database.Settings()
    }) {
        val fixedFile = uploads.tokens().parseOrNull(fixed.upload.test(null, Unit).token.raw)!!.file
        assertEquals(files().root.then("custom-ready", "docs"), fixedFile.parent)
        val dynamicFile = uploads.tokens().parseOrNull(dynamic.upload.test(null, Unit).token.raw)!!.file
        assertEquals(files().root.then("custom-ready", "dyn"), dynamicFile.parent)
        fixedFile.put(TypedData.text("hello", MediaType.Text.Plain))
        assertEquals("hello", fixedFile.get()!!.text())
    }

    @Test
    fun deprecatedEndpointsOnANewBasisFailAtDefinition() {
        val basis = FileUploadBasis(Runtime { listOf(Server.files()) }, Server.database, Runtime.Constant(listOf()))
        assertFailsWith<IllegalArgumentException> { UploadEndpoints(basis, "docs", noAuth) }
        assertFailsWith<IllegalArgumentException> { UploadEndpoints(basis, noAuth) { "docs" } }
    }
}
