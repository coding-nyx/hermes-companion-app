package app.hermes.companion.voice.stt

import app.hermes.companion.model.TranscriptionSource
import app.hermes.companion.voice.SpeechTransport
import java.io.File
import java.io.IOException
import java.net.SocketException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** What the on-device speech model looks like to the user. */
sealed interface SpeechModelStatus {
    data object NotInstalled : SpeechModelStatus
    data class Downloading(val done: Long, val total: Long) : SpeechModelStatus {
        val percent: Int get() = if (total <= 0) 0 else (done * 100 / total).toInt().coerceIn(0, 100)
    }
    data object Ready : SpeechModelStatus
    data class Failed(val message: String) : SpeechModelStatus
}

/**
 * Owns the on-device speech model: downloading it (resumable, checksummed), removing it, and
 * handing a loaded [OnDeviceTranscriber] to a call. One model is offered today; adding another
 * (a multilingual model) means another [SpeechModelSpec] and a way to choose between them.
 */
class SpeechModelManager internal constructor(
    root: File,
    private val scope: CoroutineScope,
    private val spec: SpeechModelSpec = SpeechModels.parakeet,
    private val installer: ModelInstaller = ModelInstaller(root),
    private val load: suspend (SpeechModelSpec, File) -> UtteranceTranscriber = { s, dir -> OnDeviceTranscriber.open(s, dir) },
    private val memoryOk: () -> Boolean = { true },
) : TranscriberProvider {
    /** [memoryOk] says whether the phone has room to load the model right now. */
    constructor(root: File, scope: CoroutineScope, memoryOk: () -> Boolean) :
        this(root, scope, SpeechModels.parakeet, memoryOk = memoryOk)

    private val _status = MutableStateFlow<SpeechModelStatus>(
        if (installer.isReady(spec)) SpeechModelStatus.Ready else SpeechModelStatus.NotInstalled)
    val status: StateFlow<SpeechModelStatus> = _status.asStateFlow()
    private var job: Job? = null
    private val generation = java.util.concurrent.atomic.AtomicInteger()

    val isReady: Boolean get() = _status.value == SpeechModelStatus.Ready
    /** Download size for the "Download speech model" action. */
    val downloadSize: String get() = ModelInstaller.mb(spec.totalBytes)
    val licence: String get() = spec.licence

    /** Starts (or resumes) the download. Does nothing while one is showing progress or once installed. */
    fun download() {
        // Guard on what the user sees, not on the old job: a retry right after "Failed" must start.
        if (_status.value is SpeechModelStatus.Downloading || isReady) return
        val mine = generation.incrementAndGet()
        fun current() = generation.get() == mine // a cancelled or replaced download never writes over a newer one
        _status.value = SpeechModelStatus.Downloading(installer.downloadedBytes(spec), spec.totalBytes)
        job = scope.launch {
            try {
                installer.install(spec) { done, total, _ -> if (current()) _status.value = SpeechModelStatus.Downloading(done, total) }
                if (current()) _status.value = SpeechModelStatus.Ready
            } catch (e: CancellationException) {
                if (current()) _status.value = SpeechModelStatus.NotInstalled
                throw e
            } catch (e: Exception) {
                // State first: whatever happens while logging, the user must see that the download failed.
                if (current()) _status.value = SpeechModelStatus.Failed(plainFailure(e))
                runCatching { android.util.Log.w("SpeechModel", "Download failed: ${e.javaClass.simpleName}") }
            }
        }
    }

    /** Stops the download now. What is already on disk is kept, so downloading again resumes. */
    fun cancelDownload() {
        if (_status.value !is SpeechModelStatus.Downloading) return
        generation.incrementAndGet()
        job?.cancel()
        _status.value = SpeechModelStatus.NotInstalled
    }

    /** Deletes the model. An open call keeps its loaded copy until it ends. */
    fun remove() {
        generation.incrementAndGet()
        job?.cancel()
        installer.remove(spec)
        _status.value = SpeechModelStatus.NotInstalled
    }

    override suspend fun open(source: TranscriptionSource, host: SpeechTransport): UtteranceTranscriber? = when (source) {
        // Only when the user chose "Hermes host" in Settings; a missing phone model never lands here.
        TranscriptionSource.HOST -> HostTranscriber(host)
        TranscriptionSource.PHONE -> when {
            !installer.isReady(spec) -> null
            !memoryOk() -> throw IllegalStateException(LOW_MEMORY)
            else -> load(spec, installer.directory(spec))
        }
    }

    internal companion object {
        const val LOW_MEMORY = "The phone is low on memory. Close some apps, then start voice again."

        fun plainFailure(e: Exception): String = when {
            e is IOException && e.message?.startsWith("Not enough storage") == true ->
                "Not enough storage. The speech model needs about 700 MB free."
            e is IOException && e.message?.contains("checksum") == true -> e.message.orEmpty()
            e is UnknownHostException || e is SocketException || e is SSLException || e is java.net.SocketTimeoutException ||
                (e is IOException && e.message?.startsWith("Download of") == true) ->
                "Couldn't download the speech model. Check your connection and try again. It resumes where it stopped."
            else -> "Couldn't set up the speech model. Try again."
        }
    }
}
