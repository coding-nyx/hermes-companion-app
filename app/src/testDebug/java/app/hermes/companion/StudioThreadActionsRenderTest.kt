package app.hermes.companion

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.companion.backend.*
import app.hermes.companion.backend.BackendThreadRoster
import app.hermes.companion.backend.BackendWorkspaceScreen
import app.hermes.companion.backend.ThreadRosterActions
import app.hermes.companion.design.CompanionTheme
import app.hermes.companion.model.AppearanceMode
import app.hermes.companion.model.ChatMessage
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Studio chat management: New chat, and Rename / Pin / Delete from a chat row. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class, qualifiers = "w390dp-h844dp-notnight-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StudioThreadActionsRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val bot = AgentBot("knight", "Knight", "Hermes profile")
    private val chat = AgentThread("s-1", "knight", "Release notes", preview = "Two fixes landed", messageCount = 4)
    private val group = AgentThread("g-1", "g-1", "Launch team", group = true)

    private fun rosterState(actions: Boolean) = BackendWorkspaceState(connection = AgentConnection("live", AgentRuntime.HERMES, "Work", "http://127.0.0.1"),
        capabilities = AgentCapabilities(threadActions = actions), bots = listOf(bot), threads = listOf(chat, group), section = "Chats")

    private fun mountRoster(dark: Boolean, calls: MutableList<String>) {
        rule.activity.actionBar?.hide()
        rule.setContent { CompanionTheme(mode = if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT) {
            BackendThreadRoster(rosterState(true), {}, actions = ThreadRosterActions(
                rename = { t, title -> calls += "rename:${t.id}:$title" },
                pin = { t, pinned -> calls += "pin:${t.id}:$pinned" },
                delete = { t -> calls += "delete:${t.id}" }))
        } }
    }

    @Test fun renameFromTheRowMenu() {
        val calls = mutableListOf<String>()
        mountRoster(false, calls)
        rule.onNodeWithTag("backend.thread.s-1").performTouchInput { longClick() }
        rule.onNodeWithTag("backend.thread.rename").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        captureWindows("thread-menu-light")
        rule.onNodeWithTag("backend.thread.rename").performClick()
        rule.onNodeWithTag("backend.rename.confirm").assertIsNotEnabled()
        rule.onNodeWithTag("backend.rename.field").performTextReplacement("Release plan")
        captureWindows("thread-rename-light")
        rule.onNodeWithTag("backend.rename.confirm").assertIsEnabled().performClick()
        assertEquals(listOf("rename:s-1:Release plan"), calls)
        rule.onNodeWithTag("backend.rename.dialog").assertDoesNotExist()
    }

    @Test fun deleteNeedsConfirmationAndCancelKeepsTheChat() {
        val calls = mutableListOf<String>()
        mountRoster(false, calls)
        rule.onNodeWithTag("backend.thread.s-1").performTouchInput { longClick() }
        rule.onNodeWithTag("backend.thread.delete").performClick()
        rule.onNodeWithTag("backend.delete.dialog").assertIsDisplayed()
        captureWindows("thread-delete-light")
        rule.onNodeWithTag("backend.delete.cancel").performClick()
        assertTrue(calls.isEmpty())
        rule.onNodeWithTag("backend.thread.s-1").performTouchInput { longClick() }
        rule.onNodeWithTag("backend.thread.delete").performClick()
        rule.onNodeWithTag("backend.delete.confirm").assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(listOf("delete:s-1"), calls)
    }

    @Test fun pinFromTheRowMenu() {
        val calls = mutableListOf<String>()
        mountRoster(false, calls)
        rule.onNodeWithTag("backend.thread.s-1").performTouchInput { longClick() }
        rule.onNodeWithTag("backend.thread.pin").assertTextContains("Pin").performClick()
        assertEquals(listOf("pin:s-1:true"), calls)
    }

    @Test @Config(qualifiers = "w390dp-h844dp-night-xhdpi")
    fun rowMenuAndDeleteDialogDark() {
        val calls = mutableListOf<String>()
        mountRoster(true, calls)
        rule.onNodeWithTag("backend.thread.s-1").performTouchInput { longClick() }
        captureWindows("thread-menu-dark")
        rule.onNodeWithTag("backend.thread.delete").performClick()
        captureWindows("thread-delete-dark")
    }

    @Test fun groupRowsAndUnsupportedHostsOfferNoMenu() {
        var opened: AgentThread? = null
        rule.setContent { CompanionTheme {
            BackendThreadRoster(rosterState(false), { opened = it }, actions = null)
        } }
        rule.onNodeWithTag("backend.thread.s-1").performTouchInput { longClick() }
        rule.onNodeWithTag("backend.thread.menu").assertDoesNotExist()
        rule.onNodeWithTag("backend.thread.s-1").performClick()
        assertEquals("s-1", opened?.id)
    }

    private class NewChatBackend : AgentBackend {
        override val connection = AgentConnection("live", AgentRuntime.HERMES, "Work", "http://127.0.0.1")
        val created = mutableListOf<String>()
        override suspend fun connect() = AgentHandshake("Work", AgentCapabilities(threadActions = true))
        override suspend fun bots() = listOf(AgentBot("knight", "Knight"))
        override suspend fun threads(bot: AgentBot) = emptyList<AgentThread>()
        override suspend fun open(bot: AgentBot) = AgentThread("canonical", bot.id, bot.name)
        override suspend fun history(thread: AgentThread) = emptyList<ChatMessage>()
        override fun send(thread: AgentThread, text: String, operation: String) = flow<AgentEvent> { emit(AgentEvent.Complete) }
        override suspend fun interrupt(thread: AgentThread) {}
        override suspend fun approve(thread: AgentThread, request: String, decision: String) {}
        override suspend fun newThread(bot: AgentBot): AgentThread { created += bot.id; return AgentThread("fresh-${created.size}", bot.id, "New chat") }
        override fun close() {}
    }

    @Test fun newMenuStartsAFreshChat() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val backend = NewChatBackend()
        val coordinator = BackendCoordinator(scope, PrototypeTestStore(), BackendFactory { _, _, _ -> backend })
        try {
            rule.activity.actionBar?.hide()
            coordinator.openConnection(backend.connection)
            rule.setContent {
                val state by coordinator.state.collectAsState()
                CompanionTheme { BackendWorkspaceScreen(state, coordinator, {}, {}) }
            }
            rule.waitUntil(5_000) { coordinator.state.value.connection != null }
            rule.onNodeWithTag("backend.new").performClick()
            rule.onNodeWithTag("backend.new.chat").assertIsDisplayed().assertTextEquals("New chat").assertHeightIsAtLeast(48.dp)
            rule.onNodeWithText("Create agents on this host, then refresh").assertDoesNotExist()
            captureWindows("new-chat-menu-light")
            rule.onNodeWithTag("backend.new.chat").performClick()
            rule.waitUntil(5_000) { coordinator.state.value.thread?.id == "fresh-1" }
            assertEquals(listOf("knight"), backend.created)
            rule.onNodeWithTag("chat.empty").assertIsDisplayed()
        } finally { coordinator.close(); scope.cancel() }
    }

    private fun captureWindows(name: String) {
        rule.waitForIdle()
        rule.runOnIdle {
            val decor = rule.activity.window.decorView
            val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val type = Class.forName("android.view.WindowManagerGlobal")
            val global = type.getDeclaredMethod("getInstance").invoke(null)
            val field = type.getDeclaredField("mViews").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST") val roots = field.get(global) as List<android.view.View>
            roots.forEach { root ->
                val xy = IntArray(2); root.getLocationOnScreen(xy)
                canvas.save(); canvas.translate(xy[0].toFloat(), xy[1].toFloat()); root.draw(canvas); canvas.restore()
            }
            File("build/reports/studio-threads/$name.png").apply { parentFile?.mkdirs() }.outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            bitmap.recycle()
        }
    }
}
