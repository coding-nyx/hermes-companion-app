package app.hermes.companion.chat

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.CompanionTheme
import app.hermes.companion.model.ChatMessage
import app.hermes.companion.model.MessageRole
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], qualifiers = "w360dp-h720dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatViewportRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @After fun resetFontScale() { RuntimeEnvironment.setFontScale(1f) }

    private val messages = List(30) { index ->
        ChatMessage(id = "answer-$index", role = MessageRole.ASSISTANT, text = "Answer $index: keep the transcript readable.")
    }

    private fun mount(transcript: List<ChatMessage> = messages): MutableState<Dp> {
        val height = mutableStateOf(640.dp)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompanionTheme {
                Box(Modifier.size(360.dp, height.value)) {
                    ChatScreen(
                        messages = transcript,
                        draft = "",
                        streaming = false,
                        error = null,
                        approval = null,
                        onDraftChange = {},
                        onSend = {},
                        onInterrupt = {},
                        onApproval = {},
                        threadId = "viewport-test",
                    )
                }
            }
        }
        rule.mainClock.advanceTimeBy(600)
        return height
    }

    private fun verifyTailFollowingAfterResize() {
        val height = mount()
        assertResizeKeepsTail(height)
    }

    private fun assertResizeKeepsTail(height: MutableState<Dp>) {
        rule.onNodeWithText(messages.last().text).assertIsDisplayed()
        rule.onNodeWithTag("chat.end").assertDoesNotExist()
        rule.runOnIdle { height.value = 420.dp }
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithText(messages.last().text).assertIsDisplayed()
        rule.onNodeWithTag("chat.end").assertDoesNotExist()
        val row = rule.onAllNodesWithTag("chat.assistant").fetchSemanticsNodes().last().boundsInRoot
        val list = rule.onNodeWithTag("chat.list").fetchSemanticsNode().boundsInRoot
        assertTrue("The complete final row remains inside the smaller viewport", row.bottom <= list.bottom)
    }

    /**
     * A new message and a viewport change in the same frame both scroll to the end; the loser is
     * cancelled. Following must survive that, so a later resize still lands on the tail.
     */
    @Test fun followingSurvivesACompetingScrollToEnd() {
        val height = mutableStateOf(640.dp)
        var transcript by mutableStateOf(messages)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompanionTheme {
                Box(Modifier.size(360.dp, height.value)) {
                    ChatScreen(messages = transcript, draft = "", streaming = false, error = null, approval = null,
                        onDraftChange = {}, onSend = {}, onInterrupt = {}, onApproval = {}, threadId = "viewport-test")
                }
            }
        }
        rule.mainClock.advanceTimeBy(600)
        val next = ChatMessage(id = "answer-30", role = MessageRole.ASSISTANT, text = "Answer 30: the newest reply.")
        // Open the keyboard: the viewport shrinks and the follow scroll starts on the next frame.
        rule.runOnIdle { height.value = 520.dp }
        rule.mainClock.advanceTimeByFrame()
        // A competing scroll to the end (an accessibility scroll to the newest row) cancels it mid-flight.
        rule.onNodeWithTag("chat.list").performScrollToIndex(messages.lastIndex)
        rule.runOnIdle { transcript = transcript + next }
        rule.mainClock.advanceTimeBy(600)
        // The keyboard closes and reopens: following must still be alive.
        rule.runOnIdle { height.value = 640.dp }
        rule.mainClock.advanceTimeBy(600)
        rule.runOnIdle { height.value = 420.dp }
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithText(next.text).assertIsDisplayed()
        rule.onNodeWithTag("chat.end").assertDoesNotExist()
        val row = rule.onAllNodesWithTag("chat.assistant").fetchSemanticsNodes().last().boundsInRoot
        val list = rule.onNodeWithTag("chat.list").fetchSemanticsNode().boundsInRoot
        assertTrue("The newest row stays inside the viewport after the second resize", row.bottom <= list.bottom)
    }

    @Test fun shrinkingTheViewportKeepsFollowingTheTail() = verifyTailFollowingAfterResize()

    @Test fun oversizedLastMessageKeepsItsTailAboveTheJumpControlReserveAfterResize() {
        val longAnswer = messages.last().copy(text = List(30) { index ->
            "Paragraph $index of a long answer. Its ending must remain above the transcript controls."
        }.joinToString("\n\n"))
        val height = mount(messages.dropLast(1) + longAnswer)
        rule.onNodeWithTag("chat.end").assertDoesNotExist()
        rule.runOnIdle { height.value = 420.dp }
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithTag("chat.end").assertDoesNotExist()
        val row = rule.onAllNodesWithTag("chat.assistant").fetchSemanticsNodes().last().boundsInRoot
        val list = rule.onNodeWithTag("chat.list").fetchSemanticsNode().boundsInRoot
        val reserve = with(rule.density) { (48.dp + app.hermes.companion.design.CompanionSpace.Md * 2).toPx() }
        assertTrue("The oversized final row clears the full jump-control reserve", row.bottom <= list.bottom - reserve + 1f)
    }

    @Test fun returningToTheTailAfterADragResumesFollowingAcrossResize() {
        val height = mount()
        rule.onNodeWithTag("chat.list").performTouchInput { swipeDown(durationMillis = 300) }
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithTag("chat.end").assertIsDisplayed()
        // A fling or accessibility scroll may arrive at the end after the drag-stop interaction.
        rule.onNodeWithTag("chat.list").performScrollToIndex(messages.lastIndex)
        rule.mainClock.advanceTimeBy(100)
        assertResizeKeepsTail(height)
    }

    @Test @Config(qualifiers = "w360dp-h720dp-night-xhdpi")
    fun shrinkingTheViewportKeepsFollowingTheTailWithLargeTextInDarkTheme() {
        RuntimeEnvironment.setFontScale(1.5f)
        verifyTailFollowingAfterResize()
    }

    private fun verifyLatestPillClearance() {
        mount()
        // Leave the tail by one pixel so Latest is visible while the final row is still in view.
        // With only the old 8dp content padding, that row intersects the 48dp overlay.
        rule.onNodeWithTag("chat.list").performSemanticsAction(SemanticsActions.ScrollBy) { scroll ->
            scroll(0f, -1f)
        }
        rule.mainClock.advanceTimeBy(100)
        rule.onNodeWithTag("chat.end").assertIsDisplayed()
        rule.onNodeWithText(messages.last().text).assertIsDisplayed()
        val row = rule.onAllNodesWithTag("chat.assistant").fetchSemanticsNodes().last().boundsInRoot
        val pill = rule.onNodeWithTag("chat.end").fetchSemanticsNode().boundsInRoot
        assertTrue("The entire last message clears Latest", row.bottom <= pill.top)
        rule.onNodeWithTag("chat.end").performClick()
        rule.mainClock.advanceTimeBy(100)
        rule.onNodeWithTag("chat.end").assertDoesNotExist()
    }

    @Test fun latestPillDoesNotCoverTheLastMessage() = verifyLatestPillClearance()

    @Test @Config(qualifiers = "w360dp-h720dp-night-xhdpi")
    fun latestPillDoesNotCoverTheLastMessageWithLargeTextInDarkTheme() {
        RuntimeEnvironment.setFontScale(2f)
        verifyLatestPillClearance()
    }
}
