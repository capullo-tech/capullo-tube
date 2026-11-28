package tech.capullo.tubecapullo.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ProotCommandTest {
    private fun build(seccomp: Boolean, fake: Map<String, File> = emptyMap()) = ProotCommand.build(
        proot = File("/lib/libproot.so"),
        loader = File("/lib/libprootloader.so"),
        rootfs = File("/data/files/linux/alpine"),
        prootTmp = File("/data/cache/proot-tmp"),
        guestArgv = listOf("/bin/sh", "/opt/tubecapullo/probe.sh"),
        seccomp = seccomp,
        fakeProcFiles = fake,
        extraEnv = mapOf("TUBECAPULLO_MODEL" to "opencode/big-pickle"),
    )

    @Test
    fun `the guest command follows the root, the host bindings and the working directory`() {
        val c = build(seccomp = true, fake = mapOf("/proc/stat" to File("/data/fake/stat")))

        assertEquals("/lib/libproot.so", c.argv[0])
        assertTrue(c.argv.containsAll(listOf("--kill-on-exit", "--link2symlink", "-0")))
        assertEquals("/data/files/linux/alpine", c.argv[c.argv.indexOf("-r") + 1])
        for (host in listOf("/dev", "/proc", "/sys")) {
            assertTrue("binds $host", c.argv.windowed(2).contains(listOf("-b", host)))
        }
        assertTrue(c.argv.windowed(2).contains(listOf("-b", "/data/files/linux/alpine/tmp:/dev/shm")))
        assertTrue(c.argv.windowed(2).contains(listOf("-b", "/data/fake/stat:/proc/stat")))
        assertEquals(listOf("-w", "/root", "/bin/sh", "/opt/tubecapullo/probe.sh"), c.argv.takeLast(4))
    }

    @Test
    fun `the seccomp fast path is switched off only by PROOT_NO_SECCOMP`() {
        assertFalse(build(seccomp = true).environment.containsKey("PROOT_NO_SECCOMP"))
        assertEquals("1", build(seccomp = false).environment["PROOT_NO_SECCOMP"])
    }

    @Test
    fun `the guest gets a root home, Alpine's PATH and the loader`() {
        val e = build(seccomp = false).environment

        assertEquals("/lib/libprootloader.so", e["PROOT_LOADER"])
        assertEquals("/root", e["HOME"])
        assertEquals("root", e["USER"])
        assertEquals("/bin/bash", e["SHELL"])
        assertEquals("/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin", e["PATH"])
        assertEquals("opencode/big-pickle", e["TUBECAPULLO_MODEL"])
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a stand-in for a file outside proc is rejected`() {
        build(seccomp = false, fake = mapOf("/etc/passwd" to File("/x")))
    }
}
