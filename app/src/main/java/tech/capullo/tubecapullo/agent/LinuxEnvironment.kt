package tech.capullo.tubecapullo.agent

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

private val PRETTY_JSON = Json { prettyPrint = true }

/**
 * A private Alpine Linux userland in the app's data directory, executed through PRoot.
 *
 * Layout (all app-private):
 *   files/linux/alpine     the rootfs (guest /)
 *   files/linux/fakeproc   stand-ins for /proc files SELinux hides from apps
 *   files/seed, <external files>/seed   optional pre-placed artifacts (see Downloader)
 *   cache/proot-tmp        PRoot's own scratch space
 */
class LinuxEnvironment(private val context: Context, val host: HostInfo, http: OkHttpClient) {
    private val fs: PosixFs = AndroidPosixFs
    private val libDir = File(host.nativeLibraryDir)
    val proot = File(libDir, "libproot.so")
    val loader = File(libDir, "libprootloader.so")
    val runtimeDir = File(context.filesDir, "linux")
    val rootfs = File(runtimeDir, "alpine")
    private val fakeProcDir = File(runtimeDir, "fakeproc")
    private val marker = File(rootfs, ".tubecapullo-rootfs")
    private val prootTmp = File(context.cacheDir, "proot-tmp")

    /** App-private, plus the app's external files dir (writable by `adb push` on every API level). */
    private val seedDirs by lazy {
        listOfNotNull(File(context.filesDir, "seed"), context.getExternalFilesDir("seed"))
    }
    private val downloader by lazy { Downloader(http, File(context.cacheDir, "downloads"), seedDirs) }

    /** Whether PRoot's seccomp fast path is used; decided by AgentSetup's probe. */
    @Volatile
    var seccomp: Boolean = false

    private val arch: GuestArch
        get() = host.arch ?: throw IOException("unsupported ABI (${host.supportedAbis.joinToString()}); need arm64-v8a or x86_64")

    /** Checks a regular file: `bin/sh` is a symlink to `/bin/busybox`, which dangles outside the guest. */
    val isBootstrapped: Boolean
        get() = File(rootfs, "bin/busybox").isFile && marker.readTextOrNull() == Artifacts.rootfs(arch).id

    val opencodeBinary: File get() = File(rootfs, "usr/local/bin/opencode")
    private val opencodeMarker: File get() = File(rootfs, "usr/local/lib/tubecapullo-opencode-version")

    val isOpencodeInstalled: Boolean
        get() = opencodeBinary.isFile && opencodeMarker.readTextOrNull() == Artifacts.opencode(arch).id

    fun checkExecutables() {
        for (f in listOf(proot, loader)) {
            if (!f.isFile) throw IOException("${f.path} missing: the APK's native libraries were not extracted")
        }
        if (!proot.canExecute()) throw IOException("${proot.path} is not executable")
    }

    /** Downloads (or takes from seed), verifies and unpacks the Alpine rootfs. Idempotent. */
    suspend fun bootstrap(log: (String) -> Unit) = withContext(Dispatchers.IO) {
        checkExecutables()
        val artifact = Artifacts.rootfs(arch)
        if (isBootstrapped) {
            log("rootfs present (${artifact.id})")
            return@withContext
        }
        val archive = downloader.fetch(artifact, log)
        val staging = File(runtimeDir, "alpine.installing")
        FileTrees.deleteTree(staging, fs)
        log("extracting ${archive.name}")
        val stats = Tar.extractTarGz(archive, staging, fs)
        log("  ${stats.files} files, ${stats.dirs} dirs, ${stats.symlinks} symlinks, ${stats.hardlinks} hard links")
        File(staging, ".tubecapullo-rootfs").writeText(artifact.id)
        FileTrees.deleteTree(rootfs, fs)
        if (!staging.renameTo(rootfs)) throw IOException("could not activate rootfs")
        archive.delete()
    }

