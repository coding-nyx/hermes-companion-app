package app.hermes.companion

import android.app.Application
import app.companion.backend.*
import app.hermes.companion.data.local.*
import app.hermes.companion.data.remote.HostClientPool
import app.hermes.companion.domain.DraftThread
import app.hermes.companion.model.ProfileRef
import app.hermes.companion.model.SessionRef
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Exercises the orchestration used by CompanionViewModel with the real classic thread owner. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
class StudioVoiceStartTest {
    private val connection = AgentConnection.create(AgentRuntime.HERMES, "http://127.0.0.1:8787", "Fixture host")
    private fun workspace() = BackendWorkspaceState(visible = true, connection = connection,
        capabilities = AgentCapabilities(voice = true), bots = listOf(AgentBot("knight", "Knight")), selectedBotId = "knight")

    private inner class Fixture(test: TestScope, profile: String = "default") : AutoCloseable {
        var workspace = workspace()
        val hidden = SessionRef("hidden-classic", profile, "Unrelated conversation", 0)
        val state = MutableStateFlow(CompanionState(origin = connection.endpoint, activeProfileId = profile,
            profiles = listOf(ProfileRef("default", "Default", "D"), ProfileRef("knight", "Knight", "K")),
            openSessionId = hidden.id, openSessionRef = hidden))
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(test.testScheduler))
        private val db = CompanionDatabase.inMemory(RuntimeEnvironment.getApplication())
        private val chat = ChatSessionManager(HostClientPool(), TranscriptCache(db), OutboxStore(db), state, scope)
        val events = mutableListOf<String>()
        val errors = mutableListOf<String?>()
        var startedTarget: StudioVoiceTarget? = null

        fun start(connect: suspend (String) -> Unit = { error("Already connected") }) = launchStudioAudio(
            scope, { workspace }, { state.value }, connect,
            selectProfile = { id ->
                events += "profile:$id"
                state.value = state.value.copy(activeProfileId = id)
            },
            openSession = { error("No Studio thread is open") },
            closeConversation = { error("No classic room is open") },
            newThread = { events += "new-thread"; chat.newThread() },
            reportError = errors::add,
            start = { target ->
                assertEquals("knight", state.value.activeProfileId)
                assertEquals(DraftThread.placeholder("knight"), state.value.openSession)
                assertNotEquals(hidden.id, state.value.openSessionId)
                events += "stream"
                startedTarget = target
            })

        override fun close() { scope.cancel(); db.close() }
    }

    @Test fun selectedStudioBotGetsANewThreadBeforeTheStreamStarts() = runTest {
        Fixture(this).use { f ->
            f.start()
            runCurrent()
            assertEquals(listOf("profile:knight", "new-thread", "stream"), f.events)
            assertEquals("knight", f.startedTarget?.profile)
            assertEquals(true, f.startedTarget?.newThread)
            assertNull(f.startedTarget?.session)
            assertTrue(f.errors.isEmpty())
        }
    }

    @Test fun matchingClassicProfileStillGetsAFreshThreadBeforeStreaming() = runTest {
        Fixture(this, profile = "knight").use { f ->
            f.start()
            runCurrent()
            assertEquals(listOf("new-thread", "stream"), f.events)
            assertTrue(f.errors.isEmpty())
        }
    }

    @Test fun sampleWorkspaceNeverPreparesOrStartsAudioEvenWithVoiceCapability() = runTest {
        Fixture(this).use { f ->
            f.workspace = f.workspace.copy(sample = true)
            assertNull(f.start())
            runCurrent()
            assertTrue(f.events.isEmpty())
            assertNull(f.startedTarget)
            assertEquals(f.hidden, f.state.value.openSession)
            assertEquals(listOf("Voice is not enabled for this workspace."), f.errors)
        }
    }

    @Test fun missingSelectedBotShowsAnErrorAndNeverStartsAudio() = runTest {
        Fixture(this).use { f ->
            f.workspace = f.workspace.copy(selectedBotId = null)
            assertNull(f.start())
            runCurrent()
            assertTrue(f.events.isEmpty())
            assertNull(f.startedTarget)
            assertEquals(listOf("Choose a bot before starting voice."), f.errors)
        }
    }

    @Test fun selectionChangeDuringConnectionNeverCreatesAThreadOrStartsAudio() = runTest {
        Fixture(this).use { f ->
            f.state.value = CompanionState()
            val connected = CompletableDeferred<Unit>()
            val pending = f.start {
                connected.await()
                f.state.value = CompanionState(origin = connection.endpoint, activeProfileId = "default")
            }
            runCurrent()
            assertTrue(requireNotNull(pending).isActive)
            f.workspace = f.workspace.copy(selectedBotId = null)
            connected.complete(Unit)
            runCurrent()
            assertTrue(pending.isCompleted)
            assertTrue(f.events.isEmpty())
            assertTrue(f.errors.isEmpty())
            assertNull(f.startedTarget)
        }
    }
}
