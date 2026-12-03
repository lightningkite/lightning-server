package com.lightningkite.lightningserver.typed.apiclient

import com.lightningkite.lightningserver.auth.AuthRequirement
import com.lightningkite.lightningserver.definition.generalSettings
import com.lightningkite.lightningserver.http.HttpHandler
import com.lightningkite.lightningserver.pathing.PathSpec
import com.lightningkite.lightningserver.pathing.PathSpec0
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
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.security.MessageDigest
import java.util.Base64

/**
 * Writes `restfox.json`, a Restfox collection export with a request for every typed endpoint of this server,
 * and an environment for each role of each of [ApiClientConfig.environments].
 *
 * With a [ApiClientConfig.login], each environment gets a folder under "Log In" with one login: it proves the
 * role's [ApiClientLogin.proofs], sending each a pin and submitting it, then logs in. The environment's `session`
 * and `token` follow from those responses, and `token` refreshes itself when it expires.
 * Without proofs, `session` is left empty to paste a session into; without a login, `token` is.
 */
@OptIn(ExperimentalLightningServer::class)
public class RestfoxFormat(public val apiClients: ApiClientConfig) : SDK.Format {
    context(server: Engine)
    override fun write(archive: Archive) {
        val text = server.externalSerialization.json.encodeToString(restfoxExport(apiClients))
        archive.entry("restfox.json") { it.writeString(text) }
    }
}

/** Returns the collection [RestfoxFormat] writes. */
context(server: Engine)
internal fun restfoxExport(apiClients: ApiClientConfig): JsonObject {
    val environments = apiClients.environments()
    val login = apiClients.login
    val json = Json(server.externalSerialization.json) { prettyPrint = true }
    val items = ArrayList<JsonObject>()

    fun addFolder(id: String, name: String, parentId: String?, variables: List<String> = emptyList()) {
        items += buildJsonObject {
            put("_id", id)
            put("_type", "request_group")
            put("name", name)
            put("parentId", parentId)
            put("workspaceId", WORKSPACE_ID)
            put("sortOrder", items.size)
            put("collapsed", true)
            putJsonObject("environment") { variables.forEach { put(it, "") } }
        }
    }

    fun addRequest(function: SDK.Function.Endpoint, path: List<PathSpec.Segment>, folderId: String?) {
        val handler = function.handler
        val method = function.endpoint.method.toString()
        val url = (path + function.path.segments).restfoxUrl()
        val body = function.exampleBody(json)
        items += buildJsonObject {
            put("_id", restfoxId("request $method $url"))
            put("_type", "request")
            put("name", handler.summary)
            put("description", handler.description)
            put("url", "{{ baseUrl }}/$url")
            put("method", method)
            if (body != null) putJsonObject("body") {
                put("mimeType", "application/json")
                put("text", body)
            } else putJsonObject("body") { put("mimeType", "No Body") }
            putJsonArray("headers") {
                if (body != null) addJsonObject {
                    put("name", "Content-Type")
                    put("value", "application/json")
                }
            }
            putJsonArray("parameters") {
                for (name in function.queryParameterNames()) addJsonObject {
                    put("name", name)
                    put("value", "")
                    put("disabled", true)
                }
            }
            put("authentication", if (handler.auth == AuthRequirement.None) restfoxNoAuth else restfoxBearerAuth)
            put("parentId", folderId)
            put("workspaceId", WORKSPACE_ID)
            put("sortOrder", items.size)
        }
    }

    fun addModule(module: SDK.Module, path: List<PathSpec.Segment>, folderId: String?) {
        for ((subfolder, functions) in module.endpointsBySubfolder()) {
            val subfolderId = if (subfolder == null) folderId else {
                restfoxId("folder ${subfolder.name.lowercase()} ${path.joinToString("/")}")
                    .also { addFolder(it, subfolder.name, folderId) }
            }
            for (function in functions) addRequest(function, path, subfolderId)
        }
        for (child in module.children.sortedBy { it.folderName().lowercase() }) {
            val childPath = path + child.path.segments
            val childFolderId = restfoxId("folder ${childPath.joinToString("/")}")
            // Path arguments become folder variables, filled in once per folder.
            val pathArguments = child.functions.flatMap { it.path.wildcards }.map { it.name }.distinct()
            addFolder(childFolderId, child.folderName(), folderId, pathArguments)
            addModule(child, childPath, childFolderId)
        }
    }

    fun addPost(id: String, name: String, handler: HttpHandler<PathSpec0>, body: String, folderId: String) {
        items += buildJsonObject {
            put("_id", id)
            put("_type", "request")
            put("name", name)
            put("url", "{{ baseUrl }}/${handler.location.path.segments.restfoxUrl()}")
            put("method", "POST")
            putJsonObject("body") {
                put("mimeType", "application/json")
                put("text", body)
            }
            putJsonArray("headers") {
                addJsonObject {
                    put("name", "Content-Type")
                    put("value", "application/json")
                }
            }
            putJsonArray("parameters") {}
            put("authentication", restfoxNoAuth)
            put("parentId", folderId)
            put("workspaceId", WORKSPACE_ID)
            put("sortOrder", items.size)
        }
    }

    val authFolderId = restfoxId("folder auth-tokens")
    if (login != null) addFolder(authFolderId, "Log In", null)
    addModule(server.server.sdk().processToModules(), emptyList(), null)
    val restfoxEnvironments = buildJsonArray {
        for ((environment, baseUrl, color, roles) in environments) for (role in roles) {
            val name = "$environment ${role.name}"
            addJsonObject {
                put("name", name)
                put("color", color)
                putJsonObject("environment") {
                    put("baseUrl", baseUrl)
                    if (login == null) {
                        put("token", "")
                        return@putJsonObject
                    }
                    // Restfox caches a response per request, so every environment needs its own login chain.
                    val folderId = restfoxId("folder session $name")
                    addFolder(folderId, name, authFolderId)
                    val proofs = login.proofsFor(role)
                    val proveIds = proofs.map { proof ->
                        val label = proof.label()
                        val startId = restfoxId("start ${proof.name} $name")
                        val proveId = restfoxId("prove ${proof.name} $name")
                        put(proof.property, "")
                        addPost(startId, "Send $label Pin", proof.start, "\"{{ ${proof.property} }}\"", folderId)
                        val key = responseBody(startId, "$", behavior = "never")
                        addPost(
                            proveId,
                            "Submit $label Pin",
                            proof.prove,
                            "{\n    \"key\": \"$key\",\n    \"password\": \"\"\n}",
                            folderId
                        )
                        proveId
                    }
                    if (proveIds.isEmpty()) put("session", "")
                    else {
                        val loginId = restfoxId("login $name")
                        val body = proveIds.joinToString(",\n    ", "[\n    ", "\n]") {
                            "{% response(attribute='raw', behavior='never', request='$it') %}"
                        }
                        val loginName = "Log In (${proofs.joinToString(" + ") { it.label() }})"
                        addPost(loginId, loginName, login.login, body, folderId)
                        put("session", responseBody(loginId, "$.refreshToken", behavior = "never"))
                    }
                    val tokenId = restfoxId("token $name")
                    addPost(tokenId, "Token", login.token, "\"{{ session }}\"", folderId)
                    put("token", responseBody(tokenId, "$", behavior = "when-expired"))
                }
            }
        }
    }

    return buildJsonObject {
        put("exportedFrom", "Restfox-1.0.0")
        put("collection", JsonArray(items))
        put("environments", restfoxEnvironments)
        putJsonArray("plugins") {}
    }
}

