package app.hermes.companion.device

import android.app.Application
import app.hermes.companion.domain.DeviceLanePolicy
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class HandsKeepAwakeTest {
    @Test fun renewalExtendsBoundedHoldAndOneReleaseEndsIt() {
        val hold = HandsKeepAwake(RuntimeEnvironment.getApplication())
        val wake = ShadowPowerManager.getLatestWakeLock()
        assertFalse(wake.isHeld)
        hold.renew()
        ShadowSystemClock.advanceBy(Duration.ofMillis(DeviceLanePolicy.IDLE_DISARM_MS - 1_000))
        hold.renew()
        ShadowSystemClock.advanceBy(Duration.ofMillis(2_000))
        assertTrue("Commands must extend the original deadline", wake.isHeld)
        hold.release()
        assertFalse("Renewals must not require matching releases", wake.isHeld)
        hold.release()
    }

    @Test fun holdExpiresEvenWithoutCoordinatorCleanupAndCanBeRearmed() {
        val hold = HandsKeepAwake(RuntimeEnvironment.getApplication())
        val wake = ShadowPowerManager.getLatestWakeLock()
        hold.renew()
        ShadowSystemClock.advanceBy(Duration.ofMillis(DeviceLanePolicy.IDLE_DISARM_MS + 1))
        assertFalse(wake.isHeld)
        hold.release()
        hold.renew()
        assertTrue(wake.isHeld)
        hold.release()
    }

    @Test fun holdingScreenDoesNotWakeASleepingDeviceOrChangeItsTimeout() {
        val app = RuntimeEnvironment.getApplication()
        val power = app.getSystemService(android.os.PowerManager::class.java)
        android.provider.Settings.System.putInt(app.contentResolver, android.provider.Settings.System.SCREEN_OFF_TIMEOUT, 15_000)
        shadowOf(power).setIsScreenOn(false)
        val hold = HandsKeepAwake(app)
        hold.renew()
        assertFalse(power.isInteractive)
        assertEquals(15_000, android.provider.Settings.System.getInt(app.contentResolver, android.provider.Settings.System.SCREEN_OFF_TIMEOUT))
        hold.release()
    }
}
