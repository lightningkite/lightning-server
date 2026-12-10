package com.lightningkite.lightningserver.typed.apiclient

import com.lightningkite.lightningserver.auth.noAuth
import com.lightningkite.lightningserver.definition.GeneralServerSettings
import com.lightningkite.lightningserver.definition.Runtime
import com.lightningkite.lightningserver.definition.builder.ServerBuilder
import com.lightningkite.lightningserver.definition.generalSettings
import com.lightningkite.lightningserver.http.post
import com.lightningkite.lightningserver.runtime.ServerRuntime
import com.lightningkite.lightningserver.runtime.test.TestRunner
import com.lightningkite.lightningserver.runtime.test.execute
import com.lightningkite.lightningserver.runtime.test.test
import com.lightningkite.lightningserver.runtime.test.testBlocking
import com.lightningkite.lightningserver.serialization.registerBasicMediaTypeCoders
import com.lightningkite.lightningserver.settings.set
import com.lightningkite.lightningserver.typed.ApiDocs
import com.lightningkite.lightningserver.typed.ApiHttpHandler
import com.lightningkite.lightningserver.typed.ModelRestEndpoints
import com.lightningkite.lightningserver.typed.denormalize.*
import com.lightningkite.lightningserver.typed.modelInfo
import com.lightningkite.lightningserver.typed.sdk.SDK
import com.lightningkite.lightningserver.typed.sdk.SDK.processToModules
import com.lightningkite.lightningserver.typed.sdk.SDK.sdk
import com.lightningkite.lightningserver.typed.sdk.module
import com.lightningkite.services.data.MediaType
import com.lightningkite.services.database.Database
import com.lightningkite.services.database.HasId
import com.lightningkite.services.database.ModelPermissions
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class CityEndpoints(info: ModelInfoWithDeno<HasId<*>?, DenoCity, Uuid>) : ServerBuilder() {
    val rest = path include ModelRestEndpoints(info)
    val deno = path.path("deno") include DenormalizationRefreshEndpoints(info)
    val rename = path.path("rename").post bind ApiHttpHandler(
        summary = "Rename",
        auth = noAuth,
        implementation = { _: String -> },
    )
    val tag = path.path("tag").post bind ApiHttpHandler(
        summary = "Tag",
        auth = noAuth,
        implementation = { _: List<String> -> },
    )
    val renameAgain = path.path("rename-again").post bind ApiHttpHandler(
        summary = "Rename",
        functionName = "renameAgain",
        auth = noAuth,
        implementation = { _: String -> },
    )
}

class AreaEndpoints : ServerBuilder() {
    val ping = path.path("ping").post bind ApiHttpHandler(
        summary = "Ping",
        auth = noAuth,
        implementation = { _: Unit -> },
    )
}

object ApiClientExportServer : ServerBuilder() {
    init { registerBasicMediaTypeCoders() }

    val database = setting("database", Database.Settings())

    val countryInfo = database.modelInfo<HasId<*>?, DenoCountry, Uuid>(
        auth = noAuth,
        tableName = "DenoCountry",
        permissions = { ModelPermissions.allowAll() },
    )
    val cityInfo = database.modelInfoWithDeno<HasId<*>?, DenoCity, Uuid>(
        auth = noAuth,
        tableName = "DenoCity",
        permissions = { ModelPermissions.allowAll() },
    ) { city ->
        city.country.denormalizes(countryInfo) { country ->
            city.countryName watch country.name
            city.countryNameWhenAssigned snapshot country.name
        }
    }
    val cities = path.path("cities") module CityEndpoints(cityInfo)
    // Claude: declared after cities, so the exports must sort it ahead of them.
    val areas = path.path("areas") module AreaEndpoints()

    // Claude: stand-ins for the session endpoints, which live in the sessions module.
    val emailStart = path.path("email").path("start").post bind ApiHttpHandler(summary = "Begin Email Proof", auth = noAuth, implementation = { _: String -> "key" })
    val emailProve = path.path("email").path("prove").post bind ApiHttpHandler(summary = "Prove Email", auth = noAuth, implementation = { _: String -> "proof" })
    val smsStart = path.path("sms").path("start").post bind ApiHttpHandler(summary = "Begin SMS Proof", auth = noAuth, implementation = { _: String -> "key" })
    val smsProve = path.path("sms").path("prove").post bind ApiHttpHandler(summary = "Prove SMS", auth = noAuth, implementation = { _: String -> "proof" })
    val login = path.path("login").post bind ApiHttpHandler(summary = "Login With Proofs", auth = noAuth, implementation = { _: List<String> -> "session" })
    val token = path.path("token").post bind ApiHttpHandler(summary = "Get Token", auth = noAuth, implementation = { _: String -> "token" })

