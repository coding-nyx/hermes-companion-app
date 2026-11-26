package app.hermes.companion.backend

import app.companion.backend.AgentBot
import app.companion.backend.BackendWorkspaceState
import app.hermes.companion.design.ConnectionStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class WorkspaceStatusTest {
    private val bots = listOf(AgentBot("coder", "coder"))

    @Test fun sampleIsNeverConnected() {
        assertEquals(ConnectionStatus.SAMPLE, workspaceStatus(BackendWorkspaceState(sample = true, connecting = true, unreachable = true)))
    }
    @Test fun connectingWinsOverEverythingButSample() {
        assertEquals(ConnectionStatus.CONNECTING, workspaceStatus(BackendWorkspaceState(connecting = true, unreachable = true)))
    }
    @Test fun unreachableIsOfflineEvenWithCachedBots() {
        assertEquals(ConnectionStatus.OFFLINE, workspaceStatus(BackendWorkspaceState(unreachable = true, bots = bots, error = "Host unreachable")))
        assertEquals(ConnectionStatus.OFFLINE, workspaceStatus(BackendWorkspaceState(unreachable = true)))
    }
    @Test fun actionErrorsLeaveTheStatusConnected() {
        listOf("Could not rename this chat.", "This host does not support managing chats here.", "Bot creation is unavailable on this host.").forEach {
            assertEquals(ConnectionStatus.CONNECTED, workspaceStatus(BackendWorkspaceState(error = it)))
            assertEquals(ConnectionStatus.CONNECTED, workspaceStatus(BackendWorkspaceState(error = it, bots = bots)))
        }
    }
    @Test fun healthyIsConnected() {
        assertEquals(ConnectionStatus.CONNECTED, workspaceStatus(BackendWorkspaceState(bots = bots)))
    }
}
