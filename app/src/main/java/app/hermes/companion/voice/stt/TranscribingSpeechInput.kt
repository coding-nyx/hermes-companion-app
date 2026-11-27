package app.hermes.companion.voice.stt

import app.hermes.companion.model.SpeechBackend
import app.hermes.companion.model.TranscriptionSource
import app.hermes.companion.voice.HostSpeechInput
import app.hermes.companion.voice.SpeechCapture
import app.hermes.companion.voice.SpeechInput
import app.hermes.companion.voice.SpeechTransport
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Dictation that listens on this phone: records one utterance, then turns it into text with an
 * [UtteranceTranscriber] when recording stops. The same flow as [HostSpeechInput], but the audio never
 * leaves the phone. The model starts loading as recording starts, so it is usually ready when speaking ends,
 * and it is released as soon as the text is back.
 */
internal class TranscribingSpeechInput(
    private val scope: CoroutineScope,
    private val capture: SpeechCapture,
    /** Loads the transcriber. Null means the model is not installed. Throws [SpeechUnavailableException] with plain words. */
    private val open: suspend () -> UtteranceTranscriber?,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val loader: CoroutineDispatcher = Dispatchers.Default,
) : SpeechInput {
    override val terminalErrors = true
    override val reportsReadiness = true
    private val generation = AtomicLong()
    private var job: Job? = null

    override fun startListening(onPartial: (String) -> Unit, onResult: (String) -> Unit,
        onError: (String) -> Unit, onErrorCode: ((Int) -> Unit)?, onStateChange: (Boolean) -> Unit,
        onActivity: () -> Unit, onProcessing: () -> Unit) {
        stopListening()
        val epoch = generation.get()
        fun active() = generation.get() == epoch
        job = scope.launch(dispatcher) {
            // Load while the person speaks. The load is a child of this coroutine, and a child that FAILS cancels its
            // parent with that exception, which nothing here can undo: on a scope without a handler it reaches the
            // thread's uncaught-exception handler and ends the app. So the child never fails. It returns what happened,
            // and a failure is rethrown below, inside the parent's own try, where it becomes a notice.
            val loaded = AtomicReference<UtteranceTranscriber?>()
            val loading: Deferred<Throwable?> = async(loader, start = CoroutineStart.LAZY) {
                try { open().also { loaded.set(it) }; null }
                catch (e: CancellationException) { throw e }
                catch (t: Throwable) { t }
            }
            try {
                loading.start()
                val wav = capture.record(
                    onReady = { if (active()) onStateChange(true) },
                    onActivity = { if (active()) onActivity() })
                try {
                    if (!active()) return@launch
                    onStateChange(false)
                    if (wav == null) { onResult(""); return@launch }
                    onProcessing()
                    loading.await()?.let { throw it }
                    val transcriber = loaded.getAndSet(null)
                    if (transcriber == null) { onError(SpeechSupport.MISSING); return@launch }
                    try {
                        val text = withTimeout(60_000) { transcriber.transcribe(wav) }
                        if (active()) onResult(text.trim())
                    } finally { transcriber.close() }
                } finally { wav?.fill(0) }
            } catch (e: CancellationException) {
                if (e is TimeoutCancellationException && active()) {
                    onStateChange(false); onError("Speech took too long. Try again.")
                } else throw e
            } catch (e: SecurityException) {
                if (active()) { onStateChange(false); onError("Microphone permission denied") }
            } catch (e: Throwable) {
                // Includes a missing native library on an unsupported CPU: never a crash, always words.
                if (active()) { onStateChange(false); onError(e.speechProblem()) }
            } finally {
                // Stopped or failed before anyone used the loaded model: wait for the load to settle, then free it.
                withContext(NonCancellable) {
                    loading.cancelAndJoin()
                    loaded.getAndSet(null)?.close()
                }
            }
        }
    }

    override fun stopListening() {
        generation.incrementAndGet()
        capture.cancel()
        job?.cancel(); job = null
    }
}

/**
 * Picks the dictation input for the stored speech choice. Android voice keeps Android's recogniser. Hermes voice
 * dictates on the phone unless the user chose the host, so the host is only ever touched when it was chosen.
 */
internal class DictationInputs(
    private val scope: CoroutineScope,
    private val capture: () -> SpeechCapture,
    private val android: () -> SpeechInput,
    /** Built only for the host source: needs a connected host and profile, which the phone's own speech does not. */
    private val hostTransport: () -> SpeechTransport,
    private val transcribers: TranscriberProvider,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val loader: CoroutineDispatcher = Dispatchers.Default,
) {
    fun create(backend: SpeechBackend, source: TranscriptionSource): SpeechInput = when {
        backend == SpeechBackend.SYSTEM -> android()
        source == TranscriptionSource.HOST -> HostSpeechInput(scope, capture(), hostTransport(), dispatcher)
        else -> TranscribingSpeechInput(scope, capture(), open = {
            transcribers.open(TranscriptionSource.PHONE, HostRefusedTransport)
        }, dispatcher, loader)
    }
}

/** Handed to the provider on the phone path so it can never be used to reach the host. */
private object HostRefusedTransport : SpeechTransport {
    override suspend fun transcribe(wav: ByteArray): String = error("The host is not used when the phone listens")
    override suspend fun synthesize(text: String) = error("The host is not used when the phone listens")
}
