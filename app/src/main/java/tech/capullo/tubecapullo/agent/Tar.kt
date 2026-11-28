package tech.capullo.tubecapullo.agent

import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream

/**
 * Minimal streaming tar reader + rootfs extractor (ustar, GNU long names, pax path/size).
 *
 * - Entries that would escape the destination (`..`, absolute paths, symlinked parents) are
 *   rejected.
 * - Symlinks are recreated verbatim; absolute targets are fine because PRoot resolves them
 *   inside the guest root.
 * - Hard links become copies: link(2) is not reliably permitted in an app's data directory.
 * - setuid/setgid/sticky bits are dropped; directory modes are applied last (kept owner-rwx) so
 *   read-only directories don't block their own extraction.
 */
object Tar {
    data class Entry(val name: String, val type: Char, val mode: Int, val size: Long, val linkName: String)

    data class Stats(var files: Int = 0, var dirs: Int = 0, var symlinks: Int = 0, var hardlinks: Int = 0)

    fun extractTarGz(archive: File, destination: File, fs: PosixFs): Stats = GZIPInputStream(archive.inputStream().buffered(1 shl 16), 1 shl 16).use { extract(it, destination, fs) }

    fun extract(input: InputStream, destination: File, fs: PosixFs): Stats {
        val root = destination.absoluteFile
        root.mkdirs()
        val stats = Stats()
        val hardLinks = mutableListOf<Pair<File, File>>()
        val dirModes = mutableListOf<Pair<File, Int>>()
        val buffer = ByteArray(1 shl 16)

        read(input) { entry, data ->
            val name = entry.name.removePrefix("./").trimEnd('/')
            if (name.isEmpty() || name == ".") return@read
            val target = safeResolve(root, name, fs)
            when (entry.type) {
                '5' -> {
                    target.mkdirs()
                    dirModes += target to entry.mode
                    stats.dirs++
                }
                '2' -> {
                    target.parentFile?.mkdirs()
                    if (fs.existsNoFollow(target)) FileTrees.deleteTree(target, fs)
                    fs.symlink(entry.linkName, target)
                    stats.symlinks++
                }
                '1' -> hardLinks += target to safeResolve(root, entry.linkName.removePrefix("./"), fs)
                '0', '\u0000', '7' -> {
                    target.parentFile?.mkdirs()
                    if (fs.existsNoFollow(target)) FileTrees.deleteTree(target, fs)
                    target.outputStream().use { out ->
                        while (true) {
                            val n = data.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                        }
                    }
                    fs.chmod(target, (entry.mode and 0x1FF) or 0x180) // drop suid/sgid/sticky, keep u+rw
                    stats.files++
                }
                else -> Unit // devices and fifos are meaningless inside an app sandbox
            }
        }

        for ((target, source) in hardLinks) {
            if (!source.isFile || fs.isSymlink(source)) throw IOException("hard-link target missing for ${target.path}")
            target.parentFile?.mkdirs()
            if (fs.existsNoFollow(target)) FileTrees.deleteTree(target, fs)
            source.copyTo(target)
            fs.chmod(target, modeOf(source))
            stats.hardlinks++
        }
        // Deepest first, so tightening a parent never blocks chmod of a child.
        for ((dir, mode) in dirModes.sortedByDescending { it.first.path.count { c -> c == '/' } }) {
            fs.chmod(dir, (mode and 0x1FF) or 0x1C0)
        }
        return stats
    }

    private fun modeOf(file: File): Int {
        var mode = 0x180
        if (file.canExecute()) mode = mode or 0x49 // a+x
        return mode or 0x24 // a+r
    }

    /** Iterates entries; [onEntry] may read the entry's data from the provided stream. */
    fun read(input: InputStream, onEntry: (Entry, InputStream) -> Unit) {
        val header = ByteArray(512)
        var longName: String? = null
        var longLink: String? = null
        var paxPath: String? = null
        var paxLink: String? = null
        var paxSize: Long? = null
        while (true) {
            if (!readFully(input, header)) return
            if (header.all { it.toInt() == 0 }) return // end-of-archive marker
            checkChecksum(header)
            val type = header[156].toInt().toChar()
            val size = paxSize ?: parseNumber(header, 124, 12)
            val dataStream = BoundedInput(input, size)
            when (type) {
                'L' -> longName = dataStream.readBytes().cString()
                'K' -> longLink = dataStream.readBytes().cString()
                'x' -> parsePax(dataStream.readBytes()).let { pax ->
                    pax["path"]?.let { paxPath = it }
                    pax["linkpath"]?.let { paxLink = it }
                    pax["size"]?.toLongOrNull()?.let { paxSize = it }
                }
                'g' -> dataStream.readBytes() // global pax header: nothing we need
                else -> {
                    val prefix = if (String(header, 257, 5, Charsets.US_ASCII) == "ustar") field(header, 345, 155) else ""
                    val baseName = field(header, 0, 100)
                    val name = paxPath ?: longName ?: if (prefix.isNotEmpty()) "$prefix/$baseName" else baseName
                    val entry = Entry(
                        name = name,
                        type = type,
                        mode = parseNumber(header, 100, 8).toInt(),
                        size = size,
                        linkName = paxLink ?: longLink ?: field(header, 157, 100),
                    )
                    onEntry(entry, dataStream)
                    longName = null
                    longLink = null
                    paxPath = null
                    paxLink = null
                    paxSize = null
                }
            }
            dataStream.skipRemaining()
            val padding = (512 - size % 512) % 512
            skipFully(input, padding)
            if (type !in "LKxg") paxSize = null
        }
    }

