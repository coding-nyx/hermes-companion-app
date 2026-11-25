package app.companion.backend

import app.hermes.companion.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

/** Studio conversation parity: turns outlive navigation, Stop still stops, and thread actions are gated. */
@OptIn(ExperimentalCoroutinesApi::class)
class BackendConversationTest {
    private class TurnBackend : FakeBackend() {
        val gate = CompletableDeferred<Unit>()
        var cancelled = false
        var interrupts = 0
        /** What the host reports once the turn has finished there. */
        var hostHistory = emptyList<ChatMessage>()
        override suspend fun history(thread: AgentThread) = hostHistory
        override fun send(thread: AgentThread, text: String, operation: String) = flow<AgentEvent> {
            try {
                emit(AgentEvent.Message(ChatMessage(operation, MessageRole.USER, text, delivery = MessageDelivery.SENT)))
                emit(AgentEvent.Message(ChatMessage("answer-$operation", MessageRole.ASSISTANT, "Working", streaming = true)))
                gate.await()
                emit(AgentEvent.Message(ChatMessage("answer-$operation", MessageRole.ASSISTANT, "Finished answer")))
                hostHistory = listOf(ChatMessage("1", MessageRole.USER, text), ChatMessage("2", MessageRole.ASSISTANT, "Finished answer"))
                emit(AgentEvent.Complete)
            } catch (e: CancellationException) { cancelled = true; throw e }
        }
        override suspend fun interrupt(thread: AgentThread) { interrupts++ }
    }

    private fun TestScope.coordinator(store: BackendStore, backend: AgentBackend) =
        BackendCoordinator(backgroundScope, store, BackendFactory { _, _, _ -> backend })

    @Test fun leavingAChatKeepsTheTurnRunningAndReturningShowsTheFinishedAnswer() = runTest {
        val store = MemoryStore(); val fake = TurnBackend(); val c = coordinator(store, fake)
        c.openConnection(fake.connection); runCurrent(); c.open(fake.bots().single()); runCurrent()
        val thread = requireNotNull(c.state.value.thread)
        c.draft("Write the summary"); c.send(); runCurrent()
        assertTrue(c.state.value.busy)
        c.back(); runCurrent()
        assertNull(c.state.value.thread); assertFalse(c.state.value.busy)
        fake.gate.complete(Unit); runCurrent()
        assertFalse("Leaving the chat must not cancel the turn", fake.cancelled)
        val saved = store.history(fake.connection.owner, thread.id)
        assertEquals("Finished answer", saved.last().text)
        assertTrue(saved.none { it.streaming })
        c.openThread(thread)
        // The stored history already has the answer before the host history refresh lands.
        assertEquals(listOf("Write the summary", "Finished answer"), c.state.value.messages.map { it.text })
        runCurrent()
        assertEquals(listOf("Write the summary", "Finished answer"), c.state.value.messages.map { it.text })
        assertFalse(c.state.value.busy)
        c.close()
    }

    @Test fun returningWhileTheTurnRunsShowsItBusyAndStreamsTheRest() = runTest {
        val store = MemoryStore(); val fake = TurnBackend(); val c = coordinator(store, fake)
        c.openConnection(fake.connection); runCurrent(); c.open(fake.bots().single()); runCurrent()
        val thread = requireNotNull(c.state.value.thread)
        c.draft("Long task"); c.send(); runCurrent()
        c.back(); runCurrent()
        c.openThread(thread); runCurrent()
        assertTrue(c.state.value.busy)
        assertEquals("Working", c.state.value.messages.last().text)
        fake.gate.complete(Unit); runCurrent()
        assertEquals("Finished answer", c.state.value.messages.last().text)
        assertFalse(c.state.value.busy)
        c.close()
    }

    @Test fun anotherChatNeverReceivesTheBackgroundTurn() = runTest {
        val store = MemoryStore(); val fake = TurnBackend(); val c = coordinator(store, fake)
        c.openConnection(fake.connection); runCurrent(); c.open(fake.bots().single()); runCurrent()
        c.draft("First chat"); c.send(); runCurrent()
        c.back(); runCurrent()
        val other = AgentThread("other-session", fake.connection.id, "Other")
        c.openThread(other); runCurrent()
        assertFalse(c.state.value.busy)
        fake.gate.complete(Unit); runCurrent()
        assertTrue(c.state.value.messages.none { it.text == "Finished answer" })
        assertEquals("Finished answer", store.history(fake.connection.owner, "native-session").last().text)
        c.close()
    }

    @Test fun explicitStopStillCancelsTheTurn() = runTest {
        val store = MemoryStore(); val fake = TurnBackend(); val c = coordinator(store, fake)
        c.openConnection(fake.connection); runCurrent(); c.open(fake.bots().single()); runCurrent()
        c.draft("Stop me"); c.send(); runCurrent()
        c.interrupt(); runCurrent()
        assertEquals(1, fake.interrupts)
        assertTrue(fake.cancelled)
        assertFalse(c.state.value.busy)
        assertTrue(c.state.value.messages.none { it.streaming })
        assertTrue(store.history(fake.connection.owner, "native-session").none { it.streaming })
        c.close()
    }

