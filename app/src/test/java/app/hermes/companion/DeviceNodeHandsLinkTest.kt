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
import app.hermes.hands.client.HandsEventStream
import app.hermes.hands.client.HandsLinkCopy
import app.hermes.hands.client.StreamHealth
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.RecordedRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        events = HandsEventStream(object : HandsConnectionStore {
            override fun load() = HandsConnection(endpoint, "hands-secret")
            override fun save(connection: HandsConnection) = Unit
            override fun clear() = Unit
        }, endpointAllowed = { it == endpoint }, sleep = { kotlinx.coroutines.delay(20) })
    }
    @After fun teardown() { runCatching { server.shutdown() } }

    private lateinit var events: HandsEventStream
    private fun node(scope: TestScope) = DeviceNodeCoordinator(app, HostClientPool(), credentials, sticky, scope.backgroundScope, hands, events).also {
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
        assertEquals(HandsControl.ON, s.externalHandsLastKnownControl)
        assertTrue(s.externalHandsLastStatusAtMs != null)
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
        mismatch() // the status re-read made before the command is refused
        val result = node.forwardExternalCommand("https://lab.example", DeviceCommand("one", "device.snapshot", deviceId = "phone-a"))!!
        assertFalse(result.ok)
        assertEquals("hands_version_mismatch", result.errorCode)
        assertEquals("Update Companion to keep using phone control.", result.errorMessage)
        assertEquals("only the status re-read may reach Hands, never the command", before + 1, server.requestCount)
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

    private fun mismatch() { server.enqueue(status(false, ""","protocol_version":2""")); }

    @Test fun `stopping is allowed during a version mismatch, arming and renewing are not`() = runTest {
        val node = node(this)
        mismatch(); hands.refresh(); testScheduler.runCurrent()
        assertEquals(HandsCompat.UPDATE_COMPANION, hands.state.value.compat)
        node.clock = { 100_000L }
        mismatch() // one status re-read happens before the first refusal; later ones within ten seconds do not
        val renew = node.forwardExternalCommand("https://lab.example", DeviceCommand("r", "device.arm.renew", deviceId = "phone-a"))!!
        assertEquals("hands_version_mismatch", renew.errorCode)
        val before = server.requestCount
        val arm = node.forwardExternalCommand("https://lab.example", DeviceCommand("a", "device.arm", deviceId = "phone-a"))!!
        assertEquals("hands_version_mismatch", arm.errorCode)
        val keepOn = node.forwardExternalCommand("https://lab.example",
            DeviceCommand("k", "device.display.keep_awake", """{"action":"set","enabled":true}""", deviceId = "phone-a"))!!
        assertEquals("hands_version_mismatch", keepOn.errorCode)
        assertEquals("blocked commands must not reach Hands", before, server.requestCount)

        server.enqueue(MockResponse().setBody("""{"ok":true,"result":{"armed":false}}"""))
        val stop = node.forwardExternalCommand("https://lab.example", DeviceCommand("s", "device.agent_screen.stop", deviceId = "phone-a"))!!
        assertTrue(stop.ok)
        server.enqueue(MockResponse().setBody("""{"ok":true,"result":{"enabled":false}}"""))
        val keepOff = node.forwardExternalCommand("https://lab.example",
            DeviceCommand("o", "device.display.keep_awake", """{"action":"set","enabled":false}""", deviceId = "phone-a"))!!
        assertTrue(keepOff.ok)
        // disarm is let through to Hands too; with no lease of ours Hands' client refuses it for that reason, not for the version.
        val disarm = node.forwardExternalCommand("https://lab.example", DeviceCommand("d", "device.disarm", """{"lease_id":"x"}""", deviceId = "phone-a"))!!
        assertFalse(disarm.errorCode == "hands_version_mismatch")
    }

    @Test fun `a mismatch is re-read before it blocks, at most every ten seconds`() = runTest {
        val node = node(this)
        var now = 100_000L
        node.clock = { now }
        mismatch(); hands.refresh(); testScheduler.runCurrent()

        // Hands was updated meanwhile: the re-read clears the update state and the command goes through.
        server.enqueue(status(false, ""","protocol_version":1"""))
        server.enqueue(MockResponse().setBody("""{"ok":true,"result":{"nodes":[]}}"""))
        assertTrue(node.forwardExternalCommand("https://lab.example", DeviceCommand("one", "device.snapshot", deviceId = "phone-a"))!!.ok)
        assertEquals(HandsCompat.COMPATIBLE, hands.state.value.compat)
        assertNull(node.state.value.externalHandsError.takeIf { it?.startsWith("Update") == true })

        // Mismatch again: the first check after it re-reads, a second one within ten seconds does not.
        mismatch(); hands.refresh(); testScheduler.runCurrent()
        now += 11_000
        mismatch()
        assertEquals("hands_version_mismatch", node.forwardExternalCommand("https://lab.example", DeviceCommand("two", "device.snapshot", deviceId = "phone-a"))!!.errorCode)
        val afterFirst = server.requestCount
        now += 1_000
        assertEquals("hands_version_mismatch", node.forwardExternalCommand("https://lab.example", DeviceCommand("three", "device.snapshot", deviceId = "phone-a"))!!.errorCode)
        assertEquals("no second re-read inside ten seconds", afterFirst, server.requestCount)
        now += 10_000
        server.enqueue(status(false, ""","protocol_version":1"""))
        server.enqueue(MockResponse().setBody("""{"ok":true,"result":{"nodes":[]}}"""))
        assertTrue(node.forwardExternalCommand("https://lab.example", DeviceCommand("four", "device.snapshot", deviceId = "phone-a"))!!.ok)
    }

    @Test fun `the event stream stops as soon as forwarding is turned off`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path.orEmpty().startsWith("/v1/events"))
                    MockResponse().setHeader("Content-Type", "text/event-stream")
                        .setBody("event: ready\ndata: {}\n\n: hb\n\n").throttleBody(24, 5, TimeUnit.SECONDS)
                else MockResponse().setResponseCode(500)
        }
        sticky.notifStreamOrigin = "https://lab.example"
        sticky.setNotifStreamProfile("https://lab.example", "assistant")
        val node = node(this)
        hands.refresh()  // configured and readable; the dispatcher answers status with 500 so control stays unknown, which is fine here
        node.setNotifStreamEnabled(true, deferLaneRefresh = true)
        withContext(Dispatchers.Default) { awaitHealth(StreamHealth.LIVE) }
        node.setNotifStreamEnabled(false, deferLaneRefresh = true)
        withContext(Dispatchers.Default) { awaitHealth(StreamHealth.OFF) }
        node.pauseForBackgroundLimit()
        assertEquals(StreamHealth.OFF, events.health.value)
    }

    @Test fun `disconnect asks Hands to revoke this phone, and says so when Hands could not`() = runTest {
        val actions = java.util.concurrent.CopyOnWriteArrayList<String>()
        var revokeAnswer = """{"ok":true,"result":{"revoked":true}}"""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/v1/status") return status(false)
                val action = JSONObject(request.body.readUtf8()).getString("action")
                actions += action
                return MockResponse().setBody(if (action == "device.client.revoke_self") revokeAnswer else """{"ok":true,"result":{"armed":false}}""")
            }
        }
        val node = node(this)
        val notice = kotlinx.coroutines.CompletableDeferred<String>()
        backgroundScope.launch(Dispatchers.Unconfined) { notice.complete(node.errors.first()) }
        node.disconnectExternalHands()
        withContext(Dispatchers.Default) {
            val until = System.nanoTime() + 8_000_000_000
            while ("device.client.revoke_self" !in actions) { check(System.nanoTime() < until) { "no revoke, saw $actions" }; kotlinx.coroutines.delay(20) }
        }
        assertEquals(listOf("device.disarm", "device.client.revoke_self"), actions.toList())
        // Hands answered, so nothing needs saying.
        assertFalse(notice.isCompleted)

        // The same on a Hands that cannot remove it: the person is told where to do it.
        revokeAnswer = """{"ok":false,"error":{"code":"unsupported_action","message":"x"}}"""
        actions.clear()
        node.disconnectExternalHands()
        withContext(Dispatchers.Default) { kotlinx.coroutines.withTimeout(8_000) { notice.await() } }
        assertEquals(HandsLinkCopy.DISCONNECT_LEFT_ACCESS, notice.getCompleted())
        assertFalse(snakeCase.containsMatchIn(notice.getCompleted()))
    }

    private suspend fun TestScope.disconnectNotice(prepare: () -> Unit): String {
        val node = node(this)
        val notice = kotlinx.coroutines.CompletableDeferred<String>()
        backgroundScope.launch(Dispatchers.Unconfined) { notice.complete(node.errors.first()) }
        prepare()
        node.disconnectExternalHands()
        return withContext(Dispatchers.Default) { kotlinx.coroutines.withTimeout(8_000) { notice.await() } }
    }

    @Test fun `disconnect says so plainly when Hands had already removed this phone`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(401)
                .setBody("""{"ok":false,"error":{"code":"unauthorized","message":"x"}}""")
        }
        val text = disconnectNotice {}
        assertEquals(HandsLinkCopy.DISCONNECT_ALREADY_REMOVED, text)
        assertFalse(snakeCase.containsMatchIn(text))
    }

    @Test fun `disconnect warns when Hands cannot be reached to remove access`() = runTest {
        val text = disconnectNotice { server.shutdown() }
        assertEquals(HandsLinkCopy.DISCONNECT_LEFT_ACCESS, text)
    }

    @Test fun `disconnect tells the person Hands refused the request and keeps the connection`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(403)
                .setBody("""{"ok":false,"error":{"code":"forbidden","message":"x"}}""")
        }
        val text = disconnectNotice {}
        assertEquals(HandsLinkCopy.DISCONNECT_REFUSED, text)
        assertFalse(snakeCase.containsMatchIn(text))
    }

    @Test fun `disconnect refuses, with its own copy, while control is still on`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(500).setBody("oops")
        }
        assertEquals(HandsLinkCopy.DISCONNECT_BLOCKED, disconnectNotice {})
    }

    private suspend fun awaitHealth(expected: StreamHealth) {
        val until = System.nanoTime() + 8_000_000_000
        while (events.health.value != expected) {
            check(System.nanoTime() < until) { "stream health was ${events.health.value}, wanted $expected" }
            kotlinx.coroutines.delay(20)
        }
    }
}
