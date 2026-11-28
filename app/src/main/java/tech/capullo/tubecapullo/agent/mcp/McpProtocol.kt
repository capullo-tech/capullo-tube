package tech.capullo.tubecapullo.agent.mcp

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The MCP Streamable HTTP server side, as far as OpenCode's client uses it: JSON-RPC 2.0 over
 * POST, answered as plain JSON (the spec allows it for simple request/response pairs), GET and
 * DELETE answered 405 because this server never pushes anything. Pure functions of the request
 * so the protocol can be tested off-device.
 *
 * Versions are the ones `@modelcontextprotocol/sdk` 1.29.0 (OpenCode 1.19.6) accepts; an
 * `initialize` with any other version is answered with [LATEST_PROTOCOL_VERSION], which the
 * client then adopts.
 */
object McpProtocol {
    const val LATEST_PROTOCOL_VERSION = "2025-11-25"
    val SUPPORTED_PROTOCOL_VERSIONS = listOf(LATEST_PROTOCOL_VERSION, "2025-06-18", "2025-03-26", "2024-11-05", "2024-10-07")

    const val PARSE_ERROR = -32700
    const val INVALID_REQUEST = -32600
    const val METHOD_NOT_FOUND = -32601
    const val INVALID_PARAMS = -32602

    const val SERVER_NAME = "capullo"
    const val SERVER_VERSION = "1"

    /** One tool the server offers: its JSON Schema for the arguments and the call itself. */
    class Tool(
        val name: String,
        val description: String,
        val inputSchema: JsonObject,
        val call: suspend (JsonObject) -> Result,
    )

    /** What a tool returns: text for the model, or an error it can read and correct. */
    class Result(val text: String, val isError: Boolean = false)

    /** An HTTP answer: [status], optional [sessionId] header, and a JSON [body] (null for 202/405). */
    class Response(val status: Int, val body: JsonObject? = null, val sessionId: String? = null)

    fun unauthorized(): Response = Response(401, errorBody(null, INVALID_REQUEST, "Missing or wrong bearer token"))

    fun methodNotAllowed(): Response = Response(405)
    fun badRequest(message: String): Response = Response(400, errorBody(null, INVALID_REQUEST, message))

    /**
     * Handles one POST body. [requestSessionId] is the `Mcp-Session-Id` header the client sent;
     * [sessionId] is the id this server handed out at `initialize`, which later requests must
     * carry back. Notifications get 202 with no body.
     */
    suspend fun handlePost(
        body: String,
        requestSessionId: String?,
        sessionId: String,
        tools: List<Tool>,
    ): Response {
        val message = runCatching { Json.parseToJsonElement(body) }.getOrNull()
        if (message !is JsonObject) return Response(400, errorBody(null, PARSE_ERROR, "Body is not a JSON object"))
        val id = message["id"]
        if (message["jsonrpc"]?.jsonPrimitive?.content != "2.0") {
            return Response(400, errorBody(id, INVALID_REQUEST, "jsonrpc must be \"2.0\""))
        }
        val method = message["method"]?.jsonPrimitive?.content
        if (method == null) return Response(400, errorBody(id, INVALID_REQUEST, "Not a request"))
        val params = message["params"] as? JsonObject ?: JsonObject(emptyMap())
        val isNotification = id == null || id is JsonNull
        // After initialize the client must send the session id back; initialize itself starts one.
        if (method != "initialize" && requestSessionId != sessionId) {
            return Response(404, errorBody(id, INVALID_REQUEST, "Unknown session"))
        }
        return when (method) {
            "initialize" -> {
                val requested = params["protocolVersion"]?.jsonPrimitive?.content
                val version = if (requested in SUPPORTED_PROTOCOL_VERSIONS) requested!! else LATEST_PROTOCOL_VERSION
                Response(
                    200,
                    result(
                        id,
                        buildJsonObject {
                            put("protocolVersion", version)
                            putJsonObject("capabilities") { putJsonObject("tools") {} }
                            putJsonObject("serverInfo") {
                                put("name", SERVER_NAME)
                                put("version", SERVER_VERSION)
                            }
                            put("instructions", INSTRUCTIONS)
                        },
                    ),
                    sessionId = sessionId,
                )
            }

            "notifications/initialized", "notifications/cancelled" -> Response(202)

            "ping" -> Response(200, result(id, buildJsonObject {}))

            "tools/list" -> Response(
                200,
                result(
                    id,
                    buildJsonObject {
                        putJsonArray("tools") {
                            for (tool in tools) {
                                addJsonObject {
                                    put("name", tool.name)
                                    put("description", tool.description)
                                    put("inputSchema", tool.inputSchema)
                                }
                            }
                        }
                    },
                ),
            )

            "tools/call" -> {
                val name = params["name"]?.jsonPrimitive?.content
                val tool = tools.firstOrNull { it.name == name }
                    ?: return Response(200, errorBody(id, INVALID_PARAMS, "Unknown tool: $name"))
                val args = params["arguments"] as? JsonObject ?: JsonObject(emptyMap())
                val missing = requiredOf(tool.inputSchema).filter { args[it] == null || args[it] is JsonNull }
                if (missing.isNotEmpty()) {
                    return Response(200, errorBody(id, INVALID_PARAMS, "Missing arguments: ${missing.joinToString()}"))
                }
                val outcome = try {
                    tool.call(args)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Result(e.message ?: e.javaClass.simpleName, isError = true)
                }
                Response(
                    200,
                    result(
                        id,
                        buildJsonObject {
                            putJsonArray("content") {
                                addJsonObject {
                                    put("type", "text")
                                    put("text", outcome.text)
                                }
                            }
                            if (outcome.isError) put("isError", true)
                        },
                    ),
                )
            }

            else -> if (isNotification) Response(202) else Response(200, errorBody(id, METHOD_NOT_FOUND, "Unknown method: $method"))
        }
    }

    private const val INSTRUCTIONS =
        "Tools of the CapulloTube app that hosts this Linux: search YouTube, start a radio from a song, " +
            "and read what is playing. Prefer them over shell commands for anything about the music."

    private fun requiredOf(schema: JsonObject): List<String> = (schema["required"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()

    private fun result(id: JsonElement?, value: JsonObject): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id ?: JsonNull)
        put("result", value)
    }

    private fun errorBody(id: JsonElement?, code: Int, message: String): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id ?: JsonNull)
        putJsonObject("error") {
            put("code", code)
            put("message", message)
        }
    }

    /** Builds an object schema: [properties] maps a name to its schema, [required] lists the mandatory ones. */
    fun objectSchema(required: List<String> = emptyList(), properties: Map<String, JsonObject> = emptyMap()): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") { for ((name, schema) in properties) put(name, schema) }
        putJsonArray("required") { for (name in required) add(name) }
        put("additionalProperties", false)
    }

    fun stringSchema(description: String): JsonObject = buildJsonObject {
        put("type", "string")
        put("description", description)
    }

    fun integerSchema(description: String, minimum: Int, maximum: Int): JsonObject = buildJsonObject {
        put("type", "integer")
        put("description", description)
        put("minimum", minimum)
        put("maximum", maximum)
    }
}

internal fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content

internal fun JsonObject.int(name: String): Int? = (this[name] as? JsonPrimitive)?.content?.toIntOrNull()
