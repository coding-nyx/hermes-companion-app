package app.hermes.companion.voice

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import kotlinx.coroutines.*
import kotlin.math.sqrt

/** One microphone owner, including while transcription and speaker playback are in progress. */
interface CallSpeechCapture {
    var muted: Boolean
    /** Hermes speech is audible; the capture raises its onset bar against echo residual. */
    var outputAudible: Boolean
    /**
     * [onSpeech] fires at a credible onset. Exactly one of [onUtterance] or [onNoise] follows it
     * unless the capture stops first. [onLevel] reports a 0..1 input level about ten times a second.
     */
    fun start(scope: CoroutineScope, onReady: (Boolean) -> Unit, onSpeech: () -> Unit,
        onUtterance: (ByteArray) -> Unit, onError: (String) -> Unit,
        onNoise: () -> Unit = {}, onLevel: (Float) -> Unit = {})
    fun stop(): Job?
}

class ContinuousSpeechCapture(private val pacingMs: Int = 900) : CallSpeechCapture {
    @Volatile private var recorder: AudioRecord? = null
    @Volatile override var muted: Boolean = false
    @Volatile override var outputAudible: Boolean = false
    private var job: Job? = null

    override fun start(scope: CoroutineScope, onReady: (Boolean) -> Unit, onSpeech: () -> Unit,
        onUtterance: (ByteArray) -> Unit, onError: (String) -> Unit, onNoise: () -> Unit, onLevel: (Float) -> Unit) {
        check(job == null)
        job = scope.launch(Dispatchers.IO) {
            var audio: AudioRecord? = null
            var aec: AcousticEchoCanceler? = null
            var ns: NoiseSuppressor? = null
            val samples = ShortArray(320)
            val detector = ContinuousUtteranceDetector(pacingMs)
            // Callbacks are posted, never awaited: a busy main thread must not overrun the recorder.
            fun post(block: () -> Unit) { launch(Dispatchers.Main) { block() } }
            fun open(): AudioRecord {
                val minimum = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                check(minimum > 0) { "Microphone unavailable" }
                val next = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum * 2, 32000))
                if (next.state != AudioRecord.STATE_INITIALIZED) { next.release(); error("Microphone unavailable") }
                recorder = next
                if (AcousticEchoCanceler.isAvailable()) aec = AcousticEchoCanceler.create(next.audioSessionId)?.also { it.enabled = true }
                if (NoiseSuppressor.isAvailable()) ns = NoiseSuppressor.create(next.audioSessionId)?.also { it.enabled = true }
                return next
            }
            fun close() {
                aec?.release(); ns?.release(); aec = null; ns = null
                audio?.let { runCatching { it.stop() }; it.release() }
                audio = null; recorder = null
            }
            try {
                audio = open()
                var recording = !muted
                if (recording) audio!!.startRecording()
                withContext(Dispatchers.Main.immediate) { onReady(recording) }
                var frames = 0
                var recoveries = 0
                var inUtterance = false
                while (isActive) {
                    val mic = audio!!
                    if (muted) {
                        if (recording) { mic.stop(); recording = false; post { onReady(false) } }
                        if (inUtterance) { inUtterance = false; post { onNoise() } }
                        detector.reset(); delay(50); continue
                    }
                    if (!recording) { mic.startRecording(); recording = true; post { onReady(true) } }
                    val n = mic.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
                    ensureActive()
                    if (n == AudioRecord.ERROR_DEAD_OBJECT && recoveries < 3) {
                        // Route changes and audioserver restarts invalidate the recorder; rebuild it.
                        recoveries++
                        android.util.Log.w("VoiceCapture", "Microphone restarted after a route change")
                        close(); detector.reset(); delay(100)
                        audio = open(); audio!!.startRecording(); recording = true
                        if (inUtterance) { inUtterance = false; post { onNoise() } }
                        continue
                    }
                    check(n > 0) { "Microphone recording failed" }
                    if (++frames % 25 == 0) {
                        check(mic.activeRecordingConfiguration?.isClientSilenced != true) { "Another app is using the microphone" }
                    }
                    if (muted) { detector.reset(); continue }
                    detector.outputAudible = outputAudible
                    val frame = detector.feed(samples, n)
                    if (frames % 5 == 0) { val level = frame.level; post { onLevel(level) } }
                    if (frame.started) { inUtterance = true; post { if (!muted) onSpeech() } }
                    if (frame.discarded) { inUtterance = false; post { onNoise() } }
                    frame.pcm?.let { pcm ->
                        inUtterance = false
                        android.util.Log.i("VoiceTiming", "endpoint_silence_ms=${frame.endpointSilenceMs} bytes=${pcm.size}")
                        val wav = wavPcm16(pcm)
                        pcm.fill(0)
                        post { if (!muted) onUtterance(wav) else { wav.fill(0); onNoise() } }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: SecurityException) {
                withContext(Dispatchers.Main.immediate) { onError("Microphone permission was denied or revoked") }
            }
            catch (e: Exception) { withContext(Dispatchers.Main.immediate) { onError(e.message ?: "Microphone unavailable") } }
            finally {
                samples.fill(0); detector.reset()
                close()
                withContext(NonCancellable + Dispatchers.Main.immediate) { onLevel(0f); onReady(false) }
            }
        }
    }
    override fun stop(): Job? {
        val old = job; old?.cancel(); job = null
        recorder?.let { runCatching { it.stop() } }
        return old
    }
}

