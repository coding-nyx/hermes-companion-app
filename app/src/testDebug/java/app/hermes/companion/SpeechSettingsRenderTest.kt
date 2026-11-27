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
import app.hermes.companion.model.AppearanceMode
import app.hermes.companion.design.CompanionTheme
import app.hermes.companion.model.SpeechBackend
import app.hermes.companion.model.SpeechChoice
import app.hermes.companion.model.TranscriptionSource
import app.hermes.companion.settings.SettingsBottomSheet
import app.hermes.companion.voice.stt.SpeechModelStatus
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Settings › Speech and the voice start sheet, with every state of the on-device speech model. */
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

    private fun mountSettings(dark: Boolean, scale: Float) {
        org.robolectric.RuntimeEnvironment.setFontScale(scale)
        rule.activity.actionBar?.hide()
        rule.setContent {
            CompanionTheme(mode = if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT) {
                SettingsBottomSheet(state, {}, { _, _ -> }, {}, {},
                    onSpeechChoice = { actions += "choice:$it"; state = state.copy(speechBackend = it.backend,
                        transcriptionSource = if (it == SpeechChoice.SYSTEM) state.transcriptionSource else it.source) },
                    onDownloadSpeechModel = { actions += "download" }, onCancelSpeechModelDownload = { actions += "cancel" },
                    onRemoveSpeechModel = { actions += "remove" },
                    onToggleStay = {}, onNtfyTopicChange = {}, onSaveNtfy = {}, onDisconnect = {}, onDismiss = {})
            }
        }
    }

    private fun mountStart(dark: Boolean, scale: Float) {
        org.robolectric.RuntimeEnvironment.setFontScale(scale)
        rule.activity.actionBar?.hide()
        rule.setContent {
            CompanionTheme(mode = if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT) {
                VoiceStartSheet(state, {}, { actions += "start" }, {}, onDownloadSpeechModel = { actions += "download" },
                    onCancelSpeechModelDownload = { actions += "cancel" })
            }
        }
    }

    private fun openSpeech() { rule.onNodeWithTag("settings.speech.open").performScrollTo().performClick() }

    private fun settingsStates(dark: Boolean, scale: Float) {
        val tag = "${if (dark) "dark" else "light"}-fs${(scale * 100).toInt()}"
        mountSettings(dark, scale)
        // The row under "Speech" says what is chosen, and that the model is still missing.
        rule.onNodeWithTag("settings.speech.open").performScrollTo()
        rule.onNodeWithText("On this phone · not downloaded").assertIsDisplayed()
        capture("settings-$tag")
        openSpeech()
        listOf("phone", "host", "system").forEach {
            rule.onNodeWithTag("settings.speech.$it").assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertHasClickAction()
        }
        rule.onNodeWithText("Understands you on this phone. Nothing you say leaves it.").assertIsDisplayed()
        rule.onNodeWithText("Your Hermes host turns speech into text.").assertIsDisplayed()
        rule.onNodeWithTag("settings.speech.model.download").assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        assertTrue(actions.remove("download"))
        capture("speech-notinstalled-$tag")

        rule.runOnIdle { state = state.copy(speechModel = SpeechModelStatus.Downloading(277_000_000, 661_288_526)) }
        rule.onNodeWithText("41% of 661 MB").assertIsDisplayed()
        rule.onNodeWithTag("settings.speech.model.cancel").assertIsDisplayed().performClick()
        assertTrue(actions.remove("cancel"))
        capture("speech-downloading-$tag")

        rule.runOnIdle { state = state.copy(speechModel = SpeechModelStatus.Ready) }
        rule.onNodeWithTag("settings.speech.model.ready").assertIsDisplayed()
        rule.onNodeWithTag("settings.speech.model.remove").assertIsDisplayed().performClick()
        assertTrue(actions.remove("remove"))
        capture("speech-ready-$tag")

        rule.runOnIdle { state = state.copy(speechModel = SpeechModelStatus.Failed("Couldn't download the speech model. Check your connection and try again. It resumes where it stopped.")) }
        rule.onNodeWithTag("settings.speech.model.failed").assertIsDisplayed()
        rule.onNodeWithTag("settings.speech.model.download").assertIsDisplayed().performClick()
        assertTrue(actions.remove("download"))
        capture("speech-failed-$tag")

        // Choosing the host reports the choice; the model section stays only while it holds something.
        rule.runOnIdle { state = state.copy(speechModel = SpeechModelStatus.NotInstalled) }
        rule.onNodeWithTag("settings.speech.host").performScrollTo().performClick()
        assertEquals(listOf("choice:HOST"), actions)
        rule.onNodeWithTag("settings.speech.model.download").assertDoesNotExist()
        capture("speech-host-$tag")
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

    @Test fun speechSettingsLight() = settingsStates(dark = false, scale = 1f)
    @Test fun speechSettingsDark() = settingsStates(dark = true, scale = 1f)
    @Test fun speechSettingsLargeLight() = settingsStates(dark = false, scale = 1.5f)
    @Test fun speechSettingsLargeDark() = settingsStates(dark = true, scale = 1.5f)

    private fun startStates(dark: Boolean, scale: Float) {
        val tag = "${if (dark) "dark" else "light"}-fs${(scale * 100).toInt()}"
        mountStart(dark, scale)
        // Missing model: voice cannot start, and the one action is downloading it.
        rule.onNodeWithTag("voice.start.model").assertIsDisplayed()
        rule.onNodeWithText("Hermes needs a speech model on this phone", substring = true).assertIsDisplayed()
        rule.onNodeWithText("use Wi-Fi if you can", substring = true).assertIsDisplayed()
        rule.onNodeWithText("661 MB", substring = true).assertIsDisplayed()
        rule.onNodeWithTag("voice.start.confirm").assertDoesNotExist()
        rule.onNodeWithTag("voice.start.download").performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(listOf("download"), actions)
        capture("start-missing-$tag")

        rule.runOnIdle { state = state.copy(speechModel = SpeechModelStatus.Downloading(330_000_000, 661_288_526)) }
        rule.onNodeWithTag("voice.start.download").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("Downloading speech model… 49%").assertIsDisplayed()
        rule.onNodeWithTag("voice.start.model.cancel").performScrollTo().performClick()
        assertEquals(listOf("download", "cancel"), actions)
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
