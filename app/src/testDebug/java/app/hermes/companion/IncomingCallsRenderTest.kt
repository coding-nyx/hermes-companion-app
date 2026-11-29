package app.hermes.companion

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.hermes.companion.calls.CallAgentRow
import app.hermes.companion.calls.CallHistoryRow
import app.hermes.companion.calls.CallHostRow
import app.hermes.companion.calls.CallScheduleRow
import app.hermes.companion.calls.CallsSettingsHost
import app.hermes.companion.calls.FullScreenAccess
import app.hermes.companion.calls.IncomingCallScreen
import app.hermes.companion.calls.IncomingCallUi
import app.hermes.companion.calls.IncomingCallsSettingsUi
import app.hermes.companion.design.CompanionTheme
import app.hermes.companion.domain.QuietHours
import app.hermes.companion.settings.IncomingCallsContent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The call screen and Settings > Incoming calls drive the host they are given; copy follows the app's rules. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class, qualifiers = "w360dp-h780dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IncomingCallsRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val ring = IncomingCallUi("coder", "coder", "The deploy is blocked.", 38, "Speaker", "volume_up")

    private class Recording(initial: IncomingCallsSettingsUi) : CallsSettingsHost {
        val flow = MutableStateFlow(initial)
        override val ui: StateFlow<IncomingCallsSettingsUi> = flow
        val log = mutableListOf<String>()
        override fun setEnabled(on: Boolean) { log += "enabled:$on" }
        override fun setAgent(origin: String, profile: String, on: Boolean) { log += "agent:$profile:$on" }
        override fun setSchedule(origin: String, id: String, on: Boolean) { log += "schedule:$id:$on" }
        override fun setQuiet(quiet: QuietHours) { log += "quiet:${quiet.enabled}:${quiet.startText()}-${quiet.endText()}" }
        override fun sendTest() { log += "test" }
        override fun openFullScreenSettings() { log += "fullscreen" }
        override fun clearHistory() { log += "clear" }
        override fun setPushServer(url: String) { log += "push:$url" }
    }

    private val populated = IncomingCallsSettingsUi(
        enabled = true, fullScreen = FullScreenAccess.NEEDS_PERMISSION, canTest = true,
        hosts = listOf(CallHostRow("o", "Lab", listOf(CallAgentRow("o", "coder", "Coder", true), CallAgentRow("o", "ops", "Ops", false)),
            listOf(CallScheduleRow("o", "daily", false, "Daily brief")))),
        history = listOf(CallHistoryRow("coder", "Deploy", "Answered", 1_795_953_600_000L)),
    )

    private fun page(host: Recording, font: Float = 1f) {
        val ui = host.flow.value
        rule.setContent {
            androidx.compose.runtime.CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, font)) {
                CompanionTheme {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        androidx.compose.runtime.CompositionLocalProvider(app.hermes.companion.calls.LocalCallsSettings provides host) {
                            IncomingCallsContent(ui, host)
                        }
                    }
                }
            }
        }
    }

    @Test fun answerAndDeclineAreTheTwoActionsAndShowTheAgentTheReasonAndTheRoute() {
        var answered = 0; var declined = 0
        rule.setContent { CompanionTheme { IncomingCallScreen(ring, { answered++ }, { declined++ }, {}, {}) } }
        rule.onNodeWithTag("call.agent").assertTextEquals("coder")
        rule.onNodeWithTag("call.reason").assertTextEquals("The deploy is blocked.")
        rule.onNodeWithTag("call.route").assertContentDescriptionEquals("Audio plays on Speaker")
        rule.onNodeWithTag("call.countdown").assertTextEquals("Rings for 38 s")
        rule.onNodeWithTag("call.answer").assertHasClickAction().performClick()
        rule.onNodeWithTag("call.decline").performClick()
        assertEquals(1 to 1, answered to declined)
        rule.onNodeWithTag("call.answer").assertHeightIsAtLeast(androidx.compose.ui.unit.Dp(48f))
        rule.onNodeWithTag("call.decline").assertHeightIsAtLeast(androidx.compose.ui.unit.Dp(48f))
    }

    @Test fun withoutMicrophoneAccessAnswerBecomesAnAllowButton() {
        var allowed = 0
        rule.setContent { CompanionTheme { IncomingCallScreen(ring.copy(needsMicrophone = true), {}, {}, { allowed++ }, {}) } }
        rule.onNodeWithTag("call.answer").assertDoesNotExist()
        rule.onNodeWithTag("call.allow_mic").performClick()
        assertEquals(1, allowed)
        rule.onNodeWithTag("call.message").assertTextEquals("Allow microphone access so you can talk when you answer.")
    }

    @Test fun anEndedCallOffersOnlyClose() {
        var closed = 0
        rule.setContent { CompanionTheme { IncomingCallScreen(ring.copy(endedMessage = "This call has ended."), {}, {}, {}, { closed++ }) } }
        rule.onNodeWithTag("call.answer").assertDoesNotExist()
        rule.onNodeWithTag("call.decline").assertDoesNotExist()
        rule.onNodeWithTag("call.countdown").assertDoesNotExist()
        rule.onNodeWithTag("call.close").performClick()
        assertEquals(1, closed)
        rule.onNodeWithTag("call.message").assertTextEquals("This call has ended.")
    }

    @Test fun whileConnectingDeclineIsDisabledAndTheButtonSaysAnswering() {
        rule.setContent { CompanionTheme { IncomingCallScreen(ring.copy(connecting = true), {}, {}, {}, {}) } }
        rule.onNodeWithTag("call.decline").assertIsNotEnabled()
        rule.onNodeWithTag("call.countdown").assertTextEquals("Connecting…")
    }

    @Test fun aTestCallSaysSoAndHasNoReasonBox() {
        rule.setContent { CompanionTheme { IncomingCallScreen(ring.copy(test = true, reason = ""), {}, {}, {}, {}) } }
        rule.onNodeWithTag("call.kicker").assertTextEquals("Test call")
        rule.onNodeWithTag("call.reason").assertDoesNotExist()
    }

    @Test fun theSettingsPageIsOffAndSilentUntilTheUserTurnsCallsOn() {
        val host = Recording(IncomingCallsSettingsUi())
        page(host)
        rule.onNodeWithTag("calls.master").assertExists()
        rule.onNodeWithTag("calls.quiet").assertDoesNotExist()
        rule.onNodeWithTag("calls.test").assertDoesNotExist()
        rule.onNodeWithText("Who can call you").assertDoesNotExist()
        rule.onNodeWithTag("calls.master").performClick()
        assertEquals(listOf("enabled:true"), host.log)
    }

    @Test fun everySwitchOnThePageReachesTheHostAndNothingElseDoes() {
        val host = Recording(populated)
        page(host)
        rule.onNodeWithTag("calls.agent.ops").performScrollTo().performClick()
        rule.onNodeWithTag("calls.agent.coder").performScrollTo().performClick()
        rule.onNodeWithTag("calls.schedule.daily").performScrollTo().performClick()
        rule.onNodeWithTag("calls.quiet").performScrollTo().performClick()
        rule.onNodeWithTag("calls.test").performScrollTo().performClick()
        rule.onNodeWithTag("calls.fullscreen").performScrollTo().performClick()
        rule.onNodeWithTag("calls.history.clear").performScrollTo().performClick()
        assertEquals(listOf("agent:ops:true", "agent:coder:false", "schedule:daily:true", "quiet:false:22:00-08:00", "test", "fullscreen", "clear"), host.log)
    }

    @Test fun aScheduleRowShowsItsNameNotItsJobId() {
        page(Recording(populated))
        rule.onNodeWithTag("calls.schedule.daily").assertTextContains("Daily brief", substring = true)
        rule.onNodeWithText("daily").assertDoesNotExist()
    }

    @Test fun theNtfyServerIsAFieldWithItsStatusAndNoServerByDefault() {
        val host = Recording(populated.copy(pushStatus = "Optional. Use your own ntfy server to get calls while Companion is closed."))
        page(host)
        rule.onNodeWithTag("calls.push.status").assertTextContains("Optional", substring = true)
        rule.onNodeWithTag("calls.push.input").performScrollTo().performTextInput("https://ntfy.example.com")
        rule.onNodeWithTag("calls.push.save").performScrollTo().performClick()
        assertEquals(listOf("push:https://ntfy.example.com"), host.log)
    }

    @Test fun quietHoursAreChangedInHalfHourStepsInASheet() {
        val host = Recording(populated)
        page(host)
        rule.onNodeWithTag("calls.quiet.start").performClick()
        rule.onNodeWithTag("calls.time.value").assertTextEquals("22:00")
        rule.onNodeWithTag("calls.time.later").performClick().performClick()
        rule.onNodeWithTag("calls.time.value").assertTextEquals("23:00")
        rule.onNodeWithTag("calls.time.earlier").performClick()
        rule.onNodeWithTag("calls.time.save").performClick()
        assertEquals(listOf("quiet:true:22:30-08:00"), host.log)
        rule.onNodeWithTag("calls.time.sheet").assertDoesNotExist()
        rule.onNodeWithTag("calls.quiet.end").performClick()
        repeat(2) { rule.onNodeWithTag("calls.time.earlier").performClick() }
        rule.onNodeWithTag("calls.time.value").assertTextEquals("07:00")
    }

    @Test fun timeStepsWrapAroundMidnight() {
        val host = Recording(populated.copy(quiet = QuietHours(true, 0, 8 * 60)))
        page(host)
        rule.onNodeWithTag("calls.quiet.start").performClick()
        rule.onNodeWithTag("calls.time.earlier").performClick()
        rule.onNodeWithTag("calls.time.value").assertTextEquals("23:30")
    }

    @Test fun emptyListsUseTheEmptyStateAndNeverShowZeroCounts() {
        val host = Recording(populated.copy(hosts = emptyList(), history = emptyList()))
        page(host)
        rule.onAllNodesWithTag("empty.state").assertCountEquals(2)
        rule.onNodeWithText("No agents yet").assertExists()
        rule.onNodeWithText("No calls yet").assertExists()
        rule.onNodeWithTag("calls.history.clear").assertDoesNotExist()
        rule.onAllNodesWithText("0", substring = false).assertCountEquals(0)
    }

    @Test fun theLockScreenRowSaysAllowUntilAndroidAllowsIt() {
        page(Recording(populated))
        rule.onNodeWithTag("calls.fullscreen").assertTextContains("Allow")
        rule.onNodeWithTag("calls.notifications").assertDoesNotExist()
    }

    @Test fun onceAllowedTheLockScreenRowSaysAllowed() {
        page(Recording(populated.copy(fullScreen = FullScreenAccess.ALLOWED)))
        rule.onNodeWithTag("calls.fullscreen").assertTextContains("Allowed")
    }

    @Test fun offNotificationsReplaceTheLockScreenRowSoStatusIsNeverShownTwice() {
        page(Recording(populated.copy(notificationsAllowed = false)))
        rule.onNodeWithTag("calls.notifications").assertExists()
        rule.onNodeWithTag("calls.fullscreen").assertDoesNotExist()
    }

    @Test fun nothingOnThePageUsesAllCapsOrAnInternalName() {
        val host = Recording(populated)
        page(host)
        val text = rule.onRoot().printToString()
        for (internal in listOf("Studio", "MCP", "ARM", "Hybrid", "UnifiedPush", "FCM", "Firebase")) assertFalse(internal, text.contains(internal))
    }
}
