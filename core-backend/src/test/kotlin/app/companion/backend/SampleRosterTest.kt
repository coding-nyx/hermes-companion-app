package app.companion.backend

import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class SampleRosterTest {
    @Test fun sampleRosterMatchesTheSixStudioConversations() = runTest {
        val backend = SampleBackend()
        val bots = backend.bots()
        assertEquals(6, bots.size)
        assertEquals(5, bots.count { !it.group })
        assertEquals(1, bots.count { it.group })
        assertEquals(listOf("10:12", "09:48", "09:31", "Yesterday", "Yesterday", "Mon"), bots.map { it.timestamp })
        assertEquals("Group · 3", bots.single { it.group }.description)
        assertTrue(bots.all { it.preview.isNotBlank() && it.preview != it.name })
        backend.close()
    }

    @Test fun sampleThreadsExposePinnedUnreadCountsPreviewsAndReadMessageCounts() = runTest {
        val backend = SampleBackend()
        val threads = backend.bots().flatMap { backend.threads(it) }
        val launch = threads.single { it.title == "Launch team" }
        assertTrue(launch.pinned)
        assertEquals(2, launch.unreadCount)
        assertEquals("10:20", launch.timestamp)
        assertEquals("Reviewer: I'll check reconnects and approval routing next.", launch.preview)
        val coder = threads.single { it.title == "Coder" }
        assertEquals(1, coder.unreadCount)
        assertEquals("Ready to review. Compact bot roster, correct speaker names.", coder.preview)
        assertEquals(listOf(4, 6, 9, 5), threads.filter { it.unreadCount == 0 }.map { it.messageCount })
        assertEquals(2, threads.count { it.unreadCount > 0 })
        assertTrue(threads.all { it.preview.isNotBlank() && it.preview != it.title })
        backend.close()
    }
}
