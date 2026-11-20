package app.hermes.companion

import android.view.View
import android.widget.EditText
import androidx.activity.compose.setContent
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.companion.device.CompanionAccessibilityService
import app.hermes.companion.device.DevicePrivacy
import app.hermes.companion.model.DeviceArm
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic values only. Exercises a real Android accessibility target and private Activity. */
@RunWith(AndroidJUnit4::class)
class SecureEntryDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun localFillNeverReturnsValueAndPrivacySurvivesCancelUntilLocalRelease() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val app = instrumentation.targetContext.applicationContext as CompanionApp
        var destination: EditText? = null
        instrumentation.runOnMainSync {
            if (DevicePrivacy.active) app.secureEntry.releaseLocally()
            compose.activity.setContent {
                AndroidView(factory = { context -> EditText(context).apply {
                    id = View.generateViewId()
                    hint = "Synthetic private address"
                    setText("SYNTHETIC-TARGET")
                    destination = this
                } }, modifier = Modifier.fillMaxSize())
            }
            app.deviceNode.arm()
        }
        compose.waitUntil(10_000) { app.deviceNode.state.value.arm != DeviceArm.DISARMED && CompanionAccessibilityService.bound }
        var ref: String? = null
        var snapshotId = ""
        compose.waitUntil(10_000) {
            runCatching {
                val tree = CompanionAccessibilityService.instance!!.snapshotWithToken()
                snapshotId = tree.third
                ref = tree.second.firstOrNull { it.role.contains("edittext") && it.text == "SYNTHETIC-TARGET" }?.ref
                ref != null
            }.getOrDefault(false)
        }
        var response = ""
        instrumentation.runOnMainSync {
            response = app.secureEntry.command("synthetic-host", JSONObject()
                .put("action", "request").put("package", app.packageName)
                .put("ref", ref).put("snapshot_id", snapshotId).put("label", "Postal address").toString()).toString()
        }
        assertFalse(response.contains("DUMMY-PRIVATE-1049"))
        assertEquals("pending", JSONObject(response).getString("status"))
        assertTrue(DevicePrivacy.active)
        compose.waitUntil(10_000) {
            androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance().let { monitor ->
                var ready = false
                instrumentation.runOnMainSync {
                    ready = monitor.getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                        .any { it is SecureEntryActivity }
                }
                ready
            }
        }
        instrumentation.runOnMainSync {
            val activity = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                .filterIsInstance<SecureEntryActivity>().single()
            fun find(view: View): EditText? {
                if (view is EditText) return view
                if (view is android.view.ViewGroup) for (index in 0 until view.childCount) {
                    find(view.getChildAt(index))?.let { return it }
                }
                return null
            }
            assertTrue(activity.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0)
            requireNotNull(find(activity.window.decorView)).setText("DUMMY-PRIVATE-1049")
        }
        compose.onNodeWithTag("privateEntry.fill").performScrollTo().performClick()
        compose.waitUntil(5_000) { app.secureEntry.state.value.status !in setOf("pending", "filling") }
        assertEquals("filled", app.secureEntry.state.value.status)
        instrumentation.runOnMainSync { assertEquals("DUMMY-PRIVATE-1049", destination?.text?.toString()) }
        assertTrue(DevicePrivacy.active)
        assertTrue(runCatching { CompanionAccessibilityService.instance!!.snapshot() }.isFailure)
        assertNull(runCatching { CompanionAccessibilityService.instance!!.screenshotPng() }.getOrNull())
        val id = JSONObject(response).getString("request_id")
        response = app.secureEntry.command("synthetic-host", JSONObject().put("action", "status").put("request_id", id).toString()).toString()
        assertFalse(response.contains("DUMMY-PRIVATE-1049"))
        assertEquals(setOf("request_id", "status", "privacy_active"), JSONObject(response).keys().asSequence().toSet())
        app.secureEntry.command("synthetic-host", JSONObject().put("action", "cancel").put("request_id", id).toString())
        assertTrue("A remote cancel must not release privacy", DevicePrivacy.active)
        instrumentation.runOnMainSync { destination?.text?.clear(); app.secureEntry.open() }
        compose.waitUntil(5_000) { runCatching {
            compose.onAllNodesWithTag("privateEntry.acknowledge").fetchSemanticsNodes().isNotEmpty()
        }.getOrDefault(false) }
        compose.onNodeWithTag("privateEntry.acknowledge").performScrollTo().performClick()
        compose.onNodeWithTag("privateEntry.end").performScrollTo().performClick()
        assertFalse(DevicePrivacy.active)
        assertEquals(DeviceArm.DISARMED, app.deviceNode.state.value.arm)
    }
}
