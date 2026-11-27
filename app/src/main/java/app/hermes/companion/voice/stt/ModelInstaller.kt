package app.hermes.companion.voice.stt

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * Installs a [SpeechModelSpec] under `<root>/<id>/<revision>/`. Each file downloads to a
 * `.part` file that resumes with an HTTP Range request, is checked against its pinned SHA-256,
 * then renamed into place. A `.ready` marker is written last, so a half-installed model is
 * never loaded. Safe to call again after a crash or a lost connection.
 */
internal class ModelInstaller(private val root: File) {
    fun directory(spec: SpeechModelSpec) = File(root, "${spec.id}/${spec.revision}")
    fun isReady(spec: SpeechModelSpec) = File(directory(spec), READY).isFile &&
        spec.files.all { File(directory(spec), it.name).length() == it.bytes }

    /** Bytes already on disk, counting partial downloads, for showing resumable progress. */
    fun downloadedBytes(spec: SpeechModelSpec): Long = spec.files.sumOf { file ->
        val dir = directory(spec)
        File(dir, file.name).takeIf { it.isFile }?.length() ?: File(dir, file.name + PART).length()
    }

    suspend fun install(spec: SpeechModelSpec, onProgress: (done: Long, total: Long, step: String) -> Unit) =
        withContext(Dispatchers.IO) {
            val dir = directory(spec).apply { mkdirs() }
            val needed = spec.totalBytes - downloadedBytes(spec)
            if (dir.usableSpace < needed + 64L * 1024 * 1024) {
                throw IOException("Not enough storage: needs ${mb(needed)} free, has ${mb(dir.usableSpace)}")
            }
            var before = 0L
            for (file in spec.files) {
                val target = File(dir, file.name)
                if (target.length() != file.bytes || sha256(target) != file.sha256) {
                    target.delete()
                    download(spec.url(file), File(dir, file.name + PART), file) { got ->
                        onProgress(before + got, spec.totalBytes, "Downloading ${file.name}")
                    }
                    onProgress(before + file.bytes, spec.totalBytes, "Checking ${file.name}")
                    val part = File(dir, file.name + PART)
                    val actual = sha256(part)
                    if (actual != file.sha256) {
                        part.delete()
                        throw IOException("${file.name} failed its checksum and was deleted. Download again.")
                    }
                    if (!part.renameTo(target)) throw IOException("Could not move ${file.name} into place")
                }
                before += file.bytes
                onProgress(before, spec.totalBytes, "Ready: ${file.name}")
            }
            File(dir, READY).writeText(spec.files.joinToString("\n") { "${it.name} ${it.sha256}" })
        }

    fun remove(spec: SpeechModelSpec) = File(root, spec.id).deleteRecursively()

    private suspend fun download(url: String, part: File, file: ModelFile, onBytes: (Long) -> Unit) {
        var offset = part.length().coerceAtMost(file.bytes)
        if (offset == file.bytes) { onBytes(offset); return }
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000; readTimeout = 60_000; instanceFollowRedirects = true
            if (offset > 0) setRequestProperty("Range", "bytes=$offset-")
        }
        try {
            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_OK && offset > 0) offset = 0 // Server ignored the range: restart.
            else if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                throw IOException("Download of ${file.name} failed: HTTP $code")
            }
            RandomAccessFile(part, "rw").use { out ->
                out.setLength(offset); out.seek(offset)
                connection.inputStream.use { input ->
                    val buffer = ByteArray(256 * 1024)
                    var done = offset
                    var reported = 0L
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        done += n
                        if (done - reported >= 4L * 1024 * 1024 || done == file.bytes) { reported = done; onBytes(done) }
                    }
                    if (done != file.bytes) throw IOException("Download of ${file.name} stopped at ${mb(done)} of ${mb(file.bytes)}. Try again to resume.")
                }
            }
        } finally { connection.disconnect() }
    }

    companion object {
        const val READY = ".ready"
        const val PART = ".part"
        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered(1 shl 20).use { input ->
                val buffer = ByteArray(1 shl 20)
                while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
        /** Decimal megabytes, the way Android shows file sizes. */
        fun mb(bytes: Long) = "%.0f MB".format(bytes / 1_000_000.0)
    }
}
