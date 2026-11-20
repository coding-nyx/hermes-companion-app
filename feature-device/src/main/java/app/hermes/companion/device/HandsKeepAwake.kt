package app.hermes.companion.device

import android.content.Context
import android.os.PowerManager
import app.hermes.companion.domain.DeviceLanePolicy

/** Screen hold for an armed session, including while controlling other apps. */
class HandsKeepAwake(context: Context) {
    // An Activity's KEEP_SCREEN_ON stops working when a controlled app moves in front.
    // Deliberately omit ACQUIRE_CAUSES_WAKEUP: never override the power button or keyguard.
    @Suppress("DEPRECATION")
    private val wake = context.getSystemService(PowerManager::class.java).newWakeLock(
        PowerManager.SCREEN_BRIGHT_WAKE_LOCK,
        "${context.packageName}:hands",
    ).apply { setReferenceCounted(false) }

    fun renew() {
        // Bound the OS hold as well as the coordinator's idle job, even if that job stalls.
        wake.acquire(DeviceLanePolicy.IDLE_DISARM_MS)
    }

    fun release() {
        if (wake.isHeld) wake.release()
    }
}
