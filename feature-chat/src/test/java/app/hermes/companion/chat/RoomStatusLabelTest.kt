package app.hermes.companion.chat

import app.hermes.companion.model.RoomParticipant
import app.hermes.companion.model.RoomRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class RoomStatusLabelTest {
    private fun participants(n: Int) = (1..n).map { RoomParticipant("bot$it", "bot$it") }
    private fun room(n: Int = 3, state: String = "idle", reason: String = "", speaking: String? = null, mode: String = "converse") =
        RoomRef("r", "Launch team", participants(n), state = state, pauseReason = reason, speaking = speaking, mode = mode)
    private val name: (String) -> String = { it }

    @Test fun idleRoomIsReadyNotItsInternalMode() {
        val label = roomStatusLabel(room(mode = "converse"), live = false, name = name)
        assertEquals("Ready", label)
        assertFalse("converse" in label.lowercase())
    }

    @Test fun aRoomWithNoBotsSaysSo() {
        assertEquals("No bots yet", roomStatusLabel(room(0), live = false, name = name))
    }

    @Test fun liveNamesWhoIsReplying() {
        assertEquals("bot2 is replying…", roomStatusLabel(room(speaking = "bot2"), live = true, name = name))
        assertEquals("Live", roomStatusLabel(room(), live = true, name = name))
    }

    @Test fun quietAndPausedStatesReadInWords() {
        assertEquals("Quiet", roomStatusLabel(room(state = "quiet"), live = false, name = name))
        assertEquals("Paused · turn limit reached", roomStatusLabel(room(state = "paused", reason = "budget"), live = false, name = name))
        assertEquals("Paused · time limit reached", roomStatusLabel(room(state = "paused", reason = "time"), live = false, name = name))
        assertEquals("Paused · agents are repeating themselves", roomStatusLabel(room(state = "paused", reason = "stall"), live = false, name = name))
        assertEquals("Paused by you", roomStatusLabel(room(state = "paused", reason = "operator"), live = false, name = name))
        assertEquals("Paused", roomStatusLabel(room(state = "paused"), live = false, name = name))
    }
}
