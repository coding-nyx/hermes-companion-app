package app.hermes.companion.insets

import androidx.activity.ComponentActivity
import app.hermes.testsupport.insets.*
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.companion.backend.*
import app.hermes.companion.PrototypeTestStore
import app.hermes.companion.backend.BackendWorkspaceScreen
import app.hermes.companion.backend.BackendEditor
import app.hermes.companion.backend.ConnectionSetup
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The multi-runtime workspace (OpenClaw, Codync, the sample) with its sample data: pages, chat, the new-bot and new-group editors, connection setup. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class, qualifiers = "w360dp-h780dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackendInsetSafetyTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val coordinator = BackendCoordinator(scope, PrototypeTestStore(), BackendFactory { _, _, _ -> error("Sample fixtures must never create a host adapter") })
    @After fun close() { coordinator.close(); scope.cancel(); org.robolectric.RuntimeEnvironment.setFontScale(1f) }

    private var editorGroup by androidx.compose.runtime.mutableStateOf<Boolean?>(null)

    private fun mount(font: Float, setup: Boolean = false, editors: Boolean = false) {
        coordinator.show(); coordinator.sample()
        rule.mountEdgeToEdge(font) {
            val state by coordinator.state.collectAsState()
            if (setup) ConnectionSetup(state, coordinator) {}
            else if (editors) editorGroup?.let { BackendEditor(it, state, coordinator) {} }
            else BackendWorkspaceScreen(state, coordinator, {}, { error("Sample fixture must not open live Hermes tools") })
        }
        rule.waitUntil(5_000) { coordinator.state.value.bots.size == 6 }
    }

    private fun clickIfPresent(tag: String): Boolean {
        if (rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty()) return false
        runCatching { rule.onNodeWithTag(tag).performScrollTo() }
        rule.onNodeWithTag(tag).performClick(); rule.mainClock.advanceTimeBy(500); return true
    }

    private fun workspace(font: Float, theme: String) {
        mount(font)
        val run = InsetRun(rule, "backend", "$theme-${font}x")
        val all = InsetProfiles.Everyday
        val kb = all + InsetProfiles.Keyboard + InsetProfiles.S22Keyboard
        run.check("bots", all)
        listOf("nav.threads", "nav.chats").forEach { if (clickIfPresent(it)) run.check(it.removePrefix("nav."), all) }
        if (clickIfPresent("nav.device")) run.check("device", all)
        if (clickIfPresent("nav.more")) run.check("more", all)
        rule.runOnIdle { coordinator.show(); coordinator.sample() }; rule.mainClock.advanceTimeBy(500)
        if (clickIfPresent("nav.voice")) run.check("voice", all)

        // Editors (new bot, new group): opened from the New menu, closed with the sheet's own Close before the next.
        clickIfPresent("nav.bots")
        listOf("backend.new.bot", "backend.new.group").forEach { tag ->
            if (clickIfPresent("backend.new") && clickIfPresent(tag)) {
                run.check(tag.removePrefix("backend.new."), kb)
                val close = rule.onAllNodesWithContentDescription("Close")
                if (close.fetchSemanticsNodes().isNotEmpty()) { runCatching { close.onFirst().performScrollTo() }; close.onFirst().performClick(); rule.mainClock.advanceTimeBy(800) }
            }
        }
        run.finish()
    }

    private fun chat(font: Float, theme: String) {
        mount(font)
        val run = InsetRun(rule, "backend-chat", "$theme-${font}x")
        val kb = InsetProfiles.Everyday + InsetProfiles.Keyboard + InsetProfiles.S22Keyboard
        rule.runOnIdle { coordinator.open(coordinator.state.value.bots.single { it.id == "sample-team" }) }
        rule.waitUntil(5_000) { !coordinator.state.value.loadingHistory && coordinator.state.value.approval != null }
        run.check("chat-approval", InsetProfiles.Everyday, scrollEnd = false)
        clickIfPresent("chat.draft")
        run.check("chat-composer", kb, scrollEnd = false)
        run.finish()
    }

    private fun setup(font: Float, theme: String) {
        mount(font, setup = true)
        val run = InsetRun(rule, "backend-setup", "$theme-${font}x")
        run.check("connection-setup", InsetProfiles.Everyday + InsetProfiles.Keyboard + InsetProfiles.S22Keyboard)
        run.finish()
    }

    private fun editors(font: Float, theme: String) {
        mount(font, editors = true)
        val run = InsetRun(rule, "backend-editor", "$theme-${font}x")
        listOf(false, true).forEach { group ->
            rule.runOnIdle { editorGroup = null }; rule.mainClock.advanceTimeBy(300)
            rule.runOnIdle { editorGroup = group }; rule.mainClock.advanceTimeBy(500)
            run.check(if (group) "group" else "bot", InsetProfiles.Everyday + InsetProfiles.Keyboard + InsetProfiles.S22Keyboard)
        }
        run.finish()
    }

    @Test fun editorsLight() = editors(1f, "light")
    @Config(qualifiers = S22NightQualifiers) @Test fun editorsS22DarkDoubleText() = editors(2f, "s22-dark")
    @Test fun workspaceLight() = workspace(1f, "light")
    @Config(qualifiers = S22NightQualifiers) @Test fun workspaceS22DarkDoubleText() = workspace(2f, "s22-dark")
    @Test fun chatLight() = chat(1f, "light")
    @Config(qualifiers = S22NightQualifiers) @Test fun chatS22DarkDoubleText() = chat(2f, "s22-dark")
    @Test fun setupLight() = setup(1f, "light")
    @Config(qualifiers = S22NightQualifiers) @Test fun setupS22DarkDoubleText() = setup(2f, "s22-dark")
}
