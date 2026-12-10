package com.lightningkite.lightningserver.typed.apiclient

import com.lightningkite.lightningserver.definition.Runtime
import com.lightningkite.lightningserver.definition.generalSettings
import com.lightningkite.lightningserver.http.HttpHandler
import com.lightningkite.lightningserver.pathing.PathSpec0
import com.lightningkite.lightningserver.typed.apiclient.EndpointSubfolder.Denormalization
import com.lightningkite.lightningserver.typed.apiclient.EndpointSubfolder.Destructive
import com.lightningkite.lightningserver.typed.apiclient.EndpointSubfolder.Extra
import com.lightningkite.lightningserver.typed.apiclient.EndpointSubfolder.Modify
import com.lightningkite.lightningserver.typed.sdk.SDK
import com.lightningkite.lightningserver.typed.sdk.isUnit
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.Json

/**
 * A server for API client exports, such as [RestfoxFormat] and [BrunoFormat], to make environments for,
 * one for each of [roles].
 *
 * @param color the environment's color in the client, as a CSS hex color.
 */
public data class ApiClientEnvironment(
    val name: String,
    val baseUrl: String,
    val color: String,
    val roles: List<ApiClientRole> = listOf(ApiClientRole.User, ApiClientRole.Admin),
) {
    init {
        require(Regex("#[0-9a-fA-F]{6}").matches(color)) { "color must be a CSS hex color like #0010ff, not $color" }
    }
    public companion object {
        public fun Local(baseUrl: String): ApiClientEnvironment = ApiClientEnvironment("Local", baseUrl, "#0010ff")
        public fun Dev(baseUrl: String): ApiClientEnvironment = ApiClientEnvironment("Dev", baseUrl, "#00c853")
        public fun Staging(baseUrl: String): ApiClientEnvironment = ApiClientEnvironment("Staging", baseUrl, "#ffab00")
        public fun Prod(baseUrl: String): ApiClientEnvironment = ApiClientEnvironment("Prod", baseUrl, "#d50000")
    }
}

/**
 * What API client exports, such as [RestfoxFormat] and [BrunoFormat], make environments for and how they log in.
 *
 * @param environments read on each export, so they can depend on settings. By default, one environment at this
 *   server's public URL.
 * @param login how the environments log in, or `null` to paste a token into each.
 */
public class ApiClientConfig(
    public val environments: Runtime<List<ApiClientEnvironment>> = Runtime {
        listOf(ApiClientEnvironment("Server", generalSettings().publicUrl, "#0010ff"))
    },
    public val login: ApiClientLogin? = null,
)

/** A kind of user to log in as, which proves ownership until it reaches [authStrengthRequired]. */
public data class ApiClientRole(
    val name: String,
    val authStrengthRequired: Int = 5,
) {
    public companion object {
        public val User: ApiClientRole = ApiClientRole("User")
        public val Admin: ApiClientRole = ApiClientRole("Admin", 20)
    }
}

/**
 * The endpoints an API client export logs in with: it proves enough of [proofs], logs in with the proofs
 * to get a session, and trades the session for a token.
 *
 * @param login takes a JSON list of proofs and returns an object with a `refreshToken`.
 * @param token takes a session as a JSON string and returns a token as a JSON string.
 */
public class ApiClientLogin(
    public val login: HttpHandler<PathSpec0>,
    public val token: HttpHandler<PathSpec0>,
    public val proofs: List<ApiClientProof>,
)

/**
 * A pin-based proof of the property [property], such as an email address.
 *
 * @param start takes the property's value as a JSON string and returns a key.
 * @param prove takes `{"key": ..., "password": ...}` and returns a proof.
 */
public class ApiClientProof(
    public val name: String,
    public val property: String,
    public val strength: Int,
    public val start: HttpHandler<PathSpec0>,
    public val prove: HttpHandler<PathSpec0>,
)

/** Returns the first of this login's proofs that together reach [role]'s required strength. */
internal fun ApiClientLogin.proofsFor(role: ApiClientRole): List<ApiClientProof> {
    val chosen = ArrayList<ApiClientProof>()
    for (proof in proofs) {
        if (chosen.sumOf { it.strength } < role.authStrengthRequired) chosen += proof
    }
    return chosen
}

// Short names are acronyms, so "sms" reads as "SMS" and "email" as "Email".
internal fun ApiClientProof.label(): String =
    if (name.length <= 3) name.uppercase() else name.replaceFirstChar { it.uppercase() }

