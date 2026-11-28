package tech.capullo.tubecapullo.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class TarTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun extract(builder: TarBuilder): Pair<File, Tar.Stats> {
        val dest = tmp.newFolder("root")
        return dest to Tar.extract(builder.bytes().inputStream(), dest, NioPosixFs)
    }

    @Test
    fun `extracts files, directories, symlinks and hard links`() {
        val (root, stats) = extract(
            TarBuilder()
                .dir("./usr/")
                .dir("./usr/bin/")
                .file("./usr/bin/busybox", "#!sh", mode = 0x1ED)
                .symlink("./bin/sh", "/bin/busybox")
                .symlink("./etc/ssl/cert.pem", "certs/ca-certificates.crt")
                .hardlink("./usr/bin/sh", "./usr/bin/busybox"),
        )

        assertEquals("#!sh", File(root, "usr/bin/busybox").readText())
        assertTrue("an executable keeps its x bits", File(root, "usr/bin/busybox").canExecute())
        assertEquals(
            "/bin/busybox",
            Files.readSymbolicLink(File(root, "bin/sh").toPath()).toString(),
        )
        assertEquals(
            "certs/ca-certificates.crt",
            Files.readSymbolicLink(File(root, "etc/ssl/cert.pem").toPath()).toString(),
        )
        assertFalse("a hard link becomes a copy", Files.isSymbolicLink(File(root, "usr/bin/sh").toPath()))
        assertEquals("#!sh", File(root, "usr/bin/sh").readText())
        assertEquals(Tar.Stats(files = 1, dirs = 2, symlinks = 2, hardlinks = 1), stats)
    }

    @Test
    fun `reads GNU long names and pax paths`() {
        val long = "usr/share/" + "x".repeat(150) + "/file.txt"
        val (root, _) = extract(TarBuilder().longName(long, "long").paxPath("usr/lib/pax-named", "pax"))

        assertEquals("long", File(root, long).readText())
        assertEquals("pax", File(root, "usr/lib/pax-named").readText())
        assertFalse("the placeholder name is replaced by the pax path", File(root, "short-name").exists())
    }

    @Test(expected = IOException::class)
    fun `refuses a path that leaves the destination`() {
        extract(TarBuilder().file("../evil", "x"))
    }

    @Test
    fun `refuses to write through a symlinked parent`() {
        val outside = tmp.newFolder("outside")
        try {
            extract(TarBuilder().symlink("lnk", outside.absolutePath).file("lnk/owned", "x"))
            throw AssertionError("expected IOException")
        } catch (_: IOException) {
        }
        assertFalse(File(outside, "owned").exists())
    }

    @Test
    fun `an absolute entry path stays inside the root`() {
        val (root, _) = extract(TarBuilder().file("/etc/passwd", "root:x:0:0"))

        assertEquals("root:x:0:0", File(root, "etc/passwd").readText())
    }

    @Test
    fun `drops setuid and keeps the owner's write bit`() {
        val (root, _) = extract(
            // 04755: setuid, plus rwxr-xr-x.
            TarBuilder().file("su", "x", mode = 0x9ED).file("ro", "y", mode = 0x124),
        )

        val suMode = (Files.getAttribute(File(root, "su").toPath(), "unix:mode") as Number).toInt()
        assertEquals("setuid, setgid and sticky are dropped", 0, suMode and 0xE00)
        assertEquals("the rwx bits stay", 0x1ED, suMode and 0x1FF)
        assertTrue(File(root, "ro").canWrite())
    }

    @Test
    fun `parses GNU base-256 numbers`() {
        val h = ByteArray(512)
        h[124] = 0x80.toByte()
        h[134] = 0x01
        h[135] = 0x00

        assertEquals(256L, Tar.parseNumber(h, 124, 12))
    }

    @Test
    fun `deleteTree never follows symlinks out of the tree`() {
        val outside = tmp.newFolder("keep").also { File(it, "precious").writeText("1") }
        val root = tmp.newFolder("tree")
        File(root, "a/b").mkdirs()
        NioPosixFs.symlink(outside.absolutePath, File(root, "a/b/link"))

        FileTrees.deleteTree(root, NioPosixFs)

        assertFalse(root.exists())
        assertTrue("the symlink's target survives", File(outside, "precious").exists())
    }
}
