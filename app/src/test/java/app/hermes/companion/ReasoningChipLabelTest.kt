package app.hermes.companion

import app.hermes.companion.data.local.DraftOwner
import app.hermes.companion.model.NativeSessionSettings
import app.hermes.companion.model.SessionRef
import org.junit.Assert.assertEquals
import org.junit.Test

class ReasoningChipLabelTest {
    private val session = SessionRef("s1", "coder", "Release notes", 0)
    private fun state(reasoning: String?, open: String = "s1") = CompanionState(openSessionId = open,
        sessionControls = SessionControlsPanel(DraftOwner("https://lab", "coder", "s1"), session, 1,
            settings = NativeSessionSettings("m", "p", reasoning, null)))

    @Test fun showsTheOpenChatsEffort() {
        assertEquals("Medium", reasoningChipLabel(state("medium")))
        assertEquals("Xhigh", reasoningChipLabel(state(" XHIGH ")))
        assertEquals("Off", reasoningChipLabel(state("none")))
    }

    @Test fun fallsBackToTheChipDefaultUntilHermesReports() {
        assertEquals("", reasoningChipLabel(CompanionState()))
        assertEquals("", reasoningChipLabel(state(null)))
        assertEquals("", reasoningChipLabel(state("medium", open = "other")))
    }
}
