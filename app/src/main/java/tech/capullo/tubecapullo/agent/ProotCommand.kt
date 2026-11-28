package tech.capullo.tubecapullo.agent

import java.io.File

/**
 * Builds the argv + environment that run a command inside the guest rootfs through PRoot.
 *
 *  - `--kill-on-exit`: PRoot otherwise lives as long as any tracee, and guest daemons (opencode
 *    serve, git...) would keep it, and the app's process budget, alive forever.
 *  - `--link2symlink`: Android's app sandbox forbids link(2) in many places; apk needs it.
 *  - `-0`: fake uid 0 so apk works.
 *  - `/dev`, `/proc`, `/sys` come from the host so networking and ptys work; [fakeProcFiles]
 *    replace /proc entries that Android's SELinux policy hides from apps (e.g. /proc/stat,
 *    /proc/loadavg), which some runtimes read at startup.
 *  - `PROOT_LOADER` points at the loader shipped as libprootloader.so (exec-able at targetSdk>=29).
 *  - `seccomp`: PRoot's seccomp-filter fast path traps only path-carrying syscalls instead of
 *    all of them. It is much faster but broken on some kernels, so it is probed per device;
 *    when false, `PROOT_NO_SECCOMP=1` forces plain ptrace.
 *
 * A pure function of its inputs so it can be unit tested off-device.
 */
data class ProotCommand(val argv: List<String>, val environment: Map<String, String>) {
    companion object {
        const val GUEST_PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

        fun build(
            proot: File,
            loader: File,
            rootfs: File,
            prootTmp: File,
            guestArgv: List<String>,
            seccomp: Boolean,
            guestCwd: String = "/root",
            fakeProcFiles: Map<String, File> = emptyMap(),
            extraEnv: Map<String, String> = emptyMap(),
        ): ProotCommand {
            require(guestArgv.isNotEmpty()) { "guestArgv must not be empty" }
            require(guestCwd.startsWith("/")) { "guestCwd must be absolute" }
            val argv = buildList {
                add(proot.absolutePath)
                add("--kill-on-exit")
                add("--link2symlink")
                add("-0")
                add("-r")
                add(rootfs.absolutePath)
                for (host in listOf("/dev", "/proc", "/sys")) {
                    add("-b")
                    add(host)
                }
                // No /dev/shm on Android; POSIX shm users (python multiprocessing, some JS runtimes) need one.
                add("-b")
                add("${File(rootfs, "tmp").absolutePath}:/dev/shm")
                for ((guest, file) in fakeProcFiles.toSortedMap()) {
                    require(guest.startsWith("/proc/")) { "fake proc file must live under /proc: $guest" }
                    add("-b")
                    add("${file.absolutePath}:$guest")
                }
                add("-w")
                add(guestCwd)
                addAll(guestArgv)
            }
            val env = linkedMapOf(
                "HOME" to "/root",
                "USER" to "root",
                "LOGNAME" to "root",
                "SHELL" to "/bin/bash",
                "PATH" to GUEST_PATH,
                "LANG" to "C.UTF-8",
                "TERM" to "xterm-256color",
                "TMPDIR" to "/tmp",
                "PROOT_TMP_DIR" to prootTmp.absolutePath,
                "PROOT_LOADER" to loader.absolutePath,
            )
            if (!seccomp) env["PROOT_NO_SECCOMP"] = "1"
            env.putAll(extraEnv)
            return ProotCommand(argv, env)
        }
    }
}
