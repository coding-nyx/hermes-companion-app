package app.hermes.companion.domain

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ScreenTimeoutControllerTest {
    @Test
    fun restoreRetryDecisionIsBoundedAndOnlyForTransientOutcomes() {
        assertEquals(2_000L, ScreenTimeoutController.restoreRetryDelayMs(ScreenTimeoutController.Result.RESTORE_PENDING, 0))
        assertEquals(6_000L, ScreenTimeoutController.restoreRetryDelayMs(ScreenTimeoutController.Result.READ_UNAVAILABLE, 2))
        assertEquals(null, ScreenTimeoutController.restoreRetryDelayMs(ScreenTimeoutController.Result.RESTORE_PENDING, 3))
        assertEquals(null, ScreenTimeoutController.restoreRetryDelayMs(ScreenTimeoutController.Result.RESTORED, 0))
        assertEquals(null, ScreenTimeoutController.restoreRetryDelayMs(ScreenTimeoutController.Result.DROPPED_USER_CHANGED, 0))
    }

    @Test
    fun unreadableCurrentValueIsDistinguishable() {
        val controller = ScreenTimeoutController(
            readCurrent = { null },
            writeCurrent = { true },
            loadOwed = { ScreenTimeoutPolicy.OwedRestore(30_000, ScreenTimeoutPolicy.ARMED_TIMEOUT_MS) },
            saveOwed = { true },
            clearOwed = { true },
        )
        assertEquals(ScreenTimeoutController.Result.READ_UNAVAILABLE, controller.arm(enabled = true))
        assertEquals(ScreenTimeoutController.Result.READ_UNAVAILABLE, controller.reconcile())
    }

    @Test
    fun disarmCannotClearRestoreBetweenPersistAndApply() {
        val systemValue = AtomicInteger(30_000)
        val owed = AtomicReference<ScreenTimeoutPolicy.OwedRestore?>(null)
        val armWriteEntered = CountDownLatch(1)
        val allowArmWrite = CountDownLatch(1)
        val reconcileRead = CountDownLatch(1)
        val reads = AtomicInteger(0)
        val controller = ScreenTimeoutController(
            readCurrent = {
                if (reads.incrementAndGet() == 2) reconcileRead.countDown()
                systemValue.get()
            },
            writeCurrent = { value ->
                if (value == ScreenTimeoutPolicy.ARMED_TIMEOUT_MS) {
                    armWriteEntered.countDown()
                    allowArmWrite.await(2, TimeUnit.SECONDS)
                }
                systemValue.set(value)
                true
            },
            loadOwed = { owed.get() },
            saveOwed = { owed.set(it); true },
            clearOwed = { owed.set(null); true },
        )
        val armResult = AtomicReference<ScreenTimeoutController.Result>()
        val disarmResult = AtomicReference<ScreenTimeoutController.Result>()
        val arm = Thread { armResult.set(controller.arm(enabled = true)) }
        val disarm = Thread { disarmResult.set(controller.reconcile()) }

        arm.start()
        armWriteEntered.await(2, TimeUnit.SECONDS)
        disarm.start()
        assertFalse("reconcile must wait for arm's persist+write transaction", reconcileRead.await(100, TimeUnit.MILLISECONDS))
        allowArmWrite.countDown()
        arm.join(2_000)
        disarm.join(2_000)

        assertEquals(ScreenTimeoutController.Result.APPLIED, armResult.get())
        assertEquals(ScreenTimeoutController.Result.RESTORED, disarmResult.get())
        assertEquals(30_000, systemValue.get())
        assertEquals(null, owed.get())
    }
}
