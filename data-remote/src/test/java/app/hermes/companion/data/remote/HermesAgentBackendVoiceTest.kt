package app.hermes.companion.data.remote

import app.companion.backend.AgentCapabilities
import app.companion.backend.AgentConnection
import app.companion.backend.AgentCredentials
import app.companion.backend.AgentRuntime
import app.companion.backend.SampleBackend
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue

class HermesAgentBackendVoiceTest {
    @Test fun hermesHandshakeAdvertisesVoiceWithoutEnablingDeviceControl() = runBlocking<Unit> {
        withCapabilities { capabilities ->
            assertTrue(capabilities.voice)
            assertFalse(capabilities.device)
            assertFalse(capabilities.createBot)
            assertFalse(capabilities.nativeGroups)
        }
    }

    @Test fun hermesHandshakeAdvertisesVoiceWithoutQueryingHostAudioAvailability() = runBlocking<Unit> {
        // No host voice-conversation signal is required: Companion can use on-device speech.
        val requests = withCapabilities { capabilities ->
            assertTrue(capabilities.voice)
        }
        assertEquals(emptyList<String>(), requests.filter { it.startsWith("/api/audio/") })
    }

    private suspend fun withCapabilities(
        check: (AgentCapabilities) -> Unit,
    ): List<String> {
        val requests = ConcurrentLinkedQueue<String>()
        return MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    request.path?.let { requests.add(it) }
                    return when {
                        request.path == "/api/status" -> MockResponse().setBody("""{"auth_required":false,"version":"test"}""")
                        request.path == "/" -> MockResponse().setBody("<html></html>")
                        request.path == "/api/profiles" -> MockResponse().setBody("""{"profiles":[{"name":"knight"}]}""")
                        request.getHeader("Upgrade") == "websocket" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                webSocket.send("""{"method":"event","params":{"type":"gateway.ready","payload":{"heartbeat":false,"instance_id":"voice-test"}}}""")
                            }

                            override fun onMessage(webSocket: WebSocket, text: String) {
                                val id = Json.parseToJsonElement(text).jsonObject["id"]!!.jsonPrimitive.content
                                // Voice works independently of optional native bot/group management.
                                webSocket.send("""{"jsonrpc":"2.0","id":"$id","error":{"code":-32601,"message":"not supported"}}""")
                            }
                        })
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            val origin = server.url("/").toString().trimEnd('/')
            val pool = HostClientPool()
            val backend = HermesAgentBackend(AgentConnection("live", AgentRuntime.HERMES, "Hermes fixture", origin), pool, AgentCredentials(ByteArray(32)))
            try {
                check(backend.connect().capabilities)
                requests.toList()
            } finally {
                backend.close()
                pool.evict(origin)
            }
        }
    }

    @Test fun sampleHandshakeNeverAdvertisesLiveVoiceOrDeviceControl() = runBlocking<Unit> {
        SampleBackend().use { sample ->
            val capabilities = sample.connect().capabilities
            assertFalse(capabilities.voice)
            assertFalse(capabilities.device)
        }
    }
}
