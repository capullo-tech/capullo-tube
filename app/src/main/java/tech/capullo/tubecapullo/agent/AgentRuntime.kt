package tech.capullo.tubecapullo.agent

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import tech.capullo.tubecapullo.agent.mcp.CapulloMcpServer
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

private val FILE_JSON = Json {
    prettyPrint = true
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

@Serializable
data class StepRecord(val id: String, val status: String, val detail: String, val ms: Long) {
    fun toStep(title: String): Step = Step(
        id = id,
        title = title,
        status = StepStatus.entries.firstOrNull { it.name == status } ?: StepStatus.FAIL,
        detail = detail,
        ms = ms,
    )
}

/** The last setup run, kept in files/agent-setup.json for a harness that reads it with run-as. */
@Serializable
data class SetupReport(
    val done: Boolean,
    val pass: Boolean,
    val host: String,
    val seccomp: Boolean,
    val steps: List<StepRecord>,
)

data class SetupSnapshot(
    val running: Boolean = false,
    val steps: List<Step> = emptyList(),
    val log: List<String> = emptyList(),
    /** Whether the last finished run passed; null before the first one. */
    val pass: Boolean? = null,
)

data class ChatSnapshot(
    val items: List<ChatItem> = emptyList(),
    val running: Boolean = false,
    val sessionId: String? = null,
)

/** What is installed right now. */
data class EnvStatus(
    val supported: Boolean,
    val bootstrapped: Boolean,
    val opencodeInstalled: Boolean,
    val seccomp: Boolean,
) {
    val ready: Boolean get() = supported && bootstrapped && opencodeInstalled
}

/**
 * The OpenCode agent: its Alpine environment, the setup that installs it, and the session the app
 * talks to. One guest process runs at a time; [running] says which.
 */
@Singleton
class AgentRuntime @Inject constructor(
    @ApplicationContext private val context: Context,
    private val appScope: CoroutineScope,
    http: OkHttpClient,
    private val mcpServer: CapulloMcpServer,
) {
    val host: HostInfo = HostInfo.detect(context)
    val env: LinuxEnvironment = LinuxEnvironment(context, host, http)
    val settings = ModelSettings(context)
    private val agent = AgentChat(env)
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val transcriptFile = File(context.filesDir, TRANSCRIPT_FILE)
    private val setupFile = File(context.filesDir, SETUP_FILE)
    private val hostDescription = host.describe()

    private val _setup = MutableStateFlow(SetupSnapshot())
    val setup: StateFlow<SetupSnapshot> = _setup.asStateFlow()

    private val _chat = MutableStateFlow(ChatSnapshot())
    val chat: StateFlow<ChatSnapshot> = _chat.asStateFlow()

    private val _status = MutableStateFlow(
        EnvStatus(supported = host.arch != null, bootstrapped = false, opencodeInstalled = false, seccomp = false),
    )
    val status: StateFlow<EnvStatus> = _status.asStateFlow()

    private val _running = MutableStateFlow<String?>(null)

    /** SETUP, TURN, NEW_SESSION or WIPE while a job runs, else null. */
    val running: StateFlow<String?> = _running.asStateFlow()

    private var job: Job? = null
    private var restored = false
    private var turns: List<Turn> = emptyList()
    private var uidCounter = 0L

    init {
        appScope.launch { ensureRestored() }
    }

    /** Installs or repairs the Linux environment. False when a job is already running. */
    fun startSetup(): Boolean = launch(SETUP) {
        val setup = AgentSetup(env, host)
        env.seccomp = savedSeccomp()
        _setup.value = SetupSnapshot(running = true, steps = AgentSetup.PLAN.map { (id, title) -> Step(id, title) })
        val setupLog: (String) -> Unit = { line ->
            log(line)
            _setup.update { it.copy(log = (it.log + line).takeLast(MAX_LOG)) }
        }
        try {
            val pass = setup.run(
                log = setupLog,
                onStep = { step ->
                    _setup.update { s -> s.copy(steps = s.steps.map { if (it.id == step.id) step else it }) }
                    writeSetupReport(done = false)
                    setupLog("step ${step.id} ${step.status} ${step.ms}ms ${step.detail}".trimEnd())
                },
                saveSeccomp = ::saveSeccomp,
            )
            _setup.update { it.copy(pass = pass) }
            setupLog("TUBECAPULLO_DONE pass=$pass ${_setup.value.steps.joinToString(" ") { "${it.id}=${it.status}" }}")
        } finally {
            _setup.update { it.copy(running = false) }
            writeSetupReport(done = true)
            refreshStatus()
        }
    }

    /**
     * Sends [prompt] to the agent; the turn's text, tool calls and errors stream into [chat].
     * [modelOverride] replaces the saved model for this turn only. False when a job is already
     * running.
     */
    fun send(prompt: String, modelOverride: String? = null): Boolean {
        val text = prompt.trim()
        if (text.isEmpty()) return false
        return launch(TURN) {
            if (!status.value.ready) {
                append(ChatItem.Notice(uid(), "Set up the Linux environment first.", error = true))
                return@launch
            }
            env.seccomp = savedSeccomp()
            val primary = modelOverride ?: settings.model
            // Fallback models only make sense for the shared free tier; a chosen provider is used as chosen.
            val freeTier = settings.isFreeTier && modelOverride == null
            val models = if (freeTier) (listOf(primary) + ModelSettings.FALLBACK_MODELS).distinct() else listOf(primary)
            val auth = settings.authJson()
            append(ChatItem.User(uid(), text))
            _chat.update { it.copy(running = true) }
            writeTranscript()
            val started = System.currentTimeMillis()
            var model = primary
            var outcome: AgentChat.Outcome? = null
            var turn: Turn? = null
            val lease = mcpServer.open()
            if (lease == null) log("mcp: no loopback port; the turn runs without the app's tools")
            val mcp = lease?.let { LinuxEnvironment.McpEndpoint(it.url, it.token) }
            try {
                for ((i, candidate) in models.withIndex()) {
                    model = candidate
                    log("turn: opencode run -m $model")
                    val result = env.withModelCredentials(auth) {
                        agent.send(text, model, _chat.value.sessionId, mcp, ::log, ::append, ::rememberSession)
                    }
                    outcome = result
                    // The free limit is the same for every free model; anything else that produced nothing is
                    // worth one more model.
                    val produced = result.items.any { it is ChatItem.AgentText || it is ChatItem.Tool }
                    val freeLimit = ModelErrors.Kind.FREE_LIMIT in result.kinds
                    if (!freeTier || produced || freeLimit || i == models.lastIndex) break
                    val why = result.errors.firstOrNull()?.take(160)
                        ?: if (result.exitCode == 124) "no response" else "no output"
                    append(ChatItem.Notice(uid(), "$model failed ($why); retrying with ${models[i + 1]}", error = true))
                }
                val result = checkNotNull(outcome)
                val finished = Turn(
                    prompt = text,
                    model = model,
                    exit = result.exitCode,
                    ms = System.currentTimeMillis() - started,
                    sessionId = _chat.value.sessionId,
                    errors = result.errors,
                    toolCalls = result.items.filterIsInstance<ChatItem.Tool>()
                        .map { ToolCall(it.tool, it.title, it.status, it.exit, it.output.take(MAX_TOOL_OUTPUT)) },
                    text = result.items.filterIsInstance<ChatItem.AgentText>().joinToString("\n\n") { it.text },
                )
                turn = finished
                turns = turns + finished
                writeTranscript()
                if (result.exitCode != 0 && result.errors.isEmpty()) {
                    append(ChatItem.Notice(uid(), "opencode exited with ${result.exitCode}", error = true))
                }
            } catch (e: CancellationException) {
                append(ChatItem.Notice(uid(), "Cancelled", error = true))
                val cancelled = stoppedTurn(text, primary, started, cancelled = true)
                turn = cancelled
                turns = turns + cancelled
                throw e
            } catch (e: Throwable) {
                append(ChatItem.Notice(uid(), "${e.javaClass.simpleName}: ${e.message}", error = true))
                val failed = stoppedTurn(text, primary, started, cancelled = false).copy(error = e.message)
                turn = failed
                turns = turns + failed
            } finally {
                mcpServer.close()
                _chat.update { it.copy(running = false) }
                writeTranscript()
                val done = turn
                log(
                    "TUBECAPULLO_TURN_DONE exit=${done?.exit ?: -1} tools=${done?.toolCalls?.size ?: 0} " +
                        "ms=${done?.ms ?: (System.currentTimeMillis() - started)} session=${done?.sessionId}",
                )
            }
        }
    }

    /** Stops the running job (a setup or a turn); a cancelled turn is kept as such in the transcript. */
    fun cancel() {
        job?.cancel()
    }

    /** Forgets the session, so the next message starts a conversation without earlier context. */
    fun newSession(): Boolean = launch(NEW_SESSION) {
        _chat.update { it.copy(sessionId = null) }
        writeTranscript()
    }

    /** Deletes the Linux environment and the conversation; the next Set up starts from scratch. */
    fun wipe(): Boolean {
        val previous = job
        previous?.cancel()
        return launch(WIPE) {
            previous?.join()
            env.wipe(::log)
            turns = emptyList()
            _setup.value = SetupSnapshot()
            _chat.value = ChatSnapshot()
            setupFile.delete()
            transcriptFile.delete()
            refreshStatus()
        }
    }

    fun saveModel(model: String) {
        settings.model = model
    }

    /** Stores the API key of the current model's provider; blank removes it. */
    fun saveKey(key: String) {
        settings.saveKey(key)
    }

    // --- state ---------------------------------------------------------------------------------

    private fun launch(what: String, block: suspend () -> Unit): Boolean {
        if (job?.isActive == true) {
            Log.i(TAG, "$what ignored: ${_running.value} is in progress")
            return false
        }
        _running.value = what
        job = appScope.launch {
            try {
                ensureRestored()
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "$what failed", e)
            } finally {
                _running.value = null
            }
        }
        return true
    }

    /** Reads the saved setup report, transcript and installed state once, off the main thread. */
    private fun ensureRestored() {
        synchronized(this) {
            if (restored) return
            restored = true
            readSetupReport()?.let { report ->
                val titles = AgentSetup.PLAN.toMap()
                _setup.update { s ->
                    s.copy(steps = report.steps.mapNotNull { rec -> titles[rec.id]?.let(rec::toStep) }, pass = report.pass)
                }
            }
            readTranscript()?.let { saved ->
                turns = saved.turns
                _chat.value = ChatSnapshot(items = saved.items(), sessionId = saved.sessionId)
            }
            refreshStatus()
        }
    }

    private fun readSetupReport(): SetupReport? = runCatching { FILE_JSON.decodeFromString(SetupReport.serializer(), setupFile.readText()) }.getOrNull()

    private fun readTranscript(): Transcript? = runCatching { FILE_JSON.decodeFromString(Transcript.serializer(), transcriptFile.readText()) }.getOrNull()

    private fun refreshStatus() {
        _status.value = EnvStatus(
            supported = host.arch != null,
            bootstrapped = env.isBootstrapped,
            opencodeInstalled = env.isOpencodeInstalled,
            seccomp = savedSeccomp(),
        )
    }

    private fun writeTranscript() {
        val snapshot = _chat.value
        writeAtomically(
            transcriptFile,
            FILE_JSON.encodeToString(
                Transcript.serializer(),
                Transcript(running = snapshot.running, sessionId = snapshot.sessionId, turns = turns),
            ),
        )
    }

    private fun writeSetupReport(done: Boolean) {
        val s = _setup.value
        writeAtomically(
            setupFile,
            FILE_JSON.encodeToString(
                SetupReport.serializer(),
                SetupReport(
                    done = done,
                    pass = s.pass == true,
                    host = hostDescription,
                    seccomp = env.seccomp,
                    steps = s.steps.map { StepRecord(it.id, it.status.name, it.detail, it.ms) },
                ),
            ),
        )
    }

    private fun writeAtomically(file: File, text: String) {
        runCatching {
            val tmp = File(file.path + ".tmp")
            tmp.writeText(text)
            tmp.renameTo(file)
        }
    }

    private fun append(item: ChatItem) {
        _chat.update { it.copy(items = it.items + item) }
    }

    private fun rememberSession(id: String) {
        _chat.update { it.copy(sessionId = id) }
    }

    /** A turn that didn't finish the normal way (cancelled, or the guest could not be started). */
    private fun stoppedTurn(prompt: String, model: String, started: Long, cancelled: Boolean) = Turn(
        prompt = prompt,
        model = model,
        exit = 124,
        ms = System.currentTimeMillis() - started,
        sessionId = _chat.value.sessionId,
        cancelled = cancelled,
    )

    /** PRoot's seccomp mode is a property of this device: the choice is kept per build fingerprint. */
    private fun savedSeccomp(): Boolean {
        val saved = prefs.getString(SECCOMP, null) ?: return false
        return saved.substringBeforeLast('=') == LinuxEnvironment.fingerprintKey() && saved.substringAfterLast('=') == "on"
    }

    private fun saveSeccomp(on: Boolean) {
        prefs.edit()
            .putString(SECCOMP, "${LinuxEnvironment.fingerprintKey()}=${if (on) "on" else "off"}")
            .apply()
    }

    private fun log(line: String) {
        Log.i(TAG, line.take(4000))
    }

    private fun uid(): String = "local-${System.nanoTime()}-${uidCounter++}"

    companion object {
        const val TAG = "TubeAgent"

        /** files/agent-chat.json: the conversation, with `running` true while a turn is in progress. */
        const val TRANSCRIPT_FILE = "agent-chat.json"

        /** files/agent-setup.json: the last setup run, with `done` true once it has finished. */
        const val SETUP_FILE = "agent-setup.json"

        private const val PREFS = "agent"
        private const val SECCOMP = "seccomp"

        /** [running] while the setup runs. */
        const val SETUP = "setup"

        /** [running] while the agent works on a message. */
        const val TURN = "turn"
        private const val NEW_SESSION = "new-session"
        private const val WIPE = "wipe"
        private const val MAX_LOG = 600
        private const val MAX_TOOL_OUTPUT = 4_000
    }
}
