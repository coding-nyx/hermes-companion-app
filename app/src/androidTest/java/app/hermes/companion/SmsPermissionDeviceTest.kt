package app.hermes.companion

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.companion.device.DevicePrivacy
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Grant-dialog smoke test on an empty emulator only. Never reads or sends an SMS. */
@RunWith(AndroidJUnit4::class)
class SmsPermissionDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun explicitReadRequestUsesAndroidConsentWithoutGrantingSendAccess() {
        assumeTrue(Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk_gphone"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val app = instrumentation.targetContext.applicationContext as CompanionApp
        fun shell(command: String) {
            ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
        }
        // Caller must revoke before starting instrumentation: Android kills the app on revocation.
        assumeTrue(ContextCompat.checkSelfPermission(app, Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED)
        shell("pm clear-permission-flags ${app.packageName} android.permission.READ_SMS user-set user-fixed")
        app.getSharedPreferences("sms-permission", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        val controller = MainActivity::class.java.getDeclaredField("smsPermissions").apply { isAccessible = true }
            .get(compose.activity) as SmsPermissionController
        try {
            instrumentation.runOnMainSync {
                if (DevicePrivacy.active) app.secureEntry.releaseLocally()
                app.deviceNode.disarm()
                controller.refresh()
                controller.request()
            }
            fun allowButton(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                node ?: return null
                if (node.viewIdResourceName?.endsWith(":id/permission_allow_button") == true) return node
                for (index in 0 until node.childCount) allowButton(node.getChild(index))?.let { return it }
                return null
            }
            var allow: AccessibilityNodeInfo? = null
            compose.waitUntil(8_000) { allow = allowButton(automation.rootInActiveWindow); allow != null }
            assertTrue(requireNotNull(allow).performAction(AccessibilityNodeInfo.ACTION_CLICK))
            compose.waitUntil(8_000) {
                ContextCompat.checkSelfPermission(app, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED
            }
            instrumentation.runOnMainSync { controller.refresh(); assertTrue(controller.state.granted) }
            assertEquals(PackageManager.PERMISSION_DENIED, ContextCompat.checkSelfPermission(app, Manifest.permission.SEND_SMS))
        } finally {
            // Revocation restarts the instrumented process. The disposable emulator is
            // cleaned by the caller after instrumentation has completed.
            instrumentation.runOnMainSync { controller.refresh() }
        }
    }
}
