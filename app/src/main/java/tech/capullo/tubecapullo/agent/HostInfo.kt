package tech.capullo.tubecapullo.agent

import android.content.Context
import android.os.Build
import android.system.Os
import android.system.OsConstants

/** Facts about the Android host that decide how the guest is set up. */
data class HostInfo(
    val api: Int,
    val release: String,
    val device: String,
    val supportedAbis: List<String>,
    val arch: GuestArch?,
    val kernel: KernelVersion,
    val pageSize: Long,
    val nativeLibraryDir: String,
) {
    /** Bun (which OpenCode is compiled with) documents Linux 5.1 as its minimum kernel. */
    val kernelMeetsBunMinimum: Boolean get() = kernel.atLeast(5, 1)

    fun describe(): String = "Android $release (API $api), $device, ABIs ${supportedAbis.joinToString()}, " +
        "guest ${arch?.alpine ?: "unsupported"}, kernel ${kernel.raw}, page ${pageSize / 1024} KiB"

    companion object {
        fun detect(context: Context): HostInfo {
            val libDir = context.applicationInfo.nativeLibraryDir
            return HostInfo(
                api = Build.VERSION.SDK_INT,
                release = Build.VERSION.RELEASE,
                device = "${Build.MANUFACTURER} ${Build.MODEL}",
                supportedAbis = Build.SUPPORTED_ABIS.toList(),
                arch = GuestArch.fromNativeLibraryDir(libDir),
                kernel = KernelVersion.parse(Os.uname().release),
                pageSize = Os.sysconf(OsConstants._SC_PAGESIZE),
                nativeLibraryDir = libDir,
            )
        }
    }
}

data class KernelVersion(val raw: String, val major: Int, val minor: Int, val patch: Int) {
    fun atLeast(major: Int, minor: Int): Boolean = this.major > major || (this.major == major && this.minor >= minor)

    companion object {
        private val PATTERN = Regex("""^(\d+)\.(\d+)(?:\.(\d+))?""")

        fun parse(release: String): KernelVersion {
            val m = PATTERN.find(release.trim()) ?: return KernelVersion(release, 0, 0, 0)
            return KernelVersion(
                raw = release,
                major = m.groupValues[1].toInt(),
                minor = m.groupValues[2].toInt(),
                patch = m.groupValues[3].toIntOrNull() ?: 0,
            )
        }
    }
}