    /** Extracts the OpenCode binary straight into the guest. Idempotent. */
    suspend fun installOpencode(log: (String) -> Unit) = withContext(Dispatchers.IO) {
        val artifact = Artifacts.opencode(arch)
        if (isOpencodeInstalled) {
            log("opencode present (${artifact.id})")
            return@withContext
        }
        val archive = downloader.fetch(artifact, log)
        val staged = File(opencodeBinary.parentFile, ".opencode.installing")
        staged.parentFile?.mkdirs()
        var found = false
        java.util.zip.GZIPInputStream(archive.inputStream().buffered(1 shl 16)).use { gz ->
            Tar.read(gz) { entry, data ->
                if (!found && entry.type in "0\u0000" && entry.name.removePrefix("./") == "opencode") {
                    staged.outputStream().use { data.copyTo(it, 1 shl 16) }
                    found = true
                }
            }
        }
        if (!found) throw IOException("${archive.name} has no 'opencode' binary")
        fs.chmod(staged, 0x1ED) // 0755
        if (!staged.renameTo(opencodeBinary)) throw IOException("could not move opencode into place")
        opencodeMarker.parentFile?.mkdirs()
        opencodeMarker.writeText(artifact.id)
        archive.delete()
        log("installed ${artifact.id} (${opencodeBinary.length() / 1_000_000} MB)")
    }

    /** Host-side writes into the guest that don't depend on settings, refreshed before every launch. */
    fun refreshGuest() {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val dns = runCatching {
            cm?.getLinkProperties(cm.activeNetwork)?.dnsServers.orEmpty().mapNotNull { it.hostAddress?.substringBefore('%') }
        }.getOrDefault(emptyList()).ifEmpty { listOf("8.8.8.8", "1.1.1.1") }
        File(rootfs, "etc/resolv.conf").apply {
            if (fs.existsNoFollow(this)) delete()
            writeText(dns.joinToString("\n", postfix = "\n") { "nameserver $it" })
        }
        File(rootfs, "etc/hosts").writeText("127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n")
        // /tmp is scratch: the last run's leftovers (Bun unpacks its native modules there) are dropped.
        File(rootfs, "tmp").listFiles()?.forEach { FileTrees.deleteTree(it, fs) }
        File(rootfs, "tmp").mkdirs()
        prootTmp.mkdirs()
        // Guest scripts from the APK assets. Executable: OpenCode starts one of them as a shell.
        val scripts = File(rootfs, "opt/tubecapullo").apply { mkdirs() }
        context.assets.list("guest").orEmpty().forEach { name ->
            val file = File(scripts, name)
            context.assets.open("guest/$name").use { input -> file.outputStream().use(input::copyTo) }
            fs.chmod(file, 0x1ED) // 0755
        }
        val work = File(rootfs, "root/work").apply { mkdirs() }
        File(work, "AGENTS.md").writeText(agentsMd())
    }

    /**
     * Writes OpenCode's config for [model] (an OpenCode model id, or null for its default).
     * [mcp] is this app's tool endpoint for the turn, or null when it could not be opened.
     */
    fun configureOpencode(model: String?, mcp: McpEndpoint? = null) {
        val config = File(rootfs, "root/.config/opencode").apply { mkdirs() }
        File(config, "opencode.json").writeText(opencodeConfig(model, mcp))
    }

    /** The app's MCP endpoint as the guest reaches it: loopback URL and one-time bearer token. */
    data class McpEndpoint(val url: String, val token: String)

    private fun opencodeConfig(model: String?, mcp: McpEndpoint?): String {
        val config = buildJsonObject {
            put("\$schema", "https://opencode.ai/config.json")
            put("autoupdate", false)
            put("share", "disabled")
            // The bash tool's shell (assets/guest/tool-shell.sh): bash, since Alpine's /bin/sh is
            // BusyBox ash, plus the pause that keeps a short command's output from being lost.
            put("shell", TOOL_SHELL)
            put(
                "permission",
                buildJsonObject {
                    for (tool in listOf("bash", "edit", "read", "webfetch", "external_directory")) put(tool, "allow")
                    // The app's own tools (capullo_search, capullo_play_radio, capullo_now_playing):
                    // every MCP call asks, and `opencode run` rejects every ask unless allowed here.
                    put("capullo_*", "allow")
                },
            )
            if (mcp != null) {
                put(
                    "mcp",
                    buildJsonObject {
                        put(
                            "capullo",
                            buildJsonObject {
                                put("type", "remote")
                                put("url", mcp.url)
                                putJsonObject("headers") { put("authorization", "Bearer ${mcp.token}") }
                                put("oauth", false)
                                put("timeout", MCP_TIMEOUT_MS)
                            },
                        )
                    },
                )
            }
            // OpenCode otherwise spends a model call naming every new session.
            put("agent", buildJsonObject { put("title", buildJsonObject { put("disable", true) }) })
            model?.let { put("model", it) }
        }
        return PRETTY_JSON.encodeToString(JsonObject.serializer(), config) + "\n"
    }

