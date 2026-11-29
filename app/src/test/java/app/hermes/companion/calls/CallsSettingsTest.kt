package app.hermes.companion.calls

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.hermes.companion.data.remote.CallsApi
import app.hermes.companion.data.remote.DashboardClient
import app.hermes.companion.domain.CallRecord
import app.hermes.companion.domain.CallTrigger
import app.hermes.companion.domain.QuietHours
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CallsSettingsTest {
    private val noon = 1_795_953_600_000L
    private lateinit var host: MockWebServer
    private lateinit var origin: String
    private lateinit var store: CallsStore
    private lateinit var settings: AppCallsSettings
    private lateinit var scope: CoroutineScope
    private val policies = CopyOnWriteArrayList<JSONObject>()
    private var testResponse: () -> MockResponse = { MockResponse().setBody("""{"ok":true,"invitation":{"id":"inv_${"a1".repeat(12)}"}}""") }
    private val rung = CopyOnWriteArrayList<String>()

    @Before fun setUp() {
        host = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.method == "POST" && request.path == "/companion/calls/policy" -> {
                        policies += JSONObject(request.body.readUtf8())
                        MockResponse().setBody("""{"ok":true,"known_agents":[{"profile":"writer","agent":"Writer","attempts":3}],
                            "known_schedules":[{"id":"nightly","profile":"coder","attempts":1}],"host_enabled":true}""")
                    }
                    request.method == "POST" && request.path == "/companion/calls/test" -> testResponse()
                    request.method == "POST" && request.path.orEmpty().endsWith("/state") -> MockResponse().setBody("""{"ok":true}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
            start()
        }
        origin = host.url("/").toString().trimEnd('/')
        val context = ApplicationProvider.getApplicationContext<Application>()
        store = CallsStore(context.getSharedPreferences("settings-${System.nanoTime()}", 0))
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = DashboardClient().apply { bindOrigin(origin); companionAuth = "dev_me:secret" }
        val calls = IncomingCalls(store, scope, object : CallNotifier {
            override fun showRinging(invitation: app.hermes.companion.domain.CallInvitation, nonce: String) { rung += "ring" }
            override fun cancelRinging() { rung += "cancel" }
            override fun showMissed(invitation: app.hermes.companion.domain.CallInvitation) {}
            override fun fullScreenAllowed() = true
            override fun notificationsAllowed() = true
        }, api = { CallsApi(client) }, deviceId = { "dev_me" }, inCall = { false }, dndActive = { false })
        val push = UnifiedPushCalls(store, object : PushPort {
            override fun useDistributor(onResult: (Boolean) -> Unit) = onResult(false)
            override fun register(instance: String) {}
            override fun unregister(instance: String) {}
        }, scope, api = { CallsApi(client) }, origins = { listOf(origin) }, onInvitation = { _, _ -> })
        settings = AppCallsSettings(store, calls, push, { listOf(origin) }, { "Lab" }, { origin to mapOf("coder" to "Coder") }, context, scope, clock = { noon })
    }

    @After fun tearDown() { scope.cancel(); host.shutdown() }

    private fun waitFor(block: () -> Boolean) = runBlocking { withTimeout(5_000) { while (!block()) delay(20) } }

    @Test fun callsAreOffAndTheTestCallIsUnavailableUntilTheUserTurnsThemOn() {
        val ui = settings.ui.value
        assertFalse(ui.enabled)
        assertFalse(ui.canTest)
        assertTrue(ui.history.isEmpty())
    }

    @Test fun theMasterSwitchIsWrittenToTheStoreAndSyncedToTheHost() {
        settings.setEnabled(true)
        assertTrue(store.policy().enabled)
        assertTrue(settings.ui.value.enabled)
        waitFor { policies.isNotEmpty() }
        assertTrue(policies.last().getBoolean("enabled"))
        settings.setEnabled(false)
        waitFor { policies.size >= 2 }
        assertFalse(policies.last().getBoolean("enabled"))
    }

    @Test fun anAgentSwitchIsPerHostAndTheHostIsToldOnlyWhatThisHostAllows() {
        settings.setEnabled(true)
        settings.setAgent(origin, "coder", true)
        waitFor { policies.any { it.getJSONObject("agents").has("coder") } }
        val sent = policies.last { it.getJSONObject("agents").has("coder") }
        assertTrue(sent.getJSONObject("agents").getJSONObject("coder").getBoolean("enabled"))
        assertTrue(sent.getJSONObject("agents").getJSONObject("coder").has("pause_cleared_at_ms"))
        val row = settings.ui.value.hosts.single().agents.first { it.profile == "coder" }
        assertTrue(row.on)
        assertEquals("Coder", row.name)
    }

    @Test fun agentsAndSchedulesTheHostSawAppearAsSwitchesThatAreOff() {
        settings.setEnabled(true)
        waitFor { settings.ui.value.hosts.firstOrNull()?.schedules?.isNotEmpty() == true }
        val row = settings.ui.value.hosts.single()
        val writer = row.agents.first { it.profile == "writer" }
        assertEquals("Writer", writer.name)
        assertFalse("a newly seen agent is never allowed until the user says so", writer.on)
        assertFalse(row.schedules.single { it.id == "nightly" }.on)
        assertEquals("Nightly", row.schedules.single { it.id == "nightly" }.name)
        assertFalse(store.policy().consentFor(origin).agents.contains("writer"))
    }

    @Test fun anAgentPausedAfterTwoMissesShowsWhenItResumes() {
        settings.setEnabled(true)
        settings.setAgent(origin, "coder", true)
        for (i in 0..1) store.record(CallRecord("m$i", origin, "coder", "coder", "x", CallTrigger.CHAT, noon - (3 - i) * 60_000L, "missed"))
        store.setAgent(origin, "coder", true, noon - 10 * 60_000L)  // the user's own re-enable was earlier than the misses
        settings.opened()
        waitFor { settings.ui.value.hosts.single().agents.first { it.profile == "coder" }.pausedUntilMs > 0 }
        assertEquals(noon - 2 * 60_000L + 24 * 3600_000L, settings.ui.value.hosts.single().agents.first { it.profile == "coder" }.pausedUntilMs)
        // Turning it off and on again is how the user resumes it, and only the phone can.
        settings.setAgent(origin, "coder", false)
        settings.setAgent(origin, "coder", true)
        assertEquals(0L, settings.ui.value.hosts.single().agents.first { it.profile == "coder" }.pausedUntilMs)
    }

    @Test fun quietHoursChangesArePersistedAndSynced() {
        settings.setQuiet(QuietHours(true, 23 * 60, 7 * 60 + 30))
        assertEquals(QuietHours(true, 23 * 60, 7 * 60 + 30), store.policy().quiet)
        waitFor { policies.isNotEmpty() }
        assertEquals("23:00", policies.last().getJSONObject("quiet_hours").getString("start"))
        assertEquals("07:30", policies.last().getJSONObject("quiet_hours").getString("end"))
    }

    @Test fun theTestCallReportsInPlainWordsWhatHappened() {
        settings.setEnabled(true)
        waitFor { settings.ui.value.canTest }
        fun testCall(): String { settings.sendTest(); waitFor { !settings.ui.value.testBusy }; return settings.ui.value.testNotice.orEmpty() }
        assertEquals("Your host is ringing this phone.", testCall())
        val expected = mapOf(
            "consent_off" to "Turn on incoming calls first.",
            "calls_disabled" to "Calls are switched off on this host.",
            "device_unreachable" to "Your host can't reach this phone right now. Open Companion and try again.",
            "rate_limited" to "Wait a moment before another test call.",
            "dnd" to "Do Not Disturb is on, so the call was held back.",
            "something_odd" to "The host couldn't ring this phone. Check the connection and try again.",
        )
        for ((code, words) in expected) {
            testResponse = { MockResponse().setResponseCode(403).setBody("""{"ok":false,"error":"$code"}""") }
            assertEquals(code, words, testCall())
        }
    }

    @Test fun historyRowsUsePlainOutcomeWords() {
        val rows = listOf(
            CallRecord("a", origin, "coder", "coder", "Deploy", CallTrigger.CHAT, noon - 1, "answered"),
            CallRecord("b", origin, "coder", "coder", "Deploy", CallTrigger.CHAT, noon - 2, "declined"),
            CallRecord("c", origin, "coder", "coder", "Deploy", CallTrigger.CHAT, noon - 3, "missed"),
            CallRecord("d", origin, "coder", "coder", "Deploy", CallTrigger.CHAT, noon - 4, "blocked", "quiet_hours", rang = false),
            CallRecord("e", origin, "coder", "coder", "Deploy", CallTrigger.CHAT, noon - 5, "blocked", "dnd", rang = false),
            CallRecord("f", origin, "coder", "coder", "Deploy", CallTrigger.CHAT, noon - 6, "blocked", "notifications_off", rang = false),
            CallRecord("g", origin, "coder", "coder", "Deploy", CallTrigger.CHAT, noon - 7, "failed", "speech", rang = true),
        )
        rows.forEach { store.record(it) }
        settings.clearHistory().also { rows.forEach { store.record(it) } }
        settings.opened()
        waitFor { settings.ui.value.history.size == 7 }
        assertEquals(listOf("Answered", "Declined", "Missed", "Held back: quiet hours", "Held back: Do Not Disturb", "Held back: notifications are off", "Couldn't connect"), settings.ui.value.history.map { it.outcome })
    }

    @Test fun clearingHistoryEmptiesTheList() {
        store.record(CallRecord("a", origin, "coder", "coder", "Deploy", CallTrigger.CHAT, noon, "answered"))
        settings.opened()
        waitFor { settings.ui.value.history.isNotEmpty() }
        settings.clearHistory()
        assertTrue(settings.ui.value.history.isEmpty())
        assertNull(store.history().firstOrNull())
    }

    @Test fun theNtfyServerIsASettingThatDefaultsToNone() {
        assertEquals("", settings.ui.value.pushServer)
        assertTrue(settings.ui.value.pushStatus.startsWith("Optional"))
        settings.setPushServer("https://ntfy.example.com/")
        assertEquals("https://ntfy.example.com", settings.ui.value.pushServer)
        assertTrue("no push app installed", settings.ui.value.pushStatus.startsWith("Install a push app"))
        settings.setPushServer("")
        assertEquals("", store.pushServer)
        assertTrue(settings.ui.value.pushStatus.startsWith("Optional"))
    }

    @Test fun aScheduleWithoutAHostNameIsShownReadablyNeverAsARawJobId() {
        assertEquals("Daily brief", scheduleTitle("daily-brief"))
        assertEquals("Nightly report job", scheduleTitle("nightly_report__job"))
        assertEquals("Abc123", scheduleTitle("abc123"))
        assertEquals("x", scheduleTitle("x").lowercase())
    }

    @Test fun fullScreenAccessIsReportedForTheLockScreen() {
        // Android 14 asks the user: Robolectric reports it as not allowed until granted.
        val access = settings.ui.value.fullScreen
        assertTrue(access == FullScreenAccess.NEEDS_PERMISSION || access == FullScreenAccess.ALLOWED)
    }
}
