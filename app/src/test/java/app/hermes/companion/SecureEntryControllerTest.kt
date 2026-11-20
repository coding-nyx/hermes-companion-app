package app.hermes.companion

import android.app.Application
import android.content.Context
import app.hermes.companion.device.DevicePrivacy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SecureEntryControllerTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private fun app() = CompanionApp().apply {
        Application::class.java.getDeclaredMethod("attach", Context::class.java).apply { isAccessible = true }
            .invoke(this, context)
        DevicePrivacy.initialize(this)
    }
    @After fun release() { DevicePrivacy.releaseLocally(context) }

    @Test fun directPhoneRequestsRejectValuesBeforeAccessingTheDevice() {
        DevicePrivacy.releaseLocally(context)
        val controller = SecureEntryController(app())
        listOf("text", "value", "content", "data_base64").forEach { key ->
            val request = JSONObject().put("action", "request").put("package", "com.example.target")
                .put("ref", "e1").put("label", "Address").put("snapshot_id", UUID.randomUUID().toString())
                .put(key, "DUMMY-PRIVATE-1049")
            val error = runCatching { controller.command("host", request.toString()) }.exceptionOrNull()
            assertNotNull(error)
            assertEquals("invalid_args", error?.message)
            assertFalse(controller.state.value.toString().contains("DUMMY-PRIVATE-1049"))
        }
    }

    @Test fun processRecoveryRemainsPrivateAndReturnsOnlyMetadata() {
        val app = app()
        assertTrue(DevicePrivacy.begin(app))
        val controller = SecureEntryController(app)
        val requestId = UUID.randomUUID().toString()
        listOf("status", "cancel").forEach { action ->
            val result = controller.command("host", JSONObject().put("action", action).put("request_id", requestId).toString())
            assertEquals(setOf("request_id", "status", "privacy_active"), result.keys().asSequence().toSet())
            assertEquals("expired", result.getString("status"))
            assertTrue(result.getBoolean("privacy_active"))
            assertTrue(DevicePrivacy.active)
        }
    }

    @Test fun malformedIdsAndRemoteReleaseAreRejectedWithoutEchoingArguments() {
        val controller = SecureEntryController(app())
        listOf(
            JSONObject().put("action", "status").put("request_id", "DUMMY-PRIVATE-1049"),
            JSONObject().put("action", "release"),
            JSONObject().put("action", "cancel").put("request_id", UUID.randomUUID().toString()).put("value", "DUMMY-PRIVATE-1049"),
        ).forEach { args ->
            val error = runCatching { controller.command("host", args.toString()) }.exceptionOrNull()
            assertNotNull(error)
            assertFalse(error?.message.orEmpty().contains("DUMMY-PRIVATE-1049"))
        }
    }
}
