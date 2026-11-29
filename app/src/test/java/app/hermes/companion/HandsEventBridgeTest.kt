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

    @Test fun `does nothing until it is wanted`() = runBlocking {
        bridge.sync(wanted = false, handsKey = "1/1")
        delay(200)
        assertEquals(0, server.requestCount)
        assertFalse(bridge.live.value)
    }

    @Test fun `a notification event nudges, and live is reported while the stream is open`() = runBlocking {
        server.enqueue(live("id: 4\nevent: notification\ndata: {\"secret\":\"body\"}\n\n"))
        bridge.sync(wanted = true, handsKey = "1/1")
        until("notification nudge") { notifications.get() == 1 }
        until("live") { bridge.live.value }
        assertTrue(healthChanges.get() >= 1)
        assertEquals("/v1/events?types=notification", requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)).path)
    }

    @Test fun `no longer wanted closes the stream and clears live`() = runBlocking {
        server.enqueue(live(""))
        bridge.sync(true, "1/1")
        until("live") { bridge.live.value }
        bridge.sync(false, "1/1")
        until("not live") { !bridge.live.value }
        until("stream closed") { stream.health.value == StreamHealth.OFF }
    }

    @Test fun `a refused token is not retried until the connection is reset`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        bridge.sync(true, "1/1")
        until("auth failure") { stream.health.value == StreamHealth.AUTH_FAILED }
        repeat(5) { bridge.sync(true, "1/1"); delay(30) }
        assertEquals(1, server.requestCount)

        server.enqueue(live(""))
        bridge.reset()
        bridge.sync(true, "1/1")
        until("live again") { bridge.live.value }
        assertEquals(2, server.requestCount)
    }

    @Test fun `a Hands without events is retried only after Hands changes`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"ok":false}"""))
        bridge.sync(true, "1.0/1")
        until("not offered") { stream.health.value == StreamHealth.NOT_OFFERED }
        repeat(3) { bridge.sync(true, "1.0/1"); delay(30) }
        assertEquals(1, server.requestCount)

        server.enqueue(live(""))
        bridge.sync(true, "1.1/1")
        until("live after update") { bridge.live.value }
        assertEquals(2, server.requestCount)
    }
}
