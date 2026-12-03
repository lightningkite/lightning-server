package com.lightningkite.lightningserver.typed

import com.lightningkite.services.database.optics.*
import com.lightningkite.lightningserver.auth.options
import com.lightningkite.lightningserver.definition.*
import com.lightningkite.lightningserver.definition.builder.ServerBuilder
import com.lightningkite.lightningserver.html
import com.lightningkite.lightningserver.http.*
import com.lightningkite.lightningserver.pathing.PathSpec
import com.lightningkite.lightningserver.pathing.PathSpec0
import com.lightningkite.lightningserver.runtime.ServerRuntime
import com.lightningkite.lightningserver.runtime.serverRuntime
import com.lightningkite.lightningserver.typed.apiclient.ApiClientConfig
import com.lightningkite.lightningserver.typed.apiclient.BrunoFormat
import com.lightningkite.lightningserver.typed.apiclient.RestfoxFormat
import com.lightningkite.lightningserver.typed.sdk.*
import com.lightningkite.services.data.*
import com.lightningkite.services.database.*
import kotlinx.html.*
import kotlinx.io.asOutputStream
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.*
import java.util.zip.ZipOutputStream

/**
 * Docs for a server's typed API, with client SDKs and API client exports to download.
 *
 * @param apiClients the environments and login of the [restfox] and [bruno] exports.
 */
