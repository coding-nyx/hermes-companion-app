package app.hermes.companion

import app.hermes.companion.model.ChatMessage
import app.hermes.companion.model.MessageRole
import app.hermes.companion.model.OutboxItem
import app.hermes.companion.model.SessionRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ChatFailureStateTest {
    @Test
    fun failedCreatePreservesDraftOpenPlaceholderAndRoster() {
        val session = SessionRef(id = "draft:coder", profileId = "coder", title = "", updatedAtEpochMs = 0L)
        val roster = listOf(SessionRef(id = "existing", profileId = "coder", title = "Existing", updatedAtEpochMs = 1L))
        val before = CompanionState(sessions = roster, openSessionId = session.id, openSessionRef = session, draft = "hello")

        val after = applyCreateFailure(before, "Can’t reach this host")

        assertEquals(roster, after.sessions)
        assertEquals(session, after.openSessionRef)
        assertEquals("hello", after.draft)
    }

    @Test
    fun terminalFailureReturnsMessageToComposerAndRemovesQueuedBubble() {
        val item = OutboxItem("u-1", "host", "coder", "s-1", "hello", 1L)
        val before = CompanionState(
            openSessionId = "s-1",
            messages = listOf(ChatMessage("u-1", MessageRole.USER, "hello", queued = true)),
        )

        val after = restoreFailedSend(before, item, "not sent")

        assertEquals("hello", after.draft)
        assertFalse(after.messages.any { it.id == "u-1" })
        assertEquals("not sent", after.error)
    }
}
