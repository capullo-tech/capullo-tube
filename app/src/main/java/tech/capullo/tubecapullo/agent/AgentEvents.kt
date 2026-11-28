package tech.capullo.tubecapullo.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/**
 * One line of `opencode run --format json`: `{type, timestamp, sessionID, ...data}`. A tool call
 * arrives once, when it has completed or failed; a text part once, when it is finished.
 */
data class AgentEvent(val sessionId: String?, val kind: Kind?) {
    sealed interface Kind {
        data class Text(val partId: String, val text: String) : Kind

        data class Tool(
            val partId: String,
            val tool: String,
            /** The command, the file path, or OpenCode's own title of the call. */
            val title: String,
            val status: String,
            val output: String,
            val exit: Int?,
        ) : Kind

        data class StepFinish(
            val cost: Double,
            val input: Long,
            val output: Long,
            val reasoning: Long,
            val cacheRead: Long,
            val cacheWrite: Long,
        ) : Kind

        data class Error(val message: String) : Kind
    }
}

object AgentEvents {
    /** The event in [line], or null when the line isn't one (a log line, a marker, noise). */
    fun parse(line: String): AgentEvent? {
        if (!line.startsWith("{")) return null
        val root = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return null
        val session = root.string("sessionID")
        val part = root["part"] as? JsonObject
        val kind = when (root.string("type")) {
            "text" -> part?.string("text")?.takeIf { it.isNotBlank() }
                ?.let { AgentEvent.Kind.Text(part.string("id").orEmpty(), it) }

            "tool_use" -> part?.let { p ->
                val state = p["state"] as? JsonObject
                val input = state?.get("input") as? JsonObject
                val metadata = state?.get("metadata") as? JsonObject
                AgentEvent.Kind.Tool(
                    partId = p.string("id").orEmpty(),
                    tool = p.string("tool").orEmpty(),
                    title = input?.string("command")?.takeIf { it.isNotEmpty() }
                        ?: input?.string("filePath")?.takeIf { it.isNotEmpty() }
                        ?: state?.string("title").orEmpty(),
                    status = state?.string("status").orEmpty(),
                    output = state?.string("output").orEmpty(),
                    exit = metadata?.get("exit")?.let { (it as? JsonPrimitive)?.intOrNull },
                )
            }

            "step_finish" -> part?.let { p ->
                val tokens = p["tokens"] as? JsonObject
                val cache = tokens?.get("cache") as? JsonObject
                AgentEvent.Kind.StepFinish(
                    cost = p.double("cost"),
                    input = tokens?.long("input") ?: 0,
                    output = tokens?.long("output") ?: 0,
                    reasoning = tokens?.long("reasoning") ?: 0,
                    cacheRead = cache?.long("read") ?: 0,
                    cacheWrite = cache?.long("write") ?: 0,
                )
            }

            "error" -> (root["error"] as? JsonObject)?.let { e ->
                AgentEvent.Kind.Error(
                    (e["data"] as? JsonObject)?.string("message")?.takeIf { it.isNotEmpty() }
                        ?: e.string("name").orEmpty().ifEmpty { line.take(300) },
                )
            }

            else -> null
        }
        return if (kind == null && session == null) null else AgentEvent(session, kind)
    }

    private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)
        ?.takeUnless { it is JsonNull }
        ?.content

    private fun JsonObject.long(key: String): Long? = (get(key) as? JsonPrimitive)?.longOrNull

    private fun JsonObject.double(key: String): Double = (get(key) as? JsonPrimitive)?.doubleOrNull ?: 0.0
}

/**
 * Model errors that `opencode run` only logs (with --print-logs) and then retries forever.
 * Recognizing them lets a turn fail in seconds with a useful message instead of hanging.
 */
object ModelErrors {
    enum class Kind(val message: String) {
        FREE_LIMIT(
            "OpenCode's free usage limit was reached for this network. Try again later, or use a model you have a key for.",
        ),
        AUTH("The model provider rejected the API key."),
        CONNECT("Can't reach the model's endpoint. Check your connection."),
        NO_MODEL("The provider doesn't offer that model. Pick another one."),
    }

    private val FREE_LIMIT_LINE = Regex("""FreeUsageLimitError|Free usage limit reached""")
    private val AUTH_LINE = Regex(
        """level=ERROR.*(invalid x-api-key|invalid api key|incorrect api key|unauthorized|authentication_error|\b401\b)""",
        RegexOption.IGNORE_CASE,
    )
    private val CONNECT_LINE = Regex("""level=ERROR.*Cannot connect to API""")
    private val NO_MODEL_LINE = Regex(
        """level=ERROR.*(model_not_found|not_found_error|model .* (does not exist|not found))""",
        RegexOption.IGNORE_CASE,
    )

    fun isFatal(line: String): Boolean = classify(line) != null

    /** The model error [line] reports, or null. */
    fun classify(line: String): Kind? {
        // Only opencode's own log lines and its JSON error events, never tool output that happens
        // to contain the words.
        if (!line.startsWith("timestamp=") && !line.startsWith("""{"type":"error"""")) return null
        return when {
            FREE_LIMIT_LINE.containsMatchIn(line) -> Kind.FREE_LIMIT
            AUTH_LINE.containsMatchIn(line) -> Kind.AUTH
            CONNECT_LINE.containsMatchIn(line) -> Kind.CONNECT
            NO_MODEL_LINE.containsMatchIn(line) -> Kind.NO_MODEL
            else -> null
        }
    }
}
