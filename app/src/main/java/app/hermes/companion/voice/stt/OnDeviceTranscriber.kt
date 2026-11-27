package app.hermes.companion.voice.stt

import com.k2fsa.sherpa.onnx.OfflineRecognizer
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * sherpa-onnx offline recogniser for one installed [SpeechModelSpec]. Open it when a call starts
 * (loading takes seconds and hundreds of MB) and close it when the call ends.
 *
 * Every native call runs on one private thread, so decodes never overlap and never run on Main or the
 * IO pool. [close] queues the release behind any decode in flight on that same thread, and every
 * decode re-checks, on that thread, that the release has not run, so a decode can never touch a
 * recogniser that was already freed.
 */
class OnDeviceTranscriber internal constructor(
    private val recognizer: RecognizerPort,
    private val executor: ExecutorService,
) : UtteranceTranscriber {
    private val closed = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val dispatcher = executor.asCoroutineDispatcher()
    override val failureNotice = "Couldn't understand that. Say it again."

    /** Test seam: runs between the closed check and queueing the decode, where a close can slip in. */
    internal var beforeDispatch: (() -> Unit)? = null

    override suspend fun transcribe(wav: ByteArray): String {
        // A tap or a click is not speech; decoding it only invents words.
        if (wavDurationMs(wav) < MIN_CLIP_MS) return ""
        check(!closed.get()) { "Speech recognition has been closed" }
        beforeDispatch?.invoke()
        return withContext(dispatcher) {
            check(!released.get()) { "Speech recognition has been closed" }
            recognizer.decode(pcm16ToFloat(wav))
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // FIFO on the decode thread: this runs after any decode already queued, and later decodes see `released`.
        try { executor.execute { released.set(true); recognizer.release() } }
        catch (_: RejectedExecutionException) { /* the executor is already gone */ }
        executor.shutdown()
    }

    internal companion object {
        /** Threads for the big cores; the phone's four performance cores decode fastest at four. */
        const val THREADS = 4

        private val sherpa: (SpeechModelSpec, File, Int) -> RecognizerPort =
            { spec, dir, threads -> SherpaRecognizer(OfflineRecognizer(null, spec.config(dir, threads))) }

        /**
         * Loads the model and warms it with one second of silence. If this is cancelled, or the load or the
         * warm-up fails, whatever was already loaded is released before the error moves on.
         */
        internal suspend fun open(
            spec: SpeechModelSpec,
            dir: File,
            threads: Int = THREADS,
            factory: (SpeechModelSpec, File, Int) -> RecognizerPort = sherpa,
        ): OnDeviceTranscriber {
            val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "stt") }
            val loaded = AtomicReference<RecognizerPort?>()
            try {
                val recognizer = withContext(executor.asCoroutineDispatcher()) {
                    val r = factory(spec, dir, threads)
                    try {
                        // Loading cannot be interrupted. If the caller gave up meanwhile, free it here.
                        coroutineContext.ensureActive()
                        r.decode(FloatArray(16000))
                    } catch (t: Throwable) { r.release(); throw t }
                    loaded.set(r)
                    r
                }
                return OnDeviceTranscriber(recognizer, executor)
            } catch (t: Throwable) {
                // Cancelled between the load finishing and withContext returning: nobody else holds it.
                loaded.getAndSet(null)?.let { r ->
                    try { executor.execute { r.release() } } catch (_: RejectedExecutionException) { r.release() }
                }
                executor.shutdown()
                throw t
            }
        }
    }
}
