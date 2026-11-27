package app.hermes.companion.data.remote

import app.companion.backend.AgentBot
import app.companion.backend.AgentConnection
import app.companion.backend.AgentCredentials
import app.companion.backend.AgentRuntime
import app.companion.backend.AgentThread
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue

/** Studio thread actions call the existing dashboard session endpoints and nothing else. */
class HermesAgentBackendThreadsTest {
    private val bot = AgentBot("knight", "Knight")

    @Test fun threadActionsAreAdvertisedAndUseTheSessionEndpoints() = runBlocking<Unit> {
        val rpc = ConcurrentLinkedQueue<String>()
        val rest = ConcurrentLinkedQueue<String>()
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    if (request.method in setOf("PATCH", "DELETE")) rest += "${request.method} ${path.substringBefore('?')} ${request.body.readUtf8()}"
                    return when {
                        path == "/api/status" -> MockResponse().setBody("""{"auth_required":false,"version":"test"}""")
                        path == "/" -> MockResponse().setBody("<html></html>")
                        path == "/api/profiles" -> MockResponse().setBody("""{"profiles":[{"name":"knight"}]}""")
                        request.method == "PATCH" -> MockResponse().setBody("""{"title":"Renamed on host","pinned":true}""")
                        request.method == "DELETE" -> MockResponse().setBody("""{"ok":true}""")
                        request.getHeader("Upgrade") == "websocket" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                webSocket.send("""{"method":"event","params":{"type":"gateway.ready","payload":{"heartbeat":false,"instance_id":"threads-test"}}}""")
                            }
                            override fun onMessage(webSocket: WebSocket, text: String) {
                                val root = Json.parseToJsonElement(text).jsonObject
                                val id = root["id"]!!.jsonPrimitive.content
                                val method = root["method"]!!.jsonPrimitive.content
                                rpc += method
                                if (method == "session.create") webSocket.send("""{"jsonrpc":"2.0","id":"$id","result":{"session_id":"live-9","stored_session_id":"stored-9","info":{"profile_name":"knight"}}}""")
                                else webSocket.send("""{"jsonrpc":"2.0","id":"$id","error":{"code":-32601,"message":"not supported"}}""")
                            }
                        })
                        // The host's own route-missing answer: an older Hermes with no mutation-snapshot route.
                        else -> MockResponse().setResponseCode(404).setBody("""{"detail":"Not Found"}""")
                    }
                }
            }
            val origin = server.url("/").toString().trimEnd('/')
            val pool = HostClientPool()
            val backend = HermesAgentBackend(AgentConnection("live", AgentRuntime.HERMES, "Hermes fixture", origin), pool, AgentCredentials(ByteArray(32)))
            try {
                assertTrue(backend.connect().capabilities.threadActions)
                val fresh = backend.newThread(bot)
                assertEquals("stored-9", fresh.id)
                assertEquals("knight", fresh.botId)
                assertEquals("New chat", fresh.title)
                assertTrue("session.create" in rpc)
                val thread = AgentThread("stored-9", "knight", "New chat")
                assertEquals("Renamed on host", backend.rename(thread, "Release notes").title)
                assertTrue(backend.pin(thread, true).pinned)
                backend.delete(thread)
                val calls = rest.toList()
                assertEquals(3, calls.size)
                // This fixture host has no mutation-snapshot route (an older Hermes), so the writes go unfenced;
                // the body now names the profile as the host's rename route reads it from there.
                assertEquals("PATCH /api/sessions/stored-9 {\"title\":\"Release notes\",\"profile\":\"knight\"}", calls[0])
                assertEquals("PATCH /api/sessions/stored-9 {\"pinned\":true,\"profile\":\"knight\"}", calls[1])
                assertTrue(calls[2].startsWith("DELETE /api/sessions/stored-9"))
                // Group chats are host-scheduled and never go through the session endpoints.
                val group = AgentThread("g", "g", "Group", group = true)
                assertTrue(runCatching { backend.delete(group) }.isFailure)
                assertEquals(3, rest.size)
            } finally {
                backend.close()
                pool.evict(origin)
            }
        }
    }
}
