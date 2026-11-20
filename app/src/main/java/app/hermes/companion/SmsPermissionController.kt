package app.hermes.companion

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/** Requests only SMS reading, following an explicit tap on the phone. Never reads messages. */
class SmsPermissionController(
    private val activity: ComponentActivity,
    private val onStateChanged: (SmsPermissionState) -> Unit,
) {
    private val preferences = activity.getSharedPreferences("sms-permission", android.content.Context.MODE_PRIVATE)
    private var launchFailure = false
    private var requesting = false
    private val launcher = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        // Re-read Android instead of treating the callback as a durable permission grant.
        requesting = false
        refresh()
    }

    var state: SmsPermissionState = SmsPermissionState()
        private set

    fun refresh() {
        val granted = ContextCompat.checkSelfPermission(activity, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED
        val requested = preferences.getBoolean("requested", false)
        val rationale = ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.READ_SMS)
        publish(when {
            granted -> SmsPermissionState(granted = true, canRequest = false,
                message = "SMS reading is allowed. Agents still need Hands armed to read messages.")
            requesting -> SmsPermissionState(canRequest = false,
                message = "Waiting for Android’s SMS permission decision.")
            launchFailure -> SmsPermissionState(canRequest = false,
                message = "Android could not open the SMS permission request. Open app settings to check access.")
            requested && !rationale -> SmsPermissionState(canRequest = false,
                message = "Android did not allow SMS reading. Check SMS access in app settings. If a sideloaded build is still blocked, its installer may need to allow restricted SMS permissions.")
            requested -> SmsPermissionState(message = "SMS reading was denied. You can request access again or leave it off.")
            else -> SmsPermissionState()
        })
    }

    fun request() {
        refresh()
        if (state.granted || !state.canRequest) return
        preferences.edit().putBoolean("requested", true).apply()
        requesting = true
        refresh()
        try {
            launcher.launch(Manifest.permission.READ_SMS)
        } catch (_: RuntimeException) {
            requesting = false
            launchFailure = true
            refresh()
        }
    }

    fun openSettings() {
        try {
            activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${activity.packageName}")))
        } catch (_: RuntimeException) {
            publish(state.copy(message = "Android could not open app settings. Open Settings → Apps → Hermes Companion → Permissions."))
        }
    }

    private fun publish(next: SmsPermissionState) {
        state = next
        onStateChanged(next)
    }
}

data class SmsPermissionState(
    val granted: Boolean = false,
    val canRequest: Boolean = true,
    val message: String = "Allow SMS reading only if you want an armed agent to access your message history. This does not allow sending SMS.",
)
