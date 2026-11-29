package app.hermes.companion.calls

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import app.hermes.companion.MainActivity
import app.hermes.companion.routeSymbol
import app.hermes.companion.domain.CallInvitation
import app.hermes.companion.domain.CallState
import app.hermes.companion.domain.CallTrigger
import app.hermes.companion.settings.CompanionAppTheme
import app.hermes.companion.settings.CompanionSystemBars
import app.hermes.companion.voice.route.AndroidAudioPort
import app.hermes.companion.voice.route.RouteKind
import app.hermes.companion.voice.route.RouteRules
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The full-screen call. Shows over the lock screen (like the main activity) but opens nothing else: Answer hands the
 * call to the main activity, which still applies the app lock. Reached only through this app's own notification.
 */
class IncomingCallActivity : ComponentActivity() {
    private var restored by mutableStateOf(false)
    private var connecting by mutableStateOf(false)
    private var needsMicrophone by mutableStateOf(false)
    private var ended by mutableStateOf<String?>(null)
    private var routeLabel by mutableStateOf("Speaker")
    private var routeKind by mutableStateOf(RouteKind.SPEAKER)
    private lateinit var micLauncher: androidx.activity.result.ActivityResultLauncher<String>
    private var origin = ""
    private var id = ""
    private lateinit var runtime: CallsRuntime
    /** The phone is locked: the screen says only that a call is coming until the user unlocks. */
    private var locked by mutableStateOf(true)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runtime = application.callsRuntime()
        if (!readIntent(intent)) { finish(); return }
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) { setShowWhenLocked(true); setTurnScreenOn(true) }
        else @Suppress("DEPRECATION") window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        micLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            needsMicrophone = !granted
            if (granted) answer()
        }
        refreshRoute()
        val calls = runtime.calls
        locked = isLocked()
        setContent {
            CompanionAppTheme {
                CompanionSystemBars(window)
                val ringing by calls.ringing.collectAsStateWithLifecycle()
                val invitation = ringing?.takeIf { it.id == id }
                var left by remember { mutableStateOf(0) }
                LaunchedEffect(invitation?.id) {
                    while (invitation != null) {
                        left = ((invitation.remainingMs(System.currentTimeMillis()) + 999) / 1000).toInt()
                        locked = isLocked()  // the details appear as soon as the user unlocks
                        if (left <= 0) break
                        delay(1_000)
                    }
                }
                // The call rang and the time ran out, or the host cancelled it: say so, don't leave a dead screen.
                val message = ended ?: if (restored && invitation == null && !connecting) "This call has ended." else null
                val shown = invitation ?: CallInvitation(id, origin, "", "", "Hermes", "", "", "", false,
                    CallTrigger.CHAT, "", CallState.PENDING, 0, 0)
                IncomingCallScreen(
                    IncomingCallUi(profile = shown.profile, agent = shown.agent, reason = shown.reason, secondsLeft = left,
                        routeLabel = routeLabel, routeSymbol = routeSymbol(routeKind),
                        test = shown.trigger == CallTrigger.TEST,
                        needsMicrophone = needsMicrophone, connecting = connecting, endedMessage = message, concealed = locked),
                    onAnswer = ::answer, onDecline = ::decline, onAllowMicrophone = ::askMicrophone, onClose = ::finish,
                )
            }
        }
        lifecycleScope.launch {
            // After a process restart the shade still shows the ring: fetch the invitation again and run every check, but do not ring again.
            if (calls.ringing.value?.id != id) calls.restoreRing(origin, id)
            restored = true
            if (intent.action == ANSWER && calls.ringing.value?.id == id) answer()
        }
        // The call screen goes away when the ring does.
        lifecycleScope.launch {
            calls.ringing.collect { current -> if (restored && !connecting && ended == null && current?.id != id) { delay(1_500); if (calls.ringing.value?.id != id) finish() } }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (readIntent(intent) && intent.action == ANSWER) answer()
    }

    override fun onResume() {
        super.onResume()
        locked = isLocked()
    }

    private fun isLocked(): Boolean = getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked != false

    private fun readIntent(intent: Intent): Boolean {
        if (!IncomingCallIntents.valid(intent, runtime.store)) return false
        id = IncomingCallIntents.id(intent)
        origin = IncomingCallIntents.origin(intent)
        return true
    }

    private fun refreshRoute() {
        val port = AndroidAudioPort(this)
        val route = runCatching { RouteRules.automatic(RouteRules.routes(port.communicationDevices(), port.outputDevices())) }.getOrNull()
        routeLabel = route?.label ?: "Speaker"
        routeKind = route?.kind ?: RouteKind.SPEAKER
    }

    private fun askMicrophone() { micLauncher.launch(Manifest.permission.RECORD_AUDIO) }

    private fun answer() {
        if (connecting) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needsMicrophone = true
            return
        }
        needsMicrophone = false
        connecting = true
        lifecycleScope.launch {
            when (val result = runtime.calls.answer(origin, id)) {
                is AnswerResult.Answered -> {
                    startActivity(Intent(this@IncomingCallActivity, MainActivity::class.java).setAction(ACTION_ANSWER_CALL)
                        .putExtra(MainActivity.EXTRA_NONCE, runtime.launchNonce).putExtra(EXTRA_ID, id)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP))
                    finish()
                }
                is AnswerResult.Gone -> { connecting = false; ended = result.message }
            }
        }
    }

    private fun decline() {
        lifecycleScope.launch { runtime.calls.decline(origin, id); finish() }
    }

    companion object {
        const val RING = "companion.calls.RING"
        const val ANSWER = "companion.calls.ANSWER"
        const val ACTION_ANSWER_CALL = "companion.calls.ANSWER_CALL"
        const val EXTRA_ID = IncomingCallIntents.EXTRA_ID
        const val EXTRA_ORIGIN = IncomingCallIntents.EXTRA_ORIGIN
    }
}
