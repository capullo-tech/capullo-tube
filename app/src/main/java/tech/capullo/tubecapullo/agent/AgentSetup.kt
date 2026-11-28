package tech.capullo.tubecapullo.agent

import kotlinx.coroutines.CancellationException

enum class StepStatus { PENDING, RUNNING, PASS, WARN, FAIL, SKIP }

data class Step(
    val id: String,
    val title: String,
    val status: StepStatus = StepStatus.PENDING,
    val detail: String = "",
    val ms: Long = 0,
)

/**
 * The bootstrap: Alpine rootfs -> guest boots -> PRoot mode probe -> apk tools -> OpenCode binary.
 * A failed step skips the rest. Running it again continues where it stopped: every step is
 * idempotent.
 */
class AgentSetup(private val env: LinuxEnvironment, private val host: HostInfo) {
    /**
     * Runs every step and returns true when none failed. [onStep] gets each step as its status
     * changes; [saveSeccomp] keeps the PRoot mode the probe decided on.
     */
    suspend fun run(log: (String) -> Unit, onStep: (Step) -> Unit, saveSeccomp: (Boolean) -> Unit): Boolean {
        val steps = PLAN.associate { (id, title) -> id to Step(id, title) }.toMutableMap()

        fun set(id: String, status: StepStatus, detail: String = "", ms: Long = 0) {
            steps[id] = Step(id, steps.getValue(id).title, status, detail, ms)
            onStep(steps.getValue(id))
        }

        var failed = false
        for ((id, _) in PLAN) {
            if (failed) {
                set(id, StepStatus.SKIP, "skipped after an earlier failure")
                continue
            }
            set(id, StepStatus.RUNNING)
            val started = System.currentTimeMillis()
            val (status, detail) = try {
                when (id) {
                    "host" -> stepHost(log)
                    "rootfs" -> {
                        env.bootstrap(log)
                        StepStatus.PASS to Artifacts.rootfs(host.arch!!).id
                    }
                    "guest" -> stepGuest(log)
                    "seccomp" -> stepSeccomp(log, saveSeccomp)
                    "tools" -> stepTools(log)
                    "opencode" -> stepOpencode(log)
                    else -> StepStatus.FAIL to "unknown step"
                }
            } catch (e: CancellationException) {
                set(id, StepStatus.FAIL, "cancelled", System.currentTimeMillis() - started)
                throw e
            } catch (e: Throwable) {
                log("$id: ${e.javaClass.simpleName}: ${e.message}")
                StepStatus.FAIL to (e.message ?: e.javaClass.simpleName)
            }
            set(id, status, detail, System.currentTimeMillis() - started)
            if (status == StepStatus.FAIL) failed = true
        }
        return !failed
    }

    private fun stepHost(log: (String) -> Unit): Pair<StepStatus, String> {
        log(host.describe())
        host.arch
            ?: return StepStatus.FAIL to "unsupported ABI ${host.supportedAbis}: the agent needs arm64-v8a or x86_64"
        env.checkExecutables()
        log("proot: ${env.proot.path}")
        return if (host.kernelMeetsBunMinimum) {
            StepStatus.PASS to "ok"
        } else {
            StepStatus.WARN to "kernel ${host.kernel.raw} < 5.1 (Bun's documented minimum)"
        }
    }

    private suspend fun stepGuest(log: (String) -> Unit): Pair<StepStatus, String> {
        val r = env.runScript("sanity.sh", log, timeoutMs = 120_000, seccompOverride = false)
        return if (r.exitCode == 0 && r.markers["sanity"] == "ok") {
            StepStatus.PASS to "guest runs (${r.elapsedMs} ms)"
        } else {
            StepStatus.FAIL to "sanity check exit ${r.exitCode}"
        }
    }