private const val WORKSPACE_ID = "generated"

private val restfoxNoAuth = buildJsonObject { put("type", "No Auth") }
private val restfoxBearerAuth = buildJsonObject {
    put("type", "bearer")
    put("token", "{{ token }}")
    put("prefix", "Bearer")
}

private fun List<PathSpec.Segment>.restfoxUrl(): String = joinToString("/") {
    when (it) {
        is PathSpec.Segment.Constant -> it.value
        is PathSpec.Segment.Wildcard<*> -> "{{ ${it.name} }}"
    }
}

/** Returns a Restfox tag that reads [jsonPath] from the last response of the request with [requestId]. */
private fun responseBody(requestId: String, jsonPath: String, behavior: String): String {
    // Restfox wants the JSONPath as unpadded base64, e.g. "$" is 'b64::JA'.
    val path = Base64.getEncoder().withoutPadding().encodeToString(jsonPath.toByteArray())
    return "{% response(attribute='body', behavior='$behavior', maxAge=60, request='$requestId', path='b64::$path') %}"
}

/**
 * Returns an ID derived from [key] and the project name, so the same item keeps its ID between exports
 * while other projects' exports don't share it.
 */
context(server: Engine)
private fun restfoxId(key: String): String =
    MessageDigest.getInstance("SHA-256").digest("${generalSettings().projectName} $key".toByteArray())
        .joinToString("") { "%02x".format(it) }.take(21)