    private fun agentsMd(): String = """
        # Environment

        Alpine Linux ${Artifacts.ALPINE_VERSION} (musl, PRoot) inside the CapulloTube app on ${host.device}, Android ${host.release} (API ${host.api}).
        No systemd, Docker or KVM; `apk add <package>` works. You run on a phone, with a phone's memory and
        battery: prefer small installs and short commands.

        # The app's tools

        When they are listed, `capullo_search`, `capullo_play_radio` and `capullo_now_playing` act on the
        CapulloTube app itself (search YouTube, start a radio from a song, read what plays). Use them for
        anything about the music instead of shell commands. If `capullo_play_radio` says the app refused
        to start playback, tell the user to bring CapulloTube to the front and try again.

        # When things go wrong

        - A command that needs a tool you don't have: `apk add` it first; it takes seconds.
        - Long installs can exceed the bash tool's default timeout: pass a larger `timeout` to the tool.
        - Never stop, clear or uninstall the CapulloTube app (`tech.capullo.tubecapullo`): it hosts this system.
    """.trimIndent() + "\n"

    /** Files under /proc that apps can't read on newer Android; returns guest path -> stand-in. */
    private fun fakeProcFiles(): Map<String, File> {
        val standIns = mapOf(
            "/proc/loadavg" to "0.12 0.07 0.02 2/165 765\n",
            "/proc/stat" to buildString {
                append("cpu  1957 0 2877 93280 262 342 254 87 0 0\n")
                repeat(Runtime.getRuntime().availableProcessors()) { append("cpu$it 489 0 719 23320 65 85 63 21 0 0\n") }
                append("intr 0\nctxt 0\nbtime 0\nprocesses 0\nprocs_running 1\nprocs_blocked 0\n")
            },
            "/proc/uptime" to "124.08 932.80\n",
            "/proc/vmstat" to "nr_free_pages 1000\n",
        )
        fakeProcDir.mkdirs()
        val out = linkedMapOf<String, File>()
        for ((guest, content) in standIns) {
            val readable = runCatching { File(guest).inputStream().use { it.read() } }.isSuccess
            if (readable) continue
            val f = File(fakeProcDir, guest.removePrefix("/proc/"))
            if (f.readTextOrNull() != content.trim()) f.writeText(content)
            out[guest] = f
        }
        return out
    }

    data class RunResult(val exitCode: Int, val lines: List<String>, val elapsedMs: Long) {
        val markers: Map<String, String> by lazy { GuestMarkers.parse(lines) }
    }

    /** Runs `/bin/sh [script]` (a file under /opt/tubecapullo) inside the guest. */
    suspend fun runScript(
        script: String,
        log: (String) -> Unit,
        env: Map<String, String> = emptyMap(),
        timeoutMs: Long = 30 * 60_000L,
        seccompOverride: Boolean? = null,
        quiet: Boolean = false,
        idleTimeoutMs: Long = 0,
        abortWhen: ((String) -> Boolean)? = null,
    ): RunResult = run(
        listOf("/bin/sh", "/opt/tubecapullo/$script"),
        log,
        env,
        timeoutMs,
        seccompOverride,
        quiet = quiet,
        idleTimeoutMs = idleTimeoutMs,
        abortWhen = abortWhen,
    )

