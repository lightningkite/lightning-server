package com.lightningkite.lightningserver.files

import com.lightningkite.lightningserver.HttpMethod
import com.lightningkite.lightningserver.auth.noAuth
import com.lightningkite.lightningserver.definition.builder.ServerBuilder
import com.lightningkite.lightningserver.http.*
import com.lightningkite.lightningserver.runtime.engine
import com.lightningkite.lightningserver.runtime.test.test
import com.lightningkite.lightningserver.serialization.registerBasicMediaTypeCoders
import com.lightningkite.lightningserver.settings.set
import com.lightningkite.lightningserver.typed.ApiHttpHandler
import com.lightningkite.services.data.MediaType
import com.lightningkite.services.data.TypedData
import com.lightningkite.services.database.Database
import com.lightningkite.services.files.ExternalFileSystem
import com.lightningkite.services.files.serverFile
import com.lightningkite.services.files.ServerFile
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

class FileSystemEndpointsTest {

    object Server : ServerBuilder() {
        val files = setting("files", ExternalFileSystem.Settings())
        val database = setting("database", Database.Settings())
        val served = path.path("files") include FileSystemEndpoints(files)
        val uploadEarly = path.path("upload") include GlobalUploadEndpoints(
            files = files,
            database = database,
            fileScanner = { listOf() }
        )
        val consume = path.path("consume").post bind ApiHttpHandler(
            summary = "OK",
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
    fun testFetch(): Unit = runBlocking {
        Server.test(
            settings = {
                files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost/files")
                database set Database.Settings()
            }
        ) {
            val file = files().root.then("test.txt")
            file.put(TypedData.text("Hello world!", MediaType.Text.Plain))
            println(file)
            println(file.signedUrl)
            val serialized = engine.externalSerialization.stringArrayFormat.encodeToString(
                uploadEarly.serializer(),
                file.serverFile
            )
            println("Serialized: $serialized")
            files().parseExternalUrl(serialized)!!
            println("Url parse successful")
            val match = engine.server.endpoints.match(
                engine.externalSerialization.stringArrayFormat,
                serialized.substringBefore('?').substringAfter("://").substringAfter("/")
            ) { it.http[HttpMethod.GET] }!!
            Server.served.fetch.test(
                trailingWildcard = match.path.trailingSegments,
                queryParameters = QueryParameters.parse(serialized.substringAfter('?')),
            )
        }
    }

    @Test
    fun testRangeParsing() {
        assertEquals(
            listOf(
                HttpRange.Bounded(5, 10)
            ),
            HttpHeaders(
                HttpHeader.Range to "bytes=5-10"
            ).httpRanges()
        )

        assertEquals(
            listOf(
                HttpRange.Bounded(5, 10),
                HttpRange.Bounded(15, 20)
            ),
            HttpHeaders(
                HttpHeader.Range to "bytes=5-10,15-20"
            ).httpRanges()
        )

        assertEquals(
            listOf(
                HttpRange.Last(100),
                HttpRange.UntilEnd(200),
            ),
            HttpHeaders(
                HttpHeader.Range to "bytes=-100,200-"
            ).httpRanges()
        )

        assertEquals(
            null,
            HttpHeaders(
                HttpHeader.Range to "bytes=-"
            ).httpRanges()
        )
    }

    @Test
    fun rangeRequests(): Unit = runBlocking {
        Server.test(
            settings = {
                files set ExternalFileSystem.Settings("file://build/testfiles/${Uuid.random()}?serveUrl=http://localhost/files")
                database set Database.Settings()
            }
        ) {
            val text = List(1000) { it }.joinToString("")
            val size = text.length
            val file = files().root.then("test.txt")
            file.put(
                TypedData.text(text, MediaType.Text.Plain)
            )

            val serialized = engine.externalSerialization.stringArrayFormat.encodeToString(
                uploadEarly.serializer(),
                file.serverFile
            )

            files().parseExternalUrl(serialized)!!

            val match = engine.server.endpoints.match(
                engine.externalSerialization.stringArrayFormat,
                serialized.substringBefore('?').substringAfter("://").substringAfter("/")
            ) { it.http[HttpMethod.GET] }!!

            suspend fun fetch(range: String) = Server.served.fetch.test(
                trailingWildcard = match.path.trailingSegments,
                queryParameters = QueryParameters.parse(serialized.substringAfter('?')),
                headers = HttpHeaders(HttpHeader.Range to "bytes=$range")
            )

            suspend fun assertPart(range: String, start: Int, end: Int) {
                val response = fetch(range)
                assertEquals(HttpStatus.PartialContent, response.status, range)
                assertEquals("bytes $start-$end/$size", response.headers[HttpHeader.ContentRange]?.root, range)
                assertEquals(text.substring(start..end), response.body?.text(), range)
            }

            assertPart("0-100", 0, 100)
            assertPart("50-100", 50, 100)
            assertPart("900-", 900, size - 1)
            assertPart("-10", size - 10, size - 1)

            // Players ask for a first chunk without knowing the size: a range past the end is cut to fit (RFC 9110 14.1.2).
            assertPart("0-1048575", 0, size - 1)
            assertPart("100-$size", 100, size - 1)
            assertPart("-1048576", 0, size - 1)

            assertEquals(HttpStatus.RequestedRangeNotSatisfiable, fetch("$size-").status)
            assertEquals(text, fetch("0-10, 30-50, 70-90, -10").body?.text())
            assertEquals(text, fetch("0-10, $size-").body?.text(), "416 is only for when no range fits")
        }
    }
}
