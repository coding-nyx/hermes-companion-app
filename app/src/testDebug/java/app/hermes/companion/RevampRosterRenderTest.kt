package app.hermes.companion

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import app.companion.backend.*
import app.hermes.companion.backend.*
import app.hermes.companion.design.CompanionTheme
import app.hermes.companion.model.AppearanceMode
import app.hermes.companion.model.ChatMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Roster, empty-state, Device and Connect states from the release revamp, in both themes and large text. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class, qualifiers = "w390dp-h844dp-notnight-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RevampRosterRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val coordinator = BackendCoordinator(scope, EmptyStore(), BackendFactory { _, _, _ -> error("No host access in fixtures") })
    @After fun cleanup() { scope.cancel() }

    private fun sample(): BackendWorkspaceState = runBlocking {
        val backend = SampleBackend()
        val bots = backend.bots()
        BackendWorkspaceState(sample = true, connection = backend.connection, bots = bots, threads = bots.flatMap { backend.threads(it) })
    }
    private class Frame(val dark: Boolean, val scale: Float, val content: @Composable () -> Unit)
    private var frame by mutableStateOf<Frame?>(null)
    private var mounted = false
    /** One composition per test; each variant swaps theme, text scale and content. */
    private fun show(dark: Boolean, scale: Float, content: @Composable () -> Unit) {
        rule.runOnIdle { frame = Frame(dark, scale, content) }
        if (!mounted) {
            mounted = true
            rule.activity.actionBar?.hide()
            rule.setContent { frame?.let { f -> CompanionTheme(mode = if (f.dark) AppearanceMode.DARK else AppearanceMode.LIGHT) {
                CompositionLocalProvider(LocalDensity provides Density(2f, f.scale)) { androidx.compose.runtime.key(f) { f.content() } }
            } } }
        }
        rule.waitForIdle()
    }
    private fun suffix(dark: Boolean, scale: Float) = "${if (dark) "dark" else "light"}-fs${(scale * 100).toInt()}"

    @Test fun botsWithoutGroups() = listOf(false to 1f, true to 1f, false to 1.5f).forEach { (dark, scale) ->
        val state = sample().let { s -> s.copy(bots = s.bots.filterNot { it.group }) }
        show(dark, scale) { BackendRoster(state, {}, {}) }
        rule.onNodeWithTag("backend.filter.all").assertDoesNotExist()
        capture("bots-nogroups-${suffix(dark, scale)}")
    }

    @Test fun botsEmptyAndSearchEmpty() = listOf(false to 1f, true to 1f, false to 1.5f).forEach { (dark, scale) ->
        var refreshes = 0
        show(dark, scale) { BackendRoster(sample().copy(bots = emptyList()), {}, { refreshes++ }) }
        rule.onNodeWithText("No bots on this host").assertIsDisplayed()
        rule.onNodeWithTag("empty.action").performClick()
        assertEquals(1, refreshes)
        capture("bots-empty-${suffix(dark, scale)}")
        show(dark, scale) { BackendRoster(sample(), {}, {}, searchVisible = true) }
        rule.onNode(hasSetTextAction()).performTextInput("zzz")
        rule.onNodeWithText("No matches").assertIsDisplayed()
        capture("bots-search-empty-${suffix(dark, scale)}")
    }

    @Test fun chatsEmpty() = listOf(false to 1f, true to 1f, false to 1.5f).forEach { (dark, scale) ->
        var news = 0
        show(dark, scale) { BackendThreadRoster(sample().copy(threads = emptyList()), {}, onNewChat = { news++ }) }
        rule.onNodeWithTag("backend.thread.filter.all").assertDoesNotExist()
        rule.onNodeWithTag("empty.action").performClick()
        assertEquals(1, news)
        capture("chats-empty-${suffix(dark, scale)}")
    }

    @Test fun deviceHermesSurface() = listOf(false to 1f, true to 1f, false to 1.5f).forEach { (dark, scale) ->
        val connection = AgentConnection("lab", AgentRuntime.HERMES, "Lab", "https://lab.example")
        var opened = ""
        show(dark, scale) { BackendUnavailableSurface(BackendWorkspaceState(section = "Device"), connection) { opened = it } }
        rule.onNodeWithText("Phone control is set up in Hermes").assertIsDisplayed()
        rule.onNodeWithTag("empty.action").performClick()
        assertEquals("https://lab.example", opened)
        capture("device-hermes-${suffix(dark, scale)}")
    }

    @Test fun connectWhileConnecting() = listOf(false to 1f, true to 1f, false to 2f).forEach { (dark, scale) ->
        show(dark, scale) { ConnectionSetup(BackendWorkspaceState(visible = true, connecting = true, endpoint = "https://lab.example"), coordinator, {}) }
        rule.onNodeWithTag("backend.connect").assertIsNotEnabled().assertTextContains("Connecting…")
        val title = rule.onNodeWithText("Connect to your Hermes").fetchSemanticsNode().boundsInRoot
        val picker = rule.onNodeWithTag("backend.kind.HERMES").fetchSemanticsNode().boundsInRoot
        org.junit.Assert.assertTrue("Title precedes the picker at ${scale}x", title.bottom <= picker.top)
        capture("connect-connecting-${suffix(dark, scale)}")
    }

    private fun capture(name: String) {
        rule.waitForIdle()
        val view = rule.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        rule.runOnIdle { view.draw(Canvas(bitmap)) }
        File("build/reports/wp-c2/$name.png").apply { parentFile.mkdirs() }.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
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