    /**
     * Decides per device which PRoot mode to use. Each mode must first pass probe.sh (the syscalls
     * apk and OpenCode depend on): either one can be broken on a given kernel. When both work,
     * seccomp wins unless it is clearly slower; the benchmark is noisy on a cold first run.
     */
    private suspend fun stepSeccomp(log: (String) -> Unit, saveSeccomp: (Boolean) -> Unit): Pair<StepStatus, String> {
        suspend fun probe(seccomp: Boolean) = env.runScript("probe.sh", log, timeoutMs = 90_000, seccompOverride = seccomp)
            .let { it.exitCode == 0 && it.markers["probe"] == "ok" }

        val fastWorks = probe(true)
        val slowWorks = probe(false)
        val detail: String
        when {
            fastWorks && slowWorks -> {
                val fast = env.runScript("bench.sh", log, timeoutMs = 300_000, seccompOverride = true, quiet = true)
                val slow = env.runScript("bench.sh", log, timeoutMs = 300_000, seccompOverride = false, quiet = true)
                val fastOk = fast.exitCode == 0 && fast.markers["bench"] == "ok"
                env.seccomp = fastOk && fast.elapsedMs <= slow.elapsedMs * 5 / 4
                detail = when {
                    !fastOk -> "seccomp bench failed (exit ${fast.exitCode}); using ptrace-only"
                    env.seccomp -> "seccomp on: bench ${fast.elapsedMs} ms vs ${slow.elapsedMs} ms ptrace-only"
                    else -> "seccomp is slower here (${fast.elapsedMs} ms vs ${slow.elapsedMs} ms); using ptrace-only"
                }
            }
            fastWorks -> {
                env.seccomp = true
                detail = "seccomp on: ptrace-only fails the syscall probe here"
            }
            slowWorks -> {
                env.seccomp = false
                detail = "seccomp fails the syscall probe; using ptrace-only"
            }
            else -> {
                env.seccomp = false
                detail = "both PRoot modes fail the syscall probe"
            }
        }
        saveSeccomp(env.seccomp)
        log("seccomp: $detail")
        return (if (fastWorks || slowWorks) StepStatus.PASS else StepStatus.WARN) to detail
    }

    private suspend fun stepTools(log: (String) -> Unit): Pair<StepStatus, String> {
        var r = env.runScript("tools.sh", log, timeoutMs = 30 * 60_000L)
        if (r.exitCode != 0 || r.markers["tools"] != "ok") {
            // The other PRoot mode may work where this one doesn't (e.g. a syscall one of them mishandles).
            val other = !env.seccomp
            log("apk failed with seccomp=${env.seccomp}; retrying with seccomp=$other and keeping that setting")
            env.seccomp = other
            r = env.runScript("tools.sh", log, timeoutMs = 30 * 60_000L)
        }
        return if (r.exitCode == 0 && r.markers["tools"] == "ok") {
            StepStatus.PASS to "installed (${r.elapsedMs / 1000}s, seccomp ${if (env.seccomp) "on" else "off"})"
        } else {
            StepStatus.FAIL to "apk exit ${r.exitCode}"
        }
    }

    private suspend fun stepOpencode(log: (String) -> Unit): Pair<StepStatus, String> {
        env.installOpencode(log)
        env.dropSeeds()
        val r = env.run(listOf("/usr/local/bin/opencode", "--version"), log, timeoutMs = 180_000)
        val version = r.lines.lastOrNull { it.isNotBlank() }?.trim().orEmpty()
        if (r.exitCode == 0 && version == Artifacts.OPENCODE_VERSION) {
            return StepStatus.PASS to "opencode $version starts (${r.elapsedMs} ms)"
        }
        val hint = if (!host.kernelMeetsBunMinimum) " (kernel ${host.kernel.raw} is below Bun's 5.1 minimum)" else ""
        return StepStatus.FAIL to "opencode --version exit ${r.exitCode}: '${version.take(120)}'$hint"
    }

    companion object {
        val PLAN = listOf(
            "host" to "Host check",
            "rootfs" to "Alpine rootfs",
            "guest" to "Guest boots",
            "seccomp" to "PRoot seccomp probe",
            "tools" to "apk: bash, ripgrep, git",
            "opencode" to "OpenCode binary",
        )
    }
}