    /**
     * Runs [guestArgv] inside the guest, streaming merged stdout/stderr lines to [log]. Exit code
     * 124 means the run was killed (timeout, idle or abort), matching coreutils `timeout`.
     */
    suspend fun run(
        guestArgv: List<String>,
        log: (String) -> Unit,
        env: Map<String, String> = emptyMap(),
        timeoutMs: Long = 30 * 60_000L,
        seccompOverride: Boolean? = null,
        guestCwd: String = "/root",
        quiet: Boolean = false,
        /** When > 0, kill the run if it prints nothing for this long (e.g. a hung model request). */
        idleTimeoutMs: Long = 0,
        /** Kill the run as soon as an output line matches (e.g. a fatal error that the program retries forever). */
        abortWhen: ((String) -> Boolean)? = null,
    ): RunResult = withContext(Dispatchers.IO) {
        if (!isBootstrapped) throw IOException("Linux environment is not bootstrapped")
        refreshGuest()
        val command = ProotCommand.build(
            proot = proot,
            loader = loader,
            rootfs = rootfs,
            prootTmp = prootTmp,
            guestArgv = guestArgv,
            seccomp = seccompOverride ?: seccomp,
            guestCwd = guestCwd,
            fakeProcFiles = fakeProcFiles(),
            extraEnv = env,
        )
        val started = System.nanoTime()
        val process = NativeProcess.start(command.argv, command.environment, context.filesDir.absolutePath)
        process.stdin.close() // guest commands get EOF on stdin
        val lines = Collections.synchronizedList(ArrayList<String>())
        val lastOutput = AtomicLong(System.currentTimeMillis())
        val aborted = AtomicBoolean(false)
        val reader = thread(name = "proot-output", isDaemon = true) {
            runCatching {
                process.output.bufferedReader().forEachLine { raw ->
                    val line = raw.trimEnd('\r')
                    lastOutput.set(System.currentTimeMillis())
                    lines += line
                    if (abortWhen != null && !aborted.get() && abortWhen(line)) aborted.set(true)
                    if (!quiet) log(line)
                }
            }
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        var exit: Int? = null
        try {
            while (exit == null) {
                ensureActive()
                exit = process.exitCodeOrNull()
                if (exit == null) {
                    val idle = idleTimeoutMs > 0 && System.currentTimeMillis() - lastOutput.get() > idleTimeoutMs
                    if (System.currentTimeMillis() > deadline || idle || aborted.get()) {
                        log(
                            when {
                                aborted.get() -> "stopping: fatal error in the output"
                                idle -> "no output for ${idleTimeoutMs / 1000}s; killing the guest process group"
                                else -> "timed out after ${timeoutMs / 1000}s; killing the guest process group"
                            },
                        )
                        process.kill()
                        process.waitFor()
                        exit = 124
                    } else {
                        Thread.sleep(100)
                    }
                }
            }
        } finally {
            if (exit == null) {
                process.kill()
                process.waitFor()
            }
            reader.join(3_000)
        }
        RunResult(exit, ArrayList(lines), (System.nanoTime() - started) / 1_000_000)
    }

    /**
     * Runs [block] with [authJson] (OpenCode's auth store: a provider's API key) in place, then
     * removes it again (even on failure or cancellation). The key never goes into environment
     * variables, which every command the agent runs would inherit.
     */
    suspend fun <T> withModelCredentials(authJson: String?, block: suspend () -> T): T {
        val auth = File(rootfs, "root/.local/share/opencode/auth.json")
        auth.parentFile?.mkdirs()
        if (authJson != null) {
            auth.delete()
            auth.writeText(authJson)
            AndroidPosixFs.chmod(auth, 0x180) // 0600
        } else {
            auth.delete()
        }
        return try {
            block()
        } finally {
            auth.delete()
        }
    }

    fun writeAgentPrompt(prompt: String) {
        File(rootfs, "root/work").mkdirs()
        File(rootfs, "root/work/.tubecapullo-prompt").writeText(prompt)
    }

    suspend fun wipe(log: (String) -> Unit) = withContext(Dispatchers.IO) {
        log("deleting ${runtimeDir.path}")
        FileTrees.deleteTree(runtimeDir, fs)
        FileTrees.deleteTree(prootTmp, fs)
    }

    /** Seed files are single-use: drop them once installed to give the space back. */
    fun dropSeeds() {
        seedDirs.forEach { dir -> dir.listFiles()?.forEach { it.delete() } }
    }

    companion object {
        /** The bash tool's shell inside the guest (assets/guest/tool-shell.sh). */
        const val TOOL_SHELL = "/opt/tubecapullo/tool-shell.sh"

        /** Per-request MCP timeout: a YouTube search or a radio start can take several seconds. */
        private const val MCP_TIMEOUT_MS = 60_000

        fun fingerprintKey(): String = "${Build.FINGERPRINT}|${Build.VERSION.SDK_INT}"
    }
}

internal fun File.readTextOrNull(): String? = runCatching { readText().trim() }.getOrNull()

/** `TUBECAPULLO:key=value` lines printed by the guest scripts. Later values win. */
object GuestMarkers {
    const val PREFIX = "TUBECAPULLO:"

    fun parse(lines: List<String>): Map<String, String> {
        val out = linkedMapOf<String, String>()
        for (line in lines) {
            if (!line.startsWith(PREFIX)) continue
            val body = line.removePrefix(PREFIX)
            val eq = body.indexOf('=')
            if (eq <= 0) continue
            out[body.substring(0, eq)] = body.substring(eq + 1).trim()
        }
        return out
    }
}
