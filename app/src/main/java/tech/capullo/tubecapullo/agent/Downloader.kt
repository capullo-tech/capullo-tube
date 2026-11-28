package tech.capullo.tubecapullo.agent

import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * Fetches pinned [Artifact]s. A file named [Artifact.fileName] in one of [seedDirs] (e.g. pushed
 * by a test harness, or copied for an offline install) is used instead of the network when its
 * SHA-256 matches; either way nothing unverified is ever returned.
 */
class Downloader(http: OkHttpClient, private val cacheDir: File, private val seedDirs: List<File>) {
    private val client = http.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    suspend fun fetch(artifact: Artifact, log: (String) -> Unit): File {
        for (dir in seedDirs) {
            val seeded = File(dir, artifact.fileName)
            if (!seeded.isFile) continue
            if (sha256(seeded).equals(artifact.sha256, ignoreCase = true)) {
                log("using seeded ${seeded.path} (sha256 ok)")
                return seeded
            }
            log("ignoring seeded ${seeded.path}: sha256 mismatch (${seeded.length()} bytes)")
        }
        val destination = File(cacheDir, artifact.fileName)
        if (destination.isFile && sha256(destination).equals(artifact.sha256, ignoreCase = true)) return destination
        log("downloading ${artifact.url}")
        var lastReported = -1L
        download(artifact, destination) { done, total ->
            val mb = done / 1_000_000
            if (mb / 10 != lastReported / 10) {
                lastReported = mb
                log("  $mb / ${if (total > 0) total / 1_000_000 else "?"} MB")
            }
        }
        log("sha256 verified (${artifact.sha256.take(12)}…)")
        return destination
    }

    private suspend fun download(artifact: Artifact, destination: File, progress: (Long, Long) -> Unit) {
        destination.parentFile?.mkdirs()
        val partial = File(destination.parentFile, destination.name + ".part")
        var lastError: IOException? = null
        repeat(3) { attempt ->
            coroutineContext.ensureActive()
            val call = client.newCall(Request.Builder().url(artifact.url).build())
            // A cancelled coroutine (the user pressed Stop) must also cut the socket.
            val onCancel = coroutineContext[Job]?.invokeOnCompletion { call.cancel() }
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code} for ${artifact.url}")
                    val body = response.body ?: throw IOException("empty response for ${artifact.url}")
                    val total = body.contentLength()
                    val digest = MessageDigest.getInstance("SHA-256")
                    body.byteStream().use { input ->
                        partial.outputStream().use { output ->
                            val buffer = ByteArray(1 shl 16)
                            var done = 0L
                            while (true) {
                                coroutineContext.ensureActive()
                                val n = input.read(buffer)
                                if (n < 0) break
                                output.write(buffer, 0, n)
                                digest.update(buffer, 0, n)
                                done += n
                                progress(done, total)
                            }
                        }
                    }
                    val actual = digest.digest().toHex()
                    if (!actual.equals(artifact.sha256, ignoreCase = true)) {
                        partial.delete()
                        throw IOException("checksum mismatch for ${artifact.url}: expected ${artifact.sha256}, got $actual")
                    }
                    destination.delete()
                    if (!partial.renameTo(destination)) throw IOException("could not move ${partial.name} into place")
                    return
                }
            } catch (e: IOException) {
                coroutineContext.ensureActive() // a cancelled download is not retried
                lastError = e
                partial.delete()
                if (attempt < 2) delay(2_000L * (attempt + 1))
            } finally {
                onCancel?.dispose()
            }
        }
        throw lastError ?: IOException("download failed: ${artifact.url}")
    }

    companion object {
        fun sha256(file: File): String = file.inputStream().use(::sha256)

        fun sha256(input: InputStream): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
            return digest.digest().toHex()
        }

        private fun ByteArray.toHex(): String = buildString(size * 2) {
            for (byte in this@toHex) {
                append(((byte.toInt() shr 4) and 0xF).toString(16))
                append((byte.toInt() and 0xF).toString(16))
            }
        }
    }
}
