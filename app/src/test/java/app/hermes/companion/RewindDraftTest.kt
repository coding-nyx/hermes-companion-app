package app.hermes.companion

import android.app.Application
import app.hermes.companion.data.local.*
import app.hermes.companion.data.remote.*
import app.hermes.companion.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Editing an earlier turn borrows the composer; it must hand the operator's own draft back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
class RewindDraftTest {
    private class Fixture(recovery: Boolean = false) : AutoCloseable {
        val session = SessionRef("fixture-session", "fixture-profile", "Synthetic", 0)
        val first = ChatMessage("11", MessageRole.USER, "first question")
        val second = ChatMessage("21", MessageRole.USER, "second question")
        val state = MutableStateFlow(CompanionState(origin = "https://fixture.invalid", activeProfileId = session.profileId,
            openSessionId = session.id, openSessionRef = session, draft = "my unsent thought",
            messages = listOf(first, ChatMessage("12", MessageRole.ASSISTANT, "answer"), second)))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val db = CompanionDatabase.inMemory(RuntimeEnvironment.getApplication())
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("rewind-drafts-" + java.util.UUID.randomUUID(), android.content.Context.MODE_PRIVATE)
        val store = if (recovery) ComposerDraftStore(prefs) else null
        val manager = ChatSessionManager(HostClientPool(), TranscriptCache(db), OutboxStore(db), state, scope, store)
        override fun close() { runBlocking { scope.coroutineContext[Job]!!.cancelAndJoin() }; db.close() }
    }

    @Test fun cancellingAnEditRestoresTheDraftItReplaced() {
        Fixture().use { f ->
            f.manager.beginRewind(f.second)
            assertEquals("21", f.state.value.rewindTargetId)
            assertEquals("second question", f.state.value.draft)
            f.manager.cancelRewind()
            assertNull(f.state.value.rewindTargetId)
            assertEquals("my unsent thought", f.state.value.draft)
        }
    }

    @Test fun switchingTheEditTargetStillRestoresTheOriginalDraft() {
        Fixture().use { f ->
            f.manager.beginRewind(f.second)
            f.state.value = f.state.value.copy(draft = "second question, edited")
            f.manager.beginRewind(f.first)
            assertEquals("first question", f.state.value.draft)
            f.manager.cancelRewind()
            assertEquals("my unsent thought", f.state.value.draft)
        }
    }

    @Test fun anEmptyDraftIsRestoredAsEmpty() {
        Fixture().use { f ->
            f.state.value = f.state.value.copy(draft = "")
            f.manager.beginRewind(f.second)
            f.manager.cancelRewind()
            assertEquals("", f.state.value.draft)
        }
    }

    @Test fun theSavedThreadDraftIsNeverReplacedByTheEditText() {
        Fixture(recovery = true).use { f ->
            f.manager.checkpointDraft()
            f.manager.beginRewind(f.second)
            f.manager.checkpointDraft()
            val owner = DraftOwner("https://fixture.invalid", f.session.profileId, f.session.id)
            assertEquals("my unsent thought", f.store!!.load(owner).text)
        }
    }

    @Test fun regenerateRefusesWithoutAFinishedAnswerAndKeepsTheDraft() {
        Fixture().use { f ->
            // The transcript ends with an operator turn, so there is no answer to regenerate.
            f.manager.regenerate()
            assertEquals("my unsent thought", f.state.value.draft)
            assertFalse(f.state.value.streaming)
            assertEquals(3, f.state.value.messages.size)
        }
    }
}
