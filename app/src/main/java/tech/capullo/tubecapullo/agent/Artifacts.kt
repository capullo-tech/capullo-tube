package tech.capullo.tubecapullo.agent

/** A pinned download: the SHA-256 is checked before anything is extracted or executed. */
data class Artifact(val id: String, val url: String, val sha256: String, val fileName: String)

/** Guest CPU architecture, derived from the ABI whose native libraries the installer extracted. */
enum class GuestArch(val alpine: String, val opencode: String) {
    AARCH64("aarch64", "arm64-musl"),
    X86_64("x86_64", "x64-baseline-musl"),
    ;

    companion object {
        /** `nativeLibraryDir` ends in `/arm64` or `/x86_64` (lib/<isa> inside the app's install dir). */
        fun fromNativeLibraryDir(path: String): GuestArch? = when (path.trimEnd('/').substringAfterLast('/')) {
            "arm64" -> AARCH64
            "x86_64" -> X86_64
            else -> null
        }
    }
}

object Artifacts {
    const val ALPINE_VERSION = "3.24.4"
    const val OPENCODE_VERSION = "1.19.6"

    /** Alpine's mini root filesystem: about 4 MB to download, 8.5 MB on disk. */
    fun rootfs(arch: GuestArch): Artifact {
        val sha = when (arch) {
            GuestArch.AARCH64 -> "4b14c18f7e90a063b61462ea1462a5732c154bf6adad594974fe6487cd98a8de"
            GuestArch.X86_64 -> "cdaa38cb8de3537967ee5b6c9b6cd00cc962da2b018e6eea48696bb274923012"
        }
        val file = "alpine-minirootfs-$ALPINE_VERSION-${arch.alpine}.tar.gz"
        val branch = "v" + ALPINE_VERSION.substringBeforeLast('.')
        return Artifact(
            id = "alpine-minirootfs-$ALPINE_VERSION-${arch.alpine}",
            url = "https://dl-cdn.alpinelinux.org/alpine/$branch/releases/${arch.alpine}/$file",
            sha256 = sha,
            fileName = file,
        )
    }

    /**
     * OpenCode's single-file Bun build for musl, the libc Alpine uses. The x64 *baseline* build
     * doesn't require AVX2, which emulators and older x86 devices don't always expose.
     */
    fun opencode(arch: GuestArch): Artifact {
        val sha = when (arch) {
            GuestArch.AARCH64 -> "45407388777dfc1894591c9727c169f202ad92c75757038950630a0fbb12ca97"
            GuestArch.X86_64 -> "bc6b0d702163d859161ee8e43ea3f16d1bd43b305ac7ce17742eb01ba72489f3"
        }
        val asset = "opencode-linux-${arch.opencode}.tar.gz"
        return Artifact(
            id = "opencode-$OPENCODE_VERSION-${arch.opencode}",
            url = "https://github.com/anomalyco/opencode/releases/download/v$OPENCODE_VERSION/$asset",
            sha256 = sha,
            fileName = "opencode-$OPENCODE_VERSION-linux-${arch.opencode}.tar.gz",
        )
    }
}
