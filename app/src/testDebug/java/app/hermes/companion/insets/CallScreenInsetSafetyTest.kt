package app.hermes.companion.insets

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.hermes.companion.calls.IncomingCallScreen
import app.hermes.companion.calls.IncomingCallUi
import app.hermes.testsupport.insets.*
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Hermes calls you: the full-screen call in every state, under gesture, three-button, notch and Galaxy S22 insets at 1x and
 * 1.5x/2x text in light and dark. Answer and Decline must never sit under a bar, and long names and reasons must reflow.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class, qualifiers = "w360dp-h780dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CallScreenInsetSafetyTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private var view by mutableStateOf("")

    @After fun restoreFontScale() { org.robolectric.RuntimeEnvironment.setFontScale(1f) }

    private val ring = IncomingCallUi("coder", "coder", "The deploy is blocked on a failing migration and I need a decision before 5.", 38, "Galaxy Buds2", "bluetooth")

    private fun mount(font: Float) = rule.mountEdgeToEdge(font) {
        when (view) {
            "call" -> IncomingCallScreen(ring, {}, {}, {}, {})
            "call-locked" -> IncomingCallScreen(ring.copy(concealed = true), {}, {}, {}, {})
            "call-test" -> IncomingCallScreen(ring.copy(test = true, reason = ""), {}, {}, {}, {})
            "call-mic" -> IncomingCallScreen(ring.copy(needsMicrophone = true), {}, {}, {}, {})
            "call-connecting" -> IncomingCallScreen(ring.copy(connecting = true), {}, {}, {}, {})
            "call-ended" -> IncomingCallScreen(ring.copy(endedMessage = "This call has ended."), {}, {}, {}, {})
            "call-long" -> IncomingCallScreen(ring.copy(agent = "a-very-long-agent-name-that-wraps", reason = "x ".repeat(70), routeLabel = "Wired headset, phone mic"), {}, {}, {}, {})
            else -> Unit
        }
    }

    private fun show(name: String) { rule.runOnIdle { view = name }; rule.mainClock.advanceTimeBy(500) }

    private fun sweep(font: Float, theme: String) {
        mount(font)
        val run = InsetRun(rule, "call-screen", "$theme-${font}x")
        listOf("call", "call-locked", "call-test", "call-mic", "call-connecting", "call-ended", "call-long").forEach { show(it); run.check(it) }
        run.finish()
    }

    @Test fun lightGestureAndButtons() = sweep(1f, "light")
    @Config(qualifiers = "w360dp-h780dp-night-xhdpi") @Test fun darkLargeText() = sweep(1.5f, "dark")
    @Config(qualifiers = S22Qualifiers) @Test fun s22Light() = sweep(1f, "s22-light")
    @Config(qualifiers = S22NightQualifiers) @Test fun s22DarkDoubleText() = sweep(2f, "s22-dark")
}
