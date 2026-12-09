package app.hermes.companion.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenHoldPolicyTest {
    @Test
    fun armAcquiresHoldWithHardCap() {
        val out = ScreenHoldPolicy.transition(ScreenHoldPolicy.State(), ScreenHoldPolicy.Event.Arm(1_000L))

        assertEquals(ScreenHoldPolicy.Decision.ACQUIRE, out.decision)
        assertTrue(out.state.active)
        assertEquals(1_000L, out.state.armedAtMs)
        assertEquals(1_000L + ScreenHoldPolicy.HOLD_WINDOW_MS, out.state.holdUntilMs)
    }

    @Test
    fun commandExtendsWithoutMovingHardCap() {
        val armed = ScreenHoldPolicy.transition(
            ScreenHoldPolicy.State(),
            ScreenHoldPolicy.Event.Arm(1_000L),
        ).state
        val out = ScreenHoldPolicy.transition(armed, ScreenHoldPolicy.Event.Command(60_000L))

        assertEquals(ScreenHoldPolicy.Decision.EXTEND, out.decision)
        assertEquals(60_000L + ScreenHoldPolicy.HOLD_WINDOW_MS, out.state.holdUntilMs)
    }

    @Test
    fun disarmIdleAndLaneTeardownRelease() {
        val armed = ScreenHoldPolicy.State(active = true, armedAtMs = 10L, holdUntilMs = 20L)

        listOf(
            ScreenHoldPolicy.Event.Disarm,
            ScreenHoldPolicy.Event.IdleExpiry,
            ScreenHoldPolicy.Event.LaneTeardown,
        ).forEach { event ->
            val out = ScreenHoldPolicy.transition(armed, event)
            assertEquals(ScreenHoldPolicy.Decision.RELEASE, out.decision)
            assertFalse(out.state.active)
        }
    }

    @Test
    fun commandReacquiresAfterLaneTeardownWithinOriginalCap() {
        val armed = ScreenHoldPolicy.transition(
            ScreenHoldPolicy.State(),
            ScreenHoldPolicy.Event.Arm(1_000L),
        ).state
        val tornDown = ScreenHoldPolicy.transition(armed, ScreenHoldPolicy.Event.LaneTeardown)
        val restored = ScreenHoldPolicy.transition(tornDown.state, ScreenHoldPolicy.Event.Command(2_000L))

        assertEquals(ScreenHoldPolicy.Decision.ACQUIRE, restored.decision)
        assertTrue(restored.state.active)
        assertEquals(1_000L, restored.state.armedAtMs)
    }

    @Test
    fun timeBeforeExpiryDoesNothing() {
        val armed = ScreenHoldPolicy.transition(
            ScreenHoldPolicy.State(),
            ScreenHoldPolicy.Event.Arm(1_000L),
        ).state
        val out = ScreenHoldPolicy.transition(armed, ScreenHoldPolicy.Event.TimeReached(2_000L))

        assertEquals(ScreenHoldPolicy.Decision.NONE, out.decision)
        assertEquals(armed, out.state)
    }

    @Test
    fun commandAtOrAfterCapCannotReacquireWhileArmProvenanceRemains() {
        val cap = ScreenHoldPolicy.HARD_CAP_MS
        val inactive = ScreenHoldPolicy.State(active = false, armedAtMs = 0L, holdUntilMs = null)

        for (now in listOf(cap, cap + 1L)) {
            val out = ScreenHoldPolicy.transition(inactive, ScreenHoldPolicy.Event.Command(now))
            assertEquals(ScreenHoldPolicy.Decision.NONE, out.decision)
            assertFalse(out.state.active)
            assertEquals(cap, out.state.holdUntilMs)
        }
    }

    @Test
    fun disarmWhileInactiveClearsArmProvenanceWithoutRelease() {
        val inactive = ScreenHoldPolicy.State(active = false, armedAtMs = 10L, holdUntilMs = null)
        val out = ScreenHoldPolicy.transition(inactive, ScreenHoldPolicy.Event.Disarm)

        assertEquals(ScreenHoldPolicy.Decision.NONE, out.decision)
        assertEquals(ScreenHoldPolicy.State(), out.state)
    }

    @Test
    fun hardCapExpiresAndCannotBeExtended() {
        val cap = ScreenHoldPolicy.HARD_CAP_MS
        val armed = ScreenHoldPolicy.transition(
            ScreenHoldPolicy.State(),
            ScreenHoldPolicy.Event.Arm(0L),
        ).state

        val nearCap = ScreenHoldPolicy.transition(armed, ScreenHoldPolicy.Event.Command(cap - 1_000L))
        assertEquals(cap, nearCap.state.holdUntilMs)

        val expired = ScreenHoldPolicy.transition(nearCap.state, ScreenHoldPolicy.Event.TimeReached(cap))
        assertEquals(ScreenHoldPolicy.Decision.RELEASE, expired.decision)
        assertFalse(expired.state.active)
        assertEquals(
            ScreenHoldPolicy.Decision.NONE,
            ScreenHoldPolicy.decide(expired.state, ScreenHoldPolicy.Event.Command(cap + 1L)),
        )
    }
}
