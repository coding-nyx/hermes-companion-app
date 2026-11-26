package app.hermes.companion

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.hermes.companion.connect.ConnectScreen
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionTheme
import app.hermes.companion.gateway.GatewayScreen
import app.hermes.companion.model.*
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Pixel goldens for the Studio first-run, host, header and navigation surfaces in light, dark and
 * 1.5x text. Record with COMPANION_RECORD_GOLDENS=1 only after reading build/reports/studio-golden.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class, qualifiers = "w360dp-h720dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StudioGoldenRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @After fun resetFont() = org.robolectric.RuntimeEnvironment.setFontScale(1f)

    private fun show(dark: Boolean, scale: Float = 1f, content: @Composable () -> Unit) {
        org.robolectric.RuntimeEnvironment.setFontScale(scale)
        rule.activity.actionBar?.hide()
        rule.setContent {
            CompanionTheme(mode = if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT) {
                CompositionLocalProvider(LocalDensity provides Density(2f, scale)) { content() }
            }
        }
    }

    // Connect / first run
    @Test fun connectLight() = connect("studio-connect-light", dark = false)
    @Test fun connectDark() = connect("studio-connect-dark", dark = true)
    @Test fun connectLarge() = connect("studio-connect-large-light", dark = false, scale = 1.5f)
    @Test fun connectErrorIsPlainLanguage() {
        show(dark = false) {
            ConnectScreen(origin = "https://hermes.local:9119", loading = false,
                error = "Unable to resolve host \"hermes.local\"", onOriginChange = {}, onConnect = {})
        }
        rule.onNodeWithText("Couldn't find that address", substring = true).performScrollTo().assertIsDisplayed()
        capture("studio-connect-error-light", golden = false)
    }

    private fun connect(name: String, dark: Boolean, scale: Float = 1f) {
        show(dark, scale) { ConnectScreen(origin = "", loading = false, error = null, onOriginChange = {}, onConnect = {}) }
        rule.onNodeWithText("Connect to your Hermes").assertIsDisplayed()
        rule.onNodeWithTag("connect.go").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        rule.onNodeWithText("Try the sample workspace").assertIsDisplayed()
        capture(name)
    }

    // Hosts (gateway) page
    @Test fun gatewayLight() = gateway("studio-gateway-light", dark = false)
    @Test fun gatewayDark() = gateway("studio-gateway-dark", dark = true)
    @Test fun gatewayLarge() = gateway("studio-gateway-large-light", dark = false, scale = 1.5f)

    private fun gateway(name: String, dark: Boolean, scale: Float = 1f) {
        show(dark, scale) {
            GatewayScreen(status = null, hud = GatewayHud(gateway = HudState.ON, api = HudState.ON),
                savedGateways = listOf(SavedGateway("lab", "Lab", "https://lab.example", isActive = true)),
                nativeChatConnected = true, companionAvailability = CompanionAvailability.AVAILABLE,
                notifyGranted = true, relayHealth = null)
        }
        rule.onNodeWithText("Connections").assertIsDisplayed()
        rule.onNodeWithText("Companion add-on").assertIsDisplayed()
        capture(name)
    }

    // Shell header with connection status, host/agent chips and the empty chat list
    @Test fun headerLight() = header("studio-header-light", dark = false)
    @Test fun headerDark() = header("studio-header-dark", dark = true)
    @Test fun headerLarge() = header("studio-header-large-light", dark = false, scale = 1.5f)

    private fun header(name: String, dark: Boolean, scale: Float = 1f) {
        var chats = 0
        show(dark, scale) {
            CompanionShell(CompanionState(origin = "https://lab.example", hostName = "Lab", tab = MainTab.THREADS,
                profiles = listOf(ProfileRef("coder", "Coder", "COD")), activeProfileId = "coder",
                gatewayHello = GatewayHello()),
                onOriginChange = {}, onConnect = {}, onSelectProfile = {}, onTab = {}, onOpenSession = {},
                onNewThread = { chats++ }, onCloseChat = {}, onDraftChange = {}, onSend = {}, onInterrupt = {},
                onApproval = {}, imeVisible = false)
        }
        rule.onNodeWithContentDescription("Connection: Connected").assertIsDisplayed()
        rule.onNodeWithTag("context.host").assertHeightIsAtLeast(48.dp).assertHasClickAction()
        rule.onNodeWithContentDescription("Agent: Coder. Switch agent").assertHeightIsAtLeast(48.dp)
        rule.onNodeWithText("Start a conversation with Coder.").assertIsDisplayed()
        rule.onNodeWithTag("empty.action").performClick()
        assertEquals(1, chats)
        capture(name)
        rule.onNodeWithTag("context.host").performClick()
        rule.onNodeWithTag("context.host.sheet").assertIsDisplayed()
    }

    // Bottom navigation with a selected pill and an unread badge
    @Test fun navigationLight() = navigation("studio-nav-light", dark = false)
    @Test fun navigationDark() = navigation("studio-nav-dark", dark = true)
    @Test fun navigationLarge() = navigation("studio-nav-large-light", dark = false, scale = 1.5f)

    private fun navigation(name: String, dark: Boolean, scale: Float = 1f) {
        val unread = SessionRef("s1", "coder", "Plan", 0).copy(unread = true)
        show(dark, scale) {
            Column(Modifier.fillMaxSize().background(CompanionColor.Void)) {
                Spacer(Modifier.weight(1f))
                AppNavigationBar(CompanionState(tab = MainTab.THREADS, activeProfileId = "coder", sessions = listOf(unread)),
                    false, {}, {})
            }
        }
        rule.onNodeWithTag("nav.threads").assertIsSelected()
            .assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "Unread conversations"))
        rule.onNodeWithTag("nav.bots").assert(SemanticsMatcher.expectValue(
            androidx.compose.ui.semantics.SemanticsProperties.ContentDescription, listOf("Bots")))
        rule.onNodeWithTag("nav.indicator", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("nav.badge", useUnmergedTree = true).assertExists()
        capture(name)
    }

    private fun capture(name: String, golden: Boolean = true) {
        rule.waitForIdle()
        val decor = rule.activity.window.decorView
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        rule.runOnIdle { decor.draw(Canvas(bitmap)) }
        File("build/reports/studio-golden/$name.png").apply { parentFile?.mkdirs() }.outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        try { if (golden) assertPixelGolden(name, bitmap) } finally { bitmap.recycle() }
    }
}
