package app.hermes.companion.voice

import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper

/**
 * Playback-only audio ownership for reading a message aloud. It takes audio focus and nothing else: no
 * communication mode, no Bluetooth call link and no router, so a Bluetooth headset plays over the ordinary
 * media route and the phone's own speaker is used when none is connected. Calls use [VoiceAudioSession].
 */
class ReadAloudAudioSession(context: Context) : VoiceAudioSessionControl {
    private val manager = context.getSystemService(AudioManager::class.java)
    private var request: AudioFocusRequest? = null

    override fun acquire(onLost: () -> Unit): Boolean {
        if (request != null) return true
        // A telephone/VoIP call already owns audio.
        if (manager.mode != AudioManager.MODE_NORMAL) return false
        val next = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(VoiceAudioSession.mediaAttributes)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener({ change ->
                if (request != null && change < 0 && change != AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) onLost()
            }, Handler(Looper.getMainLooper()))
            .build()
        if (manager.requestAudioFocus(next) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        request = next
        return true
    }

    override fun autoRoute(): Boolean = request != null

    override fun release() {
        val old = request ?: return
        request = null
        manager.abandonAudioFocusRequest(old)
    }
}
