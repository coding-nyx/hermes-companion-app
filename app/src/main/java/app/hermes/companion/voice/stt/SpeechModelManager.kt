package app.hermes.companion.voice.stt

import app.hermes.companion.model.TranscriptionSource
import app.hermes.companion.voice.SpeechTransport
import java.io.File
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** What the on-device speech model looks like to the user. */
sealed interface SpeechModelStatus {
    data object NotInstalled : SpeechModelStatus
    /** On mobile data: asks before spending 661 MB. Nothing downloads until the person confirms. */
    data object ConfirmMobileData : SpeechModelStatus
    data class Downloading(val done: Long, val total: Long) : SpeechModelStatus {
        val percent: Int get() = if (total <= 0) 0 else (done * 100 / total).toInt().coerceIn(0, 100)
    }
    data object Ready : SpeechModelStatus
    data class Failed(val message: String) : SpeechModelStatus
}

/**
 * Owns the on-device speech model: downloading it (resumable, checksummed), removing it, and
 * handing a loaded [OnDeviceTranscriber] to a call or to dictation. One model is offered today; adding
 * another (a multilingual model) means another [SpeechModelSpec] and a way to choose between them.
 */
class SpeechModelManager internal constructor(
    root: File,
    private val scope: CoroutineScope,
    private val spec: SpeechModelSpec = SpeechModels.parakeet,
    private val installer: ModelInstaller = ModelInstaller(root),
    private val load: suspend (SpeechModelSpec, File) -> UtteranceTranscriber = { s, dir -> OnDeviceTranscriber.open(s, dir) },
    private val memoryOk: () -> Boolean = { true },
    /** False on a phone whose CPU the speech libraries are not built for. Nothing is offered or downloaded then. */
    val supported: Boolean = true,
    private val isMetered: () -> Boolean = { false },
) : TranscriberProvider {
    /** [memoryOk]: room to load the model right now. [isMetered]: the active network charges for data. */
    constructor(root: File, scope: CoroutineScope, memoryOk: () -> Boolean, isMetered: () -> Boolean) :
        this(root, scope, SpeechModels.parakeet, memoryOk = memoryOk, supported = SpeechSupport.supported, isMetered = isMetered)

    private val _status = MutableStateFlow<SpeechModelStatus>(
        if (installer.isReady(spec)) SpeechModelStatus.Ready else SpeechModelStatus.NotInstalled)
    val status: StateFlow<SpeechModelStatus> = _status.asStateFlow()
    /** The newest download or removal. Anything that starts next waits for it to finish first. */
    private var job: Job? = null
    private val generation = AtomicInteger()

    val isReady: Boolean get() = _status.value == SpeechModelStatus.Ready
    val licence: String get() = spec.licence

    /**
     * Starts (or resumes) the download. On mobile data it asks first, unless [confirmedMobileData].
     * Does nothing while one is showing progress, once installed, or on a phone that cannot run the model.
     */
    fun download(confirmedMobileData: Boolean = false) {
        if (!supported) return
        // Guard on what the user sees, not on the old job: a retry right after "Failed" must start.
        if (_status.value is SpeechModelStatus.Downloading || isReady) return
        if (!confirmedMobileData && isMetered()) { _status.value = SpeechModelStatus.ConfirmMobileData; return }
        val mine = generation.incrementAndGet()
        fun current() = generation.get() == mine // a cancelled or replaced download never writes over a newer one
        _status.value = SpeechModelStatus.Downloading(installer.downloadedBytes(spec), spec.totalBytes)
        val previous = job
        job = scope.launch {
            // The old download or removal must be completely finished first: it may still hold the files open.
            previous?.cancelAndJoin()
            try {
                installer.install(spec) { done, total, _ -> if (current()) _status.value = SpeechModelStatus.Downloading(done, total) }
                if (current()) _status.value = SpeechModelStatus.Ready
            } catch (e: CancellationException) {
                if (current()) _status.value = SpeechModelStatus.NotInstalled
                throw e
            } catch (e: Throwable) {
                // Throwable, not Exception: running out of memory or a native error must be a failed download, not a crash.
                // State first: whatever happens while logging, the user must see that the download failed.
                if (current()) _status.value = SpeechModelStatus.Failed(plainFailure(e))
                runCatching { android.util.Log.w("SpeechModel", "Download failed: ${e.javaClass.simpleName}") }
            }
        }
    }

    /** "Wait for Wi-Fi": drops the mobile-data question without downloading anything. */
    fun waitForWifi() { if (_status.value == SpeechModelStatus.ConfirmMobileData) _status.value = SpeechModelStatus.NotInstalled }

    /** Stops the download now. What is already on disk is kept, so downloading again resumes. */
    fun cancelDownload() {
        if (_status.value !is SpeechModelStatus.Downloading) return
        generation.incrementAndGet()
        job?.cancel()
        _status.value = SpeechModelStatus.NotInstalled
    }

    /** Deletes the model, off the main thread. An open call keeps its loaded copy until it ends. */
    fun remove() {
        generation.incrementAndGet()
        val previous = job
        _status.value = SpeechModelStatus.NotInstalled
        job = scope.launch(Dispatchers.IO) {
            previous?.cancelAndJoin()
            // Nothing here may escape: a failed delete leaves files behind, and the next download overwrites them.
            try { installer.remove(spec) }
            catch (e: Throwable) { runCatching { android.util.Log.w("SpeechModel", "Remove failed: ${e.javaClass.simpleName}") } }
        }
    }

    /** Waits for the newest download or removal to finish. For tests. */
    internal suspend fun settled() { job?.join() }

    override suspend fun open(source: TranscriptionSource, host: SpeechTransport): UtteranceTranscriber? = when (source) {
        // Only when the user chose "Hermes host" in Settings; a missing phone model never lands here.
        TranscriptionSource.HOST -> HostTranscriber(host)
        TranscriptionSource.PHONE -> openOnDevice()
    }

    private suspend fun openOnDevice(): UtteranceTranscriber? {
        if (!supported) throw SpeechUnavailableException(SpeechSupport.UNSUPPORTED)
        if (!installer.isReady(spec)) return null
        if (!memoryOk()) throw SpeechUnavailableException(SpeechSupport.LOW_MEMORY)
        // Once, before the first load of these bytes: a file that changed since it was downloaded is never loaded.
        if (!installer.verify(spec)) {
            _status.value = SpeechModelStatus.NotInstalled
            throw SpeechUnavailableException(SpeechSupport.DAMAGED)
        }
        return load(spec, installer.directory(spec))
    }

    internal companion object {
        fun plainFailure(e: Throwable): String = when {
            e is NotEnoughStorageException || e.isNoSpaceChain() ->
                "Not enough storage. The speech model needs about 700 MB free."
            e is DamagedDownloadException -> "The download was damaged. Try again."
            e is UnknownHostException || e is SocketException || e is SSLException || e is SocketTimeoutException ||
                (e is IOException && (e.message?.startsWith("Download of") == true)) ->
                "Couldn't download the speech model. Check your connection and try again. It resumes where it stopped."
            else -> "Couldn't set up the speech model. Try again."
        }

        private fun Throwable.isNoSpaceChain() = generateSequence<Throwable>(this) { it.cause }.any {
            it.message?.let { m -> "ENOSPC" in m || "No space left" in m } == true
        }
    }
}
