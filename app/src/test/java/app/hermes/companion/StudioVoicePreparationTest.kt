package app.hermes.companion

import app.companion.backend.*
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
                closeConversation = { error("No room is open") })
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
            closeConversation = { error("No room is open") })
        assertTrue(ready)
    }

    @Test fun aMatchingHostWithoutAReadyProfileStillWaitsForConnect() = runTest {
        var current = CompanionState(origin = connection.endpoint)
        val workspace = workspace()
        val target = studioVoiceTarget(workspace)
        var connects = 0
        assertTrue(prepareStudioVoiceContext(target, { current }, { true },
            connect = { connects++; current = connected("knight") }, selectProfile = { error("Already selected") },
            openSession = { current = current.copy(openSessionId = it.id) }, closeConversation = {}))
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
                        closeConversation = { error("A retired selection must not navigate") })) starts++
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
                openSession = { error("Connection did not succeed") }, closeConversation = {})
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
                openSession = { error("Missing profile must not open its session") }, closeConversation = {})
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
            openSession = { events += "open-session"; current = current.copy(openSessionId = it.id) }))
        assertEquals(listOf("close-room", "open-session"), events)
    }
}
