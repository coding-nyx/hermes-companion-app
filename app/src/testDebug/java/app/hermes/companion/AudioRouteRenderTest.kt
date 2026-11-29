package app.hermes.companion

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.CompanionTheme
import app.hermes.companion.model.*
import app.hermes.companion.voice.route.AudioRoute
import app.hermes.companion.voice.route.RouteKind
import app.hermes.companion.voice.route.RouteNotice
import app.hermes.companion.voice.route.RouteProblem
import app.hermes.companion.voice.route.RouteState
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The audio route picker on the voice screen and the chat dock; synthetic, no audio device is touched. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class, qualifiers = "w390dp-h844dp-notnight-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AudioRouteRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @org.junit.After fun restoreScale() { org.robolectric.RuntimeEnvironment.setFontScale(1f) }

    private val phone = AudioRoute(1, RouteKind.EARPIECE)
    private val speaker = AudioRoute(2, RouteKind.SPEAKER)
    private val buds = AudioRoute(3, RouteKind.BLUETOOTH, "Galaxy Buds2 Pro")
    private val wired = AudioRoute(4, RouteKind.WIRED, "Headset")
    private val studio = AudioRoute(5, RouteKind.HEADPHONES, "Studio Buds", hasMic = false, viaCommunicationDevice = false)
    private val aid = AudioRoute(6, RouteKind.HEARING_AID, "Phonak Lumity")

    private val base = RouteState(available = listOf(phone, speaker), active = speaker)

    private fun call(routes: RouteState) = CompanionState(origin = "https://fixture.invalid", hostName = "Hermes · Lab",
        activeProfileId = "coder", profiles = listOf(ProfileRef("coder", "Coder", "C")),
        openSessionId = "fixture", openSessionRef = SessionRef("fixture", "coder", "Coder", 0),
        voiceStreamState = VoiceStreamState.LISTENING, voiceMicrophoneReady = true, voiceRoutes = routes,
        voiceTranscript = listOf(VoiceCaption("user", "Check the Companion prototype."),
            VoiceCaption("assistant", "Ready to review: a compact bot roster, correct speaker names and explicit connection setup.")))

    private class Calls {
        val picked = mutableListOf<Int?>(); var allow = 0; var cleared = 0
        /** What the router does in answer to a pick; by default nothing, so the picker stays as it was. */
        var react: (Int?) -> Unit = {}
        var blocked = false
    }

    // Compose allows one setContent per test, so the look changes through state.
    private var dark by mutableStateOf(false)
    private var scale by mutableStateOf(1f)
    private var current by mutableStateOf(base)

    private fun mount(routes: RouteState, darkTheme: Boolean, fontScale: Float, calls: Calls = Calls()) {
        dark = darkTheme; scale = fontScale; current = routes
        rule.activity.actionBar?.hide()
        rule.setContent { CompanionTheme(mode = if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT) {
            CompositionLocalProvider(LocalDensity provides Density(2f, scale)) {
                VoiceControlsSheet(call(current), {}, {}, AudioRouteActions({ calls.picked += it; calls.react(it) }, { calls.cleared++ }, { calls.allow++ },
                    calls.blocked), {}, {})
            }
        } }
    }

    private fun scenario(name: String, routes: RouteState, check: () -> Unit = {}) {
        mount(routes, false, 1f)
        for ((isDark, fontScale) in listOf(false to 1f, true to 1f, false to 1.5f, true to 1.5f)) {
            val tag = "${if (isDark) "dark" else "light"}-fs${(fontScale * 100).toInt()}"
            rule.runOnIdle { dark = isDark; scale = fontScale }
            rule.onNodeWithTag("voice.stage.speaker").assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
            capture("$name-control-$tag")
            rule.onNodeWithTag("voice.stage.speaker").performClick()
            rule.onNodeWithTag("voice.route.panel").assertIsDisplayed()
            routeRows(routes).forEach { row ->
                rule.onNodeWithTag("voice.route.row.${row.id ?: row.title.lowercase()}").assertExists().assertHeightIsAtLeast(48.dp)
            }
            check()
            capture("$name-$tag")
            rule.onNodeWithTag("voice.route.close").performClick()
            rule.onNodeWithTag("voice.route.panel").assertDoesNotExist()
        }
    }

    @Test fun noHeadset() = scenario("phone-speaker", base) {
        rule.onNodeWithTag("voice.route.row.2").assertIsSelected()
        rule.onNodeWithTag("voice.route.row.1").assertIsNotSelected()
        rule.onNodeWithTag("voice.route.auto").assertDoesNotExist()
        rule.onNodeWithTag("voice.route.allow").assertDoesNotExist()
    }

    @Test fun bluetoothBudsInUse() = scenario("buds", RouteState(available = listOf(phone, speaker, buds), active = buds)) {
        rule.onNodeWithTag("voice.route.row.3").assertIsSelected().assertContentDescriptionContains("Galaxy Buds2 Pro", substring = true)
    }

    @Test fun manualPickCanReturnToAutomatic() = scenario("manual", RouteState(available = listOf(phone, speaker, buds), active = phone, automatic = false)) {
        rule.onNodeWithTag("voice.route.auto").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
    }

    @Test fun headphonesWithoutAMicSayTheyUseThePhonesMic() = scenario("headphones", RouteState(available = listOf(phone, speaker, studio), active = studio, automatic = false)) {
        rule.onNodeWithTag("voice.route.row.5").assertIsSelected().assertContentDescriptionContains("phone mic", substring = true)
    }

    @Test fun permissionNeededExplainsAndOffersToAllow() = scenario("permission", base.copy(needsBluetoothPermission = true)) {
        rule.onNodeWithTag("voice.route.allow").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
    }

    @Test fun switchingShowsConnecting() = scenario("connecting", RouteState(available = listOf(phone, speaker, buds), active = speaker, pending = buds)) {
        rule.onNodeWithTag("voice.route.row.3").assertContentDescriptionContains("Connecting", substring = true)
    }

    @Test fun failedSwitchIsExplainedAndTheOldRouteStays() = scenario("failed", RouteState(available = listOf(phone, speaker, buds), active = speaker, problem = RouteProblem.SWITCH_FAILED)) {
        rule.onNodeWithTag("voice.route.problem").assertIsDisplayed()
    }

    @Test fun wiredAndHearingAidAreListed() = scenario("wired-aid", RouteState(available = listOf(phone, speaker, wired, aid), active = wired)) {
        rule.onNodeWithTag("voice.route.row.4").assertIsSelected()
        rule.onNodeWithTag("voice.route.row.6").assertExists()
    }

    @Test fun aMissingEarpieceIsGreyedWithAReason() = scenario("no-phone", RouteState(available = listOf(speaker), active = speaker)) {
        rule.onNodeWithTag("voice.route.row.phone").assertIsNotEnabled().assertContentDescriptionContains("Not available", substring = true)
    }

    @Test fun pickingARowReportsItAndClosesThePicker() {
        val calls = Calls()
        calls.react = { current = RouteState(available = listOf(phone, speaker, buds), active = buds) }
        mount(RouteState(available = listOf(phone, speaker, buds), active = speaker), false, 1f, calls)
        rule.onNodeWithTag("voice.stage.speaker").performClick()
        rule.onNodeWithTag("voice.route.row.3").performClick()
        assertEquals(listOf<Int?>(3), calls.picked)
        rule.mainClock.advanceTimeBy(600); rule.waitForIdle()
        rule.onNodeWithTag("voice.route.panel").assertDoesNotExist()
        rule.onNodeWithTag("voice.stage.speaker").assertContentDescriptionContains("Galaxy Buds2 Pro", substring = true)
    }

    @Test fun thePickerStaysOpenWhileTheSwitchIsInProgressAndClosesOnceItIsInUse() {
        val calls = Calls()
        val all = listOf(phone, speaker, buds)
        calls.react = { current = RouteState(available = all, active = speaker, pending = buds) }
        mount(RouteState(available = all, active = speaker), false, 1f, calls)
        rule.onNodeWithTag("voice.stage.speaker").performClick()
        rule.onNodeWithTag("voice.route.row.3").performClick()
        rule.mainClock.advanceTimeBy(2_000); rule.waitForIdle()
        rule.onNodeWithTag("voice.route.panel").assertIsDisplayed()
        rule.onNodeWithTag("voice.route.row.3").assertContentDescriptionContains("Connecting", substring = true)
        capture("picker-connecting-stays-open")
        rule.runOnIdle { current = RouteState(available = all, active = buds) }
        rule.mainClock.advanceTimeBy(500); rule.waitForIdle()
        rule.onNodeWithTag("voice.route.panel").assertDoesNotExist()
    }

    @Test fun aSwitchThatNeverFinishesClosesThePickerAfterAWhileRatherThanHangingOpen() {
        val calls = Calls()
        val all = listOf(phone, speaker, buds)
        calls.react = { current = RouteState(available = all, active = speaker, pending = buds) }
        mount(RouteState(available = all, active = speaker), false, 1f, calls)
        rule.onNodeWithTag("voice.stage.speaker").performClick()
        rule.onNodeWithTag("voice.route.row.3").performClick()
        rule.mainClock.advanceTimeBy(9_000); rule.waitForIdle()
        rule.onNodeWithTag("voice.route.panel").assertDoesNotExist()
    }

    @Test fun aFailedSwitchStaysVisibleOnTheCallScreenAfterThePickerClosesThenClears() {
        val calls = Calls()
        val all = listOf(phone, speaker, buds)
        calls.react = { current = RouteState(available = all, active = speaker, problem = RouteProblem.SWITCH_FAILED) }
        mount(RouteState(available = all, active = speaker), false, 1f, calls)
        rule.onNodeWithTag("voice.stage.speaker").performClick()
        rule.onNodeWithTag("voice.route.row.3").performClick()
        rule.mainClock.advanceTimeBy(1_000); rule.waitForIdle()
        rule.onNodeWithTag("voice.route.panel").assertDoesNotExist()
        rule.onNodeWithText("That didn't connect. Audio stays on Speaker.").assertIsDisplayed()
        capture("problem-on-call-screen")
        rule.mainClock.advanceTimeBy(6_500); rule.waitForIdle()
        assertEquals("the line clears itself after a few seconds", 1, calls.cleared)
    }

    @Test fun aSwitchInProgressIsSaidOnTheCallScreenAndTheDock() {
        val state = RouteState(available = listOf(phone, speaker, buds), active = speaker, pending = buds)
        mount(state, false, 1f)
        rule.onNodeWithText("Connecting to Galaxy Buds2 Pro…").assertIsDisplayed()
        rule.runOnIdle { current = state.copy(pending = null, problem = RouteProblem.SWITCH_FAILED) }
        rule.onNodeWithText("That didn't connect. Audio stays on Speaker.").assertIsDisplayed()
    }

    @Test fun permanentlyRefusedNearbyDevicesOffersSettingsNotAnotherPrompt() {
        val calls = Calls(); calls.blocked = true
        mount(base.copy(needsBluetoothPermission = true), false, 1f, calls)
        rule.onNodeWithTag("voice.stage.speaker").performClick()
        rule.onNodeWithText("Open settings").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        rule.onNodeWithText("Nearby devices is turned off for Companion. Turn it on in Settings to use a Bluetooth headset.").assertIsDisplayed()
        capture("permission-blocked")
        rule.onNodeWithTag("voice.route.allow").performClick()
        assertEquals(1, calls.allow)
    }

    @Test fun automaticAndAllowAndCloseWork() {
        val calls = Calls()
        mount(RouteState(available = listOf(phone, speaker, buds), active = phone, automatic = false, needsBluetoothPermission = true), false, 1f, calls)
        rule.onNodeWithTag("voice.stage.speaker").performClick()
        rule.onNodeWithTag("voice.route.allow").performClick()
        assertEquals(1, calls.allow)
        rule.onNodeWithTag("voice.route.panel").assertIsDisplayed()
        rule.onNodeWithTag("voice.route.auto").performClick()
        assertEquals(listOf<Int?>(null), calls.picked)
        rule.mainClock.advanceTimeBy(600); rule.waitForIdle()
        rule.onNodeWithTag("voice.route.panel").assertDoesNotExist()
        rule.onNodeWithTag("voice.stage.speaker").performClick()
        rule.onNodeWithTag("voice.route.close").performClick()
        rule.onNodeWithTag("voice.route.panel").assertDoesNotExist()
        assertEquals("closing changes nothing", listOf<Int?>(null), calls.picked)
    }

    @Test fun aDisabledRowCannotBePicked() {
        val calls = Calls()
        mount(RouteState(available = listOf(speaker), active = speaker), false, 1f, calls)
        rule.onNodeWithTag("voice.stage.speaker").performClick()
        rule.onNodeWithTag("voice.route.row.phone").performClick()
        assertTrue(calls.picked.isEmpty())
        rule.onNodeWithTag("voice.route.panel").assertIsDisplayed()
    }

    @Test fun theDockSaysConnectingAndFailureToo() {
        val calls = Calls()
        current = RouteState(available = listOf(phone, speaker, buds), active = speaker, pending = buds)
        rule.activity.actionBar?.hide()
        rule.setContent { CompanionTheme(mode = AppearanceMode.LIGHT) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                VoiceDock(call(current), {}, {}, {}, routes = AudioRouteActions({ calls.picked += it }, { calls.cleared++ }, {}))
            }
        } }
        rule.onNodeWithText("Connecting to Galaxy Buds2 Pro…", substring = true).assertIsDisplayed()
        capture("dock-connecting")
        rule.runOnIdle { current = RouteState(available = listOf(phone, speaker, buds), active = speaker, problem = RouteProblem.SWITCH_FAILED) }
        rule.onNodeWithText("That didn't connect. Audio stays on Speaker.", substring = true).assertIsDisplayed()
        capture("dock-failed")
        rule.mainClock.advanceTimeBy(6_500); rule.waitForIdle()
        assertEquals(1, calls.cleared)
    }

    @Test fun aHeadsetNoticeIsShownOnTheCallScreenThenCleared() {
        val calls = Calls()
        val removed = RouteState(available = listOf(phone, speaker), active = speaker, notice = RouteNotice.HEADSET_REMOVED)
        mount(removed, false, 1f, calls)
        rule.onNodeWithText("Headset disconnected. Now on the speaker.").assertIsDisplayed()
        capture("notice-removed-light-fs100")
        rule.mainClock.advanceTimeBy(6_500)
        rule.waitForIdle()
        assertEquals(1, calls.cleared)
    }

    @Test fun theDockHasItsOwnRouteControlAndPicker() {
        val calls = Calls()
        current = RouteState(available = listOf(phone, speaker, buds), active = buds)
        rule.activity.actionBar?.hide()
        rule.setContent { CompanionTheme(mode = if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT) {
            CompositionLocalProvider(LocalDensity provides Density(2f, scale)) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    VoiceDock(call(current), {}, {}, {}, routes = AudioRouteActions({ calls.picked += it }, { calls.cleared++ }, {}))
                }
            }
        } }
        for ((isDark, fontScale) in listOf(false to 1f, true to 1f, false to 1.5f, true to 1.5f)) {
            rule.runOnIdle { dark = isDark; scale = fontScale; current = RouteState(available = listOf(phone, speaker, buds), active = buds) }
            val tag = "${if (isDark) "dark" else "light"}${if (fontScale > 1f) "-fs150" else ""}"
            rule.onNodeWithTag("voice.stage.route").assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
                .assertContentDescriptionContains("Galaxy Buds2 Pro", substring = true)
            capture("dock-$tag")
            rule.onNodeWithTag("voice.stage.route").performClick()
            rule.onNodeWithTag("voice.route.panel").assertIsDisplayed()
            capture("dock-picker-$tag")
            rule.onNodeWithTag("voice.route.row.2").performClick()
            assertEquals(2, calls.picked.last())
            // The dock's route stays as it was here, so the sheet closes by its own time limit.
            rule.mainClock.advanceTimeBy(9_000); rule.waitForIdle()
            rule.onNodeWithTag("voice.route.panel").assertDoesNotExist()
        }
    }

    private fun capture(name: String) {
        rule.waitForIdle()
        val decor = rule.activity.window.decorView
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        rule.runOnIdle {
            val roots = android.view.inspector.WindowInspector.getGlobalWindowViews().filter { it.isShown && it.width > 0 }
            if (roots.isEmpty()) decor.draw(Canvas(bitmap)) else roots.forEach { it.draw(Canvas(bitmap)) }
        }
        File(System.getProperty("audio.render.dir") ?: "build/reports/audio-route", "$name.png").apply { parentFile?.mkdirs() }
            .outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
}
