package app.hermes.companion

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.companion.backend.*
import app.hermes.companion.backend.ConnectionSetup
import app.hermes.companion.connect.ConnectScreen
import app.hermes.companion.design.CompanionTheme
import app.hermes.companion.model.*
import java.io.File
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

/** Both connection entry points reserve opaque header/footer space at scaled text sizes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class, qualifiers = "w390dp-h844dp-notnight-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConnectChromeRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val coordinator = BackendCoordinator(scope, EmptyStore(), BackendFactory { _, _, _ -> error("No host access in fixtures") })

    @After fun cleanup() { scope.cancel(); org.robolectric.RuntimeEnvironment.setFontScale(1f) }

    @Test fun backendLight() = check(backend = true, dark = false, scale = 1f)
    @Test fun backendDark() = check(backend = true, dark = true, scale = 1f)
    @Test fun backendLargeLight() = check(backend = true, dark = false, scale = 1.5f)
    @Test fun backendLargeDark() = check(backend = true, dark = true, scale = 1.5f)
    @Test fun nativeLight() = check(backend = false, dark = false, scale = 1f)
    @Test fun nativeDark() = check(backend = false, dark = true, scale = 1f)
    @Test fun nativeLargeLight() = check(backend = false, dark = false, scale = 1.5f)
    @Test fun nativeLargeDark() = check(backend = false, dark = true, scale = 1.5f)
    @Test @Config(qualifiers = "w360dp-h720dp-notnight-xhdpi")
    fun doubleTextKeepsAuthenticationReachable() = check(backend = false, dark = false, scale = 2f)
    @Test @Config(qualifiers = "w360dp-h720dp-notnight-xhdpi")
    fun backendDoubleTextKeepsTitleBeforePicker() = check(backend = true, dark = false, scale = 2f)

    private fun check(backend: Boolean, dark: Boolean, scale: Float) {
        org.robolectric.RuntimeEnvironment.setFontScale(scale)
        rule.activity.actionBar?.hide()
        rule.setContent { CompanionTheme(mode = if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT) {
            CompositionLocalProvider(LocalDensity provides Density(2f, scale)) {
                if (backend) ConnectionSetup(BackendWorkspaceState(visible = true), coordinator, {})
                else ConnectScreen(origin = "https://fixture.invalid", loading = false, error = null,
                    onOriginChange = {}, onConnect = {}, authRequired = true)
            }
        } }
        val prefix = if (backend) "backend.setup" else "connect"
        val cta = if (backend) "backend.connect" else "connect.go"
        val sample = if (backend) "backend.sample" else "connect.sample"
        val helper = if (backend) "backend.setup.helper" else "connect.helper"
        rule.onNodeWithTag(cta).assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        rule.onNodeWithTag(sample).assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        // Same order at every scale: wordmark, title, subtitle, picker, fields.
        val headline = rule.onNodeWithText("Connect to your Hermes").fetchSemanticsNode().boundsInRoot
        val runtime = rule.onNodeWithTag(if (backend) "backend.kind.HERMES" else "connect.runtime.Hermes").fetchSemanticsNode().boundsInRoot
        assertTrue("Headline stays above the runtime picker at ${scale}x", headline.bottom <= runtime.top)
        val header = rule.onNodeWithTag("$prefix.header").fetchSemanticsNode().boundsInRoot
        val footer = rule.onNodeWithTag("$prefix.actions").fetchSemanticsNode().boundsInRoot
        capture("${if (backend) "backend" else "native"}-${if (dark) "dark" else "light"}-fs${(scale * 100).toInt()}-top")
        rule.onNodeWithTag(helper).performScrollTo().assertIsDisplayed()
        val text = rule.onNodeWithTag(helper).fetchSemanticsNode().boundsInRoot
        assertTrue("Helper clears pinned header", text.top >= header.bottom)
        assertTrue("Helper clears pinned footer", text.bottom <= footer.top)
        assertEquals(header, rule.onNodeWithTag("$prefix.header").fetchSemanticsNode().boundsInRoot)
        assertEquals(footer, rule.onNodeWithTag("$prefix.actions").fetchSemanticsNode().boundsInRoot)
        if (!backend) rule.onNodeWithTag("connect.password").performScrollTo().assertIsDisplayed()
        capture("${if (backend) "backend" else "native"}-${if (dark) "dark" else "light"}-fs${(scale * 100).toInt()}-scrolled")
    }

    private fun capture(name: String) {
        rule.waitForIdle()
        val decor = rule.activity.window.decorView
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        rule.runOnIdle { decor.draw(Canvas(bitmap)) }
        File("build/reports/studio/connect-$name.png").apply { parentFile.mkdirs() }.outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
    }

    private class EmptyStore : BackendStore {
        override fun connections() = emptyList<AgentConnection>()
        override fun save(connection: AgentConnection) = Unit
        override fun forget(connection: AgentConnection) = Unit
        override fun credentials(connection: AgentConnection) = AgentCredentials(ByteArray(32))
        override fun credentials(connection: AgentConnection, credentials: AgentCredentials) = Unit
        override fun draft(owner: String, thread: String) = ""
        override fun draft(owner: String, thread: String, text: String) = Unit
        override fun history(owner: String, thread: String) = emptyList<ChatMessage>()
        override fun history(owner: String, thread: String, messages: List<ChatMessage>) = Unit
        override fun pending(owner: String, thread: String): String? = null
        override fun pending(owner: String, thread: String, operation: String?) = Unit
    }
}