    internal fun safeResolve(root: File, relative: String, fs: PosixFs): File {
        val parts = ArrayList<String>()
        for (part in relative.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> throw IOException("refusing to extract outside destination: $relative")
                else -> parts += part
            }
        }
        if (parts.isEmpty()) throw IOException("refusing to extract onto the destination itself: $relative")
        var current = root
        for ((i, part) in parts.withIndex()) {
            current = File(current, part)
            // Reject writes through a symlinked parent ("lnk -> /data/x" followed by "lnk/file").
            if (i < parts.lastIndex && fs.isSymlink(current)) {
                throw IOException("refusing to extract through symlink: $relative")
            }
        }
        return current
    }

    private fun parsePax(data: ByteArray): Map<String, String> {
        val out = HashMap<String, String>()
        var pos = 0
        while (pos < data.size) {
            val space = indexOf(data, ' '.code.toByte(), pos)
            if (space < 0) break
            val length = String(data, pos, space - pos, Charsets.US_ASCII).trim().toIntOrNull() ?: break
            if (length <= 0 || pos + length > data.size) break
            val record = String(data, space + 1, pos + length - space - 2, Charsets.UTF_8)
            val eq = record.indexOf('=')
            if (eq > 0) out[record.substring(0, eq)] = record.substring(eq + 1)
            pos += length
        }
        return out
    }

    private fun indexOf(data: ByteArray, b: Byte, from: Int): Int {
        for (i in from until data.size) if (data[i] == b) return i
        return -1
    }

    private fun field(header: ByteArray, offset: Int, length: Int): String {
        var end = offset
        while (end < offset + length && header[end].toInt() != 0) end++
        return String(header, offset, end - offset, Charsets.UTF_8)
    }

    internal fun parseNumber(header: ByteArray, offset: Int, length: Int): Long {
        if (header[offset].toInt() and 0x80 != 0) {
            // GNU base-256 encoding for large values.
            var value = header[offset].toLong() and 0x7F
            for (i in offset + 1 until offset + length) value = (value shl 8) or (header[i].toLong() and 0xFF)
            return value
        }
        val text = field(header, offset, length).trim()
        return if (text.isEmpty()) 0 else text.toLong(8)
    }

    private fun checkChecksum(header: ByteArray) {
        val stored = parseNumber(header, 148, 8)
        var sum = 0L
        for (i in 0 until 512) sum += if (i in 148 until 156) 32 else header[i].toLong() and 0xFF
        if (sum != stored) throw IOException("corrupt tar header (checksum $sum != $stored)")
    }

    private fun ByteArray.cString(): String {
        val end = indexOf(0.toByte()).let { if (it < 0) size else it }
        return String(this, 0, end, Charsets.UTF_8)
    }

    private fun readFully(input: InputStream, buffer: ByteArray): Boolean {
        var read = 0
        while (read < buffer.size) {
            val n = input.read(buffer, read, buffer.size - read)
            if (n < 0) {
                if (read == 0) return false
                throw EOFException("truncated tar header")
            }
            read += n
        }
        return true
    }

    private fun skipFully(input: InputStream, count: Long) {
        var remaining = count
        val scratch = ByteArray(512)
        while (remaining > 0) {
            val n = input.read(scratch, 0, minOf(scratch.size.toLong(), remaining).toInt())
            if (n < 0) throw EOFException("truncated tar data")
            remaining -= n
        }
    }

    /** Exposes exactly [size] bytes of the underlying stream; close() is a no-op. */
    private class BoundedInput(private val input: InputStream, size: Long) : InputStream() {
        private var remaining = size

        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = input.read()
            if (b < 0) throw EOFException("truncated tar entry")
            remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val n = input.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n < 0) throw EOFException("truncated tar entry")
            remaining -= n
            return n
        }

        fun skipRemaining() = skipFully(input, remaining).also { remaining = 0 }

        override fun close() = Unit
    }
}
