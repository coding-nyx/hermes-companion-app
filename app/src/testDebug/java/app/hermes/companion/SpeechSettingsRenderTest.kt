package app.hermes.companion

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.CompanionTheme
import app.hermes.companion.model.AppearanceMode
import app.hermes.companion.model.SpeechBackend
import app.hermes.companion.model.SpeechChoice
import app.hermes.companion.model.TranscriptionSource
import app.hermes.companion.settings.SettingsBottomSheet
import app.hermes.companion.settings.SpeechModelActions
import app.hermes.companion.settings.SpeechModelDialog
import app.hermes.companion.voice.stt.SpeechModelStatus
import app.hermes.companion.voice.stt.SpeechSupport
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Settings › Speech, the voice start sheet and the dictation dialog, with every state of the on-device speech model. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class, qualifiers = "w390dp-h844dp-notnight-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SpeechSettingsRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val actions = mutableListOf<String>()
    private var state by mutableStateOf(base())

    private fun base() = CompanionState(origin = "https://fixture.invalid", hostName = "Lab", activeProfileId = "coder",
        speechBackend = SpeechBackend.HOST, transcriptionSource = TranscriptionSource.PHONE)
    private val model get() = SpeechModelActions(download = { actions += "download" }, cancel = { actions += "cancel" },
        remove = { actions += "remove" }, confirmMobileData = { actions += "mobile-download" }, waitForWifi = { actions += "wait" })

    private fun mountSettings(dark: Boolean, scale: Float) {
        org.robolectric.RuntimeEnvironment.setFontScale(scale)
        rule.activity.actionBar?.hide()
        rule.setContent {
            CompanionTheme(mode = if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT) {
                SettingsBottomSheet(state, {}, { _, _ -> }, {}, {},
                    onSpeechChoice = { actions += "choice:$it"; state = state.copy(speechBackend = it.backend,
                        transcriptionSource = if (it == SpeechChoice.SYSTEM) state.transcriptionSource else it.source) },
                    speechModel = model,
                    onToggleStay = {}, onNtfyTopicChange = {}, onSaveNtfy = {}, onDisconnect = {}, onDismiss = {})
            }
        }
    }

    private fun mountStart(dark: Boolean, scale: Float) {
        org.robolectric.RuntimeEnvironment.setFontScale(scale)
        rule.activity.actionBar?.hide()
        rule.setContent {
            CompanionTheme(mode = if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT) {
                VoiceStartSheet(state, {}, { actions += "start" }, {}, speechModel = model)
            }
        }
    }

    private fun mountDialog(dark: Boolean, scale: Float) {
        org.robolectric.RuntimeEnvironment.setFontScale(scale)
        rule.activity.actionBar?.hide()
        rule.setContent {
            CompanionTheme(mode = if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT) {
                SpeechModelDialog(state.speechModel, model, onDismiss = { actions += "dismiss" })
            }
        }
    }

    private fun openSpeech() { rule.onNodeWithTag("settings.speech.open").performScrollTo().performClick() }
    private fun tag(dark: Boolean, scale: Float) = "${if (dark) "dark" else "light"}-fs${(scale * 100).toInt()}"

    private fun settingsStates(dark: Boolean, scale: Float) {
        val tag = tag(dark, scale)
        mountSettings(dark, scale)
        rule.onNodeWithTag("settings.speech.open").performScrollTo()
        rule.onNodeWithText("On this phone · not downloaded").assertIsDisplayed()
        capture("settings-$tag")
        openSpeech()
        listOf("phone", "host", "system").forEach {
            rule.onNodeWithTag("settings.speech.$it").assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertHasClickAction()
        }
        // The promise is exact: the voice stays, the words go to Hermes.
        rule.onNodeWithText("Your voice is turned into words on this phone. Only the words are sent to Hermes.").assertIsDisplayed()
        rule.onNodeWithText("Your Hermes host turns speech into text. Realtime voice, if your host offers it, needs Hermes host.").assertIsDisplayed()
        rule.onNodeWithTag("settings.speech.model.download").performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        assertTrue(actions.remove("download"))
        capture("speech-notinstalled-$tag")

        // On mobile data it asks first, with both ways out.
        rule.runOnIdle { state = state.copy(speechModel = SpeechModelStatus.ConfirmMobileData) }
        rule.onNodeWithText("You're on mobile data. Download 661 MB anyway?").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("settings.speech.model.mobile.wait").performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        assertTrue(actions.remove("wait"))
        rule.onNodeWithTag("settings.speech.model.mobile.download").performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        assertTrue(actions.remove("mobile-download"))
        capture("speech-mobiledata-$tag")

        rule.runOnIdle { state = state.copy(speechModel = SpeechModelStatus.Downloading(277_000_000, 661_288_526)) }
        rule.onNodeWithText("41% of 661 MB").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("settings.speech.model.cancel").performScrollTo().assertIsDisplayed().performClick()
        assertTrue(actions.remove("cancel"))
        capture("speech-downloading-$tag")

        rule.runOnIdle { state = state.copy(speechModel = SpeechModelStatus.Ready) }
        rule.onNodeWithTag("settings.speech.model.ready").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Used when you talk to Hermes. Your voice stays on your phone; only the words go to Hermes.").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("settings.speech.model.remove").performScrollTo().assertIsDisplayed().performClick()
        assertTrue(actions.remove("remove"))
        capture("speech-ready-$tag")

        rule.runOnIdle { state = state.copy(speechModel = SpeechModelStatus.Failed("The download was damaged. Try again.")) }
        rule.onNodeWithTag("settings.speech.model.failed").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("The download was damaged. Try again.").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("settings.speech.model.download").performScrollTo().assertIsDisplayed().performClick()
        assertTrue(actions.remove("download"))
        capture("speech-failed-$tag")

        // Choosing the host reports the choice; the model section stays only while it holds something.
        rule.runOnIdle { state = state.copy(speechModel = SpeechModelStatus.NotInstalled) }
        rule.onNodeWithTag("settings.speech.host").performScrollTo().performClick()
        assertEquals(listOf("choice:HOST"), actions)
        rule.onNodeWithTag("settings.speech.model.download").assertDoesNotExist()
        capture("speech-host-$tag")
    }

    @Test fun speechSettingsLight() = settingsStates(dark = false, scale = 1f)
    @Test fun speechSettingsDark() = settingsStates(dark = true, scale = 1f)
    @Test fun speechSettingsLargeLight() = settingsStates(dark = false, scale = 1.5f)
    @Test fun speechSettingsLargeDark() = settingsStates(dark = true, scale = 1.5f)

    private fun unsupportedSettings(dark: Boolean, scale: Float) {
        val tag = tag(dark, scale)
        state = state.copy(onDeviceSpeechSupported = false)
        mountSettings(dark, scale)
        rule.onNodeWithTag("settings.speech.open").performScrollTo()
        rule.onNodeWithText("On this phone · not available").assertIsDisplayed()
        capture("settings-unsupported-$tag")
        openSpeech()
        // On a phone the libraries aren't built for: shown, explained, and not selectable. No silent switch to the host.
        rule.onNodeWithTag("settings.speech.phone").assertIsDisplayed().assertIsNotEnabled()
        rule.onNodeWithText(SpeechSupport.UNSUPPORTED_HERE).assertIsDisplayed()
        rule.onNodeWithTag("settings.speech.model.download").assertDoesNotExist()
        rule.onNodeWithText("Speech on this phone").assertDoesNotExist()
        rule.onNodeWithTag("settings.speech.phone").performClick()
        assertTrue("choosing a disabled row does nothing", actions.isEmpty())
        rule.onNodeWithTag("settings.speech.host").assertIsEnabled()
        rule.onNodeWithTag("settings.speech.system").assertIsEnabled().performClick()
        assertEquals(listOf("choice:SYSTEM"), actions)
        capture("speech-unsupported-$tag")
    }

    @Test fun unsupportedPhoneLight() = unsupportedSettings(dark = false, scale = 1f)
    @Test fun unsupportedPhoneDark() = unsupportedSettings(dark = true, scale = 1f)
    @Test fun unsupportedPhoneLargeLight() = unsupportedSettings(dark = false, scale = 1.5f)

    private fun startStates(dark: Boolean, scale: Float) {
        val tag = tag(dark, scale)
        mountStart(dark, scale)
        // Missing model: voice cannot start, and the one action is downloading it.
        rule.onNodeWithTag("voice.start.model").assertIsDisplayed()
        rule.onNodeWithText("Hermes needs a speech model on this phone", substring = true).assertIsDisplayed()
        rule.onNodeWithText("use Wi-Fi if you can", substring = true).assertIsDisplayed()
        rule.onNodeWithText("661 MB", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Your voice stays on your phone; only the words go to Hermes.", substring = true).assertIsDisplayed()
        rule.onNodeWithTag("voice.start.confirm").assertDoesNotExist()
        rule.onNodeWithTag("voice.start.download").performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(listOf("download"), actions)
        capture("start-missing-$tag")

        rule.runOnIdle { state = state.copy(speechModel = SpeechModelStatus.ConfirmMobileData) }
        rule.onNodeWithText("You're on mobile data. Download 661 MB anyway?").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("voice.start.mobile.wait").performScrollTo().assertIsDisplayed().performClick()
        rule.onNodeWithTag("voice.start.mobile.download").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(listOf("download", "wait", "mobile-download"), actions)
        capture("start-mobiledata-$tag")

        rule.runOnIdle { state = state.copy(speechModel = SpeechModelStatus.Downloading(330_000_000, 661_288_526)) }
        rule.onNodeWithText("Downloading speech model… 49%").assertIsDisplayed()
        rule.onNodeWithTag("voice.start.model.cancel").performScrollTo().performClick()
        assertEquals("cancel", actions.last())
        capture("start-downloading-$tag")

        rule.runOnIdle { state = state.copy(speechModel = SpeechModelStatus.Failed("Not enough storage. The speech model needs about 700 MB free.")) }
        rule.onNodeWithText("Not enough storage. The speech model needs about 700 MB free.").assertIsDisplayed()
        rule.onNodeWithTag("voice.start.download").performScrollTo().assertIsEnabled()
        capture("start-failed-$tag")

        // Downloaded: the ordinary start button returns, and starting works.
        rule.runOnIdle { state = state.copy(speechModel = SpeechModelStatus.Ready) }
        rule.onNodeWithTag("voice.start.model").assertDoesNotExist()
        rule.onNodeWithTag("voice.start.download").assertDoesNotExist()
        actions.clear()
        rule.onNodeWithTag("voice.start.confirm").performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf("start"), actions)
        capture("start-ready-$tag")

        // The host and Android voice never ask for the phone's model.
        for (other in listOf(TranscriptionSource.HOST to SpeechBackend.HOST, TranscriptionSource.PHONE to SpeechBackend.SYSTEM)) {
            rule.runOnIdle { state = state.copy(speechModel = SpeechModelStatus.NotInstalled, transcriptionSource = other.first, speechBackend = other.second) }
            rule.onNodeWithTag("voice.start.model").assertDoesNotExist()
            rule.onNodeWithTag("voice.start.confirm").performScrollTo().assertIsEnabled()
        }
    }

    @Test fun voiceStartLight() = startStates(dark = false, scale = 1f)
    @Test fun voiceStartDark() = startStates(dark = true, scale = 1f)
    @Test fun voiceStartLargeLight() = startStates(dark = false, scale = 1.5f)
    @Test fun voiceStartLargeDark() = startStates(dark = true, scale = 1.5f)

    private fun startUnsupported(dark: Boolean, scale: Float) {
        val tag = tag(dark, scale)
        state = state.copy(onDeviceSpeechSupported = false)
        mountStart(dark, scale)
        // The phone is the chosen listener but cannot run the model: say so; no download, no start, no host.
        rule.onNodeWithTag("voice.start.unsupported").assertIsDisplayed()
        rule.onNodeWithText(SpeechSupport.UNSUPPORTED_HERE).assertIsDisplayed()
        rule.onNodeWithTag("voice.start.download").assertDoesNotExist()
        rule.onNodeWithTag("voice.start.model").assertDoesNotExist()
        rule.onNodeWithTag("voice.start.confirm").performScrollTo().assertIsNotEnabled()
        capture("start-unsupported-$tag")
        // Choosing the host brings the ordinary start button back.
        rule.runOnIdle { state = state.copy(transcriptionSource = TranscriptionSource.HOST) }
        rule.onNodeWithTag("voice.start.unsupported").assertDoesNotExist()
        rule.onNodeWithTag("voice.start.confirm").performScrollTo().assertIsEnabled()
    }

    @Test fun voiceStartUnsupportedLight() = startUnsupported(dark = false, scale = 1f)
    @Test fun voiceStartUnsupportedDark() = startUnsupported(dark = true, scale = 1f)
    @Test fun voiceStartUnsupportedLarge() = startUnsupported(dark = false, scale = 1.5f)

    private fun dialogStates(dark: Boolean, scale: Float) {
        val tag = tag(dark, scale)
        mountDialog(dark, scale)
        // Raised by dictation (or a voice start from outside the app) when the model is missing.
        rule.onNodeWithText("Download the speech model?").assertIsDisplayed()
        rule.onNodeWithText("Hermes needs a speech model on this phone", substring = true).assertIsDisplayed()
        rule.onNodeWithTag("speech.prompt.download").assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(listOf("download"), actions)
        capture("dialog-missing-$tag")

        rule.runOnIdle { state = state.copy(speechModel = SpeechModelStatus.ConfirmMobileData) }
        rule.onNodeWithText("You're on mobile data. Download 661 MB anyway?").assertIsDisplayed()
        rule.onNodeWithTag("speech.prompt.mobile.wait").performClick()
        rule.onNodeWithTag("speech.prompt.mobile.download").performClick()
        assertEquals(listOf("download", "wait", "mobile-download"), actions)
        capture("dialog-mobiledata-$tag")

        rule.runOnIdle { state = state.copy(speechModel = SpeechModelStatus.Downloading(100_000_000, 661_288_526)) }
        rule.onNodeWithText("Downloading speech model… 15%").assertIsDisplayed()
        rule.onNodeWithTag("speech.prompt.model.cancel").performClick()
        rule.onNodeWithText("Hide").assertIsDisplayed()
        capture("dialog-downloading-$tag")

        rule.runOnIdle { state = state.copy(speechModel = SpeechModelStatus.Failed("Couldn't download the speech model. Check your connection and try again. It resumes where it stopped.")) }
        rule.onNodeWithText("Couldn't download the speech model.", substring = true).assertIsDisplayed()
        rule.onNodeWithTag("speech.prompt.download").assertIsDisplayed()
        rule.onNodeWithTag("speech.prompt.dismiss").performClick()
        assertEquals("dismiss", actions.last())
        capture("dialog-failed-$tag")
    }

    @Test fun dictationDialogLight() = dialogStates(dark = false, scale = 1f)
    @Test fun dictationDialogDark() = dialogStates(dark = true, scale = 1f)
    @Test fun dictationDialogLarge() = dialogStates(dark = false, scale = 1.5f)

    private fun downloadedUnderEachChoice(dark: Boolean, scale: Float) {
        val tag = tag(dark, scale)
        val promise = "Your voice stays on your phone"
        state = state.copy(speechModel = SpeechModelStatus.Ready)
        mountSettings(dark, scale)
        openSpeech()
        // On this phone: the model is in use, and only here does the page promise anything about the voice.
        rule.onNodeWithTag("settings.speech.model.ready").assertIsDisplayed()
        rule.onNodeWithText("$promise; only the words go to Hermes.", substring = true).assertIsDisplayed()
        assertEquals(1, rule.onAllNodesWithText(promise, substring = true).fetchSemanticsNodes().size)
        capture("downloaded-phone-$tag")
        for ((choice, name) in listOf("host" to "Hermes host", "system" to "Android voice")) {
            rule.onNodeWithTag("settings.speech.$choice").performScrollTo().performClick()
            rule.waitForIdle()
            // Another choice: the model is only sitting there. No promise, a neutral line, and Remove still works.
            rule.onNodeWithTag("settings.speech.model.ready").performScrollTo().assertIsDisplayed()
            rule.onNodeWithText("Choose On this phone to use it.").assertIsDisplayed()
            assertEquals("$name must not carry the voice promise", 0, rule.onAllNodesWithText(promise, substring = true).fetchSemanticsNodes().size)
            rule.onNodeWithTag("settings.speech.model.remove").performScrollTo().assertIsDisplayed()
            capture("downloaded-$choice-$tag")
        }
        // Back to the phone: the line returns with the choice.
        rule.onNodeWithTag("settings.speech.phone").performScrollTo().performClick()
        rule.onNodeWithText("$promise; only the words go to Hermes.", substring = true).assertExists()
    }

    @Test fun downloadedRowLight() = downloadedUnderEachChoice(dark = false, scale = 1f)
    @Test fun downloadedRowDark() = downloadedUnderEachChoice(dark = true, scale = 1f)
    @Test fun downloadedRowLarge() = downloadedUnderEachChoice(dark = false, scale = 1.5f)

    @Test fun theWakeWordNoteIsOnTheSpeechPageAndNamesTheRealSwitch() {
        mountSettings(dark = false, scale = 1f)
        openSpeech()
        rule.onNodeWithTag("settings.speech.wakeword").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("settings.speech.wakeword").assertTextContains("Keep awake during voice", substring = true)
        rule.onNodeWithTag("settings.speech.wakeword").assertTextContains("may use a network service", substring = true)
        capture("wakeword-note")
    }

    @Test fun aHostWithoutRecognitionOnlyWarnsWhenTheHostIsTheSource() {
        // The host's flag needs its own speech-to-text, which a phone that listens never uses.
        state = state.copy(hostVoiceSettings = app.hermes.companion.model.HostVoiceSettings(speechAvailable = false,
            speechReason = "Configure an available recognition and speech provider in the Hermes profile"))
        mountSettings(dark = false, scale = 1f)
        openSpeech()
        rule.onNodeWithText("Hermes speech unavailable", substring = true).assertDoesNotExist()
        rule.onNodeWithTag("settings.speech.host").performScrollTo().performClick()
        rule.onNodeWithText("Hermes speech unavailable", substring = true).assertExists()
    }

    @Test fun downloadProgressIsAnnouncedAtEachTenthNotOnEveryByte() {
        state = state.copy(speechModel = SpeechModelStatus.Downloading(0, 1000))
        mountStart(dark = false, scale = 1f)
        fun bar() = rule.onNodeWithTag("speech.model.bar", useUnmergedTree = true)
        fun spoken(percentTimesTen: Int) { rule.runOnIdle { state = state.copy(speechModel = SpeechModelStatus.Downloading(percentTimesTen.toLong(), 1000)) } }
        val live = androidx.compose.ui.semantics.SemanticsProperties.LiveRegion
        val said = androidx.compose.ui.semantics.SemanticsProperties.StateDescription
        bar().assert(SemanticsMatcher.expectValue(live, androidx.compose.ui.semantics.LiveRegionMode.Polite))
            .assert(SemanticsMatcher.expectValue(said, "0 percent"))
        // 41%, 44% and 49% all read as "40 percent": nothing new to announce, so TalkBack stays quiet.
        listOf(410, 440, 499).forEach { spoken(it); bar().assert(SemanticsMatcher.expectValue(said, "40 percent")) }
        spoken(500); bar().assert(SemanticsMatcher.expectValue(said, "50 percent"))
        spoken(1000); bar().assert(SemanticsMatcher.expectValue(said, "100 percent"))
        bar().assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.ContentDescription, listOf("Downloading speech model")))
    }

    @Test fun theRealtimeNoteIsOnTheHostChoiceAndNotOnTheOthers() {
        mountSettings(dark = false, scale = 1f)
        openSpeech()
        val note = "Realtime voice, if your host offers it, needs Hermes host."
        rule.onNodeWithText(note, substring = true).assertIsDisplayed()
        assertEquals("exactly one place says it", 1, rule.onAllNodesWithText(note, substring = true).fetchSemanticsNodes().size)
        // It belongs to the Hermes host choice: the same row carries the title and the note.
        rule.onNodeWithTag("settings.speech.host").assertTextContains(note, substring = true)
    }

    private fun capture(name: String) {
        rule.waitForIdle()
        val decor = rule.activity.window.decorView
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        rule.runOnIdle {
            val roots = android.view.inspector.WindowInspector.getGlobalWindowViews().filter { it.isShown && it.width > 0 }
            if (roots.isEmpty()) decor.draw(Canvas(bitmap)) else roots.forEach { it.draw(Canvas(bitmap)) }
        }
        File("build/reports/speech/$name.png").apply { parentFile?.mkdirs() }.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
}
