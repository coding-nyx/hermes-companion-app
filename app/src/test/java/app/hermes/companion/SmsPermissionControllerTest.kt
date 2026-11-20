package app.hermes.companion

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [31])
class SmsPermissionControllerTest {
    class Host : ComponentActivity() {
        lateinit var sms: SmsPermissionController
        var lastState: SmsPermissionState? = null
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            sms = SmsPermissionController(this) { lastState = it }
            sms.refresh()
        }
    }

    @Test fun openingTheAppDoesNotRequestAccessAndTapRequestsOnlyReadSms() {
        val host = Robolectric.buildActivity(Host::class.java).setup().get()
        assertNull(shadowOf(host).lastRequestedPermission)
        assertFalse(host.sms.state.granted)
        assertTrue(host.sms.state.canRequest)
        host.sms.request()
        val request = shadowOf(host).lastRequestedPermission
        assertArrayEquals(arrayOf(Manifest.permission.READ_SMS), request.requestedPermissions)
        host.sms.request()
        assertSame(request, shadowOf(host).lastRequestedPermission)
    }

    @Test fun deniedWithoutRationaleOffersSettingsAndDoesNotRepeatAnUnshowablePrompt() {
        val host = Robolectric.buildActivity(Host::class.java).setup().get()
        host.sms.request()
        val request = shadowOf(host).lastRequestedPermission
        host.onRequestPermissionsResult(request.requestCode, request.requestedPermissions, intArrayOf(PackageManager.PERMISSION_DENIED))
        assertFalse(host.sms.state.granted)
        assertFalse(host.sms.state.canRequest)
        assertTrue(host.sms.state.message.contains("installer"))
        host.sms.openSettings()
        val intent = shadowOf(host).nextStartedActivity
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
        assertEquals("package:${host.packageName}", intent.dataString)
    }

    @Test fun aRetryableDenialKeepsRequestAvailable() {
        val host = Robolectric.buildActivity(Host::class.java).setup().get()
        host.sms.request()
        shadowOf(host.packageManager).setShouldShowRequestPermissionRationale(Manifest.permission.READ_SMS, true)
        val request = shadowOf(host).lastRequestedPermission
        host.onRequestPermissionsResult(request.requestCode, request.requestedPermissions, intArrayOf(PackageManager.PERMISSION_DENIED))
        assertFalse(host.sms.state.granted)
        assertTrue(host.sms.state.canRequest)
        assertTrue(host.sms.state.message.contains("request access again"))
    }

    @Test fun resumeRefreshReflectsExternalGrantAndRevocation() {
        val host = Robolectric.buildActivity(Host::class.java).setup().get()
        shadowOf(host.application).grantPermissions(Manifest.permission.READ_SMS)
        host.sms.refresh()
        assertTrue(host.sms.state.granted)
        assertFalse(host.sms.state.canRequest)
        shadowOf(host.application).denyPermissions(Manifest.permission.READ_SMS)
        host.sms.refresh()
        assertFalse(host.sms.state.granted)
        assertEquals(host.sms.state, host.lastState)
    }
}
