package app.hermes.companion.voice

import android.media.AudioDeviceInfo
import app.hermes.companion.voice.route.RouteState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

interface SpeechInput {
    /** An app-owned capture loop may resume after a noise-only transcription. */
    val resumesCaptureAfterProcessing: Boolean get() = false
    val terminalErrors: Boolean get() = false
    /** True when the input signals actual microphone readiness through onStateChange(true). */
    val reportsReadiness: Boolean get() = false
    fun startListening(
        onPartial: (String) -> Unit = {},
        onResult: (String) -> Unit,
        onError: (String) -> Unit = {},
        onErrorCode: ((Int) -> Unit)? = null,
        onStateChange: (Boolean) -> Unit = {},
        onActivity: () -> Unit = {},
        onProcessing: () -> Unit = {},
    )
    fun stopListening()
}

interface SpeechOutput {
    fun feedToken(delta: String)
    /** Buffered speech can replace provisional text. Already-played system speech is not replayed. */
    fun reconcileFinal(text: String) = Unit
    fun finishFeed()
    fun stop()
    fun shutdown()
    /** Lowers audible speech while the caller may be talking; restoring it resumes normal volume. */
    fun duck(enabled: Boolean) = Unit
}

data class SpeechCallbacks(
    val onStart: () -> Unit,
    val onCompleted: () -> Unit,
    val onError: (String) -> Unit,
    /** Host output failed before any audio was handed to playback. */
    val onHostUnavailable: (String) -> Unit = onError,
)

/** One voice conversation owns focus and routing until it ends. */
interface VoiceAudioSessionControl {
    fun acquire(onLost: () -> Unit): Boolean
    fun release()
    /** Where call audio can go and where it goes now. Empty until [acquire] succeeds. */
    val routes: StateFlow<RouteState> get() = NoRoutes
    /** Use a connected headset, otherwise the loudspeaker, and forget any manual pick. False when not acquired. */
    fun autoRoute(): Boolean = true
    /** The caller picked [id] from [routes] for the rest of this call. False when it isn't available. */
    fun selectRoute(id: Int): Boolean = true
    fun clearRouteNotice() = Unit
    /** Re-read devices, e.g. after the Bluetooth permission was granted. */
    fun refreshRoutes() = Unit
    /** The microphone that belongs to the active route, for `AudioRecord.setPreferredDevice`; null = platform default. */
    fun preferredInput(): AudioDeviceInfo? = null
}

private val NoRoutes: StateFlow<RouteState> = MutableStateFlow(RouteState()).asStateFlow()
