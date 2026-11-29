package app.hermes.companion

import app.hermes.hands.client.HandsConnection
import app.hermes.hands.client.HandsConnectionStore
import app.hermes.hands.client.HandsEventStream
import app.hermes.hands.client.StreamHealth
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HandsEventBridgeTest {
    private lateinit var server: MockWebServer
    private lateinit var endpoint: String
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val notifications = AtomicInteger()
    private val healthChanges = AtomicInteger()
    private lateinit var stream: HandsEventStream
    private lateinit var bridge: HandsEventBridge

    @Before fun setup() {
        server = MockWebServer().also { it.start() }
        endpoint = server.url("/").toString().trimEnd('/')
        val store = object : HandsConnectionStore {
            override fun load() = HandsConnection(endpoint, "approved-secret")
            override fun save(connection: HandsConnection) = Unit
            override fun clear() = Unit
        }
        stream = HandsEventStream(store, endpointAllowed = { it == endpoint }, sleep = { delay(20) })
        bridge = HandsEventBridge(stream, scope, onNotification = { notifications.incrementAndGet() }, onHealthChange = { healthChanges.incrementAndGet() })
    }
    @After fun teardown() { bridge.stop(); scope.cancel(); runCatching { server.shutdown() } }

    private fun live(frames: String) = MockResponse().setHeader("Content-Type", "text/event-stream")
        .setBody("event: ready\ndata: {}\n\n$frames: hb\n\n").throttleBody(("event: ready\ndata: {}\n\n$frames").length.toLong(), 5, TimeUnit.SECONDS)

    private suspend fun until(what: String, check: () -> Boolean) {
        val limit = System.nanoTime() + 5_000_000_000
        while (!check()) { check(System.nanoTime() < limit) { "Timed out waiting for $what" }; delay(10) }
    }

    // The key a real Hands produces: it sends no app_version, so the protocol is a constant and only the tool list changes on an update.
    private val OLD_HANDS = "/1/" + setOf("device.status", "device.click").sorted().hashCode()
    private val UPDATED_HANDS = "/1/" + setOf("device.status", "device.click", "device.audio.route").sorted().hashCode()

    @Test fun `does nothing until it is wanted`() = runBlocking {
        bridge.sync(wanted = false, handsKey = OLD_HANDS)
        delay(200)
        assertEquals(0, server.requestCount)
        assertFalse(bridge.live.value)
    }

    @Test fun `a notification event nudges, and live is reported while the stream is open`() = runBlocking {
        server.enqueue(live("id: 4\nevent: notification\ndata: {\"secret\":\"body\"}\n\n"))
        bridge.sync(wanted = true, handsKey = OLD_HANDS)
        until("notification nudge") { notifications.get() == 1 }
        until("live") { bridge.live.value }
        assertTrue(healthChanges.get() >= 1)
        assertEquals("/v1/events?types=notification", requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)).path)
    }

    @Test fun `no longer wanted closes the stream and clears live`() = runBlocking {
        server.enqueue(live(""))
        bridge.sync(true, OLD_HANDS)
        until("live") { bridge.live.value }
        bridge.sync(false, OLD_HANDS)
        until("not live") { !bridge.live.value }
        until("stream closed") { stream.health.value == StreamHealth.OFF }
    }

    @Test fun `a refused token is not retried until the connection is reset`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        bridge.sync(true, OLD_HANDS)
        until("auth failure") { stream.health.value == StreamHealth.AUTH_FAILED }
        repeat(5) { bridge.sync(true, OLD_HANDS); delay(30) }
        assertEquals(1, server.requestCount)

        server.enqueue(live(""))
        bridge.reset()
        bridge.sync(true, OLD_HANDS)
        until("live again") { bridge.live.value }
        assertEquals(2, server.requestCount)
    }

    @Test fun `a Hands without events is retried only after Hands changes`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"ok":false}"""))
        bridge.sync(true, OLD_HANDS)
        until("not offered") { stream.health.value == StreamHealth.NOT_OFFERED }
        repeat(3) { bridge.sync(true, OLD_HANDS); delay(30) }
        assertEquals(1, server.requestCount)

        server.enqueue(live(""))
        bridge.sync(true, UPDATED_HANDS)
        until("live after update") { bridge.live.value }
        assertEquals(2, server.requestCount)
    }

    @Test fun `a missing route is retried on a timer even if Hands never changes`() = runBlocking {
        val timed = HandsEventBridge(stream, scope, onNotification = { notifications.incrementAndGet() }, onHealthChange = { healthChanges.incrementAndGet() },
            retryDelaysMs = listOf(150L, 150L))
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"ok":false}"""))
        timed.sync(true, OLD_HANDS)
        until("not offered") { stream.health.value == StreamHealth.NOT_OFFERED }
        server.enqueue(live(""))
        until("live after the timer") { timed.live.value }
        assertEquals(2, server.requestCount)
        timed.stop()
    }

    @Test fun `timer retries back off and stop when the stream is no longer wanted`() = runBlocking {
        val waits = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val timed = HandsEventBridge(stream, scope, onNotification = {}, onHealthChange = {},
            retryDelaysMs = listOf(10L, 20L, 40L), sleep = { waits += it; delay(10) })
        repeat(4) { server.enqueue(MockResponse().setResponseCode(401)) }
        timed.sync(true, OLD_HANDS)
        until("three timer waits") { waits.size >= 3 }
        assertEquals(listOf(10L, 20L, 40L), waits.take(3))
        timed.sync(false, OLD_HANDS)
        val count = server.requestCount
        delay(300)
        assertEquals("no retries once it is not wanted", count, server.requestCount)
    }
}
