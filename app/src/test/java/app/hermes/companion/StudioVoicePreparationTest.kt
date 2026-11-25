package app.hermes.companion

import app.companion.backend.*
import app.hermes.companion.domain.DraftThread
import app.hermes.companion.model.ProfileRef
import app.hermes.companion.model.SessionRef
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class StudioVoicePreparationTest {
    private val connection = AgentConnection.create(AgentRuntime.HERMES, "http://127.0.0.1:8787", "Fixture Hermes")
    private val thread = AgentThread("session-knight", "knight", "Knight")
    private fun workspace() = BackendWorkspaceState(visible = true, connection = connection,
        capabilities = AgentCapabilities(voice = true), thread = thread)
    private fun connected(profile: String = "default") = CompanionState(origin = connection.endpoint,
        activeProfileId = profile, profiles = listOf(ProfileRef("default", "Default", "D"), ProfileRef("knight", "Knight", "K")))

    @Test fun onlyLiveCapableIndividualHermesChatsCanPrepareVoice() {
        val base = workspace()
        listOf(
            base.copy(sample = true),
            base.copy(connection = connection.copy(runtime = AgentRuntime.OPENCLAW)),
            base.copy(connection = connection.copy(runtime = AgentRuntime.CODYNC)),
            base.copy(capabilities = AgentCapabilities(voice = false)),
            base.copy(thread = thread.copy(group = true)),
            base.copy(connection = null),
        ).forEach { rejected ->
            assertThrows(IllegalArgumentException::class.java) { studioVoiceTarget(rejected) }
        }
        val target = studioVoiceTarget(base)
        assertEquals(connection.owner, target.owner)
        assertEquals(connection.endpoint, target.origin)
        assertEquals("knight", target.profile)
        assertEquals(SessionRef(thread.id, "knight", "Knight", 0), target.session)
        assertFalse(target.newThread)
        assertTrue(target.stillSelected(base))
    }

    @Test fun connectionCompletesBeforeTheSelectedAgentAndSessionCanStartVoice() = runTest {
        var workspace = workspace()
        val target = studioVoiceTarget(workspace)
        var current = CompanionState()
        val connectionReady = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        var starts = 0
        val preparing = async {
            val ready = prepareStudioVoiceContext(target, { current }, { target.stillSelected(workspace) },
                connect = { origin ->
                    events += "connect:$origin"
                    connectionReady.await()
                    current = connected()
                    events += "connected"
                },
                selectProfile = { id -> events += "profile:$id"; current = current.copy(activeProfileId = id) },
                openSession = { session ->
                    assertEquals("knight", current.activeProfileId)
                    events += "session:${session.id}"
                    current = current.copy(openSessionId = session.id, openSessionRef = session)
                },
                closeConversation = { error("No room is open") }, newThread = { error("Use the visible Studio thread") })
            if (ready) { starts++; events += "start" }
        }
        runCurrent()
        assertEquals(listOf("connect:${connection.endpoint}"), events)
        assertEquals(0, starts)
        assertFalse(preparing.isCompleted)
        connectionReady.complete(Unit)
        preparing.await()
        assertEquals(listOf("connect:${connection.endpoint}", "connected", "profile:knight", "session:session-knight", "start"), events)
        assertEquals(1, starts)
        assertEquals(thread.id, current.openSessionId)
        assertTrue(workspace.visible)
    }

    @Test fun connectedSameHostReusesItsContextWithoutConnectingOrReopening() = runTest {
        val workspace = workspace()
        val target = studioVoiceTarget(workspace)
        val current = connected("knight").copy(openSessionId = thread.id)
        val ready = prepareStudioVoiceContext(target, { current }, { target.stillSelected(workspace) },
            connect = { error("The matching connected host must be reused") },
            selectProfile = { error("The selected profile must be reused") },
            openSession = { error("The attached session must be reused") },
            closeConversation = { error("No room is open") }, newThread = { error("Use the visible Studio thread") })
        assertTrue(ready)
    }

    @Test fun aMatchingHostWithoutAReadyProfileStillWaitsForConnect() = runTest {
        var current = CompanionState(origin = connection.endpoint)
        val workspace = workspace()
        val target = studioVoiceTarget(workspace)
        var connects = 0
        assertTrue(prepareStudioVoiceContext(target, { current }, { true },
            connect = { connects++; current = connected("knight") }, selectProfile = { error("Already selected") },
            openSession = { current = current.copy(openSessionId = it.id) }, closeConversation = {},
            newThread = { error("Use the visible Studio thread") }))
        assertEquals(1, connects)
    }

    @Test fun workspaceChangesDuringConnectFenceOffThePendingMicrophoneStart() = runTest {
        val original = workspace()
        listOf(
            original.copy(visible = false),
            original.copy(sample = true),
            original.copy(capabilities = AgentCapabilities(voice = false)),
            original.copy(thread = thread.copy(group = true)),
            original.copy(connection = connection.copy(id = "another-host")),
            original.copy(thread = thread.copy(botId = "coder")),
            original.copy(thread = thread.copy(id = "another-session")),
        ).forEach { changed ->
            var selected = original
            val target = studioVoiceTarget(original)
            var current = CompanionState()
            val ready = CompletableDeferred<Unit>()
            var starts = 0
            val pending = async {
                if (prepareStudioVoiceContext(target, { current }, { target.stillSelected(selected) },
                        connect = { ready.await(); current = connected("knight") },
                        selectProfile = { error("A retired selection must not change agent") },
                        openSession = { error("A retired selection must not open a conversation") },
                        closeConversation = { error("A retired selection must not navigate") },
                        newThread = { error("A retired selection must not create a thread") })) starts++
            }
            runCurrent()
            selected = changed
            ready.complete(Unit)
            pending.await()
            assertEquals(0, starts)
        }
    }

    @Test fun failedConnectionCannotStartVoiceOnThePreviousHost() = runTest {
        val target = studioVoiceTarget(workspace())
        var current = connected().copy(origin = "http://127.0.0.1:9999")
        try {
            prepareStudioVoiceContext(target, { current }, { true },
                connect = { current = current.copy(origin = null, error = "Login expired") },
                selectProfile = { error("Connection did not succeed") },
                openSession = { error("Connection did not succeed") }, closeConversation = {}, newThread = {})
            fail("Failed connection must not report a voice-ready context")
        } catch (failure: IllegalStateException) {
            assertEquals("Login expired", failure.message)
        }
    }

    @Test fun missingAgentCannotFallBackToAnotherProfilesMicrophoneSession() = runTest {
        val target = studioVoiceTarget(workspace())
        val current = connected().copy(profiles = listOf(ProfileRef("default", "Default", "D")))
        try {
            prepareStudioVoiceContext(target, { current }, { true },
                connect = { error("Already connected") }, selectProfile = { error("Missing profile must not be selected") },
                openSession = { error("Missing profile must not open its session") }, closeConversation = {}, newThread = {})
            fail("Unavailable agents must not borrow the active profile")
        } catch (failure: IllegalArgumentException) {
            assertEquals("This agent is not available on the voice host.", failure.message)
        }
    }

    @Test fun classicRoomIsClosedBeforeOpeningTheStudioIndividualConversation() = runTest {
        val target = studioVoiceTarget(workspace())
        var current = connected("knight").copy(openRoomId = "old-room")
        val events = mutableListOf<String>()
        assertTrue(prepareStudioVoiceContext(target, { current }, { true },
            connect = { error("Already connected") }, selectProfile = { error("Already selected") },
            closeConversation = { events += "close-room"; current = current.copy(openRoomId = null) },
            openSession = { events += "open-session"; current = current.copy(openSessionId = it.id) },
            newThread = { error("Use the visible Studio thread") }))
        assertEquals(listOf("close-room", "open-session"), events)
    }

    @Test fun noStudioThreadReplacesAHiddenClassicConversationForTheSelectedBot() = runTest {
        val workspace = workspace().copy(thread = null, selectedBotId = "knight", bots = listOf(AgentBot("knight", "Knight")))
        val target = studioVoiceTarget(workspace)
        val hidden = SessionRef("hidden-classic", "default", "Unrelated conversation", 0)
        var current = connected().copy(openSessionId = hidden.id, openSessionRef = hidden)
        val events = mutableListOf<String>()
        assertTrue(target.newThread)
        assertEquals("knight", target.profile)
        assertNull(target.session)
        assertTrue(prepareStudioVoiceContext(target, { current }, { target.stillSelected(workspace) },
            connect = { error("Already connected") },
            selectProfile = { id -> events += "profile:$id"; current = current.copy(activeProfileId = id) },
            openSession = { error("A hidden classic session must not be opened") }, closeConversation = {},
            newThread = {
                assertEquals("knight", current.activeProfileId)
                events += "new-thread"
                val draft = DraftThread.placeholder(current.activeProfileId!!)
                current = current.copy(openSessionId = draft.id, openSessionRef = draft)
            }))
        assertEquals(listOf("profile:knight", "new-thread"), events)
        assertNotEquals(hidden.id, current.openSessionId)
        assertEquals(DraftThread.placeholder("knight"), current.openSession)
    }

    @Test fun newThreadIsRequiredEvenWhenTheClassicProfileAlreadyMatches() = runTest {
        val workspace = workspace().copy(thread = null, selectedBotId = "knight", bots = listOf(AgentBot("knight", "Knight")))
        val target = studioVoiceTarget(workspace)
        val hidden = SessionRef("hidden-knight", "knight", "Unrelated Knight conversation", 0)
        val current = connected("knight").copy(openSessionId = hidden.id, openSessionRef = hidden)
        try {
            prepareStudioVoiceContext(target, { current }, { true },
                connect = { error("Already connected") }, selectProfile = { error("Already selected") },
                openSession = { error("No Studio session") }, closeConversation = {}, newThread = {})
            fail("An unchanged hidden classic session must never be voice-ready")
        } catch (failure: IllegalStateException) {
            assertEquals("Could not prepare a new voice conversation.", failure.message)
        }
    }

    @Test fun noSelectedBotCannotBorrowTheClassicActiveProfile() {
        val workspace = workspace().copy(thread = null)
        val failure = assertThrows(IllegalArgumentException::class.java) { studioVoiceTarget(workspace) }
        assertEquals("Choose a bot before starting voice.", failure.message)
    }

    @Test fun newThreadTargetRequiresTheSameBotAndNoOpenStudioThread() {
        val workspace = workspace().copy(thread = null, selectedBotId = "knight",
            bots = listOf(AgentBot("knight", "Knight"), AgentBot("default", "Default")))
        val target = studioVoiceTarget(workspace)
        assertTrue(target.stillSelected(workspace.copy(section = "Voice")))
        listOf(
            workspace.copy(selectedBotId = "default"),
            workspace.copy(thread = thread),
            workspace.copy(bots = emptyList()),
            workspace.copy(visible = false),
            workspace.copy(sample = true),
            workspace.copy(connection = connection.copy(id = "another-host")),
        ).forEach { assertFalse(target.stillSelected(it)) }
    }
}
