package tech.capullo.tubecapullo.agent

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.IOException

/**
 * The handful of POSIX file operations the rootfs code needs beyond java.io.File.
 *
 * On Android these go through android.system.Os; unit tests use a java.nio implementation
 * instead (see NioPosixFs in the test sources).
 */
interface PosixFs {
    fun symlink(target: String, link: File)

    fun chmod(file: File, mode: Int)

    /** True if [file] itself is a symlink (never follows it). */
    fun isSymlink(file: File): Boolean

    /** True if [file] exists, without following a final symlink. */
    fun existsNoFollow(file: File): Boolean
}

object AndroidPosixFs : PosixFs {
    override fun symlink(target: String, link: File) {
        try {
            Os.symlink(target, link.path)
        } catch (e: ErrnoException) {
            throw IOException("symlink ${link.path} -> $target: ${e.message}", e)
        }
    }

    override fun chmod(file: File, mode: Int) {
        try {
            Os.chmod(file.path, mode)
        } catch (e: ErrnoException) {
            throw IOException("chmod ${file.path}: ${e.message}", e)
        }
    }

    override fun isSymlink(file: File): Boolean = try {
        OsConstants.S_ISLNK(Os.lstat(file.path).st_mode)
    } catch (_: ErrnoException) {
        false
    }

    override fun existsNoFollow(file: File): Boolean = try {
        Os.lstat(file.path)
        true
    } catch (_: ErrnoException) {
        false
    }
}

object FileTrees {
    /**
     * Deletes [root] recursively WITHOUT following symlinks. A rootfs is full of absolute links
     * (`/bin/sh -> /bin/busybox`, `/etc/ssl/cert.pem -> certs/...`) that would resolve against the
     * *host* filesystem, so File.deleteRecursively() (which may follow them) must never be used on
     * it.
     */
    fun deleteTree(root: File, fs: PosixFs) {
        if (!fs.existsNoFollow(root)) return
        if (fs.isSymlink(root) || !root.isDirectory) {
            if (!root.delete() && fs.existsNoFollow(root)) throw IOException("could not delete ${root.path}")
            return
        }
        // The guest may have left directories read-only; we own them, so restore u+rwx first.
        root.setReadable(true, true)
        root.setWritable(true, true)
        root.setExecutable(true, true)
        root.listFiles()?.forEach { deleteTree(it, fs) }
        if (!root.delete() && root.exists()) throw IOException("could not delete ${root.path}")
    }
}
