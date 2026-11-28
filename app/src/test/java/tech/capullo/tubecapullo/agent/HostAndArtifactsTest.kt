package tech.capullo.tubecapullo.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostAndArtifactsTest {
    @Test
    fun `kernel versions compare on major and minor`() {
        val k = KernelVersion.parse("3.18.94+")

        assertEquals(3, k.major)
        assertEquals(18, k.minor)
        assertEquals(94, k.patch)
        assertFalse(k.atLeast(5, 1))
        assertTrue(KernelVersion.parse("5.10.198-android12-9-00085-g2a5e1d2").atLeast(5, 1))
        assertTrue(KernelVersion.parse("6.1.0").atLeast(5, 1))
        assertFalse(KernelVersion.parse("5.0.21").atLeast(5, 1))
        assertEquals(0, KernelVersion.parse("garbage").major)
    }

    @Test
    fun `the guest architecture follows the ABI the installer extracted`() {
        assertEquals(GuestArch.AARCH64, GuestArch.fromNativeLibraryDir("/data/app/~~x/tech.capullo.tubecapullo-y/lib/arm64"))
        assertEquals(GuestArch.X86_64, GuestArch.fromNativeLibraryDir("/data/app/tech.capullo.tubecapullo-1/lib/x86_64/"))
        assertNull("a 32-bit device has no guest", GuestArch.fromNativeLibraryDir("/data/app/x-1/lib/arm"))
    }

    @Test
    fun `every download is pinned with a checksum and named after its architecture`() {
        for (arch in GuestArch.entries) {
            val rootfs = Artifacts.rootfs(arch)
            val opencode = Artifacts.opencode(arch)

            assertTrue(rootfs.url, rootfs.url.endsWith(rootfs.fileName))
            assertEquals(64, rootfs.sha256.length)
            assertTrue(rootfs.fileName.contains(arch.alpine))

            assertTrue(opencode.url.endsWith("/v${Artifacts.OPENCODE_VERSION}/opencode-linux-${arch.opencode}.tar.gz"))
            assertEquals(64, opencode.sha256.length)
            assertTrue(opencode.fileName.contains(arch.opencode))
        }
    }

    @Test
    fun `the rootfs is Alpine's mini root filesystem on its release branch`() {
        val aarch64 = Artifacts.rootfs(GuestArch.AARCH64)

        assertEquals("alpine-minirootfs-${Artifacts.ALPINE_VERSION}-aarch64.tar.gz", aarch64.fileName)
        assertTrue(
            aarch64.url,
            aarch64.url.startsWith("https://dl-cdn.alpinelinux.org/alpine/v"),
        )
    }

    @Test
    fun `markers take the last value of each key and ignore other lines`() {
        val m = GuestMarkers.parse(
            listOf(
                "noise",
                "TUBECAPULLO:probe=fail",
                "TUBECAPULLO:host_pkg=package:/data/app/x=y/base.apk",
                "TUBECAPULLO:probe=ok",
                "TUBECAPULLO:bad",
            ),
        )

        assertEquals("ok", m["probe"])
        assertEquals("package:/data/app/x=y/base.apk", m["host_pkg"])
        assertEquals(2, m.size)
    }
}
