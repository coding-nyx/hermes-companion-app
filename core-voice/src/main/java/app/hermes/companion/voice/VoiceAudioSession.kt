package app.hermes.companion.voice

import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import app.hermes.companion.voice.route.AndroidAudioPort
import app.hermes.companion.voice.route.AudioManagerRouter
import app.hermes.companion.voice.route.AudioPort
import app.hermes.companion.voice.route.RouteState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow

/**
 * Foreground classic voice ownership. Routing goes through [AudioManagerRouter]; a future Telecom call
 * needs its own owner behind the same [VoiceAudioSessionControl] (during Telecom, routing belongs to Telecom).
 */
class VoiceAudioSession(private val context: Context, port: AudioPort? = null) : VoiceAudioSessionControl {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val router by lazy {
        AudioManagerRouter(port ?: AndroidAudioPort(context), CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
    }
    override val routes: StateFlow<RouteState> get() = router.state
    private var request: AudioFocusRequest? = null
    private var receiver: BroadcastReceiver? = null
    private var ownsMode = false

    override fun acquire(onLost: () -> Unit): Boolean {
        if (request != null) return true
        // A telephone/VoIP call already owns audio. Do not override its mode or route.
        if (manager.mode != AudioManager.MODE_NORMAL) return false
        val next = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes)
            // Let Android duck us for notifications and navigation prompts instead of ending the call.
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener({ change ->
                if (request != null && change < 0 && change != AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) onLost()
            }, Handler(Looper.getMainLooper()))
            .build()
        if (manager.requestAudioFocus(next) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        request = next
        try {
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            ownsMode = true
            router.start()
            // Unplugging a headset reroutes a call; it does not end it.
            val noisy = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && request != null)
                        android.util.Log.i("VoiceAudio", "Audio route changed during voice")
                }
            }
            ContextCompat.registerReceiver(context, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED)
            receiver = noisy
            return true
        } catch (e: RuntimeException) {
            release()
            return false
        }
    }

    override fun autoRoute(): Boolean = request != null && router.automatic()

    override fun selectRoute(id: Int): Boolean = request != null && router.select(id)

    override fun clearRouteNotice() = router.clearNotice()

    override fun refreshRoutes() = router.refresh()

    override fun preferredInput(): AudioDeviceInfo? = if (request != null) router.preferredInput() else null

    override fun release() {
        val old = request ?: return
        request = null
        receiver?.let { runCatching { context.unregisterReceiver(it) } }
        receiver = null
        runCatching { router.stop() }
        // MODE_NORMAL releases this process's mode request; it does not restore another app's mode.
        if (ownsMode) runCatching { manager.mode = AudioManager.MODE_NORMAL }
        ownsMode = false
        manager.abandonAudioFocusRequest(old)
    }

    companion object {
        val attributes: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    }
}
