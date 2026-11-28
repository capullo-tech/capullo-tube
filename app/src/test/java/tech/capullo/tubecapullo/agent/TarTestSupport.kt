package tech.capullo.tubecapullo.agent

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission

/** java.nio stand-in for AndroidPosixFs in JVM unit tests. */
object NioPosixFs : PosixFs {
    override fun symlink(target: String, link: File) {
        Files.createSymbolicLink(link.toPath(), Paths.get(target))
    }

    override fun chmod(file: File, mode: Int) {
        val bits = listOf(
            0x100 to PosixFilePermission.OWNER_READ,
            0x80 to PosixFilePermission.OWNER_WRITE,
            0x40 to PosixFilePermission.OWNER_EXECUTE,
            0x20 to PosixFilePermission.GROUP_READ,
            0x10 to PosixFilePermission.GROUP_WRITE,
            0x8 to PosixFilePermission.GROUP_EXECUTE,
            0x4 to PosixFilePermission.OTHERS_READ,
            0x2 to PosixFilePermission.OTHERS_WRITE,
            0x1 to PosixFilePermission.OTHERS_EXECUTE,
        )
        Files.setPosixFilePermissions(file.toPath(), bits.filter { mode and it.first != 0 }.map { it.second }.toSet())
    }

    override fun isSymlink(file: File): Boolean = Files.isSymbolicLink(file.toPath())

    override fun existsNoFollow(file: File): Boolean = Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
}

/** Builds tar archives in memory (ustar + GNU long names + pax) for tests. */
class TarBuilder {
    private val out = java.io.ByteArrayOutputStream()

    fun file(name: String, content: String, mode: Int = 0x1A4): TarBuilder = entry(name, '0', mode, content.toByteArray())

    fun dir(name: String, mode: Int = 0x1ED): TarBuilder = entry(name, '5', mode, ByteArray(0))

    fun symlink(name: String, target: String): TarBuilder = entry(name, '2', 0x1FF, ByteArray(0), target)

    fun hardlink(name: String, target: String): TarBuilder = entry(name, '1', 0x1A4, ByteArray(0), target)

    fun longName(name: String, content: String): TarBuilder {
        raw("././@LongLink", 'L', 0, (name + "\u0000").toByteArray(), "")
        return entry(name.take(99), '0', 0x1A4, content.toByteArray())
    }

    fun paxPath(name: String, content: String): TarBuilder {
        val record = "path=$name\n"
        var len = record.length + 3
        while ("$len $record".length != len) len = "$len $record".length
        raw("PaxHeaders/x", 'x', 0x1A4, "$len $record".toByteArray(), "")
        return entry("short-name", '0', 0x1A4, content.toByteArray())
    }

    fun entry(name: String, type: Char, mode: Int, data: ByteArray, link: String = ""): TarBuilder {
        raw(name, type, mode, data, link)
        return this
    }

    private fun raw(name: String, type: Char, mode: Int, data: ByteArray, link: String) {
        val h = ByteArray(512)
        fun put(offset: Int, s: String) = s.toByteArray().copyInto(h, offset)
        put(0, name.take(100))
        put(100, "%07o".format(mode) + "\u0000")
        put(108, "0000000\u0000")
        put(116, "0000000\u0000")
        put(124, "%011o".format(data.size) + "\u0000")
        put(136, "00000000000\u0000")
        h[156] = type.code.toByte()
        put(157, link.take(100))
        put(257, "ustar\u000000")
        for (i in 148 until 156) h[i] = ' '.code.toByte()
        val sum = h.sumOf { it.toInt() and 0xFF }
        put(148, "%06o".format(sum) + "\u0000 ")
        out.write(h)
        out.write(data)
        val pad = (512 - data.size % 512) % 512
        out.write(ByteArray(pad))
    }

    fun bytes(): ByteArray = out.toByteArray() + ByteArray(1024)
}