internal data class CaptureFrame(
    val started: Boolean = false,
    val pcm: ByteArray? = null,
    val endpointSilenceMs: Int = 0,
    /** An onset that never became speech (a click, cough or door); nothing is transcribed. */
    val discarded: Boolean = false,
    /** Input level normalised to the current onset threshold, 0..1. */
    val level: Float = 0f,
)

/**
 * 20 ms PCM frames, 300 ms pre-roll and bounded two-minute utterances.
 *
 * The room floor is the minimum frame energy over the last 1.5 s of non-speech, so steady noise
 * (fans, cars) is learned quickly while speech, which always has dips, never raises it. Onset
 * needs 120 ms of loud frames within 240 ms rather than strictly consecutive frames, and a lower
 * continue threshold keeps soft passages inside one utterance.
 */
internal class ContinuousUtteranceDetector(pacingMs: Int = 900) {
    private val quietLimit = 16 * pacingMs.also { require(it in setOf(600, 900, 1400)) }
    private val preRoll = ByteArray(9600)
    private var preCount = 0
    private var preHead = 0
    private val history = DoubleArray(FLOOR_FRAMES)
    private var historyCount = 0
    private var historyHead = 0
    private var floor = 0.0
    private val onset = BooleanArray(ONSET_WINDOW)
    private var onsetHead = 0
    private var onsetLoud = 0
    private var voicedFrames = 0
    private var quiet = 0
    private var sinceDip = 0
    private var minSinceDip = Double.MAX_VALUE
    private var current: ClearedPcmBuffer? = null
    /** While Hermes is audible, echo residual must not count as the caller barging in. */
    @Volatile var outputAudible = false

