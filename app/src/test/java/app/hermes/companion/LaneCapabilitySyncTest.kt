package app.hermes.companion

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LaneCapabilitySyncTest {
    private var reported: Set<String> = setOf("device.status")
    private var open = true
    private var reregistered = 0
    private var holders = false

    private fun sync(scope: TestScope) = LaneCapabilitySync(scope.backgroundScope, 2_000, { reported }, { open }, { holders }, 5_000, { reregistered++ })

    @Test fun `an unchanged list never re-registers`() = runTest {
        val s = sync(this)
        s.registered(listOf("device.status"))
        s.onReport(setOf("device.status", "device.not_a_real_action"))
        advanceTimeBy(10_000)
        assertEquals(0, reregistered)
    }

    @Test fun `a new tool re-registers once after it settles`() = runTest {
        val s = sync(this)
        s.registered(listOf("device.status"))
        reported = setOf("device.status", "device.audio.route")
        s.onReport(reported)
        advanceTimeBy(1_999); assertEquals(0, reregistered)
        advanceTimeBy(2); assertEquals(1, reregistered)
    }

    @Test fun `a list that flips back during the wait does nothing`() = runTest {
        val s = sync(this)
        s.registered(listOf("device.status"))
        s.onReport(setOf("device.status", "device.audio.route"))
        advanceTimeBy(1_000)
        reported = setOf("device.status")
        s.onReport(reported)
        advanceTimeBy(10_000)
        assertEquals(0, reregistered)
    }

    @Test fun `a list that changes again keeps one pending re-registration`() = runTest {
        val s = sync(this)
        s.registered(emptyList())
        reported = setOf("device.status")
        s.onReport(reported); advanceTimeBy(1_500)
        reported = setOf("device.status", "device.audio.route")
        s.onReport(reported); advanceTimeBy(1_999); assertEquals(0, reregistered)
        advanceTimeBy(2); assertEquals(1, reregistered)
    }

    @Test fun `nothing happens before the first registration or with no lane open`() = runTest {
        val s = sync(this)
        s.onReport(setOf("device.status")); advanceTimeBy(10_000)
        s.registered(emptyList()); open = false
        reported = setOf("device.status"); s.onReport(reported); advanceTimeBy(10_000)
        assertEquals(0, reregistered)
    }

    @Test fun `a lost Hands that reports nothing is not treated as removing every tool`() = runTest {
        // HandsClient keeps its last capability set while unreachable, so the report is unchanged.
        val s = sync(this)
        s.registered(listOf("device.status"))
        s.onReport(setOf("device.status")); advanceTimeBy(10_000)
        assertEquals(0, reregistered)
    }

    @Test fun `an agent session is never interrupted, the change applies when the holders release`() = runTest {
        val s = sync(this)
        s.registered(listOf("device.status"))
        holders = true
        reported = setOf("device.status", "device.audio.route")
        s.onReport(reported)
        advanceTimeBy(60_000)
        assertEquals("a held lane must keep its registration", 0, reregistered)
        holders = false
        advanceTimeBy(5_001)
        assertEquals(1, reregistered)
    }

    @Test fun `if Hands goes back to the registered list while held, nothing is applied afterwards`() = runTest {
        val s = sync(this)
        s.registered(listOf("device.status"))
        holders = true
        reported = setOf("device.status", "device.audio.route")
        s.onReport(reported); advanceTimeBy(10_000)
        reported = setOf("device.status")
        holders = false
        advanceTimeBy(10_000)
        assertEquals(0, reregistered)
    }
}
