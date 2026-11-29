package app.hermes.companion.voice

import android.media.AudioDeviceInfo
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
     * Hermes' own voice can leak back into the microphone: true on the loudspeaker and earpiece, false on a headset.
     * The echo guards (the raised onset bar while Hermes talks) apply only while this is true.
     */
    var echoRisk: Boolean get() = true; set(_) {}
    /** The microphone that belongs to the call's route, read each time the recorder is built; null leaves it to Android. */
    var inputDevice: () -> AudioDeviceInfo? get() = { null }; set(_) {}
    /** The call moved to another route (headset in or out): rebuild the recorder on [inputDevice] and relearn the room. */
    fun routeChanged() {}
    /** How long the capture waited after the last word before it ended the latest utterance; 0 before the first one. */
    val lastEndpointSilenceMs: Int get() = 0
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
    @Volatile override var echoRisk: Boolean = true
    @Volatile override var inputDevice: () -> AudioDeviceInfo? = { null }
    @Volatile override var lastEndpointSilenceMs: Int = 0
    @Volatile private var rebuild = false
    /** The microphone the recorder was built for; a route change that keeps it needs no new recorder. */
    @Volatile private var builtFor: Int? = null
    private var job: Job? = null

    override fun routeChanged() { rebuild = true }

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
                // Follow the call's route (a headset's own microphone). A device that refuses leaves Android's choice.
                builtFor = runCatching { inputDevice()?.also { next.setPreferredDevice(it) } }.getOrNull()?.id
                try {
                    if (AcousticEchoCanceler.isAvailable()) aec = AcousticEchoCanceler.create(next.audioSessionId)?.also { it.enabled = true }
                    if (NoiseSuppressor.isAvailable()) ns = NoiseSuppressor.create(next.audioSessionId)?.also { it.enabled = true }
                } catch (e: RuntimeException) { aec?.release(); ns?.release(); aec = null; ns = null; next.release(); throw e }
                recorder = next
                return next
            }
            /** An audioserver restart takes a second or two; keep trying for about 2.5 s. */
            suspend fun reopen(): AudioRecord {
                var last: Exception? = null
                repeat(5) {
                    delay(500)
                    try { return open() } catch (e: CancellationException) { throw e } catch (e: Exception) { last = e }
                }
                throw last ?: IllegalStateException("Microphone unavailable")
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
                    if (rebuild) {
                        rebuild = false
                        // Speaker to earpiece keeps the same microphone: nothing to rebuild.
                        if (runCatching { inputDevice()?.id }.getOrNull() != builtFor) {
                            // The route changed to another microphone: a recorder opened for the old one keeps hearing it.
                            close(); detector.reset(); detector.forgetRoom()
                            // Nothing restarted the audio server, so there is no reason to wait before opening again.
                            audio = try { open() } catch (e: CancellationException) { throw e } catch (e: Exception) { reopen() }
                            audio!!.startRecording(); recording = true
                            if (inUtterance) { inUtterance = false; post { onNoise() } }
                            continue
                        }
                    }
                    if (!recording) { mic.startRecording(); recording = true; post { onReady(true) } }
                    val n = mic.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
                    ensureActive()
                    if (n == AudioRecord.ERROR_DEAD_OBJECT && recoveries < 3) {
                        // Route changes and audioserver restarts invalidate the recorder; rebuild it.
                        recoveries++
                        android.util.Log.w("VoiceCapture", "Microphone restarted after a route change")
                        close(); detector.reset()
                        audio = reopen(); audio!!.startRecording(); recording = true
                        if (inUtterance) { inUtterance = false; post { onNoise() } }
                        continue
                    }
                    check(n > 0) { "Microphone recording failed" }
                    if (++frames % 1500 == 0) recoveries = 0 // 30 s of good audio forgives earlier route changes.
                    if (frames % 25 == 0) {
                        check(mic.activeRecordingConfiguration?.isClientSilenced != true) { "Another app is using the microphone" }
                    }
                    if (muted) { detector.reset(); continue }
                    detector.outputAudible = outputAudible
                    detector.echoRisk = echoRisk
                    val frame = detector.feed(samples, n)
                    if (frames % 5 == 0) { val level = frame.level; post { onLevel(level) } }
                    if (frame.started) { inUtterance = true; post { if (!muted) onSpeech() } }
                    if (frame.discarded) { inUtterance = false; post { onNoise() } }
                    frame.pcm?.let { pcm ->
                        inUtterance = false
                        lastEndpointSilenceMs = frame.endpointSilenceMs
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
 * 20 ms PCM frames, 300 ms pre-roll and utterances bounded at 30 s.
 *
 * The room floor is the minimum frame energy over the last 1.5 s of non-speech, so steady noise
 * (fans, cars) is learned quickly while speech, which always has dips, never raises it. Onset
 * needs 120 ms of loud frames within 240 ms rather than strictly consecutive frames, and a lower
 * continue threshold keeps soft passages inside one utterance.
 */
internal class ContinuousUtteranceDetector(private val pacingMs: Int = 900) {
    init { require(pacingMs in setOf(600, 900, 1400)) }
    private val preRoll = ByteArray(9600)
    private var preCount = 0
    private var preHead = 0
    private val history = DoubleArray(FLOOR_FRAMES)
    private var historyCount = 0
    private var historyHead = 0
    private var floor = 0.0
    /** Median non-speech energy: babble hovers well above its minimum, so endings use this too. */
    private var ambient = 0.0
    private val sorted = DoubleArray(FLOOR_FRAMES)
    private val onset = BooleanArray(ONSET_WINDOW)
    private var onsetHead = 0
    private var onsetLoud = 0
    private var voicedFrames = 0
    private var quiet = 0
    private var sinceDip = 0
    private var minSinceDip = Double.MAX_VALUE
    /** Smoothed level of this utterance's loud frames; reverb tails well below it count as silence. */
    private var speechLevel = 0.0
    private val buffer = ClearedPcmBuffer()
    private var current: ClearedPcmBuffer? = null
    /** While Hermes is audible, echo residual must not count as the caller barging in. */
    @Volatile var outputAudible = false
    /** False on a headset: Hermes' voice cannot reach the microphone, so [outputAudible] changes nothing. */
    @Volatile var echoRisk = true

    fun feed(samples: ShortArray, count: Int = samples.size): CaptureFrame {
        require(count in 1..samples.size)
        val rms = sqrt((0 until count).sumOf { samples[it].toDouble() * samples[it] } / count)
        val audible = outputAudible && echoRisk
        if (current == null && !audible) learnFloor(rms)
        val start = maxOf(MIN_START, floor * START_RATIO) * (if (audible) AUDIBLE_RATIO else 1.0)
        val keep = maxOf(MIN_CONTINUE, floor * CONTINUE_RATIO, ambient * AMBIENT_RATIO, speechLevel * SPEECH_TAIL_RATIO) *
            (if (audible) AUDIBLE_CONTINUE_RATIO else 1.0)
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
                current = buffer.apply {
                    clear()
                    val begin = (preHead - preCount + preRoll.size) % preRoll.size
                    repeat(preCount) { write(preRoll[(begin + it) % preRoll.size]) }
                }
                voicedFrames = onsetLoud; quiet = 0; sinceDip = 0; minSinceDip = Double.MAX_VALUE; started = true
                speechLevel = rms
                onset.fill(false); onsetLoud = 0
            }
        } else {
            current!!.write(bytes)
            if (rms >= keep) { quiet = 0; voicedFrames++ } else quiet += count
            if (rms >= start) speechLevel = speechLevel * 0.9 + rms * 0.1
            if (rms < keep) { sinceDip = 0; minSinceDip = Double.MAX_VALUE } else { sinceDip += count; minSinceDip = minOf(minSinceDip, rms) }
        }
        bytes.fill(0)
        val output = current ?: return CaptureFrame(started, level = level)
        // Speech always dips between words; four seconds without one is noise that arrived mid-utterance.
        val stationary = sinceDip >= 16000 * 4
        if (quiet >= 16 * adaptiveQuietMs(pacingMs, voicedFrames * 20, outputAudible && echoRisk) || stationary || output.size >= MAX_UTTERANCE_BYTES) {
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
        history.copyInto(sorted, 0, 0, historyCount)
        sorted.sort(0, historyCount)
        floor = sorted[0]
        ambient = sorted[historyCount / 2]
    }

    private fun seedFloor(rms: Double) {
        history.fill(rms); historyCount = history.size; historyHead = 0; floor = rms; ambient = rms
    }

    /** A new microphone hears a different room: forget the learned floor so onset is judged afresh. */
    fun forgetRoom() {
        history.fill(0.0); historyCount = 0; historyHead = 0; floor = 0.0; ambient = 0.0
    }

    /** Clears any utterance in progress; the learned room floor survives. */
    fun reset() {
        current?.clear(); current = null
        preRoll.fill(0); preCount = 0; preHead = 0
        onset.fill(false); onsetHead = 0; onsetLoud = 0
        voicedFrames = 0; quiet = 0; sinceDip = 0; minSinceDip = Double.MAX_VALUE; speechLevel = 0.0
    }

    private companion object {
        const val FLOOR_FRAMES = 75
        const val ONSET_WINDOW = 12
        const val ONSET_FRAMES = 6
        const val MIN_VOICED_FRAMES = 10
        const val MIN_START = 300.0
        const val MIN_CONTINUE = 180.0
        const val START_RATIO = 2.8
        const val CONTINUE_RATIO = 2.3
        const val SPEECH_TAIL_RATIO = 0.12
        const val AMBIENT_RATIO = 1.4
        const val AUDIBLE_RATIO = 2.0
        const val AUDIBLE_CONTINUE_RATIO = 1.5
        /** One spoken turn; longer monologues are split rather than uploaded as minutes of audio. */
        const val MAX_UTTERANCE_BYTES = 16000 * 2 * 30
    }
}

/**
 * How long to wait after the last word before calling the utterance finished. The setting is the base; a hesitation of
 * 0.6 to 1 s waits up to 300 ms longer, and a long run of speech usually ends decisively so it waits up to 200 ms less.
 * Under 0.6 s ("stop", "yes", "no") and anything said over Hermes' voice keep the plain setting, so commands are never
 * slowed. Never outside 600..1,400 ms, and never further than that from the setting.
 */
internal fun adaptiveQuietMs(baseMs: Int, voicedMs: Int, hermesAudible: Boolean = false): Int {
    val adjusted = when {
        voicedMs < 600 || hermesAudible && voicedMs < 4_000 -> baseMs
        voicedMs < 1_000 -> baseMs + 300
        voicedMs > 4_000 -> baseMs - 200
        else -> baseMs
    }
    return adjusted.coerceIn(maxOf(600, baseMs - 200), minOf(1_400, baseMs + 300))
}

internal fun wavPcm16(pcm: ByteArray): ByteArray = java.nio.ByteBuffer.allocate(44 + pcm.size)
    .order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()); putInt(36 + pcm.size); put("WAVEfmt ".toByteArray()); putInt(16)
        putShort(1); putShort(1); putInt(16000); putInt(32000); putShort(2); putShort(16)
        put("data".toByteArray()); putInt(pcm.size); put(pcm)
    }.array()

/** Fixed capacity avoids uncleared copies from a growable output stream; one per detector, reused. */
private class ClearedPcmBuffer {
    private val bytes = ByteArray(16000 * 2 * 30 + 640)
    var size = 0; private set
    fun write(byte: Byte) { check(size < bytes.size); bytes[size++] = byte }
    fun write(value: ByteArray) { check(size + value.size <= bytes.size); value.copyInto(bytes, size); size += value.size }
    fun toByteArray() = bytes.copyOf(size)
    fun clear() { bytes.fill(0); size = 0 }
}