    fun feed(samples: ShortArray, count: Int = samples.size): CaptureFrame {
        require(count in 1..samples.size)
        val rms = sqrt((0 until count).sumOf { samples[it].toDouble() * samples[it] } / count)
        val audible = outputAudible
        if (current == null && !audible) learnFloor(rms)
        val start = maxOf(MIN_START, floor * START_RATIO) * (if (audible) AUDIBLE_RATIO else 1.0)
        val keep = maxOf(MIN_CONTINUE, floor * CONTINUE_RATIO)
        val level = (rms / start).coerceIn(0.0, 1.0).toFloat()
        val bytes = ByteArray(count * 2)
        for (i in 0 until count) { bytes[2*i] = samples[i].toByte(); bytes[2*i+1] = (samples[i].toInt() shr 8).toByte() }
        var started = false
        if (current == null) {
            for (byte in bytes) { preRoll[preHead] = byte; preHead = (preHead + 1) % preRoll.size; preCount = minOf(preRoll.size, preCount + 1) }
            if (onset[onsetHead]) onsetLoud--
            onset[onsetHead] = rms >= start
            if (onset[onsetHead]) onsetLoud++
            onsetHead = (onsetHead + 1) % onset.size
            if (onsetLoud >= ONSET_FRAMES) {
                current = ClearedPcmBuffer().apply {
                    val begin = (preHead - preCount + preRoll.size) % preRoll.size
                    repeat(preCount) { write(preRoll[(begin + it) % preRoll.size]) }
                }
                voicedFrames = onsetLoud; quiet = 0; sinceDip = 0; minSinceDip = Double.MAX_VALUE; started = true
                onset.fill(false); onsetLoud = 0
            }
        } else {
            current!!.write(bytes)
            if (rms >= keep) { quiet = 0; voicedFrames++ } else quiet += count
            if (rms < keep) { sinceDip = 0; minSinceDip = Double.MAX_VALUE } else { sinceDip += count; minSinceDip = minOf(minSinceDip, rms) }
        }
        bytes.fill(0)
        val output = current ?: return CaptureFrame(started, level = level)
        // Speech always dips between words; four seconds without one is noise that arrived mid-utterance.
        val stationary = sinceDip >= 16000 * 4
        if (quiet >= quietLimit || stationary || output.size >= 16000 * 2 * 120) {
            val endpointSilenceMs = quiet / 16
            val speech = voicedFrames >= MIN_VOICED_FRAMES
            val pcm = if (speech) output.toByteArray() else null
            if (stationary) seedFloor(minSinceDip)
            reset()
            return CaptureFrame(started, pcm, endpointSilenceMs, discarded = !speech, level = level)
        }
        return CaptureFrame(started, level = level)
    }

    private fun learnFloor(rms: Double) {
        history[historyHead] = rms
        historyHead = (historyHead + 1) % history.size
        historyCount = minOf(history.size, historyCount + 1)
        var min = Double.MAX_VALUE
        for (i in 0 until historyCount) min = minOf(min, history[i])
        floor = min
    }

    private fun seedFloor(rms: Double) {
        history.fill(rms); historyCount = history.size; historyHead = 0; floor = rms
    }

    /** Clears any utterance in progress; the learned room floor survives. */
    fun reset() {
        current?.clear(); current = null
        preRoll.fill(0); preCount = 0; preHead = 0
        onset.fill(false); onsetHead = 0; onsetLoud = 0
        voicedFrames = 0; quiet = 0; sinceDip = 0; minSinceDip = Double.MAX_VALUE
    }

    private companion object {
        const val FLOOR_FRAMES = 75
        const val ONSET_WINDOW = 12
        const val ONSET_FRAMES = 6
        const val MIN_VOICED_FRAMES = 10
        const val MIN_START = 300.0
        const val MIN_CONTINUE = 180.0
        const val START_RATIO = 2.8
        const val CONTINUE_RATIO = 1.8
        const val AUDIBLE_RATIO = 2.0
    }
}

internal fun wavPcm16(pcm: ByteArray): ByteArray = java.nio.ByteBuffer.allocate(44 + pcm.size)
    .order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()); putInt(36 + pcm.size); put("WAVEfmt ".toByteArray()); putInt(16)
        putShort(1); putShort(1); putInt(16000); putInt(32000); putShort(2); putShort(16)
        put("data".toByteArray()); putInt(pcm.size); put(pcm)
    }.array()

/** Fixed capacity avoids uncleared copies from a growable output stream. */
private class ClearedPcmBuffer {
    private val bytes = ByteArray(16000 * 2 * 120 + 640)
    var size = 0; private set
    fun write(byte: Byte) { check(size < bytes.size); bytes[size++] = byte }
    fun write(value: ByteArray) { check(size + value.size <= bytes.size); value.copyInto(bytes, size); size += value.size }
    fun toByteArray() = bytes.copyOf(size)
    fun clear() { bytes.fill(0); size = 0 }
}
