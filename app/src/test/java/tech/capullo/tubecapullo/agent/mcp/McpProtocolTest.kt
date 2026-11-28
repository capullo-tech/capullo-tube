package tech.capullo.tubecapullo.agent.mcp

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpProtocolTest {
    private val echo = McpProtocol.Tool(
        name = "echo",
        description = "Echoes text",
        inputSchema = McpProtocol.objectSchema(
            required = listOf("text"),
            properties = mapOf("text" to McpProtocol.stringSchema("What to echo"), "n" to McpProtocol.integerSchema("Times", 1, 3)),
        ),
        call = { args -> McpProtocol.Result(args.string("text")!!.repeat(args.int("n") ?: 1)) },
    )
    private val boom = McpProtocol.Tool(
        name = "boom",
        description = "Fails",
        inputSchema = McpProtocol.objectSchema(),
        call = { error("kaboom") },
    )
    private val tools = listOf(echo, boom)

    private suspend fun post(body: String, session: String? = "s1"): McpProtocol.Response = McpProtocol.handlePost(body, session, "s1", tools)

    private fun request(id: Int, method: String, params: JsonObject? = null): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("method", method)
        params?.let { put("params", it) }
    }.toString()

    private fun notification(method: String): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("method", method)
    }.toString()

    private fun result(response: McpProtocol.Response): JsonObject = response.body!!["result"]!!.jsonObject

    private fun error(response: McpProtocol.Response): JsonObject = response.body!!["error"]!!.jsonObject

    @Test
    fun `initialize answers a version the SDK accepts and hands out the session id`() = runTest {
        val r = post(request(1, "initialize", buildJsonObject { put("protocolVersion", "2025-06-18") }), session = null)

        assertEquals(200, r.status)
        assertEquals("s1", r.sessionId)
        assertEquals("2025-06-18", result(r)["protocolVersion"]!!.jsonPrimitive.content)
        assertEquals("capullo", result(r)["serverInfo"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertTrue(result(r)["capabilities"]!!.jsonObject.containsKey("tools"))
    }

    @Test
    fun `an unknown protocol version is answered with the latest one`() = runTest {
        val r = post(request(1, "initialize", buildJsonObject { put("protocolVersion", "1999-01-01") }), session = null)

        assertEquals(McpProtocol.LATEST_PROTOCOL_VERSION, result(r)["protocolVersion"]!!.jsonPrimitive.content)
        assertTrue(McpProtocol.LATEST_PROTOCOL_VERSION in McpProtocol.SUPPORTED_PROTOCOL_VERSIONS)
    }

    @Test
    fun `a request without the session id is rejected after initialize`() = runTest {
        val r = post(request(2, "tools/list"), session = null)

        assertEquals(404, r.status)
    }

    @Test
    fun `the initialized notification is accepted with no body`() = runTest {
        val r = post(notification("notifications/initialized"))

        assertEquals(202, r.status)
        assertNull(r.body)
    }

    @Test
    fun `tools list carries names, descriptions and object schemas`() = runTest {
        val r = post(request(3, "tools/list"))

        val list = result(r)["tools"]!!.jsonArray
        assertEquals(listOf("echo", "boom"), list.map { it.jsonObject["name"]!!.jsonPrimitive.content })
        val schema = list[0].jsonObject["inputSchema"]!!.jsonObject
        assertEquals("object", schema["type"]!!.jsonPrimitive.content)
        assertEquals(listOf("text"), schema["required"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(false, schema["additionalProperties"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `a tool call returns its text as content`() = runTest {
        val r = post(
            request(
                4,
                "tools/call",
                buildJsonObject {
                    put("name", "echo")
                    putJsonObject("arguments") {
                        put("text", "ha")
                        put("n", 2)
                    }
                },
            ),
        )

        val content = result(r)["content"]!!.jsonArray
        assertEquals("text", content[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("haha", content[0].jsonObject["text"]!!.jsonPrimitive.content)
        assertFalse(result(r).containsKey("isError"))
    }

    @Test
    fun `a missing required argument is an invalid-params error, not a call`() = runTest {
        val r = post(
            request(
                5,
                "tools/call",
                buildJsonObject {
                    put("name", "echo")
                    putJsonObject("arguments") {}
                },
            ),
        )

        assertEquals(McpProtocol.INVALID_PARAMS, error(r)["code"]!!.jsonPrimitive.int)
        assertTrue(error(r)["message"]!!.jsonPrimitive.content.contains("text"))
    }

    @Test
    fun `an unknown tool is an error the model can read`() = runTest {
        val r = post(request(6, "tools/call", buildJsonObject { put("name", "nope") }))

        assertEquals(McpProtocol.INVALID_PARAMS, error(r)["code"]!!.jsonPrimitive.int)
    }

    @Test
    fun `a tool that throws comes back as isError with its message`() = runTest {
        val r = post(request(7, "tools/call", buildJsonObject { put("name", "boom") }))

        assertEquals(true, result(r)["isError"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("kaboom", result(r)["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun `an unknown method is method-not-found, an unknown notification is accepted`() = runTest {
        assertEquals(McpProtocol.METHOD_NOT_FOUND, error(post(request(8, "resources/list")))["code"]!!.jsonPrimitive.int)
        assertEquals(202, post(notification("notifications/something")).status)
    }

    @Test
    fun `malformed bodies and wrong jsonrpc versions are bad requests`() = runTest {
        assertEquals(400, post("not json").status)
        assertEquals(McpProtocol.PARSE_ERROR, error(post("not json"))["code"]!!.jsonPrimitive.int)
        assertEquals(400, post("""{"jsonrpc":"1.0","id":1,"method":"ping"}""").status)
        assertEquals(400, post("""{"jsonrpc":"2.0","id":1}""").status)
    }

    @Test
    fun `ping answers an empty result`() = runTest {
        val r = post(request(9, "ping"))

        assertEquals(200, r.status)
        assertEquals(JsonObject(emptyMap()), result(r))
    }

    @Test
    fun `the endpoint refuses a wrong token and GET`() {
        assertEquals(401, McpProtocol.unauthorized().status)
        assertEquals(405, McpProtocol.methodNotAllowed().status)
    }
}
