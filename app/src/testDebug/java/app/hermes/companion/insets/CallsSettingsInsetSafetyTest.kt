package app.hermes.companion.insets

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.hermes.companion.calls.CallAgentRow
import app.hermes.companion.calls.CallHistoryRow
import app.hermes.companion.calls.CallHostRow
import app.hermes.companion.calls.CallScheduleRow
import app.hermes.companion.calls.CallsSettingsHost
import app.hermes.companion.calls.FullScreenAccess
import app.hermes.companion.calls.IncomingCallsSettingsUi
import app.hermes.companion.calls.LocalCallsSettings
import app.hermes.companion.settings.SettingsBottomSheet
import app.hermes.companion.insets.ClassicFixtures as F
import app.hermes.testsupport.insets.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Settings > Incoming calls (off, populated, empty) and its quiet-hours time sheet, under gesture, three-button, notch and Galaxy
 * S22 insets at 1x and 1.5x/2x text in light and dark. The last row must clear the navigation bar.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class, qualifiers = "w360dp-h780dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CallsSettingsInsetSafetyTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private var view by mutableStateOf("")

    @After fun restoreFontScale() { org.robolectric.RuntimeEnvironment.setFontScale(1f) }

    private class FakeCalls(initial: IncomingCallsSettingsUi) : CallsSettingsHost {
        override val ui: StateFlow<IncomingCallsSettingsUi> = MutableStateFlow(initial)
    }

    private val populated = IncomingCallsSettingsUi(
        enabled = true, fullScreen = FullScreenAccess.NEEDS_PERMISSION, canTest = true, testNotice = "Your host is ringing this phone.",
        hosts = listOf(CallHostRow("http://lab:9120", "Lab", listOf(
            CallAgentRow("http://lab:9120", "coder", "coder", true), CallAgentRow("http://lab:9120", "writer", "writer", true, pausedUntilMs = 1_795_953_600_000L),
            CallAgentRow("http://lab:9120", "ops", "ops", false)), listOf(CallScheduleRow("http://lab:9120", "daily-brief", true)))),
        history = listOf(CallHistoryRow("coder", "Deploy is blocked", "Answered", 1_795_953_600_000L),
            CallHistoryRow("writer", "Draft is ready", "Held back: quiet hours", 1_795_950_000_000L),
            CallHistoryRow("ops", "Disk is almost full on the build machine", "Missed", 1_795_940_000_000L)),
    )

    private fun mount(font: Float) = rule.mountEdgeToEdge(font) {
        when (view) {
            "settings-off", "settings-on", "settings-empty" -> CompositionLocalProvider(LocalCallsSettings provides FakeCalls(when (view) {
                "settings-on" -> populated
                "settings-empty" -> populated.copy(hosts = emptyList(), history = emptyList(), testNotice = null)
                else -> IncomingCallsSettingsUi()
            })) { SettingsBottomSheet(F.populated(), {}, { _, _ -> }, {}, {}, onToggleStay = {}, onNtfyTopicChange = {}, onSaveNtfy = {}, onDisconnect = {}, onDismiss = {}) }
            else -> Unit
        }
    }

    private fun show(name: String) { rule.runOnIdle { view = name }; rule.mainClock.advanceTimeBy(500) }

    private fun openPage(name: String) {
        show(""); show(name)
        rule.onNodeWithTag("settings.calls.open").performScrollTo().performClick(); rule.mainClock.advanceTimeBy(500)
    }

    private fun sweep(font: Float, theme: String) {
        mount(font)
        val run = InsetRun(rule, "calls-settings", "$theme-${font}x")
        listOf("settings-off", "settings-on", "settings-empty").forEach { name -> openPage(name); run.check(name) }
        // The quiet-hours time sheet, opened from the populated page.
        openPage("settings-on")
        rule.onNodeWithTag("calls.quiet.start").performScrollTo().performClick(); rule.mainClock.advanceTimeBy(500)
        run.check("settings-time-sheet", scrollEnd = false)
        run.finish()
    }

    @Test fun lightGestureAndButtons() = sweep(1f, "light")
    @Config(qualifiers = "w360dp-h780dp-night-xhdpi") @Test fun darkLargeText() = sweep(1.5f, "dark")
    @Config(qualifiers = S22Qualifiers) @Test fun s22Light() = sweep(1f, "s22-light")
    @Config(qualifiers = S22NightQualifiers) @Test fun s22DarkDoubleText() = sweep(2f, "s22-dark")
}
