package com.lightningkite.lightningserver.typed.apiclient

import com.lightningkite.lightningserver.auth.AuthRequirement
import com.lightningkite.lightningserver.definition.generalSettings
import com.lightningkite.lightningserver.pathing.PathSpec
import com.lightningkite.lightningserver.runtime.Engine
import com.lightningkite.lightningserver.runtime.location
import com.lightningkite.lightningserver.typed.sdk.Archive
import com.lightningkite.lightningserver.typed.sdk.SDK
import com.lightningkite.lightningserver.typed.sdk.SDK.processToModules
import com.lightningkite.lightningserver.typed.sdk.SDK.sdk
import com.lightningkite.services.data.ExperimentalLightningServer
import kotlinx.io.writeString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Writes `bruno.json`, a Bruno collection for "Import Collection", with a request for every typed endpoint of
 * this server and an environment for each role of each of [ApiClientConfig.environments].
 *
 * With a [ApiClientConfig.login], a "Log In" folder has a folder per role that proves the role's
 * [ApiClientLogin.proofs], sending each a pin and submitting it, then logs in. Running its requests in order sets
 * the selected environment's `session`; after that, a collection script fetches a new `token` before any request
 * once the last one is over a minute old.
 * Without proofs, `session` is left empty to paste a session into; without a login, `token` is.
 */
@OptIn(ExperimentalLightningServer::class)
public class BrunoFormat(public val apiClients: ApiClientConfig) : SDK.Format {
    context(server: Engine)
    override fun write(archive: Archive) {
        val text = server.externalSerialization.json.encodeToString(brunoExport(apiClients))
        archive.entry("bruno.json") { it.writeString(text) }
    }
}

