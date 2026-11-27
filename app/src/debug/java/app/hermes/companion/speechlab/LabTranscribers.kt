package app.hermes.companion.speechlab


import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Debug
import android.os.SystemClock
import app.hermes.companion.data.remote.DashboardClient
import app.hermes.companion.voice.stt.OnDeviceTranscriber
import app.hermes.companion.voice.stt.SpeechModelSpec
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope

/** One engine the lab can score. On-device models and the host share this so results line up. */
internal interface LabTranscriber : AutoCloseable {
    val engine: String
    suspend fun transcribe(wav: ByteArray): String
    override fun close() {}
}

/**
 * The same on-device transcriber the call loop uses, scored under the lab's engine name. Opening
 * it loads the model (hundreds of MB); closing it frees the memory.
 */
internal class OnDeviceLabTranscriber(
    spec: SpeechModelSpec,
    private val inner: OnDeviceTranscriber,
) : LabTranscriber {
    override val engine = spec.id
    override suspend fun transcribe(wav: ByteArray): String = inner.transcribe(wav)
    override fun close() = inner.close()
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
