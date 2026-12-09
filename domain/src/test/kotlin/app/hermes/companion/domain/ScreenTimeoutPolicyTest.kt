package app.hermes.companion.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenTimeoutPolicyTest {
    @Test
    fun timeoutCeilingMatchesWakeLockHardCap() {
        assertEquals(ScreenHoldPolicy.HARD_CAP_MS.toInt(), ScreenTimeoutPolicy.ARMED_TIMEOUT_MS)
    }

    @Test
    fun armedOptInRaisesTimeoutAndRecordsExactRestore() {
        val out = ScreenTimeoutPolicy.onArm(enabled = true, currentMs = 30_000)
        assertEquals(
            ScreenTimeoutPolicy.Decision.Apply(
                ScreenTimeoutPolicy.ARMED_TIMEOUT_MS,
                ScreenTimeoutPolicy.OwedRestore(30_000, ScreenTimeoutPolicy.ARMED_TIMEOUT_MS),
            ),
            out,
        )
    }

    @Test
    fun disabledSettingDoesNothing() {
        assertEquals(
            ScreenTimeoutPolicy.Decision.None,
            ScreenTimeoutPolicy.onArm(enabled = false, currentMs = 30_000),
        )
    }

    @Test
    fun disarmRestoresExactPreviousValue() {
        val owed = ScreenTimeoutPolicy.OwedRestore(45_000, ScreenTimeoutPolicy.ARMED_TIMEOUT_MS)
        assertEquals(
            ScreenTimeoutPolicy.Decision.Restore(45_000),
            ScreenTimeoutPolicy.reconcile(owed, currentMs = ScreenTimeoutPolicy.ARMED_TIMEOUT_MS),
        )
    }

    @Test
    fun userChangeWhileArmedIsNeverClobbered() {
        val owed = ScreenTimeoutPolicy.OwedRestore(45_000, ScreenTimeoutPolicy.ARMED_TIMEOUT_MS)
        assertEquals(
            ScreenTimeoutPolicy.Decision.DropOwedUserChanged,
            ScreenTimeoutPolicy.reconcile(owed, currentMs = 120_000),
        )
    }

    @Test
    fun crashRecoveryUsesSameCompareAndRestoreRule() {
        val owed = ScreenTimeoutPolicy.OwedRestore(60_000, ScreenTimeoutPolicy.ARMED_TIMEOUT_MS)
        assertEquals(
            ScreenTimeoutPolicy.Decision.Restore(60_000),
            ScreenTimeoutPolicy.reconcile(owed, currentMs = ScreenTimeoutPolicy.ARMED_TIMEOUT_MS),
        )
        assertEquals(ScreenTimeoutPolicy.Decision.None, ScreenTimeoutPolicy.reconcile(null, 60_000))
        assertEquals(
            ScreenTimeoutPolicy.Decision.DropOwedNotApplied,
            ScreenTimeoutPolicy.reconcile(owed, currentMs = 60_000),
        )
    }
}
