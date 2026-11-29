package app.hermes.companion.voice

import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import kotlin.math.PI
import kotlin.math.sin

/** A very short sound that says "still working" while Hermes is quiet, so a pause does not feel like a dropped call. */
fun interface ThinkingCue { fun play() }

/** One soft, low tone with a smooth fade, played on the call's own audio route at a low level. */
internal class AndroidThinkingCue : ThinkingCue {
    override fun play() {
        runCatching {
            val rate = 16_000
            val count = rate * DURATION_MS / 1000
            val pcm = ShortArray(count) { i ->
                val envelope = sin(PI * i / count) // fades in and out: no click
                (sin(2 * PI * FREQUENCY * i / rate) * envelope * AMPLITUDE).toInt().toShort()
            }
            val track = AudioTrack.Builder().setAudioAttributes(VoiceAudioSession.attributes)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(count * 2).build()
            track.write(pcm, 0, count)
            track.play()
            Handler(Looper.getMainLooper()).postDelayed({ runCatching { track.release() } }, DURATION_MS + 300L)
        }
    }

    private companion object {
        const val DURATION_MS = 180
        const val FREQUENCY = 392.0
        const val AMPLITUDE = 2_400.0 // about 7% of full scale
    }
}
