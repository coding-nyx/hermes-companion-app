package app.hermes.companion.speechlab

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import app.hermes.companion.voice.wavPcm16
import java.io.ByteArrayOutputStream
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * Push-to-talk capture with the same front end as a Hermes voice call
 * (`ContinuousSpeechCapture`): VOICE_COMMUNICATION, 16 kHz mono PCM16, platform AEC, and the
 * extra NoiseSuppressor unless [extraNoiseSuppression] is off (the research doc asks whether it
 * hurts recognition). Stops at [stop] or after 30 s, like a call utterance.
 */
internal class LabRecorder {
    @Volatile private var stopRequested = false
    @Volatile var level = 0f; private set

    fun stop() { stopRequested = true }

    @SuppressLint("MissingPermission") // The screen requests RECORD_AUDIO before recording.
    suspend fun record(extraNoiseSuppression: Boolean): ByteArray = withContext(Dispatchers.IO) {
        stopRequested = false
        val minimum = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0) { "Microphone unavailable" }
        val audio = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum * 2, 32000))
        if (audio.state != AudioRecord.STATE_INITIALIZED) { audio.release(); error("Microphone unavailable") }
        val aec = if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(audio.audioSessionId)?.also { it.enabled = true } else null
        val ns = if (extraNoiseSuppression && NoiseSuppressor.isAvailable()) NoiseSuppressor.create(audio.audioSessionId)?.also { it.enabled = true } else null
        val pcm = ByteArrayOutputStream(16000 * 2 * 8)
        try {
            audio.startRecording()
            val samples = ShortArray(320)
            val bytes = ByteArray(samples.size * 2)
            while (coroutineContext.isActive && !stopRequested && pcm.size() < MAX_BYTES) {
                val n = audio.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
                if (n <= 0) error("Microphone stopped (code $n)")
                var energy = 0.0
                for (i in 0 until n) {
                    val s = samples[i].toInt()
                    energy += s * s.toDouble()
                    bytes[i * 2] = (s and 0xFF).toByte(); bytes[i * 2 + 1] = (s shr 8).toByte()
                }
                pcm.write(bytes, 0, n * 2)
                level = (sqrt(energy / n) / 3000.0).coerceIn(0.0, 1.0).toFloat()
            }
        } finally {
            level = 0f
            runCatching { audio.stop() }
            aec?.release(); ns?.release(); audio.release()
        }
        wavPcm16(pcm.toByteArray())
    }

    companion object { const val MAX_BYTES = 16000 * 2 * 30 }
}
