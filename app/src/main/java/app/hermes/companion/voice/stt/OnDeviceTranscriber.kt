package app.hermes.companion.voice.stt

import com.k2fsa.sherpa.onnx.OfflineRecognizer
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * sherpa-onnx offline recogniser for one installed [SpeechModelSpec]. Open it when a call
 * starts (loading takes seconds and hundreds of MB) and close it when the call ends.
 *
 * Decodes run one at a time on a private thread, never on Main or the IO pool, so a slow
 * decode cannot stall the UI or overlap with another. [close] queues the release behind any
 * decode in flight.
 */
class OnDeviceTranscriber private constructor(
    private val recognizer: OfflineRecognizer,
    private val executor: ExecutorService,
) : UtteranceTranscriber {
    private val closed = AtomicBoolean(false)
    private val dispatcher = executor.asCoroutineDispatcher()
    override val failureNotice = "Couldn't understand that. Say it again."

    override suspend fun transcribe(wav: ByteArray): String {
        check(!closed.get()) { "Speech recognition has been closed" }
        return withContext(dispatcher) { decode(recognizer, pcm16ToFloat(wav)) }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        executor.execute { recognizer.release() }
        executor.shutdown()
    }

    internal companion object {
        /** Threads for the big cores; the phone's four performance cores decode fastest at four. */
        const val THREADS = 4

        internal suspend fun open(spec: SpeechModelSpec, dir: File, threads: Int = THREADS): OnDeviceTranscriber {
            val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "stt") }
            val dispatcher = executor.asCoroutineDispatcher()
            try {
                val recognizer = withContext(dispatcher) {
                    OfflineRecognizer(null, spec.config(dir, threads)).also { decode(it, FloatArray(16000)) } // warm-up: one second of silence
                }
                return OnDeviceTranscriber(recognizer, executor)
            } catch (e: Throwable) {
                executor.shutdown()
                throw e
            }
        }

        private fun decode(recognizer: OfflineRecognizer, samples: FloatArray): String {
            val stream = recognizer.createStream()
            try {
                stream.acceptWaveform(samples, 16000)
                recognizer.decode(stream)
                return recognizer.getResult(stream).text.trim()
            } finally { stream.release() }
        }
    }
}
