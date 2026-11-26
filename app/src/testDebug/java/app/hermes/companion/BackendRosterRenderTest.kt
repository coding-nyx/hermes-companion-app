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
import app.hermes.companion.backend.*
import app.hermes.companion.design.CompanionTheme
import app.hermes.companion.model.AppearanceMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Screen-local presentation evidence, with no live host or phone controls. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class, qualifiers = "w390dp-h844dp-notnight-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackendRosterRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun sample(): BackendWorkspaceState = runBlocking {
        val backend = SampleBackend()
        val bots = backend.bots()
        BackendWorkspaceState(sample = true, connection = backend.connection, bots = bots,
            threads = bots.flatMap { backend.threads(it) })
    }
    @Test fun filteringIsLocalAndDoesNotRefreshTheHost() {
        var refreshes = 0
        val state = sample()
        rule.setContent { CompanionTheme { BackendRoster(state, {}, { refreshes++ }) } }
        rule.onNodeWithTag("backend.sort").assertDoesNotExist()
        rule.onNodeWithTag("backend.filter.bots").performClick()
        rule.onNodeWithTag("backend.filter.all").performClick()
        assertEquals(0, refreshes)
        rule.onNodeWithTag("backend.bot.sample-team").assertIsDisplayed()
    }
    @Test fun emptyHostOffersRefreshAndNoFilterRow() {
        var refreshes = 0
        val state = sample().copy(bots = emptyList(), threads = emptyList())
        rule.setContent { CompanionTheme { BackendRoster(state, {}, { refreshes++ }) } }
        rule.onNodeWithTag("backend.filter.all").assertDoesNotExist()
        rule.onNodeWithText("No bots on this host").assertIsDisplayed()
        rule.onNodeWithTag("empty.action").performClick()
        assertEquals(1, refreshes)
    }
    @Test fun structuredPreviewsCollapseToOneLine() {
        val state = sample().let { it.copy(bots = it.bots.map { bot -> if (bot.id == "hermes:coder")
            bot.copy(preview = "Personal · mail.me.nyx@gmail.com · 0 unread None. Side · raju911200") else bot }) }
        rule.setContent { CompanionTheme { BackendRoster(state, {}, {}) } }
        rule.onNodeWithText("Personal…", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("mail.me.nyx@gmail.com", substring = true, useUnmergedTree = true).assertDoesNotExist()
    }
    @Test fun botsLight() = bots(false, 1f)
    @Test fun botsDark() = bots(true, 1f)
    @Test fun botsLargeLight() = bots(false, 1.5f)
    @Test fun botsLargeDark() = bots(true, 1.5f)
    private fun bots(dark: Boolean, scale: Float) {
        val state = sample()
        var opened: AgentBot? = null
        rule.activity.actionBar?.hide()
        rule.setContent { CompanionTheme(mode = if(dark) AppearanceMode.DARK else AppearanceMode.LIGHT) {
            CompositionLocalProvider(LocalDensity provides Density(2f,scale)) {
                BackendRoster(state,{opened=it},{})
            }
        } }
        // Filters name the subset; counts never appear on them.
        rule.onNodeWithTag("backend.filter.all").assertTextEquals("All")
        rule.onNodeWithTag("backend.filter.bots").assertTextEquals("Bots")
        rule.onNodeWithTag("backend.filter.groups").assertTextEquals("Groups")
        rule.onNodeWithTag("backend.search").assertDoesNotExist()
        rule.onNodeWithText("10:12",useUnmergedTree=true).assertIsDisplayed()
        rule.onNodeWithTag("backend.bot.hermes:coder").assertHeightIsAtLeast(48.dp).performClick()
        assertEquals("hermes:coder",opened?.id)
        capture("bots-${if(dark) "dark" else "light"}-fs${(scale*100).toInt()}")
        rule.onNodeWithTag("backend.filter.groups").performClick()
        rule.onNodeWithTag("backend.bot.sample-team").assertIsDisplayed()
        rule.onNodeWithTag("backend.bot.hermes:coder").assertDoesNotExist()
    }

    @Test fun chatsLight() = chats(false, 1f)
    @Test fun chatsDark() = chats(true, 1f)
    @Test fun chatsLargeLight() = chats(false, 1.5f)
    @Test fun chatsLargeDark() = chats(true, 1.5f)
    private fun chats(dark:Boolean,scale:Float) {
        val state=sample()
        var opened:AgentThread?=null
        rule.activity.actionBar?.hide()
        rule.setContent { CompanionTheme(mode=if(dark) AppearanceMode.DARK else AppearanceMode.LIGHT) {
            CompositionLocalProvider(LocalDensity provides Density(2f,scale)) { BackendThreadRoster(state,{opened=it}) }
        } }
        rule.onNodeWithTag("backend.thread.filter.all").assertTextEquals("All")
        rule.onNodeWithTag("backend.thread.filter.unread").assertTextEquals("Unread 2")
        rule.onNodeWithTag("backend.thread.filter.rooms").assertTextEquals("Rooms")
        rule.onNodeWithText("Pinned").assertIsDisplayed()
        rule.onNodeWithTag("backend.thread.sample-team").assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription,"Unread, 2 new"))
        rule.onAllNodes(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription,"Unread, 1 new")).assertCountEquals(1)
        capture("chats-${if(dark) "dark" else "light"}-fs${(scale*100).toInt()}")
        rule.onNodeWithTag("backend.thread.filter.unread").performClick()
        rule.onNodeWithTag("backend.thread.openclaw:research").assertDoesNotExist()
        rule.onNodeWithTag("backend.thread.sample-team").performClick()
        assertEquals(2,opened?.unreadCount)
    }

    private fun capture(name:String) {
        rule.waitForIdle()
        val view=rule.activity.window.decorView
        val bitmap=Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888)
        rule.runOnIdle { view.draw(Canvas(bitmap)) }
        File("build/reports/studio-rosters/$name.png").apply { parentFile.mkdirs() }.outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG,100,it)
        }
        bitmap.recycle()
    }
}