@OptIn(ExperimentalLightningServer::class)
public class ApiDocs(
    private val packageName: String,
    private val apiClients: ApiClientConfig = ApiClientConfig(),
) : ServerBuilder() {
//    TODO: Dart SDK
//    public val dart: Locationed<HttpEndpoint<PathSpec0>, HttpHandler<PathSpec0>> =
//        path.path("sdk.dart").get bind HttpHandler {
//            HttpResponse(
//                TypedData.text(
//                    text = buildString { /*Documentable.dartSdk("sdk.dart", this)*/ },
//                    mediaType = MediaType.Text.Plain
//                )
//            )
//        }

    public val typescript: HttpHandler<PathSpec0> =
        path.path("sdk.ts").get bind HttpHandler { request ->
            HttpResponse(
                TypedData.sink(
                    mediaType = MediaType.Text.Plain,
                    emit = { sink ->
                        Archive.singleStream(sink).use {
                            TypescriptFetcherSdk(
                                fileStructure = TypescriptFetcherSdk.Structure.SingleFile("sdk.kt"),
                                includeDocComments = request.queryParameters["comments"] != "false",
                                erasableTypes = request.queryParameters["erasable"] == "true",
                            ).write(it)
                        }
                    },
                )
            )
        }

    public val typescriptZip: HttpHandler<PathSpec0> =
        path.path("sdk.ts.zip").get bind HttpHandler { request ->
            HttpResponse(
                TypedData.sink(
                    mediaType = MediaType.Application.Zip,
                    emit = { sink ->
                        Archive.zip(
                            ZipOutputStream(sink.asOutputStream())
                        ).use { zip ->
                            TypescriptFetcherSdk(
                                includeDocComments = request.queryParameters["comments"] != "false",
                                erasableTypes = request.queryParameters["erasable"] == "true"
                            ).write(zip.sub("sdk"))
                        }
                    },
                )
            )
        }

    public val kotlin: HttpHandler<PathSpec0> =
        path.path("sdk.kt").get bind HttpHandler {
            HttpResponse(
                TypedData.sink(
                    mediaType = MediaType.Text.Plain,
                    emit = { sink ->
                        Archive.singleStream(sink).use {
                            FetcherSdk(
                                packageName,
                                fileStructure = FetcherSdk.Structure.SingleFile("sdk.kt")
                            ).write(it)
                        }
                    },
                )
            )
        }

    public val kotlinZip: HttpHandler<PathSpec0> =
        path.path("sdk.kt.zip").get bind HttpHandler {
            HttpResponse(
                TypedData.sink(
                    mediaType = MediaType.Application.Zip,
                    emit = { sink ->
                        Archive.zip(
                            ZipOutputStream(sink.asOutputStream())
                        ).use { zip ->
                            FetcherSdk(packageName).write(zip.sub("sdk"))
                        }
                    },
                )
            )
        }

    private val oldPath = path.path("sdk.zip").get bind kotlinZip

    /** Serves [RestfoxFormat] as a file to import into Restfox. */
    public val restfox: HttpHandler<PathSpec0> =
        path.path("restfox.json").get bind HttpHandler {
            HttpResponse(
                body = TypedData.sink(
                    mediaType = MediaType.Application.Json,
                    emit = { sink -> Archive.singleStream(sink).use { RestfoxFormat(apiClients).write(it) } },
                ),
                headers = HttpHeaders {
                    add("Content-Disposition", "attachment; filename=\"${generalSettings().projectName}-Restfox.json\"")
                },
            )
        }

    /** Serves [BrunoFormat] as a file to import into Bruno. */
    public val bruno: HttpHandler<PathSpec0> =
        path.path("bruno.json").get bind HttpHandler {
            HttpResponse(
                body = TypedData.sink(
                    mediaType = MediaType.Application.Json,
                    emit = { sink -> Archive.singleStream(sink).use { BrunoFormat(apiClients).write(it) } },
                ),
                headers = HttpHeaders {
                    add("Content-Disposition", "attachment; filename=\"${generalSettings().projectName}-Bruno.json\"")
                },
            )
        }

    public val index: HttpHandler<PathSpec0> = path.slash.get bind HttpHandler { _ ->

        val module = serverRuntime.externalSerialization.serializersModule

        @OptIn(ExperimentalSerializationApi::class)
        fun KSerializer<*>.uncontextualize(): KSerializer<*>? {
            return if (this.descriptor.kind == SerialKind.CONTEXTUAL) {
                module.getContextual(
                    descriptor.capturedKClass ?: return null
                )
            } else this
        }

        fun FlowContent.documentType(serializer: KSerializer<*>, body: FlowContent.() -> Unit) {
            val desc = serializer.descriptor
            val name = desc.serialName.substringBefore('<').substringAfterLast('.').substringBefore('/')
            details {
                summary {
                    id = name
                    +(name)
                }
                desc.annotations.filterIsInstance<Description>().firstOrNull()?.let {
                    div {
                        it.text.trimIndent().split('\n').forEach {
                            p { +it }
                        }
                    }
                }
                body()
            }
        }

        fun FlowContent.type(type: KSerializer<*>) {
            type.nullElement()?.let {
                type(it)
                +"?"
                return
            }
            if (type.descriptor.kind == SerialKind.CONTEXTUAL) {
                type.uncontextualize()?.let { type(it) }
                return
            }
            val baseName = type.descriptor.serialName.substringBefore('<').substringAfterLast('.')
            val arguments: Array<KSerializer<*>> = type.typeParametersSerializersOrNull() ?: arrayOf()
            span {
                a(href = "#$baseName") {
                    +(baseName)
                }
                arguments.takeUnless { it.isEmpty() }?.let {
                    +"<"
                    var first = true
                    it.forEach {
                        if (first) first = false
                        else +", "
                        type(it)
                    }
                    +">"
                }
            }
        }

        HttpResponse(body = TypedData.html {
            head { title("${generalSettings().projectName} - Generated Documentation") }
            body {
                h1 { +"API Docs" }
                div {
                    h2 { +"Links" }
                    ol {
                        li { a(href = "sdk.ts") { +"Typescript SDK" } }
                        li { a(href = "sdk.kt") { +"Kotlin SDK" } }
                        li { a(href = "restfox.json") { +"Restfox Collection" } }
                        li { a(href = "bruno.json") { +"Bruno Collection" } }
//                        li { a(href = "sdk.protobuf") { +"Protobuf Types" } }
//                        li { a(href = "sdk.dart") { +"Dart SDK" } }
                        li { a(href = "#types") { +"Types" } }
                    }
                }

                val endpoints = serverRuntime.server.locationedApiHttpHandlers
                val usedTypes = buildSet {
                    fun traverse(type: KSerializer<*>) {
                        if (type in this) return
                        this += type
                        type.childSerializersOrNull()?.forEach { traverse(type) }
                        type.typeParametersSerializersOrNull()?.forEach { traverse(type) }
                    }
                    endpoints.forEach { traverse(it.value.inputType); traverse(it.value.outputType) }
                }
                    .sortedBy {
                        it.descriptor.serialName.substringBefore('<').substringAfterLast('.').substringBefore('/')
                    }
                    .distinctBy {
                        it.descriptor.serialName.substringBefore('<').substringAfterLast('.').substringBefore('/')
                    }

                h2 { +"Endpoints" }
                for ((location, handler) in endpoints) {
                    val (pathSpec, method) = location
                    details {
                        summary {
                            +method.toString()
                            +" "
                            +pathSpec.toString()
                            +" - "
                            +handler.summary
                        }
                        p { +handler.description }
                        p {
                            +"Input: "
                            handler.inputType.let {
                                type(it)
                            }
                        }
                        p {
                            +"Output: "
                            handler.outputType.let {
                                type(it)
                            }
                        }
                        p {
                            +"You need to be authenticated as a: "
                            +handler.auth.options().joinToString()
                        }
                    }
                }

                h2 {
                    id = "types"
                    +"Types"
                }

                h3 { +"Types stored directly in the database" }

                ul {
                    usedTypes
                        .forEach { serializer ->
                            val desc = serializer.descriptor
                            when (desc.kind) {
                                StructureKind.CLASS -> {
                                    if (desc.elementNames.none { it == "_id" }) return@forEach
                                    val baseName = desc.serialName.substringBefore('<').substringAfterLast('.')
                                    li { a(href = "#$baseName") { +baseName } }
                                }

                                else -> {}
                            }
                        }
                }

                h3 { +"Index" }

                ul {
                    usedTypes
                        .forEach { serializer ->
                            val desc = serializer.descriptor
                            when (desc.kind) {
                                StructureKind.CLASS,
                                SerialKind.ENUM,
                                PrimitiveKind.BOOLEAN,
                                PrimitiveKind.STRING,
                                PrimitiveKind.BYTE,
                                PrimitiveKind.CHAR,
                                PrimitiveKind.SHORT,
                                PrimitiveKind.INT,
                                PrimitiveKind.LONG,
                                PrimitiveKind.FLOAT,
                                PrimitiveKind.DOUBLE,
                                StructureKind.LIST,
                                StructureKind.MAP,
                                    -> {
                                    val baseName = desc.serialName.substringBefore('<').substringAfterLast('.')
                                    li { a(href = "#$baseName") { +baseName } }
                                }

                                else -> {}
                            }
                        }
                }

                usedTypes
                    .forEach { serializer ->
                        val desc = serializer.descriptor
                        when (desc.kind) {
                            StructureKind.CLASS -> {
                                documentType(serializer) {
                                    serializer.fields?.toList()?.forEachIndexed { index, item ->
                                        p {
                                            +item.name
                                            +": "
                                            type(item.serializer)
                                            desc.getElementAnnotations(index).filterIsInstance<Description>()
                                                .firstOrNull()?.let {
                                                    +" - "
                                                    +it.text
                                                }
                                        }
                                    } ?: run {
                                        for ((index, part) in (serializer.childSerializersOrNull()
                                            ?: arrayOf()).withIndex()) {
                                            p {
                                                +desc.getElementName(index)
                                                +": "
                                                type(part)
                                                desc.getElementAnnotations(index).filterIsInstance<Description>()
                                                    .firstOrNull()?.let {
                                                        +" - "
                                                        +it.text
                                                    }
                                            }
                                        }
                                    }
                                }
                            }

                            SerialKind.ENUM -> {
                                documentType(serializer) {
                                    p {
                                        +"A string containing one of the following values:"
                                    }
                                    ul {
                                        for (index in 0 until desc.elementsCount) {
                                            li {
                                                +desc.getElementName(index)
                                            }
                                        }
                                    }
                                }
                            }

                            PrimitiveKind.BOOLEAN -> {
                                documentType(serializer) {
                                    +"A JSON boolean, either true or false."
                                }
                            }

                            PrimitiveKind.STRING -> {
                                documentType(serializer) {
                                    +"A JSON string."
                                }
                            }

                            PrimitiveKind.BYTE,
                            PrimitiveKind.CHAR,
                            PrimitiveKind.SHORT,
                            PrimitiveKind.INT,
                            PrimitiveKind.LONG,
                            PrimitiveKind.FLOAT,
                            PrimitiveKind.DOUBLE,
                                -> {
                                documentType(serializer) {
                                    +"A JSON number."
                                }
                            }

                            StructureKind.LIST -> {
                                documentType(serializer) {
                                    +"A JSON array."
                                }
                            }

                            StructureKind.MAP -> {
                                documentType(serializer) {
                                    +"A JSON object, also known as a map or dictionary."
                                }
                            }

                            else -> {}
                        }
                    }
            }
        })
    }
}

internal val ServerDefinition.locationedApiHttpHandlers: List<Locationed<HttpEndpoint<PathSpec>, ApiHttpHandler<*, *, *, *>>>
    get() = endpoints.entries.flatMap {
        it.value.http.entries
            .filter { it.value is ApiHttpHandler<*, *, *, *> }
            .map { h -> Locationed(HttpEndpoint(it.key, h.key), h.value as ApiHttpHandler<*, *, *, *>) }
    }
        .sortedBy { it.location.run { "$method $path" } }

internal val ServerDefinition.locationedApiWebSocketHandlers: List<Locationed<PathSpec, ApiWebSocketHandler<*, *, *, *, *>>>
    get() = endpoints.entries.mapNotNull {
        (it.value.webSocket as? ApiWebSocketHandler<*, *, *, *, *>)
            ?.let { h -> Locationed(it.key, h) }
    }
        .sortedBy { it.location.toString() }
