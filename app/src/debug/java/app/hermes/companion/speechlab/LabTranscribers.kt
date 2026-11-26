package app.hermes.companion.speechlab

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Debug
import android.os.SystemClock
import app.hermes.companion.data.remote.DashboardClient
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/** One engine the lab can score. On-device models and the host share this so results line up. */
internal interface LabTranscriber : AutoCloseable {
    val engine: String
    suspend fun transcribe(wav: ByteArray): String
    override fun close() {}
}

/**
 * sherpa-onnx offline recogniser for one installed [SpeechModelSpec]. Construction loads the
 * model (hundreds of MB); decodes run one at a time on [dispatcher], never on Main or IO.
 */
internal class OnDeviceLabTranscriber(
    spec: SpeechModelSpec,
    dir: File,
    threads: Int,
    private val dispatcher: CoroutineDispatcher,
) : LabTranscriber {
    override val engine = spec.id
    private val recognizer = OfflineRecognizer(null, spec.config(dir, threads))

    override suspend fun transcribe(wav: ByteArray): String = withContext(dispatcher) {
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(pcm16ToFloat(wav), 16000)
            recognizer.decode(stream)
            recognizer.getResult(stream).text.trim()
        } finally { stream.release() }
    }

    override fun close() = recognizer.release()
}

/** Today's path: the connected Hermes host transcribes the same WAV. Baseline only. */
internal class HostLabTranscriber(
    private val client: DashboardClient,
    private val origin: String,
    private val profile: String,
) : LabTranscriber {
    override val engine = "host"
    override suspend fun transcribe(wav: ByteArray) =
        client.transcribeAudio(origin, profile, wav, "audio/wav").text.trim()
}

/** Strips a 44-byte PCM16 WAV header (as written by the lab and the call capture) and scales to -1..1. */
internal fun pcm16ToFloat(wav: ByteArray): FloatArray {
    val offset = if (wav.size >= 44 && String(wav, 0, 4) == "RIFF") 44 else 0
    val buffer = ByteBuffer.wrap(wav, offset, wav.size - offset).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    return FloatArray(buffer.remaining()) { buffer.get(it) / 32768f }
}

internal fun wavDurationMs(wav: ByteArray): Long = ((wav.size - 44).coerceAtLeast(0) / 2) * 1000L / 16000

/** Peak native heap and PSS while [block] runs, sampled every 200 ms; PSS is the honest number. */
internal class MemoryProbe {
    var peakNativeMb = 0.0; private set
    var peakPssMb = 0.0; private set

    fun sampleNow() {
        peakNativeMb = maxOf(peakNativeMb, Debug.getNativeHeapAllocatedSize() / 1_048_576.0)
        peakPssMb = maxOf(peakPssMb, Debug.getPss() / 1024.0)
    }

    suspend fun <T> during(block: suspend () -> T): T = coroutineScope {
        val sampler = launch { while (true) { sampleNow(); delay(200) } }
        try { block() } finally { sampler.cancel(); sampleNow() }
    }

    fun reset() { peakNativeMb = 0.0; peakPssMb = 0.0 }
}

internal fun batteryTemperatureC(context: Context): Double? =
    androidx.core.content.ContextCompat.registerReceiver(context, null, IntentFilter(Intent.ACTION_BATTERY_CHANGED),
        androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        ?.takeIf { it != Int.MIN_VALUE }?.div(10.0)

internal inline fun <T> timed(block: () -> T): Pair<T, Long> {
    val start = SystemClock.elapsedRealtime()
    val value = block()
    return value to SystemClock.elapsedRealtime() - start
}
