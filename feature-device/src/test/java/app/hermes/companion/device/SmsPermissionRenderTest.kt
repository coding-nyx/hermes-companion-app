package app.hermes.companion.device

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import app.hermes.companion.design.CompanionTheme
import app.hermes.companion.model.PairingPhase
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], qualifiers = "w360dp-h720dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SmsPermissionRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test @Config(qualifiers = "w360dp-h720dp-night-xhdpi")
    fun darkSheetExplainsAccessAndWaitsForExplicitRequest() {
        var requests = 0
        rule.setContent { CompanionTheme {
            DeviceScreen(PairingPhase.PAIRED, "", "phone", deviceProfileId = "assistant", error = null,
                onPair = {}, onCancel = {}, onRevoke = {}, onRequestSmsPermission = { requests++ })
        } }
        rule.onNodeWithTag("device.sms.open").performScrollTo().assertTextContains("Read access · Not allowed").performClick()
        assertEquals(0, requests)
        rule.onNodeWithTag("device.sms.request").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, requests)
        capture("sms-permission-dark")
    }

    @Test fun lightDeniedSheetShowsSettingsRecovery() {
        var settings = 0
        rule.setContent { CompanionTheme {
            DeviceScreen(PairingPhase.PAIRED, "", "phone", deviceProfileId = "assistant", error = null,
                smsPermissionCanRequest = false,
                smsPermissionMessage = "Android did not allow SMS reading. Check SMS access in app settings. If a sideloaded build is still blocked, its installer may need to allow restricted SMS permissions.",
                onPair = {}, onCancel = {}, onRevoke = {}, onOpenSmsSettings = { settings++ })
        } }
        rule.onNodeWithTag("device.sms.open").performScrollTo().performClick()
        rule.onNodeWithTag("device.sms.request").assertDoesNotExist()
        rule.onNodeWithTag("device.sms.settings").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, settings)
        capture("sms-permission-light-denied")
    }

    @Test fun largeTextGrantedSheetKeepsStatusAndSettingsReadable() {
        org.robolectric.RuntimeEnvironment.setFontScale(2f)
        rule.setContent {
            CompanionTheme {
                DeviceScreen(PairingPhase.PAIRED, "", "phone", deviceProfileId = "assistant", error = null,
                    smsReadGranted = true, smsPermissionCanRequest = false,
                    smsPermissionMessage = "SMS reading is allowed. Agents still need Hands armed to read messages.",
                    onPair = {}, onCancel = {}, onRevoke = {})
            }
        }
        rule.onNodeWithTag("device.sms.open").performScrollTo().assertTextContains("Read access · Allowed").performClick()
        rule.onNodeWithTag("device.sms.status").performScrollTo().assertIsDisplayed().assertTextContains("SMS reading is allowed")
        rule.onNodeWithTag("device.sms.request").assertDoesNotExist()
        rule.onNodeWithTag("device.sms.settings").performScrollTo().assertIsDisplayed()
        capture("sms-permission-large-text")
    }

    private fun capture(name: String) {
        rule.mainClock.advanceTimeBy(1_000)
        rule.waitForIdle()
        val view = rule.activity.window.decorView
        val bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
        rule.runOnIdle { view.draw(android.graphics.Canvas(bitmap)) }
        val file = java.io.File("build/reports/device-render/$name.png")
        file.parentFile?.mkdirs()
        file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        rule.runOnIdle {
            val sheetWindow = android.view.inspector.WindowInspector.getGlobalWindowViews()
                .last { it !== view && it.isShown && it.width > 0 && it.height > 0 }
            val sheet = android.graphics.Bitmap.createBitmap(sheetWindow.width, sheetWindow.height, android.graphics.Bitmap.Config.ARGB_8888)
            sheetWindow.draw(android.graphics.Canvas(sheet))
            java.io.File(file.parentFile, "$name-sheet.png").outputStream().use { sheet.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            sheet.recycle()
        }
    }
}
