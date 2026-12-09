package app.hermes.companion

import app.hermes.companion.domain.SelectionRevision
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RosterConnectContinuationTest {
    @Test fun lateConnectAfterABAInitializesHostButCannotResetThreadOrConsumeWake() = runBlocking<Unit> {
        val selection = SelectionRevision()
        val ticket = selection.advance()
        val fetch = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        var state = CompanionState(origin = "host", activeProfileId = "a")
        var pendingWake = "wake-for-a"
        var initialized = 0
        var navigations = 0
        val connect = launch {
            completeRosterConnect(selection, ticket, { started.complete(Unit); fetch.await() },
                { state.origin == "host" }, { initialized++ }, {
                    navigations++
                    pendingWake = ""
                    state = state.copy(openSessionId = null, draft = "")
                })
        }
        started.await() // The real continuation is suspended in its roster load.
        selection.advance() // A -> B.
        state = state.copy(activeProfileId = "b")
        selection.advance() // B -> A: equality cannot identify this newer visit.
        state = state.copy(activeProfileId = "a", openSessionId = "a-thread", draft = "keep draft")
        selection.advance() // User opens the newer thread/draft.
        fetch.complete(Unit)
        connect.join()
        assertEquals(1, initialized)
        assertEquals(0, navigations)
        assertEquals("a-thread", state.openSessionId)
        assertEquals("keep draft", state.draft)
        assertEquals("wake-for-a", pendingWake)
    }

    @Test fun ownedConnectMayNavigateAndDisconnectedConnectCannotInitialize() = runBlocking<Unit> {
        val selection = SelectionRevision()
        val ticket = selection.advance()
        var initialized = 0
        var navigated = 0
        completeRosterConnect(selection, ticket, {}, { true }, { initialized++ }, { navigated++ })
        assertEquals(1, navigated)
        selection.advance()
        completeRosterConnect(selection, ticket, {}, { false }, { initialized++ }, { navigated++ })
        assertEquals(1, initialized)
        assertEquals(1, navigated)
    }
}
