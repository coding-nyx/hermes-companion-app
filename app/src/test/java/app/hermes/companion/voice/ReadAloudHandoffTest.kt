package app.hermes.companion.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class ReadAloudHandoffTest {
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
}