/** Returns the name of this module's folder, such as "User" for `UserApi`. */
internal fun SDK.Module.folderName(): String = info.interfaceName.removeSuffix("Api")

/**
 * Returns this module's endpoints grouped by subfolder, in the order clients show them.
 *
 * The `null` subfolder, the module's own folder, comes first with the common model reads; then Extra, Modify,
 * Denormalization and Destructive, each only if it has endpoints. Every request that changes data sits in
 * Modify or Destructive.
 */
internal fun SDK.Module.endpointsBySubfolder(): List<Pair<EndpointSubfolder?, List<SDK.Function.Endpoint>>> {
    // SortedBy is stable, so custom endpoints keep their declared order after the model endpoints.
    val bySubfolder = functions
        .filterIsInstance<SDK.Function.Endpoint>()
        .sortedBy { function ->
            ENDPOINT_SUBFOLDERS.indexOfFirst { it.first == function.handler.summary }.takeIf { it >= 0 }
                ?: Int.MAX_VALUE
        }
        .groupBy { function ->
            val summary = function.handler.summary
            if (function.endpoint.method.toString() == "DELETE" || "delete" in summary.lowercase()) Destructive
            else ENDPOINT_SUBFOLDERS.firstOrNull { it.first == summary }?.second
        }
    return (listOf(null) + EndpointSubfolder.entries)
        .mapNotNull { subfolder -> bySubfolder[subfolder]?.let { subfolder to it } }
}

/** A folder within a module's folder that clients put some of its endpoints in, listed in the order they show. */
internal enum class EndpointSubfolder { Extra, Modify, Denormalization, Destructive }

/**
 * Returns the JSON body to send to this endpoint, or `null` if it takes none.
 *
 * The body is the endpoint's first example if it has one, or else an empty value of the input's shape,
 * such as `""` for a string or `[]` for a list.
 */
internal fun SDK.Function.Endpoint.exampleBody(json: Json): String? {
    if (handler.inputType.isUnit() || endpoint.method.toString() == "GET") return null
    val example = handler.examples.firstOrNull()?.input
    if (example != null) {
        @Suppress("UNCHECKED_CAST")
        return json.encodeToString(handler.inputType as KSerializer<Any?>, example)
    }
    val descriptor = handler.inputType.descriptor
    return when (descriptor.kind) {
        PrimitiveKind.STRING, PrimitiveKind.CHAR -> "\"\""
        PrimitiveKind.BOOLEAN -> "false"
        is PrimitiveKind -> "0"
        SerialKind.ENUM -> "\"${descriptor.getElementName(0)}\""
        StructureKind.LIST -> "[]"
        else -> "{}"
    }
}

/** Returns the names of this endpoint's query parameters: the fields of a GET endpoint's input. */
internal fun SDK.Function.Endpoint.queryParameterNames(): List<String> {
    val input = handler.inputType.descriptor
    return if (endpoint.method.toString() == "GET" && input.kind == StructureKind.CLASS) input.elementNames.toList()
    else emptyList()
}

/**
 * The summaries of the model REST and denormalization endpoints, in the order they appear, each with its subfolder.
 *
 * A `null` subfolder keeps the endpoint in its module's folder. Redundant writes stay in Modify.
 */
internal val ENDPOINT_SUBFOLDERS: List<Pair<String, EndpointSubfolder?>> = listOf(
    "Detail" to null,
    "List" to null,
    "Query" to null,
    "Count" to null,
    "Group Count" to null,
    "Aggregate" to null,
    "Group Aggregate" to null,
    "QueryPartial" to Extra,
    "Text Query" to Extra,
    "Group Count 2" to Extra,
    "Group Aggregate 2" to Extra,
    "Default" to Extra,
    "Permissions" to Extra,
    "Insert" to Modify,
    "Insert Bulk" to Modify,
    "Upsert" to Modify,
    "Modify" to Modify,
    "Bulk Modify" to Modify,
    "Replace" to Modify,
    "Bulk Replace" to Modify,
    "Simplified Modify" to Modify,
    "Modify with Diff" to Modify,
    "Delete" to Destructive,
    "Bulk Delete" to Destructive,
    "Refresh Denormalizations" to Denormalization,
    "Refresh All Denormalizations" to Denormalization,
)
