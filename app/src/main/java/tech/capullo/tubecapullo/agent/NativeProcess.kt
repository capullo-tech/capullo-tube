package tech.capullo.tubecapullo.agent

import android.os.ParcelFileDescriptor
import java.io.InputStream
import java.io.OutputStream

/**
 * A child process started by libtubecapullo_agent's fork/exec: its own session and process group
 * (so [kill] reaches every daemon it started), clean signal state, and optionally a PTY.
 */
class NativeProcess private constructor(val pid: Int, stdinFd: Int, outputFd: Int, val isPty: Boolean) {
    private val masterFd = if (isPty) outputFd else -1
    val stdin: OutputStream = ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.adoptFd(stdinFd))
    val output: InputStream = ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.adoptFd(outputFd))

    @Volatile
    private var exitCode: Int? = null

    /** Blocks until the process exits; returns its status (128+N if killed by signal N). */
    fun waitFor(): Int {
        exitCode?.let { return it }
        synchronized(this) {
            exitCode?.let { return it }
            return nativeWait(pid, false).also { exitCode = it }
        }
    }

    /** The exit status, or null while still running. */
    fun exitCodeOrNull(): Int? {
        exitCode?.let { return it }
        synchronized(this) {
            exitCode?.let { return it }
            val status = nativeWait(pid, true)
            if (status == STILL_RUNNING) return null
            exitCode = status
            return status
        }
    }

    val isAlive: Boolean get() = exitCodeOrNull() == null

    /** Signals the whole process group (default SIGKILL). */
    fun kill(signal: Int = 9) {
        if (exitCode == null) nativeKill(pid, signal)
    }

    fun resize(rows: Int, cols: Int) {
        if (masterFd >= 0) nativeResize(masterFd, rows, cols)
    }

    companion object {
        private const val STILL_RUNNING = -2

        init {
            System.loadLibrary("tubecapullo_agent")
        }

        fun start(
            argv: List<String>,
            environment: Map<String, String>,
            cwd: String,
            pty: Boolean = false,
            rows: Int = 40,
            cols: Int = 120,
        ): NativeProcess {
            val fds = nativeSpawn(
                argv.toTypedArray(),
                environment.map { (k, v) -> "$k=$v" }.toTypedArray(),
                cwd,
                pty,
                rows,
                cols,
            )
            return NativeProcess(fds[0], fds[1], fds[2], pty)
        }

        @JvmStatic
        private external fun nativeSpawn(
            argv: Array<String>,
            env: Array<String>,
            cwd: String,
            pty: Boolean,
            rows: Int,
            cols: Int,
        ): IntArray

        @JvmStatic
        private external fun nativeWait(pid: Int, noHang: Boolean): Int

        @JvmStatic
        private external fun nativeKill(pid: Int, signal: Int): Int

        @JvmStatic
        private external fun nativeResize(fd: Int, rows: Int, cols: Int)
    }
}
