package app.hermes.companion

import android.app.UiAutomation
import android.graphics.BitmapFactory
import android.graphics.Color
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.companion.device.CompanionAccessibilityService
import app.hermes.companion.device.DeviceObservationException
import app.hermes.companion.device.ScreenObservation
import app.hermes.companion.model.DeviceArm
import app.hermes.companion.model.SnapshotNode
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic screens only: navigation, dark/light pixels, and OS capture protection. */
@RunWith(AndroidJUnit4::class)
class ScreenObservationDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun awaitService(app: CompanionApp): CompanionAccessibilityService {
        instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        instrumentation.runOnMainSync { app.deviceNode.arm() }
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            val service = CompanionAccessibilityService.instance
            if (service != null && app.deviceNode.state.value.arm != DeviceArm.DISARMED) return service
            Thread.sleep(100)
        }
        error("Screen-control ARM did not complete; enable debugging and Companion Accessibility for device verification")
    }

    private fun tree(service: CompanionAccessibilityService, expected: String): ScreenObservation {
        val result = service.snapshot()
        assertTrue("Expected $expected, got ${result.nodes.map { it.text }}", result.nodes.any { it.text == expected })
        assertTrue(result.capturedAtMs > 0)
        assertTrue(result.windowId >= 0)
        return result
    }

    private fun button(tree: ScreenObservation, label: String): SnapshotNode {
        val node = tree.nodes.firstOrNull { it.text.equals(label, ignoreCase = true) && it.clickable }
        assertNotNull("Missing $label in ${tree.nodes.map { "${it.text} clickable=${it.clickable}" }}", node)
        return requireNotNull(node)
    }

    private fun validate(service: CompanionAccessibilityService, expected: ScreenObservation) {
        fun state(): String = listOf("uiEpoch", "lastObservationEpoch", "lastObservation").joinToString { name ->
            val field = service.javaClass.getDeclaredField(name).apply { isAccessible = true }
            "$name=${field.get(service)}"
        }
        val before = state()
        if (!service.validateObservation(expected.windowId, expected.generation)) {
            val after = state()
            val current = runCatching { service.snapshot() }.fold({ it.toString() }, { it.toString() })
            fail("Ref validation failed; expected=$expected; before=$before; after=$after; current=$current")
        }
    }

    @Test fun navigationReturnsCurrentDescriptionsAndDifferentNonblankPixels() {
        val app = instrumentation.targetContext.applicationContext as CompanionApp
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val layout = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 200, 48, 100) }
                fun page(second: Boolean) {
                    layout.removeAllViews()
                    layout.setBackgroundColor(if (second) Color.rgb(16, 20, 28) else Color.WHITE)
                    layout.addView(TextView(activity).apply {
                        text = if (second) "Observation page two" else "Observation page one"
                        textSize = 28f
                        setTextColor(if (second) Color.CYAN else Color.BLACK)
                    })
                    layout.addView(Button(activity).apply {
                        text = if (second) "Return to first page" else "Open second page"
                        minHeight = 160
                        setOnClickListener { page(!second) }
                    })
                }
                page(false)
                activity.setContentView(layout)
            }
            try {
                val service = awaitService(app)
                repeat(3) {
                    val first = tree(service, "Observation page one")
                    val firstPixels = requireNotNull(service.screenshotPng())
                    if (it == 0) java.io.File(app.cacheDir, "screen-observation-light.png").writeBytes(firstPixels.bytes)
                    assertEquals(first.windowId, firstPixels.windowId)
                    validate(service, first)
                    val next = button(first, "Open second page")
                    assertTrue(service.click(next))
                    assertFalse("Completed navigation must invalidate old refs", service.validateObservation(first.windowId, first.generation))
                    // Deliberately no manual sleep: the observation pipeline owns settling.
                    val second = tree(service, "Observation page two")
                    val secondPixels = requireNotNull(service.screenshotPng())
                    if (it == 0) java.io.File(app.cacheDir, "screen-observation-dark.png").writeBytes(secondPixels.bytes)
                    assertTrue(second.generation > first.generation)
                    assertTrue(first.nodes.map { it.ref }.intersect(second.nodes.map { it.ref }.toSet()).isEmpty())
                    assertFalse(firstPixels.bytes.contentEquals(secondPixels.bytes))
                    val bitmap = requireNotNull(BitmapFactory.decodeByteArray(secondPixels.bytes, 0, secondPixels.bytes.size))
                    assertTrue(bitmap.width > 0 && bitmap.height > 0)
                    bitmap.recycle()
                    assertTrue(service.click(button(second, "Return to first page")))
                }
                tree(service, "Observation page one")
                assertTrue(service.press("home"))
                val home = service.snapshot()
                assertNotEquals("Home must report the launcher, not the previous app", app.packageName, home.app)
                assertEquals(home.app, requireNotNull(service.screenshotPng()).app)
                assertTrue(service.openApp(app.packageName))
                tree(service, "Observation page one")
                assertEquals(app.packageName, requireNotNull(service.screenshotPng()).app)
            } finally {
                instrumentation.runOnMainSync { app.deviceNode.disarm() }
            }
        }
    }

    @Test fun secureWindowReturnsExplicitCaptureFailureAndRecoversAfterRelease() {
        val app = instrumentation.targetContext.applicationContext as CompanionApp
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContentView(TextView(activity).apply {
                    text = "Synthetic capture protection test"
                    setBackgroundColor(Color.WHITE)
                    setTextColor(Color.BLACK)
                    textSize = 26f
                })
            }
            try {
                val service = awaitService(app)
                tree(service, "Synthetic capture protection test")
                scenario.onActivity { it.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) }
                try {
                    service.screenshotPng()
                    fail("A secure window must not be reported as a readable screenshot")
                } catch (failure: DeviceObservationException) {
                    assertTrue(failure.code, failure.code in setOf("screenshot_secure_window", "screenshot_blank"))
                }
                scenario.onActivity { it.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
                tree(service, "Synthetic capture protection test")
                assertNotNull(service.screenshotPng())
            } finally {
                scenario.onActivity { it.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
                instrumentation.runOnMainSync { app.deviceNode.disarm() }
            }
        }
    }
}