/** Returns the collection [BrunoFormat] writes. */
context(server: Engine)
internal fun brunoExport(apiClients: ApiClientConfig): JsonObject {
    val environments = apiClients.environments()
    val login = apiClients.login
    val json = Json(server.externalSerialization.json) { prettyPrint = true }

    fun request(
        name: String,
        method: String,
        url: String,
        body: String?,
        bearer: Boolean,
        afterResponse: String = "",
        docs: String = "",
        queryParameters: List<String> = emptyList(),
    ) = buildJsonObject {
        put("type", "http")
        put("name", name)
        putJsonObject("request") {
            put("url", "{{baseUrl}}/$url")
            put("method", method)
            putJsonArray("headers") {}
            putJsonArray("params") {
                for (parameter in queryParameters) addJsonObject {
                    put("name", parameter)
                    put("value", "")
                    put("enabled", false)
                    put("type", "query")
                }
            }
            putJsonObject("body") {
                if (body == null) put("mode", "none")
                else {
                    put("mode", "json")
                    put("json", body)
                }
            }
            putJsonObject("auth") {
                if (bearer) {
                    put("mode", "bearer")
                    putJsonObject("bearer") { put("token", "{{token}}") }
                } else put("mode", "none")
            }
            putJsonObject("script") {
                put("req", "")
                put("res", afterResponse)
            }
            putJsonObject("vars") {
                putJsonArray("req") {}
                putJsonArray("res") {}
            }
            putJsonArray("assertions") {}
            put("tests", "")
            put("docs", docs)
        }
    }

    // Claude: Bruno orders items by seq, numbered from 1 within each folder.
    fun sequenced(items: List<JsonObject>) =
        JsonArray(items.mapIndexed { index, item -> JsonObject(item + ("seq" to JsonPrimitive(index + 1))) })

    fun folder(name: String, items: List<JsonObject>, variables: List<String> = emptyList()) = buildJsonObject {
        put("type", "folder")
        put("name", name)
        if (variables.isNotEmpty()) putJsonObject("root") {
            putJsonObject("request") {
                putJsonObject("vars") {
                    putJsonArray("req") {
                        for (variable in variables) addJsonObject {
                            put("name", variable)
                            put("value", "")
                            put("enabled", true)
                        }
                    }
                    putJsonArray("res") {}
                }
            }
        }
        put("items", sequenced(items))
    }

    fun moduleItems(module: SDK.Module, path: List<PathSpec.Segment>): List<JsonObject> {
        val items = ArrayList<JsonObject>()
        for ((subfolder, functions) in module.endpointsBySubfolder()) {
            // Claude: Bruno saves each request as a file named after it, so a repeated name in one folder gets a number.
            val uses = HashMap<String, Int>()
            val requests = functions.map { function ->
                val summary = function.handler.summary
                val use = uses.merge(summary.lowercase(), 1, Int::plus)!!
                request(
                    name = if (use == 1) summary else "$summary ($use)",
                    method = function.endpoint.method.toString(),
                    url = (path + function.path.segments).brunoUrl(),
                    body = function.exampleBody(json),
                    bearer = function.handler.auth != AuthRequirement.None,
                    docs = function.handler.description,
                    queryParameters = function.queryParameterNames(),
                )
            }
            if (subfolder == null) items += requests else items += folder(subfolder.name, requests)
        }
        for (child in module.children.sortedBy { it.folderName().lowercase() }) {
            val childPath = path + child.path.segments
            // Claude: path arguments become folder variables, filled in once per folder.
            val pathArguments = child.functions.flatMap { it.path.wildcards }.map { it.name }.distinct()
            items += folder(child.folderName(), moduleItems(child, childPath), pathArguments)
        }
        return items
    }

    val items = ArrayList<JsonObject>()
    if (login != null) {
        val roles = environments.flatMap { it.roles }.distinct()
        items += folder("Log In", roles.map { role ->
            val proofs = login.proofsFor(role)
            val requests = ArrayList<JsonObject>()
            for (proof in proofs) {
                val label = proof.label()
                requests += request(
                    name = "Send $label Pin",
                    method = "POST",
                    url = proof.start.location.path.segments.brunoUrl(),
                    body = "\"{{${proof.property}}}\"",
                    bearer = false,
                    afterResponse = "bru.setVar(\"${proof.name}Key\", res.body);",
                )
                requests += request(
                    name = "Submit $label Pin",
                    method = "POST",
                    url = proof.prove.location.path.segments.brunoUrl(),
                    body = "{\n  \"key\": \"{{${proof.name}Key}}\",\n  \"password\": \"\"\n}",
                    bearer = false,
                    afterResponse = "bru.setVar(\"${proof.name}Proof\", JSON.stringify(res.body));",
                )
            }
            if (proofs.isNotEmpty()) requests += request(
                name = "Log In (${proofs.joinToString(" + ") { it.label() }})",
                method = "POST",
                url = login.login.location.path.segments.brunoUrl(),
                body = proofs.joinToString(",\n  ", "[\n  ", "\n]") { "{{${it.name}Proof}}" },
                bearer = false,
                // Claude: a new session needs a new token, so the next request fetches one.
                afterResponse = "bru.setEnvVar(\"session\", res.body.refreshToken);\nbru.setEnvVar(\"tokenFetchedAt\", \"0\");",
            )
            // Claude: session and token go in the environment, so switching environments never sends another server's token.
            requests += request(
                name = "Token",
                method = "POST",
                url = login.token.location.path.segments.brunoUrl(),
                body = "\"{{session}}\"",
                bearer = false,
                afterResponse = "bru.setEnvVar(\"token\", res.body);\nbru.setEnvVar(\"tokenFetchedAt\", String(Date.now()));",
            )
            folder(role.name, requests)
        })
    }
    items += moduleItems(server.server.sdk().processToModules(), emptyList())

    return buildJsonObject {
        put("version", "1")
        put("name", generalSettings().projectName)
        put("items", sequenced(items))
        if (login != null) putJsonObject("root") {
            putJsonObject("request") {
                putJsonObject("script") {
                    put("req", brunoTokenRefresh(login.token.location.path.segments.brunoUrl()))
                    put("res", "")
                }
            }
        }
        putJsonArray("environments") {
            for ((environment, baseUrl, color, roles) in environments) for (role in roles) addJsonObject {
                put("name", "$environment ${role.name}")
                put("color", color)
                putJsonArray("variables") {
                    val variables = buildList {
                        add("baseUrl" to baseUrl)
                        if (login != null) {
                            for (proof in login.proofsFor(role)) add(proof.property to "")
                            add("session" to "")
                        }
                        add("token" to "")
                        if (login != null) add("tokenFetchedAt" to "0")
                    }
                    for ((name, value) in variables) addJsonObject {
                        put("name", name)
                        put("value", value)
                        put("type", "text")
                        put("enabled", true)
                        put("secret", false)
                    }
                }
            }
        }
    }
}

// Claude: the script sets the header itself because Bruno doesn't document whether {{token}} is filled in before it runs.
/**
 * Returns a collection pre-request script that, like Restfox's token tag, fetches a new token from [tokenUrl]
 * when the last one is over a minute old, then sends it on requests with bearer auth.
 */
private fun brunoTokenRefresh(tokenUrl: String): String = """
    if (req.getAuthMode() === "bearer" && bru.getEnvVar("session")) {
      if (Date.now() - Number(bru.getEnvVar("tokenFetchedAt") || 0) > 60000) {
        const res = await bru.sendRequest({
          method: "POST",
          url: bru.getEnvVar("baseUrl") + "/$tokenUrl",
          headers: { "Content-Type": "application/json" },
          data: JSON.stringify(bru.getEnvVar("session")),
        });
        bru.setEnvVar("token", res.data);
        bru.setEnvVar("tokenFetchedAt", String(Date.now()));
      }
      req.setHeader("Authorization", "Bearer " + bru.getEnvVar("token"));
    }
""".trimIndent()

private fun List<PathSpec.Segment>.brunoUrl(): String = joinToString("/") {
    when (it) {
        is PathSpec.Segment.Constant -> it.value
        is PathSpec.Segment.Wildcard<*> -> "{{${it.name}}}"
    }
}
