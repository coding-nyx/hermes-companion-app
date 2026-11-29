package app.hermes.companion.insets

import androidx.activity.ComponentActivity
import app.hermes.testsupport.insets.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.hermes.companion.*
import app.hermes.companion.domain.PairDeepLink
import app.hermes.companion.insets.ClassicFixtures as F
import app.hermes.companion.model.*
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * What only shows up in some states of the classic shell: the strips above and below the transcript (approval, error, attachments,
 * commands, mentions, deep link, pair link), the Hermes hosts and Device detail sheets and their dialogs, the Console's new-session
 * form, the message actions sheet and the expanded draft.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class, qualifiers = "w360dp-h780dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ShellDetailsInsetSafetyTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private var screen by mutableStateOf(CompanionState())
    @After fun restoreFontScale() { org.robolectric.RuntimeEnvironment.setFontScale(1f) }

    private fun mount(font: Float) = rule.mountEdgeToEdge(font) {
        CompanionShell(screen, onOriginChange = {}, onConnect = {}, onSelectProfile = {}, onTab = {}, onOpenSession = {}, onNewThread = {}, onCloseChat = {},
            onDraftChange = {}, onSend = {}, onInterrupt = {}, onApproval = {})
    }

    private fun set(s: CompanionState) { rule.runOnIdle { screen = s }; rule.mainClock.advanceTimeBy(500) }
    private fun chat(s: CompanionState = F.populated()) = s.copy(tab = MainTab.THREADS, openSessionId = "design", messages = F.chatMessages)
    private fun room(s: CompanionState = F.populated()) = s.copy(tab = MainTab.THREADS, openRoomId = F.room.id, openRoom = F.room, messages = F.roomMessages)
    private fun click(tag: String) {
        runCatching { rule.onNodeWithTag(tag).performScrollTo() } // not every control sits in a scroller
        rule.onNodeWithTag(tag).performClick(); rule.mainClock.advanceTimeBy(500)
    }
    private fun clickIfPresent(tag: String): Boolean {
        if (rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty()) return false
        click(tag); return true
    }

    private fun sweep(font: Float, theme: String) {
        mount(font)
        val run = InsetRun(rule, "shell", "$theme-${font}x")
        val all = InsetProfiles.Everyday
        val kb = all + InsetProfiles.Keyboard + InsetProfiles.S22Keyboard
        fun reopen(tab: MainTab) { set(F.populated().copy(tab = MainTab.BOTS)); set(F.populated().copy(tab = tab)) }

        // Strips around the transcript (the transcript itself follows its tail from a frame callback, so no scroll-to-end here).
        val strips = mapOf(
            "strip-approval" to chat().copy(approval = ApprovalPrompt("r1", "approval", "git push origin builder/release-revamp --force-with-lease", listOf("once", "session", "deny"))),
            "strip-error" to chat().copy(error = "Couldn't reach the host. Check the connection and try again."),
            "strip-attachments" to chat().copy(pendingAttachments = listOf(
                ChatAttachment("a1", "content://fixture/1", "Quarterly-report-final-v2.pdf", "application/pdf", ChatBlockKind.FILE),
                ChatAttachment("a2", "content://fixture/2", "photo.jpg", "image/jpeg", ChatBlockKind.IMAGE))),
            "strip-attach-menu" to chat().copy(attachOpen = true),
            "strip-deeplink" to chat().copy(pendingDeepLink = DeepLinkRequest("ash", "release")),
            "strip-pairlink" to chat().copy(pendingPairLink = PairDeepLink("http://100.85.151.99:9120", "ABCD1234", "ash")),
            "strip-room-mentions" to room().copy(draft = "@co"),
            "strip-slash-draft" to chat().copy(draft = "/co"),
        )
        strips.forEach { (name, s) -> set(s); run.check(name, kb, scrollEnd = false) }
        set(chat()); if (clickIfPresent("chat.slash")) run.check("strip-slash-bar", kb, scrollEnd = false)
        set(F.populated().copy(tab = MainTab.BOTS, pendingDeepLink = DeepLinkRequest("ash", "release"), pendingPairLink = PairDeepLink("http://100.85.151.99:9120", "ABCD1234", "ash")))
        run.check("strips-on-bots", all)

        // Message actions (long press) and the expanded draft.
        set(chat())
        val long = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick)).fetchSemanticsNodes()
        if (long.isNotEmpty()) {
            rule.runOnIdle { long.last().config[SemanticsActions.OnLongClick].action?.invoke() }; rule.mainClock.advanceTimeBy(500)
            run.check("message-actions", all)
        }
        set(chat())
        if (clickIfPresent("chat.draft") && clickIfPresent("chat.controls") && clickIfPresent("chat.expand")) run.check("expanded-draft", kb)

        // Hermes hosts: its detail sheets, then the Software and unlink dialogs.
        reopen(MainTab.GATEWAY); run.check("gateway", kb)
        listOf("gateway.current", "gateway.add", "gateway.health.open", "gateway.notifications.native").forEach { tag ->
            reopen(MainTab.GATEWAY)
            if (clickIfPresent(tag)) run.check(tag.removePrefix("gateway."), if (tag == "gateway.add") kb else all)
        }

        // Device: identity, notification and transcript destination sheets, then the stream confirmation.
        reopen(MainTab.DEVICE); run.check("device", all)
        listOf("device.identity", "device.stream.route", "device.transcripts.route", "device.stream.start").forEach { tag ->
            reopen(MainTab.DEVICE)
            if (clickIfPresent(tag)) run.check(tag.removePrefix("device."), kb, scrollEnd = tag != "device.stream.start")
        }

        // Console: the new-session form.
        set(F.populated().copy(tab = MainTab.CONSOLE))
        if (rule.onAllNodesWithText("New session").fetchSemanticsNodes().isNotEmpty()) {
            rule.onAllNodesWithText("New session").onFirst().performClick(); rule.mainClock.advanceTimeBy(500)
            run.check("console-new-session", kb)
        }
        run.finish()
    }

    @Test fun lightGestureAndButtons() = sweep(1f, "light")
    @Config(qualifiers = "w360dp-h780dp-night-xhdpi") @Test fun darkLargeText() = sweep(1.5f, "dark")
    @Config(qualifiers = S22Qualifiers) @Test fun s22Light() = sweep(1f, "s22-light")
    @Config(qualifiers = S22NightQualifiers) @Test fun s22DarkDoubleText() = sweep(2f, "s22-dark")
}
