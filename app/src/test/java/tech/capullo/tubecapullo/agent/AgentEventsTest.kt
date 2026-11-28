package tech.capullo.tubecapullo.agent

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentEventsTest {
    private fun toolLine(
        tool: String,
        state: String,
        partId: String = "prt_tool",
    ) = """{"type":"tool_use","timestamp":1,"sessionID":"ses_1","part":{"id":"$partId","sessionID":"ses_1","type":"tool","tool":"$tool","state":$state}}"""

    @Test
    fun `a text event carries the session and the finished part`() {
        val event = AgentEvents.parse(
            """{"type":"text","timestamp":1764000000000,"sessionID":"ses_1","part":{"id":"prt_1","type":"text","text":"  Hello there "}}""",
        )!!

        assertEquals("ses_1", event.sessionId)
        assertEquals(AgentEvent.Kind.Text("prt_1", "  Hello there "), event.kind)
    }

    @Test
    fun `a bash call reports its command, status, output and exit code`() {
        val event = AgentEvents.parse(
            toolLine(
                "bash",
                """{"status":"completed","time":{"start":1,"end":2},"input":{"command":"echo hi"},"output":"hi\n","title":"echo hi","metadata":{"exit":0,"output":"hi\n"}}""",
            ),
        )!!

        assertEquals(AgentEvent.Kind.Tool("prt_tool", "bash", "echo hi", "completed", "hi\n", 0), event.kind)
    }

    @Test
    fun `a file tool is titled by its path, and a failed call has no exit code`() {
        val event = AgentEvents.parse(
            toolLine("edit", """{"status":"error","error":"permission denied","input":{"filePath":"/root/work/a.txt"},"output":""}"""),
        )!!

        assertEquals(AgentEvent.Kind.Tool("prt_tool", "edit", "/root/work/a.txt", "error", "", null), event.kind)
    }

    @Test
    fun `a finished step reads its cost and tokens`() {
        val event = AgentEvents.parse(
            """{"type":"step_finish","timestamp":1,"sessionID":"ses_1","part":{"id":"prt_s","type":"step-finish","cost":0.0012,"tokens":{"input":10,"output":20,"reasoning":3,"cache":{"read":100,"write":5}}}}""",
        )!!

        assertEquals(AgentEvent.Kind.StepFinish(0.0012, 10, 20, 3, 100, 5), event.kind)
    }

    @Test
    fun `an error event takes the provider's message, or else the error's name`() {
        fun error(error: String) = """{"type":"error","timestamp":1,"sessionID":"ses_1","error":$error}"""

        assertEquals(
            AgentEvent.Kind.Error("rate limited"),
            AgentEvents.parse(error("""{"name":"AI_APICallError","data":{"message":"rate limited"}}"""))!!.kind,
        )
        assertEquals(
            AgentEvent.Kind.Error("SomeError"),
            AgentEvents.parse(error("""{"name":"SomeError"}"""))!!.kind,
        )
    }

    @Test
    fun `log lines, markers and malformed JSON are not events`() {
        assertNull(AgentEvents.parse("""timestamp=2026-11-21T12:33:42.107Z level=ERROR message="stream error""""))
        assertNull(AgentEvents.parse("TUBECAPULLO:probe=ok"))
        assertNull(AgentEvents.parse("{not json"))
        assertNull("an unknown event without a session says nothing", AgentEvents.parse("""{"type":"step_start","part":{"id":"x"}}"""))
    }

    @Test
    fun `any event tells the session, even one without a kind of its own`() {
        val event = AgentEvents.parse("""{"type":"step_start","timestamp":1,"sessionID":"ses_1","part":{"id":"x"}}""")!!

        assertEquals("ses_1", event.sessionId)
        assertNull(event.kind)
    }
}

class ModelErrorsTest {
    private val freeLimitLog =
        """timestamp=2026-11-21T12:33:42.107Z level=ERROR run=036ca6ba message="stream error" providerID=opencode modelID=big-pickle error.error="AI_APICallError: Free usage limit reached. Free models work in OpenCode""""

    @Test
    fun `the free usage limit is fatal in a log line and in a JSON error event`() {
        assertEquals(ModelErrors.Kind.FREE_LIMIT, ModelErrors.classify(freeLimitLog))
        assertTrue(ModelErrors.isFatal(freeLimitLog))
        assertTrue(ModelErrors.Kind.FREE_LIMIT.message.contains("free usage limit"))
        assertEquals(
            ModelErrors.Kind.FREE_LIMIT,
            ModelErrors.classify("""{"type":"error","error":{"name":"FreeUsageLimitError"}}"""),
        )
    }

    @Test
    fun `a tool's output that mentions the limit is not an error of the model`() {
        val toolEvent = """{"type":"tool_use","part":{"state":{"output":"Free usage limit reached"}}}"""

        assertFalse(ModelErrors.isFatal(toolEvent))
        assertNull(ModelErrors.classify("Free usage limit reached"))
    }

    @Test
    fun `warnings and unrelated lines are not fatal`() {
        assertNull(ModelErrors.classify("""timestamp=x level=WARN message="retrying" providerID=opencode"""))
    }

    @Test
    fun `a rejected key, an unreachable endpoint and an unknown model are told apart`() {
        val key =
            """timestamp=2026-11-22T01:44:15.151Z level=ERROR run=de1fedd6 message="stream error" providerID=anthropic modelID=claude-haiku-5-5 error.error="AI_APICallError: invalid x-api-key""""
        val conn =
            """timestamp=x level=ERROR message="stream error" providerID=opencode error.error="AI_APICallError: Cannot connect to API: ECONNREFUSED""""

        assertEquals(ModelErrors.Kind.AUTH, ModelErrors.classify(key))
        assertEquals(ModelErrors.Kind.CONNECT, ModelErrors.classify(conn))
        assertTrue(ModelErrors.Kind.AUTH.message.contains("API key"))
        assertTrue(ModelErrors.Kind.CONNECT.message.contains("reach"))
    }
}

class TranscriptTest {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val transcript = Transcript(
        sessionId = "ses_1",
        turns = listOf(
            Turn(
                prompt = "list the files",
                model = "opencode/big-pickle",
                exit = 0,
                ms = 5,
                toolCalls = listOf(
                    ToolCall("bash", "ls", "completed", 0, "a.txt"),
                    ToolCall("bash", "cat missing", "error", 1, ""),
                ),
                text = "There is one file.",
            ),
            Turn(prompt = "and now?", model = "opencode/big-pickle", exit = 124, ms = 6, cancelled = true),
        ),
    )

    @Test
    fun `the conversation is rebuilt in order, prompt then tool calls then reply`() {
        val items = transcript.items()

        assertEquals(
            listOf(
                ChatItem.User("turn-0-prompt", "list the files"),
                ChatItem.Tool("turn-0-tool-0", "bash", "ls", "completed", "a.txt", 0),
                ChatItem.Tool("turn-0-tool-1", "bash", "cat missing", "error", "", 1),
                ChatItem.AgentText("turn-0-text", "There is one file."),
                ChatItem.User("turn-1-prompt", "and now?"),
            ),
            items,
        )
    }

    @Test
    fun `the transcript survives the file it is kept in`() {
        val text = json.encodeToString(Transcript.serializer(), transcript)

        assertEquals(transcript, json.decodeFromString(Transcript.serializer(), text))
    }
}
