package com.lightningkite.lightningserver.typed

import com.lightningkite.lightningserver.auth.noAuth
import com.lightningkite.lightningserver.definition.builder.ServerBuilder
import com.lightningkite.lightningserver.http.HttpStatus
import com.lightningkite.lightningserver.http.post
import com.lightningkite.lightningserver.runtime.test.test
import com.lightningkite.lightningserver.serialization.registerBasicMediaTypeCoders
import com.lightningkite.services.data.MediaType
import com.lightningkite.services.data.TypedData
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.junit.Test
import kotlin.test.assertEquals

/** What a typed endpoint makes of an empty request body, which engines give a `Content-Length: 0` request. */
class EmptyBodyInputTest {

    @Serializable
    data class Filter(val q: String = "", val limit: Int = 10)

    object TestServer : ServerBuilder() {
        init { registerBasicMediaTypeCoders() }

        val search = path.path("search").post bind ApiHttpHandler(
            summary = "Search",
            auth = noAuth,
            implementation = { input: Filter -> "${input.q}|${input.limit}" }
        )
    }

    @Test
    fun emptyFormBodyDecodesToDefaults() = runBlocking {
        TestServer.test({}) {
            // An HTML form posted with nothing filled in.
            val response = TestServer.search.test(body = TypedData.text("", MediaType.Application.FormUrlEncoded))
            assertEquals(HttpStatus.OK, response.status)
            assertEquals("\"|10\"", response.body!!.text())
        }
    }

    @Test
    fun emptyJsonBodyIsMissing() = runBlocking {
        TestServer.test({}) {
            val response = TestServer.search.test(body = TypedData.text("", MediaType.Application.Json))
            assertEquals(HttpStatus.BadRequest, response.status)
        }
    }

    @Test
    fun noBodyIsMissing() = runBlocking {
        TestServer.test({}) {
            val response = TestServer.search.test(body = null)
            assertEquals(HttpStatus.BadRequest, response.status)
        }
    }
}
