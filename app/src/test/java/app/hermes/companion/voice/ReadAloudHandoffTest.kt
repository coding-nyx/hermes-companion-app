package app.hermes.companion.voice

import app.companion.backend.AgentCapabilities
import app.companion.backend.AgentConnection
import app.companion.backend.AgentRuntime
import app.companion.backend.AgentThread
import app.companion.backend.BackendWorkspaceState
import app.hermes.companion.CompanionState
import app.hermes.companion.MainTab
import app.hermes.companion.launchStudioAudio
import app.hermes.companion.model.ChatMessage
import app.hermes.companion.model.MessageRole
import app.hermes.companion.model.ProfileRef
import app.hermes.companion.studioVoiceTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReadAloudHandoffTest {
    private val answer = ChatMessage("answer", MessageRole.ASSISTANT, "Studio answer")
    private fun workspace() = BackendWorkspaceState(
        visible = true,
        connection = AgentConnection.create(AgentRuntime.HERMES, "http://127.0.0.1:8787", "Fixture Hermes"),
        capabilities = AgentCapabilities(voice = true),
        thread = AgentThread("session-knight", "knight", "Knight"),
        messages = listOf(answer),
    )

    @Test fun studioHandoffPlaysWorkspaceOnlyMessageDespiteUnrelatedClassicState() = runTest {
        val workspace = workspace()
        val target = studioVoiceTarget(workspace)
        val classicSnapshot = CompanionState(tab = MainTab.THREADS, messages = listOf(answer))
        val classicCurrent = classicSnapshot.copy(tab = MainTab.BOTS, messages = emptyList())
        assertFalse(classicReadAloudStillCurrent(answer, classicSnapshot, classicCurrent, 1L, 2L, false))
        assertTrue(studioReadAloudStillCurrent(answer, target, workspace, false))

        val released = CompletableDeferred<Unit>()
        var plays = 0
        val handoff = launch {
            playAfterVoiceRelease({ released.await() },
                { studioReadAloudStillCurrent(answer, target, workspace, false) }, { plays++ })
        }
        runCurrent()
        assertEquals(0, plays)
        released.complete(Unit)
        handoff.join()
        assertEquals(1, plays)
    }

    @Test fun studioRejectsRetiredSampleOrMissingWorkspaceMessages() {
        val workspace = workspace()
        val target = studioVoiceTarget(workspace)
        listOf(
            workspace.copy(thread = workspace.thread!!.copy(id = "another-session")),
            workspace.copy(thread = workspace.thread!!.copy(botId = "another-agent")),
            workspace.copy(connection = workspace.connection!!.copy(id = "another-host")),
            workspace.copy(sample = true),
            workspace.copy(messages = emptyList()),
            workspace.copy(messages = listOf(answer.copy(text = "Changed answer"))),
        ).forEach { changed ->
            assertFalse(studioReadAloudStillCurrent(answer, target, changed, false))
        }
        assertFalse(studioReadAloudStillCurrent(answer, target, workspace, true))
    }

    @Test fun classicRequiresItsMessageEpochAndNavigationToRemainCurrent() {
        val snapshot = CompanionState(tab = MainTab.THREADS, messages = listOf(answer))
        assertTrue(classicReadAloudStillCurrent(answer, snapshot, snapshot, 1L, 1L, false))
        listOf(
            snapshot.copy(messages = emptyList()),
            snapshot.copy(messages = listOf(answer.copy(text = "Changed answer"))),
            snapshot.copy(tab = MainTab.BOTS),
            snapshot.copy(chatMinimized = !snapshot.chatMinimized),
        ).forEach { changed ->
            assertFalse(classicReadAloudStillCurrent(answer, snapshot, changed, 1L, 1L, false))
        }
        assertFalse(classicReadAloudStillCurrent(answer, snapshot, snapshot, 1L, 2L, false))
        assertFalse(classicReadAloudStillCurrent(answer, snapshot, snapshot, 1L, 1L, true))
    }

    @Test fun anActiveCallStopsBeforeItsVisibleExplanationIsPublished() {
        val events = mutableListOf<String>()
        endVoiceForReadAloud(true, { events += "stopped" }, { events += it })

        assertEquals(listOf("stopped", "Voice ended so this message can be read aloud."), events)
    }

    @Test fun readingWithoutACallDoesNotClaimVoiceEnded() {
        val events = mutableListOf<String>()
        endVoiceForReadAloud(false, { events += "stopped" }, { events += it })

        assertEquals(listOf("stopped"), events)
    }

    @Test fun conversationChangeWhileWaitingAbandonsPlayback() = runTest {
        val released = CompletableDeferred<Unit>()
        var epoch = 1L; val selectedEpoch = epoch; var plays = 0
        val handoff = launch {
            playAfterVoiceRelease({ released.await() }, { epoch == selectedEpoch }, { plays++ })
        }
        runCurrent()
        assertTrue(handoff.isActive)
        epoch++
        released.complete(Unit)
        handoff.join()
        assertEquals(0, plays)
    }

    @Test fun messageRemovalWhileWaitingAbandonsPlayback() = runTest {
        val released = CompletableDeferred<Unit>()
        val messages = mutableListOf("answer"); var plays = 0
        val handoff = launch {
            playAfterVoiceRelease({ released.await() }, { "answer" in messages }, { plays++ })
        }
        runCurrent()
        assertTrue(handoff.isActive)
        messages.clear()
        released.complete(Unit)
        handoff.join()
        assertEquals(0, plays)
    }

    @Test fun timeoutShowsVisibleFailureWithRetryWithoutCancellingTheCallRelease() = runTest {
        val released = CompletableDeferred<Unit>(); var plays = 0
        var attempts = 0
        val state = MutableStateFlow(CompanionState())
        val handoff = ReadAloudHandoff(this, state) { released.await() }
        fun read() {
            attempts++
            handoff.start(answer.id, true, {}, { true }, { plays++ }, ::read)
        }
        read()
        runCurrent()
        assertEquals(answer.id, state.value.readAloudPendingMessageId)
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(2_000L, testScheduler.currentTime)
        assertEquals(0, plays)
        assertTrue(released.isActive)
        assertEquals("Couldn't start Read aloud", state.value.voiceNotice)
        assertTrue(state.value.voiceNoticeRetryAvailable)
        assertNull(state.value.readAloudPendingMessageId)

        released.complete(Unit)
        handoff.retry()
        runCurrent()
        assertEquals(2, attempts)
        assertEquals(1, plays)
        assertFalse(state.value.voiceNoticeRetryAvailable)
        assertNull(state.value.readAloudPendingMessageId)
        assertEquals("Voice ended so this message can be read aloud.", state.value.voiceNotice)
    }

    @Test fun repeatTapWhileWaitingExposesPendingAndDoesNotStartAnotherPlayback() = runTest {
        val released = CompletableDeferred<Unit>(); var plays = 0; var stops = 0
        val state = MutableStateFlow(CompanionState())
        val handoff = ReadAloudHandoff(this, state) { released.await() }
        handoff.start(answer.id, true, { stops++ }, { true }, { plays++ }, {})
        runCurrent()
        handoff.dismissNotice()
        handoff.start(answer.id, false, { stops++ }, { true }, { plays++ }, {})
        assertEquals("Starting Read aloud…", state.value.voiceNotice)
        assertEquals(answer.id, state.value.readAloudPendingMessageId)
        assertFalse(state.value.voiceNoticeRetryAvailable)
        assertEquals(1, stops)
        assertEquals(0, plays)

        released.complete(Unit)
        runCurrent()
        assertEquals(1, plays)
        assertNull(state.value.readAloudPendingMessageId)
    }

    @Test fun retiredSelectionClearsPendingWithoutPlaybackOrRetry() = runTest {
        val released = CompletableDeferred<Unit>(); var current = true; var plays = 0
        val state = MutableStateFlow(CompanionState())
        val handoff = ReadAloudHandoff(this, state) { released.await() }
        handoff.start(answer.id, true, {}, { current }, { plays++ }, {})
        runCurrent()
        current = false
        released.complete(Unit)
        runCurrent()
        assertEquals(0, plays)
        assertNull(state.value.readAloudPendingMessageId)
        assertNull(state.value.voiceNotice)
        assertFalse(state.value.voiceNoticeRetryAvailable)
    }

    @Test fun retryDoesNotReplayAMessageWhoseSelectionOrContentWasRetired() = runTest {
        var current = true; var retries = 0
        val state = MutableStateFlow(CompanionState())
        val handoff = ReadAloudHandoff(this, state) { CompletableDeferred<Unit>().await() }
        handoff.start(answer.id, true, {}, { current }, {}, { retries++ })
        advanceTimeBy(2_000)
        runCurrent()
        assertTrue(state.value.voiceNoticeRetryAvailable)
        current = false
        handoff.retry()
        assertEquals(0, retries)
        assertNull(state.value.voiceNotice)
        assertFalse(state.value.voiceNoticeRetryAvailable)
    }

    @Test fun retryForTheSameSelectionCanHandOffANewActiveCall() = runTest {
        var voiceActive = false; var retries = 0
        val state = MutableStateFlow(CompanionState())
        val handoff = ReadAloudHandoff(this, state) { CompletableDeferred<Unit>().await() }
        handoff.start(answer.id, true, {}, { !voiceActive }, {}, { retries++ }, canRetry = { true })
        advanceTimeBy(2_000)
        runCurrent()
        voiceActive = true
        handoff.retry()
        assertEquals(1, retries)
        assertFalse(state.value.voiceNoticeRetryAvailable)
    }

    @Test fun cancellingTheHandoffClearsPendingWithoutCancellingRelease() = runTest {
        val released = CompletableDeferred<Unit>(); var plays = 0
        val state = MutableStateFlow(CompanionState())
        val handoff = ReadAloudHandoff(this, state) { released.await() }
        handoff.start(answer.id, true, {}, { true }, { plays++ }, {})
        runCurrent()
        handoff.cancel()
        runCurrent()
        assertNull(state.value.readAloudPendingMessageId)
        assertNull(state.value.voiceNotice)
        assertFalse(state.value.voiceNoticeRetryAvailable)
        assertTrue(released.isActive)
        released.complete(Unit)
        runCurrent()
        assertEquals(0, plays)
    }

    @Test fun studioPreparationStoppingClassicVoiceStillWaitsForReleaseAndExplainsTheHandoff() = runTest {
        val workspace = workspace()
        var voiceActive = true
        val state = MutableStateFlow(CompanionState(origin = workspace.connection!!.endpoint,
            activeProfileId = "default", profiles = listOf(ProfileRef("knight", "Knight", "K"))))
        val released = CompletableDeferred<Unit>(); var plays = 0; var releaseWaits = 0
        val handoff = ReadAloudHandoff(this, state) { releaseWaits++; released.await() }
        // This snapshot precedes prepareStudioAudio, as in readStudioMessageAloud.
        val voiceWasActive = voiceActive
        launchStudioAudio(this, { workspace }, { state.value },
            connect = { error("Already connected") },
            selectProfile = { profile ->
                voiceActive = false
                state.value = state.value.copy(activeProfileId = profile)
            },
            openSession = { session ->
                voiceActive = false
                state.value = state.value.copy(openSessionId = session.id, openSessionRef = session)
            },
            closeConversation = { error("Not in a room") }, newThread = { error("Existing Studio thread") },
            reportError = { fail(it) },
            start = { target ->
                assertFalse(voiceActive)
                handoff.start(answer.id, voiceWasActive, {},
                    { studioReadAloudStillCurrent(answer, target, workspace, voiceActive) }, { plays++ }, {})
            })
        runCurrent()
        assertEquals(1, releaseWaits)
        assertEquals(0, plays)
        assertEquals("Starting Read aloud…", state.value.voiceNotice)
        released.complete(Unit)
        runCurrent()
        assertEquals(1, plays)
        assertEquals("Voice ended so this message can be read aloud.", state.value.voiceNotice)
    }

    @Test fun inactiveVoiceStillAwaitsAnOutstandingRelease() = runTest {
        val released = CompletableDeferred<Unit>(); var plays = 0
        val state = MutableStateFlow(CompanionState())
        val handoff = ReadAloudHandoff(this, state) { released.await() }
        handoff.start(answer.id, false, {}, { true }, { plays++ }, {})
        runCurrent()
        assertEquals(0, plays)
        assertEquals(answer.id, state.value.readAloudPendingMessageId)
        released.complete(Unit)
        runCurrent()
        assertEquals(1, plays)
        assertNull(state.value.voiceNotice)
    }
}
