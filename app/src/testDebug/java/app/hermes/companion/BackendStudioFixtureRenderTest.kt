package app.hermes.companion

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.companion.backend.*
import app.hermes.companion.backend.BackendWorkspaceScreen
import app.hermes.companion.design.CompanionTheme
import app.hermes.companion.model.AppearanceMode
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Studio's actual sample destinations: these must never dial a host or acquire phone permissions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class, qualifiers = "w390dp-h844dp-notnight-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackendStudioFixtureRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val coordinator = BackendCoordinator(scope, PrototypeTestStore(), BackendFactory { _, _, _ ->
        error("Sample fixtures must never create a host adapter")
    })
    @After fun close() { coordinator.close(); scope.cancel(); org.robolectric.RuntimeEnvironment.setFontScale(1f) }

    private fun mount(dark: Boolean, scale: Float = 1f) {
        org.robolectric.RuntimeEnvironment.setFontScale(scale)
        rule.activity.actionBar?.hide()
        coordinator.show(); coordinator.sample()
        rule.setContent {
            val state by coordinator.state.collectAsState()
            CompanionTheme(mode = if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT) {
                BackendWorkspaceScreen(state, coordinator, {}, { error("Sample fixture must not open live Hermes tools") })
            }
        }
        rule.waitUntil(5_000) { coordinator.state.value.bots.size == 6 }
    }

    @Test fun sampleDeviceLight() = device(false)
    @Test fun sampleDeviceDark() = device(true)
    @Test fun sampleDeviceLargeLight() = device(false, 1.5f)
    @Test fun sampleDeviceLargeDark() = device(true, 1.5f)
    private fun device(dark: Boolean, scale: Float = 1f) {
        mount(dark, scale)
        rule.onNodeWithTag("nav.device").performClick().assertIsSelected()
        rule.onNodeWithText("Galaxy S22").assertIsDisplayed()
        rule.onNodeWithText("Paired · default").assertIsDisplayed()
        rule.onNodeWithText("Ready").assertIsDisplayed()
        if (scale == 1f) rule.onNodeWithTag("backend.sample.banner").assertHeightIsEqualTo(36.dp)
        capture("device-${theme(dark)}-fs${(scale * 100).toInt()}-top")
        listOf("device.arm", "device.hands.open", "device.stream.start", "device.awake", "device.biometric").forEach {
            rule.onNodeWithTag(it).performScrollTo().assertHeightIsAtLeast(48.dp)
        }
        if (scale == 1f) rule.onNodeWithTag("device.biometric").assertHeightIsEqualTo(56.dp)
        capture("device-${theme(dark)}-fs${(scale * 100).toInt()}-preferences")
        rule.onNodeWithTag("device.arm").performScrollTo().performClick()
        rule.onNodeWithText("Sample workspace", substring = false).assertIsDisplayed()
        rule.onNodeWithText("Close").performClick()
        rule.onNodeWithText("Connected · control off").assertExists()
    }

    @Test fun sampleVoiceLight() = voice(false)
    @Test fun sampleVoiceDark() = voice(true)
    @Test fun sampleVoiceLargeLight() = voice(false, 1.5f)
    @Test fun sampleVoiceLargeDark() = voice(true, 1.5f)
    private fun voice(dark: Boolean, scale: Float = 1f) {
        mount(dark, scale)
        rule.onNodeWithTag("nav.voice").performClick()
        rule.onNodeWithText("Voice · Coder").assertIsDisplayed()
        rule.onNodeWithText("Listening").assertIsDisplayed()
        listOf("voice.controls.mute", "voice.stage.speaker", "voice.controls.stop").forEach {
            rule.onNodeWithTag(it).assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        }
        capture("voice-${theme(dark)}-fs${(scale * 100).toInt()}")
        rule.onNodeWithTag("voice.controls.mute").performClick()
        assertTrue(rule.onAllNodesWithText("Mic muted", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        rule.onNodeWithTag("voice.stage.speaker").performClick()
        rule.onNodeWithText("Speaker off").assertIsDisplayed()
        capture("voice-muted-${theme(dark)}-fs${(scale * 100).toInt()}")
        rule.onNodeWithTag("voice.controls.stop").performClick()
        rule.onNodeWithTag("voice.controls").assertDoesNotExist()
    }

    @Test fun sampleMoreLight() = more(false)
    @Test fun sampleMoreDark() = more(true)
    private fun more(dark: Boolean) {
        mount(dark)
        rule.onNodeWithTag("nav.more").performClick()
        listOf("Appearance", "Connections", "Gateways", "Code review", "Schedules", "Coding agents", "Agent profiles", "Settings")
            .forEach { rule.onNodeWithText(it).assertExists() }
        rule.onNodeWithContentDescription("Close").assertExists()
        rule.onNodeWithTag("backend.more.connections").assertExists()
        capture("more-${theme(dark)}")
        rule.onNodeWithTag("nav.review").performClick()
        rule.onNodeWithText("No changes waiting for review.").assertIsDisplayed()
    }

    private fun theme(dark: Boolean) = if (dark) "dark" else "light"
    private fun capture(name: String) {
        rule.waitForIdle()
        val decor = rule.activity.window.decorView
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        rule.runOnIdle {
            val roots = android.view.inspector.WindowInspector.getGlobalWindowViews().filter { it.isShown && it.width > 0 }
            if (roots.isEmpty()) decor.draw(Canvas(bitmap)) else roots.forEach { it.draw(Canvas(bitmap)) }
        }
        File("build/reports/studio-rework/$name.png").apply { parentFile.mkdirs() }.outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
    }
}
