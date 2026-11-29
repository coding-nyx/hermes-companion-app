package app.hermes.hands.client

import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Hands' `/v1/events` as the real server frames it: `event: ready`, then `id:/event:/data:` frames and `: heartbeat` comments. */
class HandsEventStreamTest {
    private lateinit var server: MockWebServer
    private lateinit var endpoint: String
    private var store: HandsConnectionStore? = null
    private val sleeps = mutableListOf<Long>()

    @Before fun setup() {
        server = MockWebServer().also { it.start() }
        endpoint = server.url("/").toString().trimEnd('/')
        store = Store(HandsConnection(endpoint, "approved-secret"))
    }
    @After fun teardown() { runCatching { server.shutdown() } }

    private fun stream() = HandsEventStream(store!!, endpointAllowed = { it == endpoint }, sleep = { sleeps += it })

    private fun sse(body: String) = MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body)
    /** Stays open (no end of stream) for a while after [content], so tests can look at a live connection. */
    private fun holdOpen(content: String) = sse(content + ": heartbeat\n\n").throttleBody(content.length.toLong(), 3, TimeUnit.SECONDS)
    private val ready = "event: ready\ndata: {}\n\n"
    private fun frame(id: Int, type: String, data: String = "{}") = "id: $id\nevent: $type\ndata: $data\n\n"

    private fun <T> within(block: suspend () -> T): T = runBlocking { withTimeout(15_000) { block() } }

    @Test fun `delivers events, drops payloads, and sends the token and type filter`() = within {
        server.enqueue(holdOpen(ready + ": heartbeat\n\n" + frame(7, "notification", """{"text":"secret body"}""") + frame(8, "battery")))
        val s = stream()
        val events = s.events(setOf("notification", "battery")).take(2).toList()
        assertEquals(listOf(HandsEvent(7, "notification"), HandsEvent(8, "battery")), events)
        val request = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("/v1/events?types=notification,battery", request.path)
        assertEquals("Bearer approved-secret", request.getHeader("Authorization"))
        assertEquals("text/event-stream", request.getHeader("Accept"))
        assertEquals(StreamHealth.OFF, s.health.value)
    }

    @Test fun `ready makes the stream live, and cancelling turns it off`() = within {
        server.enqueue(holdOpen(ready + frame(1, "screen")))
        val s = stream()
        var healthWhenEventArrived: StreamHealth? = null
        s.events().take(1).collect { healthWhenEventArrived = s.health.value }
        assertEquals(StreamHealth.LIVE, healthWhenEventArrived)
        assertEquals(StreamHealth.OFF, s.health.value)
    }

    @Test fun `a dropped stream reconnects after a short backoff`() = within {
        server.enqueue(sse(ready + frame(1, "notification")))
        server.enqueue(sse(ready + frame(2, "notification")))
        val got = stream().events().take(2).toList()
        assertEquals(listOf(1L, 2L), got.map { it.seq })
        assertTrue(server.requestCount >= 2)
        assertEquals(listOf(1_000L), sleeps.take(1))
    }

    @Test fun `a server that drops right after ready keeps backing off`() = within {
        repeat(4) { server.enqueue(sse(ready)) }
        server.enqueue(sse(ready + frame(9, "network")))
        // The clock never advances, so no stream is ever live for the 30 s needed to reset the backoff.
        val s = HandsEventStream(store!!, endpointAllowed = { it == endpoint }, sleep = { sleeps += it }, now = { 0L })
        assertEquals(9L, s.events().take(1).toList().single().seq)
        assertEquals(listOf(1_000L, 2_000L, 5_000L, 10_000L), sleeps.take(4))
    }

    @Test fun `a stream that stayed live resets the backoff`() = within {
        var clock = 0L
        server.enqueue(sse(ready))
        server.enqueue(sse(ready))
        server.enqueue(sse(ready + frame(5, "network")))
        // Each connection reads `ready` at the clock's current time and ends 31 s later.
        val s = HandsEventStream(store!!, endpointAllowed = { it == endpoint }, sleep = { sleeps += it },
            now = { clock.also { clock += 31_000 } })
        assertEquals(5L, s.events().take(1).toList().single().seq)
        assertEquals(listOf(1_000L, 1_000L), sleeps.take(2))
    }

    @Test fun `server errors back off further each time and recover`() = within {
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(sse(ready + frame(3, "network")))
        assertEquals(3L, stream().events().take(1).toList().single().seq)
        assertEquals(listOf(1_000L, 2_000L, 5_000L), sleeps.take(3))
    }

    @Test fun `a refused token ends the flow and is never retried`() = within {
        server.enqueue(MockResponse().setResponseCode(401))
        val s = stream()
        assertTrue(s.events().toList().isEmpty())
        assertEquals(StreamHealth.AUTH_FAILED, s.health.value)
        assertEquals(1, server.requestCount)
        assertTrue(sleeps.isEmpty())
    }

    @Test fun `a Hands without the route means poll instead`() = within {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"ok":false,"error":{"code":"not_found"}}"""))
        val s = stream()
        assertTrue(s.events().toList().isEmpty())
        assertEquals(StreamHealth.NOT_OFFERED, s.health.value)
        assertEquals(1, server.requestCount)
    }

    @Test fun `a JSON answer instead of a stream is not an event stream`() = within {
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"ok":true}"""))
        val s = stream()
        assertTrue(s.events().toList().isEmpty())
        assertEquals(StreamHealth.NOT_OFFERED, s.health.value)
    }

    @Test fun `without a connection nothing is requested`() = within {
        store = Store(null)
        val s = stream()
        assertTrue(s.events().toList().isEmpty())
        assertEquals(StreamHealth.OFF, s.health.value)
        assertEquals(0, server.requestCount)
    }

    @Test fun `a connection to another endpoint is refused before any request`() = within {
        val s = HandsEventStream(store!!, endpointAllowed = { false }, sleep = { sleeps += it })
        assertTrue(s.events().toList().isEmpty())
        assertEquals(0, server.requestCount)
    }

    private class Store(private var connection: HandsConnection?) : HandsConnectionStore {
        override fun load() = connection
        override fun save(connection: HandsConnection) { this.connection = connection }
        override fun clear() { connection = null }
    }
}
