package dev.connect.daemon.api

import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** One registered route. Recorded by [ApiRoutes.op] at the moment the Ktor route is installed — never written by hand. */
data class Operation(
    val method: String,
    val path: String,
    val summary: String,
    val tag: String,
    val request: KSerializer<*>?,
    val response: KSerializer<*>?,
    val query: List<String>,
    val status: Int,
)

/**
 * "Generated, not hand-written" (local-api-cli.md §OpenAPI): the spec is built from the same [Operation] list that
 * installed the routes, with JSON schemas derived from the kotlinx-serialization descriptors of the real DTOs.
 */
object OpenApi {
    fun document(ops: List<Operation>, version: String): JsonObject {
        val schemas = LinkedHashMap<String, JsonObject>()
        val paths = ops.groupBy { it.path }.toSortedMap()
        return buildJsonObject {
            put("openapi", "3.1.0")
            putJsonObject("info") {
                put("title", "CONNECT local API")
                put("version", version)
                put("description", "Loopback only. Authorization: Bearer <contents of ~/.connect/api.token>.")
            }
            putJsonArray("servers") { add(buildJsonObject { put("url", "http://127.0.0.1:47600") }) }
            putJsonObject("components") {
                putJsonObject("securitySchemes") {
                    putJsonObject("token") { put("type", "http"); put("scheme", "bearer") }
                }
                // Filled below; JsonObject is immutable so we build paths first, then schemas.
            }
            put("security", buildJsonArray { add(buildJsonObject { put("token", JsonArray(emptyList())) }) })
            putJsonObject("paths") {
                for ((path, list) in paths) {
                    putJsonObject(path) {
                        for (op in list.sortedBy { it.method }) {
                            putJsonObject(op.method.lowercase()) {
                                put("summary", op.summary)
                                put("operationId", operationId(op))
                                putJsonArray("tags") { add(JsonPrimitive(op.tag)) }
                                val params = Regex("\\{(\\w+)}").findAll(path).map { it.groupValues[1] }.toList()
                                if (params.isNotEmpty() || op.query.isNotEmpty()) {
                                    putJsonArray("parameters") {
                                        params.forEach { p ->
                                            add(buildJsonObject {
                                                put("name", p); put("in", "path"); put("required", true)
                                                putJsonObject("schema") { put("type", "string") }
                                            })
                                        }
                                        op.query.forEach { q ->
                                            add(buildJsonObject {
                                                put("name", q); put("in", "query"); put("required", false)
                                                putJsonObject("schema") { put("type", "string") }
                                            })
                                        }
                                    }
                                }
                                op.request?.let { r ->
                                    putJsonObject("requestBody") {
                                        put("required", true)
                                        putJsonObject("content") { putJsonObject("application/json") { put("schema", schema(r.descriptor, schemas)) } }
                                    }
                                }
                                putJsonObject("responses") {
                                    putJsonObject(op.status.toString()) {
                                        put("description", "OK")
                                        op.response?.let { r ->
                                            putJsonObject("content") { putJsonObject("application/json") { put("schema", schema(r.descriptor, schemas)) } }
                                        }
                                    }
                                    putJsonObject("default") {
                                        put("description", "RFC 7807 problem")
                                        putJsonObject("content") {
                                            putJsonObject("application/problem+json") {
                                                put("schema", schema(dev.connect.api.model.Problem.serializer().descriptor, schemas))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }.let { doc ->
            // Insert the collected schemas into components.
            val comps = (doc["components"] as JsonObject).toMutableMap()
            comps["schemas"] = JsonObject(schemas.toSortedMap())
            JsonObject(doc.toMutableMap().also { it["components"] = JsonObject(comps) })
        }
    }

    private fun operationId(op: Operation): String {
        val parts = op.path.removePrefix("/v1/").split('/', '.', '-').filter { it.isNotEmpty() }
            .map { if (it.startsWith("{")) "By" + it.trim('{', '}').replaceFirstChar(Char::uppercase) else it.replaceFirstChar(Char::uppercase) }
        return op.method.lowercase() + parts.joinToString("")
    }

    private fun simpleName(d: SerialDescriptor) = d.serialName.removeSuffix("?").substringAfterLast('.')

    /** Descriptor → JSON schema. Classes become `$ref`s into components/schemas. */
    fun schema(d: SerialDescriptor, out: MutableMap<String, JsonObject>): JsonObject {
        if (d.serialName.startsWith("kotlinx.serialization.json.Json")) return JsonObject(emptyMap()) // any JSON
        return when (val k = d.kind) {
            PrimitiveKind.STRING, PrimitiveKind.CHAR -> type("string")
            PrimitiveKind.BOOLEAN -> type("boolean")
            PrimitiveKind.INT, PrimitiveKind.LONG, PrimitiveKind.SHORT, PrimitiveKind.BYTE -> type("integer")
            PrimitiveKind.FLOAT, PrimitiveKind.DOUBLE -> type("number")
            SerialKind.ENUM -> buildJsonObject {
                put("type", "string")
                put("enum", JsonArray((0 until d.elementsCount).map { JsonPrimitive(d.getElementName(it)) }))
            }
            StructureKind.LIST -> buildJsonObject { put("type", "array"); put("items", schema(d.getElementDescriptor(0), out)) }
            StructureKind.MAP -> buildJsonObject { put("type", "object"); put("additionalProperties", schema(d.getElementDescriptor(1), out)) }
            StructureKind.CLASS, StructureKind.OBJECT -> {
                val name = simpleName(d)
                if (name !in out) {
                    out[name] = JsonObject(emptyMap()) // placeholder breaks recursion
                    out[name] = buildJsonObject {
                        put("type", "object")
                        putJsonObject("properties") {
                            for (i in 0 until d.elementsCount) put(d.getElementName(i), schema(d.getElementDescriptor(i), out))
                        }
                        val required = (0 until d.elementsCount).filter { !d.isElementOptional(it) }.map { d.getElementName(it) }
                        if (required.isNotEmpty()) put("required", JsonArray(required.map(::JsonPrimitive)))
                    }
                }
                buildJsonObject { put("\$ref", "#/components/schemas/$name") }
            }
            is PolymorphicKind, SerialKind.CONTEXTUAL -> JsonObject(emptyMap())
        }
    }

    private fun type(t: String) = buildJsonObject { put("type", t) }
}
