package app.hermes.companion

import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import app.hermes.companion.calls.AndroidCallNotifier
import app.hermes.companion.calls.CallNotifier
import app.hermes.companion.calls.CallsRuntime
import app.hermes.companion.calls.CallsRuntimeTestHook
import app.hermes.companion.calls.CallsStore
import app.hermes.companion.calls.IncomingCallActivity
import app.hermes.companion.calls.IncomingCalls
import app.hermes.companion.data.remote.CallsApi
import app.hermes.companion.data.remote.DashboardClient
import app.hermes.companion.domain.CallInvitation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * The real call screen, started from the real notification intents after a "process restart": it must not ring again, must keep the
 * notification's own nonce working, runs the checks again on Answer, and must not say who is calling over a locked screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h780dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IncomingCallActivityTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val me = "dev_me"
    private val id = "inv_" + "a1".repeat(12)
    private val now = AtomicLong(1_795_953_600_000L)
    private lateinit var host: MockWebServer
    private lateinit var origin: String
    private lateinit var scope: CoroutineScope
    private lateinit var store: CallsStore
    private val log = CopyOnWriteArrayList<String>()
    private val reports = CopyOnWriteArrayList<JSONObject>()
    private val nonces = ConcurrentHashMap<String, String>()
    private val context: Context = ApplicationProvider.getApplicationContext()

    private class FakeNotifier(val log: MutableList<String>, val nonces: MutableMap<String, String>) : CallNotifier {
        override fun showRinging(invitation: CallInvitation, nonce: String) { log += "ring"; nonces[invitation.id] = nonce }
        override fun cancelRinging() { log += "cancel" }
        override fun showMissed(invitation: CallInvitation) { log += "missed" }
        override fun notificationsAllowed() = true
        override fun fullScreenAllowed() = true
    }

    private fun newCalls(): IncomingCalls {
        val client = DashboardClient().apply { bindOrigin(origin); companionAuth = "$me:secret" }
        return IncomingCalls(store, scope, FakeNotifier(log, nonces), api = { CallsApi(client, clock = { now.get() }) }, deviceId = { me },
            inCall = { false }, dndActive = { false }, clock = { now.get() }, utcOffsetMinutes = { 0 })
    }

    private fun install(calls: IncomingCalls) {
        CallsRuntimeTestHook.override = object : CallsRuntime {
            override val store = this@IncomingCallActivityTest.store
            override val calls = calls
            override val launchNonce = "launch-nonce"
        }
    }

    @Before fun setUp() {
        host = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.method == "GET" && request.path.orEmpty().startsWith("/companion/calls/inv_") -> MockResponse().setBody(
                        """{"ok":true,"now":${now.get()},"invitation":{"id":"$id","device_id":"$me","profile":"coder","agent":"coder","session_id":"sess-1",
                        "reason":"Deploy is blocked","context":"","urgency":"normal","trigger":"chat","state":"ringing","created_at":${now.get()},
                        "expires_at":${now.get() + 45_000},"ring_seconds":45,"max_call_seconds":1200}}""")
                    request.method == "POST" && request.path.orEmpty().endsWith("/state") -> { reports += JSONObject(request.body.readUtf8()); MockResponse().setBody("""{"ok":true}""") }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            start()
        }
        origin = host.url("/").toString().trimEnd('/')
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        store = CallsStore(context.getSharedPreferences("activity-${System.nanoTime()}", 0))
        store.setEnabled(true); store.setAgent(origin, "coder", true, 1L); store.setQuiet(app.hermes.companion.domain.QuietHours(false))
        shadowOf(context as Application).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
    }

    @After fun tearDown() { CallsRuntimeTestHook.override = null; scope.cancel(); host.shutdown() }

    /** A ring that was posted by a process that has since died: its notification intents, and the store they live in. */
    private fun ringThenDie(): Intent {
        val before = newCalls()
        runBlocking { before.onNotice(origin, id) }
        assertEquals(id, before.ringing.value?.id)
        val notification = AndroidCallNotifier(context, nonce = { "unused" }).buildRinging(before.ringing.value!!, nonces.getValue(id))
        reports.clear(); log.clear()
        return shadowOf(notification.actions.first { it.title.toString() == "Answer" }.actionIntent).savedIntent
    }

    private fun waitFor(what: String, block: () -> Boolean) {
        val end = System.currentTimeMillis() + 8_000
        while (!block()) {
            check(System.currentTimeMillis() < end) { "timed out: $what" }
            shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(25)
        }
    }

    @Test fun aColdAnswerThroughTheRealActivityDoesNotRingAgainAndHandsTheCallToTheApp() {
        val answer = ringThenDie()
        val afterRestart = newCalls()
        install(afterRestart)
        ActivityScenario.launch<IncomingCallActivity>(answer).use {
            waitFor("answered") { reports.any { r -> r.getString("state") == "answered" } }
            assertEquals(id, afterRestart.answeredCall()?.id)
            assertFalse("no second ring, no new nonce", log.contains("ring"))
            waitFor("main activity started") { shadowOf(context as Application).peekNextStartedActivity() != null }
            val started = shadowOf(context as Application).nextStartedActivity
            assertNotNull(started)
            assertEquals(IncomingCallActivity.ACTION_ANSWER_CALL, started.action)
            assertEquals("launch-nonce", started.getStringExtra(MainActivity.EXTRA_NONCE))
            assertEquals(id, started.getStringExtra(IncomingCallActivity.EXTRA_ID))
            assertFalse("the answered ring's buttons are spent", store.nonceValid(id, nonces.getValue(id)))
        }
    }

    @Test fun aColdAnswerRunsEveryCheckAgainSoConsentTurnedOffWhileAwayEndsIt() {
        val answer = ringThenDie()
        store.setEnabled(false)
        install(newCalls())
        ActivityScenario.launch<IncomingCallActivity>(answer).use {
            waitFor("screen says ended") { runCatching { rule.onNodeWithTag("call.message").assertTextEquals("This call has ended.") }.isSuccess }
            assertTrue("nothing was answered", reports.none { r -> r.getString("state") == "answered" })
            assertNull(shadowOf(context as Application).nextStartedActivity)
        }
    }

    @Test fun anIntentWithTheWrongNonceNeverOpensTheScreenOrTouchesTheHost() {
        val answer = ringThenDie()
        install(newCalls())
        val forged = Intent(answer).putExtra("invitation_nonce", "00".repeat(16))
        ActivityScenario.launch<IncomingCallActivity>(forged).use { scenario ->
            assertEquals(androidx.lifecycle.Lifecycle.State.DESTROYED, scenario.state)
        }
        assertTrue(reports.isEmpty())
        assertNull(shadowOf(context as Application).nextStartedActivity)
    }

    private fun ringIntentWhileLocked(locked: Boolean): Intent {
        shadowOf(context.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(locked)
        val answer = ringThenDie()
        return Intent(answer).setAction(IncomingCallActivity.RING)
    }

    @Test fun overALockedScreenItSaysOnlyThatACallIsComing() {
        val ring = ringIntentWhileLocked(true)
        install(newCalls())
        ActivityScenario.launch<IncomingCallActivity>(ring).use {
            waitFor("ring shown") { runCatching { rule.onNodeWithTag("call.countdown").assertExists() }.isSuccess }
            rule.onNodeWithTag("call.kicker").assertTextEquals("Incoming call")
            rule.onNodeWithTag("call.agent").assertTextEquals("Hermes")
            rule.onNodeWithTag("call.subtitle").assertTextEquals("Unlock to see who is calling")
            rule.onNodeWithTag("call.reason").assertDoesNotExist()
            rule.onNodeWithTag("call.answer").assertExists()
        }
    }

    @Test fun onceUnlockedTheAgentAndTheReasonAppear() {
        val ring = ringIntentWhileLocked(false)
        install(newCalls())
        ActivityScenario.launch<IncomingCallActivity>(ring).use {
            waitFor("details shown") { runCatching { rule.onNodeWithTag("call.reason").assertTextEquals("Deploy is blocked") }.isSuccess }
            rule.onNodeWithTag("call.agent").assertTextEquals("coder")
        }
    }
}