    @Test fun switchingConnectionsStillRetiresTheTurn() = runTest {
        val store = MemoryStore(); val fake = TurnBackend(); val c = coordinator(store, fake)
        c.openConnection(fake.connection); runCurrent(); c.open(fake.bots().single()); runCurrent()
        c.draft("Old host"); c.send(); runCurrent()
        c.disconnect(); runCurrent()
        assertTrue(fake.cancelled)
        c.close()
    }

    private class ThreadBackend(val supported: Boolean = true) : FakeBackend() {
        val calls = mutableListOf<String>()
        override suspend fun connect() = AgentHandshake(connection.name, AgentCapabilities(threadActions = supported))
        override suspend fun newThread(bot: AgentBot): AgentThread { calls += "new:${bot.id}"; return AgentThread("fresh", bot.id, "New chat") }
        override suspend fun rename(thread: AgentThread, title: String): AgentThread { calls += "rename:${thread.id}:$title"; return thread.copy(title = title) }
        override suspend fun delete(thread: AgentThread) { calls += "delete:${thread.id}" }
        override suspend fun pin(thread: AgentThread, pinned: Boolean): AgentThread { calls += "pin:${thread.id}:$pinned"; return thread.copy(pinned = pinned) }
    }

    @Test fun newChatOpensAFreshThreadForTheBot() = runTest {
        val fake = ThreadBackend(); val c = coordinator(MemoryStore(), fake)
        c.openConnection(fake.connection); runCurrent()
        val bot = fake.bots().single()
        c.newThread(bot); runCurrent()
        assertEquals(listOf("new:${bot.id}"), fake.calls)
        assertEquals("fresh", c.state.value.thread?.id)
        assertTrue(c.state.value.messages.isEmpty())
        assertFalse(c.state.value.loadingHistory)
        assertEquals("fresh", c.state.value.threads.first().id)
        c.close()
    }

    @Test fun renameAndPinUpdateTheRosterAndDeleteRemovesTheChat() = runTest {
        val store = MemoryStore(); val fake = ThreadBackend(); val c = coordinator(store, fake)
        c.openConnection(fake.connection); runCurrent()
        c.section("Chats"); runCurrent()
        val thread = c.state.value.threads.single()
        c.renameThread(thread, "  Release notes  "); runCurrent()
        assertEquals("Release notes", c.state.value.threads.single().title)
        c.pinThread(c.state.value.threads.single(), true); runCurrent()
        assertTrue(c.state.value.threads.single().pinned)
        store.history(fake.connection.owner, thread.id, listOf(ChatMessage("1", MessageRole.USER, "cached")))
        c.deleteThread(c.state.value.threads.single()); runCurrent()
        assertTrue(c.state.value.threads.isEmpty())
        assertTrue(store.history(fake.connection.owner, thread.id).isEmpty())
        assertEquals(listOf("rename:${thread.id}:Release notes", "pin:${thread.id}:true", "delete:${thread.id}"), fake.calls)
        c.close()
    }

    @Test fun deletingTheOpenChatReturnsToTheRoster() = runTest {
        val fake = ThreadBackend(); val c = coordinator(MemoryStore(), fake)
        c.openConnection(fake.connection); runCurrent(); c.open(fake.bots().single()); runCurrent()
        val thread = requireNotNull(c.state.value.thread)
        c.deleteThread(thread); runCurrent()
        assertNull(c.state.value.thread)
        c.close()
    }

    @Test fun threadActionsAreRefusedWhenTheHostDoesNotSupportThem() = runTest {
        val fake = ThreadBackend(supported = false); val c = coordinator(MemoryStore(), fake)
        c.openConnection(fake.connection); runCurrent()
        val bot = fake.bots().single()
        c.newThread(bot); c.renameThread(AgentThread("t", bot.id, "T"), "X"); c.deleteThread(AgentThread("t", bot.id, "T")); runCurrent()
        assertTrue(fake.calls.isEmpty())
        assertNotNull(c.state.value.error)
        c.close()
    }

    @Test fun backendsWithoutThreadActionsReportThemUnsupported() = runTest {
        val sample = SampleBackend()
        assertFalse(sample.connect().capabilities.threadActions)
        val bot = sample.bots().first()
        assertTrue(runCatching { sample.newThread(bot) }.exceptionOrNull() is UnsupportedOperationException)
        assertTrue(runCatching { sample.rename(AgentThread("t", bot.id, "T"), "X") }.exceptionOrNull() is UnsupportedOperationException)
        assertTrue(runCatching { sample.delete(AgentThread("t", bot.id, "T")) }.exceptionOrNull() is UnsupportedOperationException)
        sample.close()
    }
}