    val apiClients = ApiClientConfig(
        environments = Runtime {
            listOf(ApiClientEnvironment.Dev("https://dev.example.com").copy(roles = listOf(ApiClientRole.User, ApiClientRole("Two Factor", 20))))
        },
        login = ApiClientLogin(
            login = login,
            token = token,
            proofs = listOf(
                ApiClientProof("email", "email", 10, emailStart, emailProve),
                ApiClientProof("sms", "phone", 10, smsStart, smsProve),
            ),
        ),
    )
    val docs = path.path("docs") include ApiDocs("com.test.sdk", apiClients)
}

class ApiClientExportTest {
    private fun serverTest(action: suspend context(TestRunner<ApiClientExportServer>) ApiClientExportServer.() -> Unit) =
        ApiClientExportServer.testBlocking(settings = {
            generalSettings set GeneralServerSettings()
            database set Database.Settings()
        }, action = action)

    private fun export(build: context(ServerRuntime) () -> JsonObject): JsonObject {
        var export = JsonObject(emptyMap())
        serverTest { export = execute { build() } }
        return export
    }

    private fun JsonObject.string(key: String) = this[key]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.items() = this["items"]!!.jsonArray.map { it.jsonObject }
    private fun JsonObject.child(name: String) = items().single { it.string("name") == name }
    private fun JsonObject.request() = this["request"]!!.jsonObject

    @Test
    fun `every model REST and denormalization endpoint is in the subfolder table`() {
        var summaries = listOf<String>()
        serverTest {
            summaries = execute {
                contextOf<ServerRuntime>().server.sdk().processToModules().children.single { it.info.interfaceName == "CityApi" }
                    .functions.filterIsInstance<SDK.Function.Endpoint>().map { it.handler.summary }
            }
        }
        assertTrue("Detail" in summaries && "Refresh Denormalizations" in summaries)
        val known = ENDPOINT_SUBFOLDERS.map { it.first }
        val unknown = summaries.filter { it !in known && it !in listOf("Rename", "Tag") }
        assertEquals(listOf(), unknown, "Add these to ENDPOINT_SUBFOLDERS so they land in the right subfolder")
    }

    @Test
    fun `restfox sorts model endpoints into subfolders and points every token template at a request`() {
        val items = export { restfoxExport(ApiClientExportServer.apiClients) }["collection"]!!.jsonArray.map { it.jsonObject }
        fun namesIn(folderId: String?) = items.filter { it.string("parentId") == folderId }.map { it.string("name") }
        fun folder(parentId: String?, name: String) =
            items.single { it.string("_type") == "request_group" && it.string("parentId") == parentId && it.string("name") == name }.string("_id")

        val ids = items.map { it.string("_id") }
        assertEquals(ids.size, ids.toSet().size)
        val references = Regex("request='([^']+)'").findAll(items.toString()).map { it.groupValues[1] }.toList()
        assertTrue(references.isNotEmpty())
        for (reference in references) assertTrue(reference in ids, reference)

        val city = folder(null, "City")
        val names = namesIn(city)
        assertTrue(names.indexOf("Detail") < names.indexOf("Rename"))
        assertEquals(listOf("Extra", "Modify", "Denormalization", "Destructive"), names.filter { it in listOf("Extra", "Modify", "Denormalization", "Destructive") })
        assertEquals("Insert", namesIn(folder(city, "Modify")).first())
        assertEquals(listOf("Delete", "Bulk Delete"), namesIn(folder(city, "Destructive")))
        assertEquals(2, namesIn(folder(city, "Denormalization")).size)
        assertTrue(items.any { it.string("url") == "{{ baseUrl }}/cities/{{ id }}" })
    }

    @Test
    fun `restfox logs each role in with just enough proofs to reach its strength`() {
        val export = export { restfoxExport(ApiClientExportServer.apiClients) }
        val items = export["collection"]!!.jsonArray.map { it.jsonObject }
        fun requestsIn(folder: String) = items.single { it.string("name") == folder }.string("_id")
            .let { id -> items.filter { it.string("parentId") == id }.map { it.string("name") } }

        assertEquals(listOf("Send Email Pin", "Submit Email Pin", "Log In (Email)", "Token"), requestsIn("Dev User"))
        assertEquals(
            listOf("Send Email Pin", "Submit Email Pin", "Send SMS Pin", "Submit SMS Pin", "Log In (Email + SMS)", "Token"),
            requestsIn("Dev Two Factor"),
        )
        for (environment in export["environments"]!!.jsonArray.map { it.jsonObject }) {
            val variables = environment["environment"]!!.jsonObject
            assertTrue("request='" in variables.string("session")!!)
            assertTrue("request='" in variables.string("token")!!)
        }
    }

