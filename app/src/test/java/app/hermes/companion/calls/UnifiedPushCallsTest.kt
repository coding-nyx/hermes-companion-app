package app.hermes.companion.calls

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.hermes.companion.data.remote.CallsApi
import app.hermes.companion.data.remote.DashboardClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
class UnifiedPushCallsTest {
    private lateinit var host: MockWebServer
    private lateinit var origin: String
    private lateinit var store: CallsStore
    private lateinit var scope: CoroutineScope
    private lateinit var push: UnifiedPushCalls
    private val registered = CopyOnWriteArrayList<JSONObject>()
    private val calls = CopyOnWriteArrayList<String>()
    private val invited = CopyOnWriteArrayList<Pair<String, String>>()
    private var distributor = true
    private val id = "inv_" + "a1".repeat(12)

    @Before fun setUp() {
        host = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path == "/companion/calls/push") registered += JSONObject(request.body.readUtf8())
                    return MockResponse().setBody("""{"ok":true}""")
                }
            }
            start()
        }
        origin = host.url("/").toString().trimEnd('/')
        store = CallsStore(ApplicationProvider.getApplicationContext<Application>().getSharedPreferences("push-${System.nanoTime()}", 0))
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = DashboardClient().apply { bindOrigin(origin); companionAuth = "dev_me:secret" }
        push = UnifiedPushCalls(store, object : PushPort {
            override fun useDistributor(onResult: (Boolean) -> Unit) { calls += "use"; onResult(distributor) }
            override fun register(instance: String) { calls += "register:$instance" }
            override fun unregister(instance: String) { calls += "unregister:$instance" }
        }, scope, api = { CallsApi(client) }, origins = { listOf(origin, "http://second:9120") }, onInvitation = { o, i -> invited += o to i })
    }

    @After fun tearDown() { scope.cancel(); host.shutdown() }

    private fun waitFor(block: () -> Boolean) = runBlocking { withTimeout(5_000) { while (!block()) delay(20) } }

    @Test fun withoutAServerCallPushIsOffAndTouchesNothing() {
        assertEquals(CallPushState.OFF, push.state.value)
        push.refresh()
        assertEquals(emptyList<String>(), calls.toList())
        assertEquals(CallPushState.OFF, push.state.value)
        assertTrue(registered.isEmpty())
    }

    @Test fun aServerPlusAPushAppRegistersAndAnEndpointOnThatServerReachesTheHost() {
        push.setServer("https://ntfy.example.com")
        assertEquals(listOf("use", "register:calls"), calls.toList())
        assertEquals(CallPushState.CONNECTING, push.state.value)
        push.onEndpoint("https://ntfy.example.com/upAbC123")
        assertEquals(CallPushState.READY, push.state.value)
        waitFor { registered.isNotEmpty() }
        assertEquals("unifiedpush", registered.first().getString("kind"))
        assertEquals("https://ntfy.example.com/upAbC123", registered.first().getString("endpoint"))
        assertEquals("https://ntfy.example.com/upAbC123", store.pushEndpoint)
    }

    @Test fun anEndpointOnAnotherServerIsRefusedAndNeverSentToAHost() {
        push.setServer("https://ntfy.example.com")
        push.onEndpoint("https://evil.example.org/up1")
        assertEquals(CallPushState.REFUSED, push.state.value)
        assertEquals("", store.pushEndpoint)
        assertTrue(calls.contains("unregister:calls"))
        runBlocking { delay(200) }
        assertTrue(registered.isEmpty())
        assertTrue(push.statusText().contains("isn't on your server"))
    }

    @Test fun withoutAPushAppTheStatusSaysWhatToInstall() {
        distributor = false
        push.setServer("https://ntfy.example.com")
        assertEquals(CallPushState.NEEDS_APP, push.state.value)
        assertTrue(push.statusText().startsWith("Install a push app"))
        assertFalse(calls.contains("register:calls"))
    }

    @Test fun anUnusableServerTurnsItOffInPlainWords() {
        push.setServer("http://ntfy.example.com")  // cleartext over the internet
        assertEquals(CallPushState.OFF, push.state.value)
        assertTrue(push.statusText().contains("isn't usable"))
        assertTrue(calls.isEmpty() || !calls.contains("register:calls"))
    }

    @Test fun clearingTheServerUnregistersAndTellsTheHostToStop() {
        push.setServer("https://ntfy.example.com")
        push.onEndpoint("https://ntfy.example.com/up1")
        waitFor { registered.isNotEmpty() }
        registered.clear()
        push.setServer("")
        assertEquals(CallPushState.OFF, push.state.value)
        assertEquals("", store.pushEndpoint)
        waitFor { registered.isNotEmpty() }
        assertEquals("""{"kind":"none"}""", registered.first().toString())
        assertTrue(calls.contains("unregister:calls"))
    }

    @Test fun thePushAppDroppingUsTellsTheHostAndShowsWhatToDo() {
        push.setServer("https://ntfy.example.com")
        push.onEndpoint("https://ntfy.example.com/up1")
        waitFor { registered.isNotEmpty() }
        registered.clear()
        push.onUnregistered()
        assertEquals(CallPushState.NEEDS_APP, push.state.value)
        waitFor { registered.isNotEmpty() }
        assertEquals("none", registered.first().getString("kind"))
    }

    @Test fun onlyAWellFormedInvitationIdFromAPushIsHandedToEveryPairedHost() {
        push.onMessage("""{"type":"call.invite","id":"$id"}""".toByteArray())
        waitFor { invited.size == 2 }
        assertEquals(setOf(origin to id, "http://second:9120" to id), invited.toSet())
        invited.clear()
        push.onMessage("""{"type":"call.invite","id":"inv_../../etc"}""".toByteArray())
        push.onMessage("""{"type":"other","id":"$id"}""".toByteArray())
        push.onMessage("garbage".toByteArray())
        runBlocking { delay(200) }
        assertTrue(invited.isEmpty())
    }

    @Test fun registeringWithAHostDoesNothingUntilAnEndpointIsReady() {
        runBlocking { push.registerWith(origin) }
        push.setServer("https://ntfy.example.com")
        runBlocking { push.registerWith(origin) }
        assertTrue("connecting is not ready", registered.isEmpty())
        push.onEndpoint("https://ntfy.example.com/up1")
        waitFor { registered.isNotEmpty() }  // onEndpoint tells every paired host by itself
        registered.clear()
        runBlocking { push.registerWith(origin) }
        assertEquals(1, registered.size)
    }
}
