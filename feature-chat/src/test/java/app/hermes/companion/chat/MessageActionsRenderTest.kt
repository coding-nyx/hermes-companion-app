package app.hermes.companion.chat

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assert
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.CompanionTheme
import app.hermes.companion.model.ChatMessage
import app.hermes.companion.model.MessageRole
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Message actions: long-press menu, regenerate on the latest answer, and visible links. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], qualifiers = "w360dp-h720dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MessageActionsRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val firstQuestion = ChatMessage("11", MessageRole.USER, "What changed in the release?")
    private val firstAnswer = ChatMessage("12", MessageRole.ASSISTANT, "Two fixes landed.")
    private val question = ChatMessage("21", MessageRole.USER, "Summarise the second fix.")
    private val answer = ChatMessage("22", MessageRole.ASSISTANT, "It keeps drafts when an edit is cancelled. See [the notes](https://example.com/notes).")
    private val transcript = listOf(firstQuestion, firstAnswer, question, answer)

    private fun mount(
        messages: List<ChatMessage> = transcript,
        streaming: Boolean = false,
        onRewind: ((ChatMessage) -> Unit)? = {},
        onRegenerate: (() -> Unit)? = {},
    ) {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompanionTheme {
                Box(Modifier.size(360.dp, 720.dp)) {
                    ChatScreen(messages = messages, draft = "", streaming = streaming, error = null, approval = null,
                        onDraftChange = {}, onSend = {}, onInterrupt = {}, onApproval = {}, threadId = "s1",
                        onRewind = onRewind, onRegenerate = onRegenerate, assistantName = "Research")
                }
            }
        }
        rule.mainClock.advanceTimeBy(600)
        // Streaming rows animate forever; settled transcripts can let sheets finish their entry.
        rule.mainClock.autoAdvance = !streaming
    }

    @Test fun regenerateAppearsOnlyOnTheLatestFinishedAnswer() {
        var regenerated = 0
        mount(onRegenerate = { regenerated++ })
        rule.onNodeWithTag("chat.regenerate.22").assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        rule.onNodeWithTag("chat.regenerate.12").assertDoesNotExist()
        rule.onNodeWithTag("chat.regenerate.22").performClick()
        assertEquals(1, regenerated)
    }

    @Test fun regenerateIsHiddenWhileATurnStreamsOrWhenUnsupported() {
        mount(messages = transcript.dropLast(1) + answer.copy(streaming = true), streaming = true)
        rule.onNodeWithTag("chat.regenerate.22").assertDoesNotExist()
        rule.onNodeWithTag("chat.more.22").assertDoesNotExist()
    }

    @Test fun regenerateIsHiddenWithoutAHandler() {
        mount(onRegenerate = null)
        rule.onNodeWithTag("chat.regenerate.22").assertDoesNotExist()
        rule.onNodeWithTag("chat.more.22").assertIsDisplayed()
    }

    @Test fun tappingAUserMessageNoLongerStartsAnEdit() {
        val edits = mutableListOf<String>()
        mount(onRewind = { edits += it.id })
        rule.onNodeWithTag("chat.body.21").performClick()
        rule.mainClock.advanceTimeBy(600)
        assertTrue(edits.isEmpty())
        rule.onNodeWithTag("chat.actions").assertDoesNotExist()
    }

    @Test fun longPressOnAUserMessageOffersCopyShareSelectAndEdit() {
        val edits = mutableListOf<String>()
        mount(onRewind = { edits += it.id })
        rule.onNodeWithTag("chat.body.21").performTouchInput { longClick() }
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithTag("chat.actions").assertIsDisplayed()
        snapWindows("actions-user-light")
        rule.onNodeWithTag("chat.actions.copy").assertHeightIsAtLeast(48.dp)
        rule.onNodeWithTag("chat.actions.select").assertExists()
        rule.onNodeWithTag("chat.actions.share").assertExists()
        rule.onNodeWithTag("chat.actions.regenerate").assertDoesNotExist()
        rule.onNodeWithTag("chat.actions.edit").assertHeightIsAtLeast(48.dp).performClick()
        rule.mainClock.advanceTimeBy(600)
        assertEquals(listOf("21"), edits)
    }

    @Test fun copyFromTheMenuPutsTheUserMessageOnTheClipboard() {
        mount()
        rule.onNodeWithTag("chat.body.11").performTouchInput { longClick() }
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithTag("chat.actions.copy").performClick()
        rule.mainClock.advanceTimeBy(600)
        val clipboard = rule.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals("What changed in the release?", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        rule.onNodeWithTag("chat.actions").assertDoesNotExist()
    }

    @Test fun editIsNotOfferedForLocalTurnsOrWithoutRewind() {
        mount(messages = listOf(ChatMessage("u-local", MessageRole.USER, "Not on the host yet")))
        rule.onNodeWithTag("chat.body.u-local").performTouchInput { longClick() }
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithTag("chat.actions.copy").assertExists()
        rule.onNodeWithTag("chat.actions.edit").assertDoesNotExist()
    }

    @Test fun editIsNotOfferedWhenTheSurfaceHasNoRewind() {
        mount(onRewind = null)
        rule.onNodeWithTag("chat.body.21").performTouchInput { longClick() }
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithTag("chat.actions.copy").assertExists()
        rule.onNodeWithTag("chat.actions.edit").assertDoesNotExist()
    }

    @Test fun answerMenuOffersRegenerateAndShareUsesTheSystemChooser() {
        var regenerated = 0
        mount(onRegenerate = { regenerated++ })
        rule.onNodeWithTag("chat.more.22").assertHeightIsAtLeast(48.dp).performClick()
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithTag("chat.actions.edit").assertDoesNotExist()
        rule.onNodeWithTag("chat.actions.share").performClick()
        rule.mainClock.advanceTimeBy(600)
        val started = shadowOf(rule.activity).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, started.action)
        @Suppress("DEPRECATION") val inner = started.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        assertNotNull(inner)
        assertEquals(Intent.ACTION_SEND, inner!!.action)
        assertEquals("text/plain", inner.type)
        assertEquals(answer.text, inner.getStringExtra(Intent.EXTRA_TEXT))
        rule.onNodeWithTag("chat.more.22").performClick()
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithTag("chat.actions.regenerate").performClick()
        rule.mainClock.advanceTimeBy(600)
        assertEquals(1, regenerated)
    }

    @Test fun onlyTheLatestReplyShowsInlineActions() {
        mount()
        rule.onNodeWithTag("chat.more.22").assertIsDisplayed()
        rule.onNodeWithTag("chat.copy.22").assertIsDisplayed()
        for (tag in listOf("chat.more.12", "chat.copy.12", "chat.read.12", "chat.regenerate.12")) rule.onNodeWithTag(tag).assertDoesNotExist()
    }

    @Test fun olderAnswersDoNotOfferRegenerateInTheirMenu() {
        mount()
        // Older replies keep every action behind long-press.
        rule.onNodeWithTag("chat.body.12").performTouchInput { longClick() }
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithTag("chat.actions.copy").assertExists()
        rule.onNodeWithTag("chat.actions.regenerate").assertDoesNotExist()
    }

    @Test fun anOlderReplyCanBeReadAloudFromLongPress() {
        val read = mutableListOf<String>()
        rule.mainClock.autoAdvance = false
        rule.setContent { CompanionTheme { Box(Modifier.size(360.dp, 720.dp)) {
            ChatScreen(messages = transcript, draft = "", streaming = false, error = null, approval = null,
                onDraftChange = {}, onSend = {}, onInterrupt = {}, onApproval = {}, threadId = "s1",
                onReadAloud = { read += it.id }, assistantName = "Research")
        } } }
        rule.mainClock.advanceTimeBy(600)
        rule.mainClock.autoAdvance = true
        rule.onNodeWithTag("chat.read.12").assertDoesNotExist()
        rule.onNodeWithTag("chat.body.12").performTouchInput { longClick() }
        rule.onNodeWithTag("chat.actions.read").assertTextEquals("Read aloud").performClick()
        assertEquals(listOf("12"), read)
        rule.onNodeWithTag("chat.actions").assertDoesNotExist()
    }

    @Test fun stopStaysReachableWhenANewerReplyCompletesDuringPlayback() {
        var messages by mutableStateOf(transcript.take(2))
        val read = mutableListOf<String>()
        rule.mainClock.autoAdvance = false
        rule.setContent { CompanionTheme { Box(Modifier.size(360.dp, 720.dp)) {
            ChatScreen(messages = messages, draft = "", streaming = false, error = null, approval = null,
                onDraftChange = {}, onSend = {}, onInterrupt = {}, onApproval = {}, threadId = "s1",
                onReadAloud = { read += it.id }, readAloudMessageId = "12", assistantName = "Research")
        } } }
        rule.mainClock.advanceTimeBy(600)
        // Nothing streams here, so the clock may run freely while the newer turn lands.
        rule.mainClock.autoAdvance = true
        rule.runOnIdle { messages = transcript }
        rule.waitForIdle()
        // The newer reply gets its row, and the one still playing keeps its Stop.
        rule.onNodeWithTag("chat.read.22").assertIsDisplayed()
        rule.onNodeWithTag("chat.read.12").assertIsDisplayed()
            .assert(androidx.compose.ui.test.hasContentDescription("Stop reading aloud")).performClick()
        assertEquals(listOf("12"), read)
        rule.onNodeWithTag("chat.body.12").performTouchInput { longClick() }
        rule.onNodeWithTag("chat.actions.read").assertTextEquals("Stop reading aloud")
    }

    @Test fun selectTextShowsTheWholeMessageInASelectableSheet() {
        mount()
        rule.onNodeWithTag("chat.more.22").performClick()
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithTag("chat.actions.select").performClick()
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithTag("chat.select").assertIsDisplayed()
        rule.onNodeWithTag("chat.select.text", useUnmergedTree = true).assertTextEquals(answer.text)
        snapWindows("actions-select-light")
    }

    @Test @Config(qualifiers = "w360dp-h720dp-night-xhdpi")
    fun actionsSheetDark() {
        mount()
        rule.onNodeWithTag("chat.more.22").performClick()
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithTag("chat.actions").assertIsDisplayed()
        snapWindows("actions-answer-dark")
    }

    @Test fun markdownLinksAreUnderlinedInTheAccentColourAndStayClickable() {
        mount()
        val node = rule.onNodeWithText("the notes", substring = true, useUnmergedTree = true).fetchSemanticsNode()
        val text = node.config.getOrNull(SemanticsProperties.Text)!!.first()
        val links = text.getLinkAnnotations(0, text.length)
        assertEquals(1, links.size)
        val link = links.single().item as LinkAnnotation.Url
        assertEquals("https://example.com/notes", link.url)
        assertEquals(TextDecoration.Underline, link.styles?.style?.textDecoration)
        assertTrue(link.styles?.style?.color?.let { it.alpha > 0f } == true)
        snapWindows("transcript-actions-light")
    }

    /** Draws every window (the sheet is its own window) for visual review under build/reports. */
    private fun snapWindows(name: String) {
        rule.mainClock.advanceTimeByFrame()
        runCatching {
            rule.activityRule.scenario.onActivity { activity ->
                val decor = activity.window.decorView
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
                val dir = File("build/reports/chat-render").apply { mkdirs() }
                File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
        }.onFailure { println("capture skipped for $name: ${it.message}") }
    }
}