    @Test
    fun `without a login, restfox leaves a token to paste and has no login folder`() {
        val export = export { restfoxExport(ApiClientConfig()) }
        val environments = export["environments"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("Server User", "Server Admin"), environments.map { it.string("name") })
        assertEquals("", environments.first()["environment"]!!.jsonObject.string("token"))
        assertTrue(export["collection"]!!.jsonArray.none { it.jsonObject.string("name") == "Log In" })
    }

    @Test
    fun `bruno numbers items, keeps names unique per folder and fills in path variables per folder`() {
        val export = export { brunoExport(ApiClientExportServer.apiClients) }
        assertEquals("1", export.string("version"))
        assertTrue("{{ " !in export.toString())

        val city = export.child("City")
        assertEquals((1..city.items().size).toList(), city.items().map { it.string("seq")!!.toInt() })
        val names = city.items().map { it.string("name") }
        assertTrue("Rename" in names && "Rename (2)" in names)
        val folderVariables = city["root"]!!.jsonObject["request"]!!.jsonObject["vars"]!!.jsonObject["req"]!!.jsonArray
        assertTrue(folderVariables.any { it.jsonObject.string("name") == "id" })
        for (request in city.items().filter { it.string("type") == "http" }) {
            assertTrue(request.request().string("url")!!.startsWith("{{baseUrl}}/cities"))
        }
    }

    @Test
    fun `both exports put Log In first and the module folders in alphabetical order`() {
        val bruno = export { brunoExport(ApiClientExportServer.apiClients) }
        val brunoFolders = bruno.items().filter { it.string("type") == "folder" }.map { it.string("name") }
        assertEquals(listOf("Log In", "Area", "City"), brunoFolders)

        val restfox = export { restfoxExport(ApiClientExportServer.apiClients) }["collection"]!!.jsonArray.map { it.jsonObject }
        val restfoxFolders = restfox
            .filter { it.string("_type") == "request_group" && it.string("parentId") == null }
            .sortedBy { it.string("sortOrder")!!.toInt() }
            .map { it.string("name") }
        assertEquals(listOf("Log In", "Area", "City"), restfoxFolders)
    }

    @Test
    fun `bruno logs each role in and keeps the session and token in the environment`() {
        val export = export { brunoExport(ApiClientExportServer.apiClients) }
        val logIn = export.child("Log In")
        assertEquals(listOf("Send Email Pin", "Submit Email Pin", "Log In (Email)", "Token"), logIn.child("User").items().map { it.string("name") })
        assertEquals(
            listOf("Send Email Pin", "Submit Email Pin", "Send SMS Pin", "Submit SMS Pin", "Log In (Email + SMS)", "Token"),
            logIn.child("Two Factor").items().map { it.string("name") },
        )
        val token = logIn.child("Two Factor").child("Token").request()
        assertTrue("bru.setEnvVar(\"token\", res.body);" in token["script"]!!.jsonObject.string("res")!!)

        val twoFactor = export["environments"]!!.jsonArray.map { it.jsonObject }.single { it.string("name") == "Dev Two Factor" }
        assertEquals(
            listOf("baseUrl", "email", "phone", "session", "token", "tokenFetchedAt"),
            twoFactor["variables"]!!.jsonArray.map { it.jsonObject.string("name") },
        )
    }

    @Test
    fun `bruno refreshes the token before bearer requests from a collection script`() {
        val script = export { brunoExport(ApiClientExportServer.apiClients) }["root"]!!.jsonObject["request"]!!
            .jsonObject["script"]!!.jsonObject.string("req")!!
        assertTrue("req.getAuthMode() === \"bearer\"" in script)
        assertTrue("bru.getEnvVar(\"baseUrl\") + \"/token\"" in script)
        assertTrue("req.setHeader(\"Authorization\"" in script)

        val withoutLogin = export { brunoExport(ApiClientConfig()) }
        assertTrue("root" !in withoutLogin)
    }

    @Test
    fun `requests without examples get an empty body of their input's shape`() {
        val city = export { brunoExport(ApiClientExportServer.apiClients) }.child("City")
        fun bodyOf(name: String) = city.child(name).request()["body"]!!.jsonObject.string("json")
        assertEquals("\"\"", bodyOf("Rename"))
        assertEquals("[]", bodyOf("Tag"))
    }

    @Test
    fun `docs serve both exports as downloads and link them`() = serverTest {
        for (handler in listOf(docs.restfox, docs.bruno)) {
            val response = handler.test()
            assertEquals(MediaType.Application.Json, response.body?.mediaType)
            assertEquals("attachment", response.headers["Content-Disposition"]?.root)
            Json.parseToJsonElement(response.body!!.text()).jsonObject
        }
        val index = docs.index.test().body!!.text()
        assertTrue("restfox.json" in index && "bruno.json" in index)
    }
}
