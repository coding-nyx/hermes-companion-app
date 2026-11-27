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

/** A downloaded file did not match its pinned SHA-256 and was deleted. Shown to people as "damaged", never by file name. */
internal class DamagedDownloadException(val fileName: String) :
    IOException("$fileName failed its checksum and was deleted. Download again.")

/** The disk filled up while writing, or there was not enough room to start. */
internal class NotEnoughStorageException(message: String) : IOException(message)

/**
 * Installs a [SpeechModelSpec] under `<root>/<id>/<revision>/`. Each file downloads to a
 * `.part` file that resumes with an HTTP Range request, is checked against its pinned SHA-256,
 * then renamed into place. A `.ready` marker is written last, so a half-installed model is
 * never loaded. Safe to call again after a crash or a lost connection.
 */
internal open class ModelInstaller(private val root: File) {
    fun directory(spec: SpeechModelSpec) = File(root, "${spec.id}/${spec.revision}")
    fun isReady(spec: SpeechModelSpec) = File(directory(spec), READY).isFile &&
        spec.files.all { File(directory(spec), it.name).length() == it.bytes }

    /** Bytes already on disk, counting partial downloads, for showing resumable progress. */
    fun downloadedBytes(spec: SpeechModelSpec): Long = spec.files.sumOf { file ->
        val dir = directory(spec)
        File(dir, file.name).takeIf { it.isFile }?.length() ?: File(dir, file.name + PART).length()
    }

    open suspend fun install(spec: SpeechModelSpec, onProgress: (done: Long, total: Long, step: String) -> Unit) =
        withContext(Dispatchers.IO) {
            val dir = directory(spec).apply { mkdirs() }
            val needed = spec.totalBytes - downloadedBytes(spec)
            if (dir.usableSpace < needed + 64L * 1024 * 1024) {
                throw NotEnoughStorageException("Not enough storage: needs ${mb(needed)} free, has ${mb(dir.usableSpace)}")
            }
            var before = 0L
            for (file in spec.files) {
                val target = File(dir, file.name)
                if (target.length() != file.bytes || sha256(target) != file.sha256) {
                    target.delete()
                    try {
                        download(spec.url(file), File(dir, file.name + PART), file) { got ->
                            onProgress(before + got, spec.totalBytes, "Downloading ${file.name}")
                        }
                    } catch (e: IOException) {
                        // A full disk surfaces as a bare IOException from write(); say what it is.
                        if (e !is NotEnoughStorageException && e.isNoSpace()) throw NotEnoughStorageException("Not enough storage while writing ${file.name}")
                        throw e
                    }
                    onProgress(before + file.bytes, spec.totalBytes, "Checking ${file.name}")
                    val part = File(dir, file.name + PART)
                    val actual = sha256(part)
                    if (actual != file.sha256) {
                        part.delete()
                        throw DamagedDownloadException(file.name)
                    }
                    if (!part.renameTo(target)) throw IOException("Could not move ${file.name} into place")
                }
                before += file.bytes
                onProgress(before, spec.totalBytes, "Ready: ${file.name}")
            }
            File(dir, READY).writeText(spec.files.joinToString("\n") { "${it.name} ${it.sha256}" })
            // Every file was just hashed above, so remember exactly these bytes as verified.
            File(dir, VERIFIED).writeText(signature(spec))
        }

    fun remove(spec: SpeechModelSpec) = File(root, spec.id).deleteRecursively()

    /**
     * Confirms the installed files still match their pinned SHA-256 before the model is loaded. Hashing 660 MB takes
     * seconds, so the result is remembered against each file's size and modification time and only redone when
     * either changes. A mismatch deletes the model: it is never loaded, and the caller offers the download again.
     */
    suspend fun verify(spec: SpeechModelSpec): Boolean = withContext(Dispatchers.IO) {
        val dir = directory(spec)
        if (!isReady(spec)) return@withContext false
        val marker = File(dir, VERIFIED)
        if (marker.isFile && marker.readText() == signature(spec)) return@withContext true
        val ok = spec.files.all { file -> coroutineContext.ensureActive(); sha256(File(dir, file.name)) == file.sha256 }
        if (ok) marker.writeText(signature(spec)) else remove(spec)
        ok
    }

    /** Size and modification time of every file, in catalogue order. A change to either invalidates the marker. */
    private fun signature(spec: SpeechModelSpec): String = spec.files.joinToString("\n") {
        val f = File(directory(spec), it.name)
        "${it.name} ${f.length()} ${f.lastModified()}"
    }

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
                        // Never write past the pinned size: a longer response is wrong, and a runaway one fills the disk.
                        if (done + n > file.bytes) {
                            part.delete()
                            throw IOException("Download of ${file.name} was larger than expected.")
                        }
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
        const val VERIFIED = ".verified"
        const val PART = ".part"
        /** Walks the cause chain: a full disk reads "ENOSPC" or "No space left on device". */
        fun Throwable.isNoSpace(): Boolean = generateSequence(this) { it.cause }.any {
            it.message?.let { m -> "ENOSPC" in m || "No space left" in m } == true
        }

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
