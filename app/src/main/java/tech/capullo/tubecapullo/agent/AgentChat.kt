package tech.capullo.tubecapullo.agent

import kotlinx.serialization.Serializable
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** One entry in the agent conversation. */
sealed interface ChatItem {
    val id: String

    data class User(override val id: String, val text: String) : ChatItem

    data class AgentText(override val id: String, val text: String) : ChatItem

    data class Tool(
        override val id: String,
        val tool: String,
        val title: String,
        val status: String,
        val output: String,
        val exit: Int?,
    ) : ChatItem

    data class Notice(override val id: String, val text: String, val error: Boolean = false) : ChatItem
}

@Serializable
data class ToolCall(
    val tool: String,
    val command: String,
    val status: String,
    val exit: Int? = null,
    val output: String,
)

/** One turn, as kept in the transcript file (files/agent-chat.json). */
@Serializable
data class Turn(
    val prompt: String,
    val model: String,
    val exit: Int,
    val ms: Long,
    val sessionId: String? = null,
    val cancelled: Boolean = false,
    val error: String? = null,
    val errors: List<String> = emptyList(),
    val toolCalls: List<ToolCall> = emptyList(),
    val text: String = "",
)

/** The whole conversation since the session began. */
@Serializable
data class Transcript(
    val running: Boolean = false,
    val sessionId: String? = null,
    val turns: List<Turn> = emptyList(),
) {
    /** Rebuilds the conversation from the saved turns, in order. */
    fun items(): List<ChatItem> = buildList {
        turns.forEachIndexed { t, turn ->
            add(ChatItem.User("turn-$t-prompt", turn.prompt))
            turn.toolCalls.forEachIndexed { c, call ->
                add(ChatItem.Tool("turn-$t-tool-$c", call.tool, call.command, call.status, call.output, call.exit))
            }
            if (turn.text.isNotBlank()) add(ChatItem.AgentText("turn-$t-text", turn.text))
        }
    }
}

/**
 * One OpenCode session in the guest: every [send] is one `opencode run -s <session>` turn (guest
 * script agent.sh), so the model remembers the earlier turns.
 */
class AgentChat(private val env: LinuxEnvironment) {
    class Outcome(
        val exitCode: Int,
        val ms: Long,
        /** What the turn showed, in order. */
        val items: List<ChatItem>,
        /** Model errors that ended the turn early or that OpenCode reported, as shown to the user. */
        val errors: List<String>,
        val kinds: Set<ModelErrors.Kind>,
        val sessionId: String?,
    )

    /**
     * Runs one turn for [prompt] as [model], continuing [sessionId] (null starts a new session).
     * [mcp] is the app's tool endpoint for this turn, or null to run without the app's tools.
     * Every text, tool call and error is passed to [onItem] as it arrives, [onSession] once the
     * session id is known, and [log] gets a readable line per event.
     */
    suspend fun send(
        prompt: String,
        model: String,
        sessionId: String?,
        mcp: LinuxEnvironment.McpEndpoint?,
        log: (String) -> Unit,
        onItem: (ChatItem) -> Unit,
        onSession: (String) -> Unit,
    ): Outcome {
        env.configureOpencode(model, mcp)
        env.writeAgentPrompt(prompt)
        val produced = linkedMapOf<String, ChatItem>()
        val errors = mutableListOf<String>()
        val kinds = mutableSetOf<ModelErrors.Kind>()
        val session = AtomicReference<String?>(null)

        fun upsert(item: ChatItem) {
            produced[item.id] = item
            onItem(item)
        }

        val r = env.runScript(
            "agent.sh",
            { line ->
                ModelErrors.classify(line)?.let { kind ->
                    if (kinds.add(kind)) {
                        errors += kind.message
                        upsert(ChatItem.Notice(uid(), kind.message, error = true))
                    }
                    return@runScript
                }
                val event = AgentEvents.parse(line)
                if (event == null) {
                    if (line.isNotBlank() && !line.startsWith(GuestMarkers.PREFIX)) log("chat: $line")
                    return@runScript
                }
                event.sessionId?.let { id ->
                    session.set(id)
                    onSession(id)
                }
                when (val kind = event.kind) {
                    is AgentEvent.Kind.Text -> {
                        log("text: ${kind.text.take(500)}")
                        upsert(ChatItem.AgentText(kind.partId.ifEmpty { uid() }, kind.text.trim()))
                    }

                    is AgentEvent.Kind.Tool -> {
                        log("tool ${kind.tool}: ${kind.title.take(200)} -> ${kind.output.replace('\n', ' ').take(200)}")
                        upsert(
                            ChatItem.Tool(
                                kind.partId.ifEmpty { uid() },
                                kind.tool,
                                kind.title,
                                kind.status,
                                kind.output,
                                kind.exit,
                            ),
                        )
                    }

                    is AgentEvent.Kind.Error -> {
                        errors += kind.message
                        upsert(ChatItem.Notice(uid(), "Agent error: ${kind.message}", error = true))
                    }

                    is AgentEvent.Kind.StepFinish -> Unit
                    null -> Unit
                }
            },
            env = mapOf("TUBECAPULLO_MODEL" to model, "TUBECAPULLO_SESSION" to (sessionId ?: "")),
            timeoutMs = 30 * 60_000L,
            abortWhen = ModelErrors::isFatal,
            // Events only arrive when a step or tool finishes, and the bash tool's default timeout is 5
            // minutes, so 10 minutes of silence means a hung model request rather than a slow command.
            idleTimeoutMs = 10 * 60_000L,
        )
        return Outcome(r.exitCode, r.elapsedMs, produced.values.toList(), errors, kinds, session.get())
    }

    private companion object {
        private val counter = AtomicLong()

        fun uid(): String = "event-${System.nanoTime()}-${counter.getAndIncrement()}"
    }
}
