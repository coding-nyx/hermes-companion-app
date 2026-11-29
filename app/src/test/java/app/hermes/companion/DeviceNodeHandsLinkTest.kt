package app.hermes.companion

import android.app.Application
import android.content.Context
import app.hermes.companion.data.local.DeviceCredStore
import app.hermes.companion.data.local.StickyStore
import app.hermes.companion.data.remote.HostClientPool
import app.hermes.companion.model.DeviceCommand
import app.hermes.companion.model.DeviceCred
import app.hermes.hands.client.HandsClient
import app.hermes.hands.client.HandsCompat
import app.hermes.hands.client.HandsConnection
import app.hermes.hands.client.HandsConnectionStore
import app.hermes.hands.client.HandsControl
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** What the device coordinator makes of the Hands link: honest control state, plain copy, version gate. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceNodeHandsLinkTest {
    private lateinit var server: MockWebServer
    private lateinit var app: CompanionApp
    private lateinit var credentials: DeviceCredStore
    private lateinit var hands: HandsClient
    private lateinit var sticky: StickyStore
    private val snakeCase = Regex("[a-z]+_[a-z_]+")

    @Before fun setup() {
        server = MockWebServer().also { it.start() }
        app = CompanionApp().apply {
            Application::class.java.getDeclaredMethod("attach", Context::class.java).apply { isAccessible = true }
                .invoke(this, RuntimeEnvironment.getApplication())
        }
        credentials = DeviceCredStore(app.getSharedPreferences("hands-link-test", 0))
        credentials.save(DeviceCred("phone-a", "paired-profile", "relay-secret", "https://lab.example"))
        val endpoint = server.url("/").toString().trimEnd('/')
        hands = HandsClient(object : HandsConnectionStore {
            override fun load() = HandsConnection(endpoint, "hands-secret")
            override fun save(connection: HandsConnection) = Unit
            override fun clear() = Unit
        }, endpointAllowed = { it == endpoint }, companionVersion = 10)
        sticky = StickyStore(app).apply { stayConnected = false; notifStreamEnabled = false }
    }
    @After fun teardown() { runCatching { server.shutdown() } }

    private fun node(scope: TestScope) = DeviceNodeCoordinator(app, HostClientPool(), credentials, sticky, scope.backgroundScope, hands).also {
        (DeviceNodeCoordinator::class.java.getDeclaredField("notifications").apply { isAccessible = true }.get(it) as HandsNotificationRelay).pause()
    }

    private fun status(armed: Boolean, extra: String = "") =
        MockResponse().setBody("""{"ok":true,"result":{"armed":$armed,"a11y_bound":true,"capabilities":["device.status"]$extra}}""")

    private fun readinessFields(node: DeviceNodeCoordinator): JSONObject {
        val fields = DeviceNodeCoordinator::class.java.getDeclaredMethod("deviceReadinessFields").apply { isAccessible = true }.invoke(node) as String
        return JSONObject("{" + fields.removePrefix(",") + "}")
    }

    @Test fun `a lost Hands is unknown, in plain words, and still not armed for the host`() = runTest {
        val node = node(this)
        server.enqueue(status(true)); hands.refresh()
        testScheduler.runCurrent()
        assertEquals(HandsControl.ON, node.state.value.externalHandsControl)
        server.shutdown()
        hands.refresh()
        testScheduler.runCurrent()
        val s = node.state.value
        assertEquals(HandsControl.UNKNOWN, s.externalHandsControl)
        assertFalse(s.externalHandsArmed)
        assertEquals("Companion can't reach Hands. Open Hands to start it.", s.externalHandsError)
        assertFalse(snakeCase.containsMatchIn(s.externalHandsError.orEmpty()))
    }

    @Test fun `the host is told unknown, additively, and armed stays false`() = runTest {
        val node = node(this)
        server.enqueue(status(true)); hands.refresh()
        server.shutdown(); hands.refresh()
        val fields = readinessFields(node)
        assertEquals("unknown", fields.getString("control_state"))
        assertFalse(fields.getBoolean("armed"))
        assertFalse(fields.getBoolean("hands_reachable"))
        assertTrue(fields.has("status_age_s"))
        // The keys the host already reads are all still there.
        listOf("a11y_bound", "screen_control_available", "privacy_active", "control_owner", "protected_packages").forEach { assertTrue(it, fields.has(it)) }
    }

    @Test fun `armed and disarmed read as on and off to the host`() = runTest {
        val node = node(this)
        server.enqueue(status(true)); hands.refresh()
        assertEquals("on", readinessFields(node).getString("control_state"))
        server.enqueue(status(false)); hands.refresh()
        assertEquals("off", readinessFields(node).getString("control_state"))
    }

    @Test fun `a newer Hands protocol asks for a Companion update and blocks forwarding`() = runTest {
        val node = node(this)
        server.enqueue(status(false, ""","protocol_version":2""")); hands.refresh()
        testScheduler.runCurrent()
        assertEquals(HandsCompat.UPDATE_COMPANION, node.state.value.externalHandsCompat)
        assertEquals("Update Companion to keep using phone control.", node.state.value.externalHandsError)
        val before = server.requestCount
        val result = node.forwardExternalCommand("https://lab.example", DeviceCommand("one", "device.snapshot", deviceId = "phone-a"))!!
        assertFalse(result.ok)
        assertEquals("hands_version_mismatch", result.errorCode)
        assertEquals("Update Companion to keep using phone control.", result.errorMessage)
        assertEquals("nothing may reach Hands", before, server.requestCount)
    }

    @Test fun `an older Hands asks for a Hands update`() = runTest {
        val node = node(this)
        server.enqueue(status(false, ""","protocol_version":0""")); hands.refresh()
        testScheduler.runCurrent()
        assertEquals("Update Hands to keep using phone control.", node.state.value.externalHandsError)
    }

    @Test fun `a Hands that does not say its version is not blocked`() = runTest {
        val node = node(this)
        server.enqueue(status(false)); hands.refresh()
        testScheduler.runCurrent()
        assertEquals(HandsCompat.UNKNOWN, node.state.value.externalHandsCompat)
        server.enqueue(MockResponse().setBody("""{"ok":true,"result":{"nodes":[]}}"""))
        assertTrue(node.forwardExternalCommand("https://lab.example", DeviceCommand("one", "device.snapshot", deviceId = "phone-a"))!!.ok)
    }
}
