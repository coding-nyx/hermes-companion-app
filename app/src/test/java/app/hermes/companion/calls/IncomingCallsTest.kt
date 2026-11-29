package app.hermes.companion.calls

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.hermes.companion.data.remote.CallsApi
import app.hermes.companion.data.remote.DashboardClient
import app.hermes.companion.domain.CallInvitation
import app.hermes.companion.domain.HostCallConsent
import app.hermes.companion.domain.QuietHours
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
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
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
class IncomingCallsTest {
    private val me = "dev_me"
    private val noon = 1_795_953_600_000L // 2026-11-29 12:00 UTC
    private val now = AtomicLong(noon)
    private lateinit var host: MockWebServer
    private lateinit var origin: String
    private lateinit var store: CallsStore
    private lateinit var prefs: android.content.SharedPreferences
    private lateinit var calls: IncomingCalls
    private lateinit var scope: CoroutineScope
    private val notices = CopyOnWriteArrayList<String>()
    private val reports = CopyOnWriteArrayList<Pair<String, JSONObject>>()
    @Volatile private var inCall = false
    @Volatile private var dnd = false
    @Volatile private var ended = 0
    @Volatile private var connectingFlag = false
    @Volatile private var testId = id(1)
    @Volatile private var stateDelayMs = 0L
    /** What the fake host answers for GET /companion/calls/{id}. */
    private var invitationJson: (String) -> String = { id -> invitation(id) }

    @Volatile private var notificationsOn = true
    private val nonces = java.util.concurrent.ConcurrentHashMap<String, String>()

    private inner class FakeNotifier(val log: MutableList<String>) : CallNotifier {
        override fun notificationsAllowed() = notificationsOn
        override fun showRinging(invitation: CallInvitation, nonce: String) { log += "ring:${invitation.id}"; nonces[invitation.id] = nonce }
        override fun cancelRinging() { log += "cancel" }
        override fun showMissed(invitation: CallInvitation) { log += "missed:${invitation.id}" }
        override fun fullScreenAllowed() = true
    }

    private fun id(n: Int) = "inv_" + n.toString().padStart(24, '0')

    private fun invitation(id: String, profile: String = "coder", trigger: String = "chat", expiresIn: Long = 45_000, device: String = me,
                           state: String = "pending", schedule: String = "") =
        """{"ok":true,"now":${now.get()},"invitation":{"id":"$id","device_id":"$device","profile":"$profile","agent":"$profile","session_id":"sess-1",
        "reason":"Deploy is blocked","context":"The pipeline failed","urgency":"normal","trigger":"$trigger","schedule_id":"$schedule","state":"$state",
        "created_at":${now.get()},"expires_at":${now.get() + expiresIn},"ring_seconds":45,"max_call_seconds":1200}}"""

    @Before fun setUp() {
        host = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        request.method == "GET" && path.startsWith("/companion/calls/inv_") -> MockResponse().setBody(invitationJson(path.substringAfterLast('/')))
                        request.method == "POST" && path.endsWith("/state") -> {
                            val body = JSONObject(request.body.readUtf8())
                            reports += path.substringAfter("/companion/calls/").substringBefore('/') to body
                            if (stateDelayMs > 0 && body.getString("state") == "answered" && !body.has("ended_at_ms")) Thread.sleep(stateDelayMs)
                            if (conflict) MockResponse().setResponseCode(409).setBody("""{"ok":false,"error":"state_conflict"}""") else MockResponse().setBody("""{"ok":true}""")
                        }
                        request.method == "POST" && path == "/companion/calls/test" -> MockResponse().setBody(invitationJson(testId))
                        request.method == "POST" && path.endsWith("/policy") -> MockResponse().setBody("""{"ok":true,"known_agents":[{"profile":"coder","agent":"coder","attempts":1}]}""")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            start()
        }
        origin = host.url("/").toString().trimEnd('/')
        prefs = ApplicationProvider.getApplicationContext<Application>().getSharedPreferences("calls-test-${System.nanoTime()}", 0)
        store = CallsStore(prefs)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = DashboardClient().apply { bindOrigin(origin); companionAuth = "$me:secret" }
        calls = IncomingCalls(store, scope, FakeNotifier(notices), api = { CallsApi(client, clock = { now.get() }) }, deviceId = { me },
            inCall = { inCall }, dndActive = { dnd }, endCall = { ended++ }, clock = { now.get() }, utcOffsetMinutes = { 0 }, connecting = { connectingFlag })
        conflict = false
    }

    private var conflict = false

    @After fun tearDown() { scope.cancel(); host.shutdown() }

    private fun allow(agents: Set<String> = setOf("coder"), schedules: Set<String> = emptySet(), master: Boolean = true) {
        store.setEnabled(master)
        store.setQuiet(QuietHours(false))
        agents.forEach { store.setAgent(origin, it, true, 1L) }
        schedules.forEach { store.setSchedule(origin, it, true) }
    }

    private fun states() = reports.map { it.second.getString("state") + (it.second.optString("reason").takeIf { r -> r.isNotBlank() }?.let { r -> ":$r" } ?: "") }
    private fun notice(n: Int) = runBlocking { calls.onNotice(origin, id(n)) }
    private fun waitFor(what: String, block: () -> Boolean) = runBlocking { withTimeout(5_000) { while (!block()) delay(25) }; Unit }

    @Test fun consentIsOffByDefaultSoNothingRingsAndTheHostIsToldWhy() {
        notice(1)
        assertNull(calls.ringing.value)
        assertTrue(notices.isEmpty())
        assertEquals(listOf("cancelled:consent_off"), states())
        assertEquals("blocked", store.history().single().outcome)
    }

    @Test fun withNotificationsOffACallIsRefusedNotRungAndNeverCountedAsAMiss() {
        allow()
        notificationsOn = false
        repeat(3) { index -> now.addAndGet(11 * 60_000L); notice(index + 1) }
        assertNull(calls.ringing.value)
        assertTrue(notices.isEmpty())
        assertEquals(List(3) { "cancelled:notifications_off" }, states())
        assertTrue(store.history().all { it.outcome == "blocked" && !it.rang && it.detail == "notifications_off" })
        // Three refusals do not pause the agent or start a cooldown: once notifications are back, the next call rings.
        notificationsOn = true; reports.clear()
        now.addAndGet(1_000)
        notice(4)
        assertEquals(id(4), calls.ringing.value?.id)
    }

    @Test fun anAllowedAgentRingsAndTheHostLearnsItRang() {
        allow()
        notice(1)
        assertEquals(id(1), calls.ringing.value?.id)
        assertEquals(listOf("ring:${id(1)}"), notices.toList())
        assertEquals(listOf("ringing"), states())
        assertEquals("sess-1", calls.ringing.value?.sessionId)
    }

    @Test fun theSameNoticeFromLaneAndPushRingsOnce() {
        allow()
        runBlocking { listOf(launchNotice(1), launchNotice(1)).forEach { it.join() } }
        assertEquals(1, notices.count { it.startsWith("ring:") })
        assertEquals(listOf("ringing"), states())
    }

    private fun launchNotice(n: Int): Job = scope.launch { calls.onNotice(origin, id(n)) }

    @Test fun anAgentTheUserDidNotAllowIsRefused() {
        allow(agents = setOf("writer"))
        notice(1)
        assertNull(calls.ringing.value)
        assertEquals(listOf("cancelled:agent_not_allowed"), states())
    }

    @Test fun quietHoursDoNotDisturbCapsAndCooldownAreAllEnforcedOnThePhone() {
        allow()
        store.setQuiet(QuietHours(true, 0, 24 * 60 - 1))  // quiet all day (noon UTC)
        notice(1); assertEquals(listOf("cancelled:quiet_hours"), states())
        store.setQuiet(QuietHours(false)); reports.clear()
        dnd = true
        notice(2); assertEquals(listOf("cancelled:dnd"), states())
        dnd = false; reports.clear()
        // Three answered calls in the last hour reach the cap.
        repeat(3) { index -> store.record(app.hermes.companion.domain.CallRecord("old$index", origin, "coder", "coder", "x",
            app.hermes.companion.domain.CallTrigger.CHAT, noon - (20 + index) * 60_000L, "answered")) }
        notice(3); assertEquals(listOf("cancelled:local_cap"), states())
        assertNull(calls.ringing.value)
        assertTrue(notices.isEmpty())
    }

    @Test fun aSecondInvitationWhileRingingOrInACallIsBusy() {
        allow()
        notice(1)
        notice(2)
        assertEquals(id(1), calls.ringing.value?.id)
        assertEquals(listOf("ringing", "cancelled:busy"), states())
        runBlocking { calls.decline(origin, id(1)) }
        reports.clear(); inCall = true
        notice(3)
        assertEquals(listOf("cancelled:busy"), states())
    }

    @Test fun decliningIsReportedRecordedAndStartsTheCooldown() {
        allow()
        notice(1)
        runBlocking { calls.decline(origin, id(1)) }
        assertNull(calls.ringing.value)
        assertEquals(listOf("ringing", "declined"), states())
        assertEquals("declined", store.history().first().outcome)
        reports.clear()
        now.addAndGet(60_000)
        notice(2)
        assertEquals(listOf("cancelled:cooldown"), states())
    }

    @Test fun anUnansweredRingBecomesAMissedCall() {
        allow()
        invitationJson = { invitation(it, expiresIn = 400) }
        notice(1)
        assertEquals(id(1), calls.ringing.value?.id)
        waitFor("missed") { notices.any { it.startsWith("missed:") } }
        assertNull(calls.ringing.value)
        assertTrue(notices.contains("cancel"))
        waitFor("report") { states().contains("missed") }
        assertEquals("missed", store.history().first().outcome)
    }

    @Test fun answeringTellsTheHostAndReturnsTheInvitation() {
        allow()
        notice(1)
        val result = runBlocking { calls.answer(origin, id(1)) }
        assertTrue(result is AnswerResult.Answered)
        assertEquals("answered", states().last())
        assertNull(calls.ringing.value)
        assertEquals(id(1), calls.answeredCall()?.id)
        assertTrue(calls.busy)
        assertEquals("answered", store.history().first().outcome)
    }

    @Test fun aHostConflictOnAnswerEndsTheCallInsteadOfStartingOne() {
        allow()
        notice(1)
        conflict = true
        val result = runBlocking { calls.answer(origin, id(1)) }
        assertTrue(result is AnswerResult.Gone)
        assertNull(calls.ringing.value)
        assertNull(calls.answeredCall())
    }

    @Test fun anUnreachableHostDoesNotStopAnAnswerThatAlreadyRang() {
        allow()
        notice(1)
        host.shutdown()
        assertTrue(runBlocking { calls.answer(origin, id(1)) } is AnswerResult.Answered)
    }

    @Test fun aColdAnswerFromTheShadeRunsEveryCheckAgain() {
        allow()
        // The process restarted: nothing is ringing in memory, the user taps Answer on the old notification.
        val result = runBlocking { calls.answer(origin, id(1)) }
        assertTrue(result is AnswerResult.Answered)
        store.setEnabled(false)
        val refused = runBlocking { calls.answer(origin, id(2)) }
        assertTrue(refused is AnswerResult.Gone)
        invitationJson = { invitation(it, state = "answered") }
        store.setEnabled(true)
        assertTrue(runBlocking { calls.answer(origin, id(3)) } is AnswerResult.Gone)
    }

    @Test fun aHostCancellationStopsTheRingWithoutAMiss() {
        allow()
        notice(1)
        calls.onCancel(id(1))
        assertNull(calls.ringing.value)
        assertTrue(notices.contains("cancel"))
        assertTrue(notices.none { it.startsWith("missed") })
        calls.onCancel("inv_other")
    }

    @Test fun anInvitationForAnotherPhoneOrAnUnknownOneNeverRings() {
        allow()
        invitationJson = { invitation(it, device = "dev_other") }
        notice(1)
        assertNull(calls.ringing.value)
        assertTrue(states().isEmpty())
        invitationJson = { """{"ok":false}""" }
        notice(2)
        runBlocking { calls.onNotice(origin, "not-an-invitation") }
        assertNull(calls.ringing.value)
    }

    @Test fun aScheduleCallsOnlyWhenTheUserMarkedIt() {
        allow(schedules = setOf("daily"))
        invitationJson = { invitation(it, trigger = "schedule", schedule = "nightly") }
        notice(1)
        assertEquals(listOf("cancelled:agent_not_allowed"), states())
        reports.clear()
        invitationJson = { invitation(it, trigger = "schedule", schedule = "daily") }
        notice(2)
        assertEquals(id(2), calls.ringing.value?.id)
    }

    @Test fun aTestCallRingsWithoutAgentConsentOnlyWhenTheUserJustAskedForOneAndNeverWithoutTheMasterSwitch() {
        allow(agents = emptySet())
        invitationJson = { invitation(it, profile = "", trigger = "test") }
        assertEquals(id(1), runBlocking { calls.requestTest(origin) }.getOrThrow())
        notice(1)
        assertEquals(id(1), calls.ringing.value?.id)
        runBlocking { calls.decline(origin, id(1)) }
        store.setEnabled(false)
        reports.clear()
        testId = id(2)
        assertTrue(runBlocking { calls.requestTest(origin) }.isSuccess)
        notice(2)
        assertNull(calls.ringing.value)
        assertEquals(listOf("cancelled:consent_off"), states())
    }

    @Test fun aHostCannotRingAForgedTestCallAtAll() {
        // Everything a test call skips (agent switch, caps, cooldown, quiet hours) stays enforced when the user asked for no test.
        allow(agents = emptySet())
        invitationJson = { invitation(it, profile = "coder", trigger = "test") }
        notice(1)
        assertNull(calls.ringing.value)
        assertTrue(notices.isEmpty())
        assertTrue("an invalid invitation is dropped silently, not even reported", states().isEmpty())
    }

    @Test fun onlyTheInvitationIdTheHostAnsweredWithMayRingAsATest() {
        allow(agents = emptySet())
        invitationJson = { invitation(it, profile = "", trigger = "test") }
        testId = id(1)
        runBlocking { calls.requestTest(origin) }
        notice(2)  // a different test invitation inside the window: refused
        assertNull(calls.ringing.value)
        assertTrue(notices.isEmpty())
        notice(1)
        assertEquals(id(1), calls.ringing.value?.id)
    }

    @Test fun aTestNoticeThatBeatsTheHostsAnswerWaitsForItsId() {
        allow(agents = emptySet())
        invitationJson = { invitation(it, profile = "", trigger = "test") }
        stateDelayMs = 0
        val asking = scope.launch { calls.requestTest(origin) }
        notice(1)  // the notice can arrive before requestTest returns
        runBlocking { asking.join() }
        assertEquals(id(1), calls.ringing.value?.id)
    }

    @Test fun aRequestedTestCallRingsOnceAndExpiresAfterAMinute() {
        allow(agents = emptySet())
        invitationJson = { invitation(it, profile = "", trigger = "test") }
        runBlocking { calls.requestTest(origin) }
        notice(1)
        assertEquals(id(1), calls.ringing.value?.id)
        runBlocking { calls.decline(origin, id(1)) }
        notice(2)  // a second one with no new request
        assertNull(calls.ringing.value)
        testId = id(3)
        runBlocking { calls.requestTest(origin) }
        now.addAndGet(61_000)
        notice(3)
        assertNull("the window closed", calls.ringing.value)
    }

    @Test fun aFailedTestRequestClosesTheWindow() {
        allow(agents = emptySet())
        host.shutdown()
        assertTrue(runBlocking { calls.requestTest(origin) }.isFailure)
        host = MockWebServer()
        invitationJson = { invitation(it, profile = "", trigger = "test") }
        notice(1)
        assertNull(calls.ringing.value)
    }

    @Test fun nothingTheHostSendsCanChangeConsentOrTheLimits() {
        allow()
        val before = store.policy()
        invitationJson = { invitation(it).replace("\"ok\":true,", "\"ok\":true,\"consent\":{\"enabled\":false},\"policy\":{\"enabled\":true},") }
        notice(1)
        notice(2)
        assertEquals(before, store.policy())
    }

    @Test fun anInvitationThatClaimsToOverrideDoNotDisturbIsStillJudgedByThePhone() {
        allow()
        invitationJson = { invitation(it).replace("\"urgency\":\"normal\"", "\"urgency\":\"urgent\",\"override_dnd\":true") }
        dnd = true
        notice(1)
        assertNull(calls.ringing.value)
        assertEquals(listOf("cancelled:dnd"), states())
    }

    @Test fun theOpeningNamesTheReasonAndGrantsNoAuthority() {
        allow()
        notice(1)
        val opening = calls.opening(calls.ringing.value!!)
        assertEquals("Hello?", opening.text)
        assertTrue(opening.context.contains("Deploy is blocked"))
        assertTrue(opening.context.contains("agent_initiated"))
        assertTrue(opening.context.contains("no extra authority"))
    }

    @Test fun anAnsweredCallIsEndedAtTheLengthCapAndTheHostGetsTheEnd() {
        allow()
        notice(1)
        val inv = (runBlocking { calls.answer(origin, id(1)) } as AnswerResult.Answered).invitation
        inCall = true
        calls.armAnswer(inv)
        assertEquals(inv, calls.consumeAnswer())
        assertNull(calls.consumeAnswer())
        now.addAndGet(21 * 60_000L)
        try { waitFor("end") { ended > 0 } } catch (e: Exception) { throw AssertionError("cap never fired; reports=$reports ended=$ended", e) }
        inCall = false
        try { waitFor("end report") { reports.any { it.second.has("ended_at_ms") } } } catch (e: Exception) { throw AssertionError("end never reported; reports=$reports", e) }
    }

    @Test fun syncingPolicyKeepsTheKnownAgentsTheHostReported() {
        allow()
        runBlocking { calls.syncPolicy(listOf(origin)) }
        assertEquals("coder", calls.hostView(origin)?.knownAgents?.single()?.profile)
        val sent = host.takeRequest()
        assertTrue(sent.path!!.endsWith("/policy"))
    }

    // ---- an answered call that cannot start must not leave the phone busy ------------------------------------------

    private fun answered(): CallInvitation {
        allow(); notice(1)
        return (runBlocking { calls.answer(origin, id(1)) } as AnswerResult.Answered).invitation
    }

    private fun assertFreedAndTold(reason: String, shown: List<String>) {
        assertFalse("the phone is no longer busy", calls.busy)
        assertNull(calls.answeredCall())
        assertNull("nothing is left armed for an ordinary voice start", calls.consumeAnswer())
        waitFor("host told") { reports.any { it.second.has("ended_at_ms") } }
        val end = reports.last { it.second.has("ended_at_ms") }.second
        assertEquals("answered", end.getString("state"))
        assertEquals("start_failed", end.getString("reason"))
        assertEquals(0, end.getInt("duration_s"))
        assertEquals("failed", store.history().first { it.id == id(1) }.outcome)
        assertEquals(reason, store.history().first { it.id == id(1) }.detail)
        assertEquals(1, shown.size)
    }

    @Test fun aConversationThatCannotBeOpenedFreesThePhoneAndSaysSo() {
        val inv = answered(); val shown = mutableListOf<String>()
        runBlocking { startAnsweredCall(inv, calls, prepare = { false }, voiceActive = { false }, speechBlocked = { false }, startVoice = { error("must not start") }, showReason = { shown += it }) }
        assertEquals("That call's conversation isn't available on this phone.", shown.single())
        assertFreedAndTold(shown.single(), shown)
    }

    @Test fun anAlreadyRunningVoiceCallFreesThePhoneAndSaysSo() {
        val inv = answered(); val shown = mutableListOf<String>()
        runBlocking { startAnsweredCall(inv, calls, prepare = { true }, voiceActive = { true }, speechBlocked = { false }, startVoice = { error("must not start") }, showReason = { shown += it }) }
        assertEquals("You're already in a voice conversation.", shown.single())
        assertFreedAndTold(shown.single(), shown)
    }

    @Test fun aSpeechModelThatIsNotReadyLeavesNothingArmedAndTheUserReadsWhy() {
        val inv = answered(); val shown = mutableListOf<String>()
        runBlocking { startAnsweredCall(inv, calls, prepare = { true }, voiceActive = { false }, speechBlocked = { true }, startVoice = { error("must not start") }, showReason = { shown += it }) }
        assertEquals("The call couldn't start because speech isn't ready on this phone yet.", shown.single())
        assertFreedAndTold(shown.single(), shown)
    }

    @Test fun anErrorWhileStartingFreesThePhoneWithItsMessage() {
        val inv = answered(); val shown = mutableListOf<String>()
        runBlocking { startAnsweredCall(inv, calls, prepare = { throw IllegalStateException("Could not connect to the Hermes voice host.") }, voiceActive = { false }, speechBlocked = { false }, startVoice = {}, showReason = { shown += it }) }
        assertFreedAndTold("Could not connect to the Hermes voice host.", shown)
        val inv2 = answered2(); val shown2 = mutableListOf<String>()
        runBlocking { startAnsweredCall(inv2, calls, prepare = { true }, voiceActive = { false }, speechBlocked = { false }, startVoice = { throw RuntimeException() }, showReason = { shown2 += it }) }
        assertEquals("The call couldn't start.", shown2.single())
    }

    private fun answered2(): CallInvitation {
        now.addAndGet(11 * 60_000); store.clearHistory(); reports.clear()
        notice(2)
        return (runBlocking { calls.answer(origin, id(2)) } as AnswerResult.Answered).invitation
    }

    @Test fun aCancelledStartAlsoFreesThePhone() {
        val inv = answered()
        try {
            runBlocking { startAnsweredCall(inv, calls, prepare = { throw kotlinx.coroutines.CancellationException("left") }, voiceActive = { false }, speechBlocked = { false }, startVoice = {}, showReason = {}) }
        } catch (e: kotlinx.coroutines.CancellationException) { }
        assertFalse(calls.busy)
        assertNull(calls.consumeAnswer())
    }

    @Test fun aSuccessfulStartArmsTheCallForTheVoiceServiceOnce() {
        val inv = answered(); var started = 0
        runBlocking { startAnsweredCall(inv, calls, prepare = { true }, voiceActive = { false }, speechBlocked = { false }, startVoice = { started++ }, showReason = { error("no error expected") }) }
        assertEquals(1, started)
        assertTrue(calls.busy)
        assertEquals(inv.id, calls.consumeAnswer()?.id)
        assertNull(calls.consumeAnswer())
    }

    @Test fun anAnswerThatIsNeverTakenOverStopsCountingAsBusyAndTheHostIsTold() {
        answered()
        assertTrue(calls.busy)
        now.addAndGet(IncomingCalls.START_TIMEOUT_MS + 1_000)
        waitFor("not busy") { !calls.busy }
        waitFor("end reported") { reports.any { it.second.has("ended_at_ms") } }
    }

    @Test fun anArmedAnswerExpiresAndOnlyMatchesItsOwnConversation() {
        val inv = answered()
        calls.armAnswer(inv)
        now.addAndGet(IncomingCalls.ARM_WINDOW_MS + 1)
        assertNull("an ordinary voice start 16 s later never says Hello with old context", calls.consumeAnswer())
        calls.armAnswer(inv)
        assertNull("a different conversation is open", calls.consumeAnswer { false })
        assertNull("and it was dropped, not kept for later", calls.consumeAnswer())
        calls.armAnswer(inv)
        assertEquals(inv.id, calls.consumeAnswer { it.profile == "coder" }?.id)
    }

    // ---- Answer and Decline from the shade keep working after the process died --------------------------------------

    private fun realIntents(n: Int): Pair<android.content.Intent, android.content.Intent> {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val inv = calls.ringing.value!!
        val notification = AndroidCallNotifier(context, nonce = { "unused" }).buildRinging(inv, nonces.getValue(id(n)))
        fun intent(title: String) = org.robolectric.Shadows.shadowOf(notification.actions.first { it.title.toString() == title }.actionIntent).savedIntent
        return intent("Answer") to intent("Decline")
    }

    private fun restarted(): IncomingCalls {
        val client = DashboardClient().apply { bindOrigin(origin); companionAuth = "$me:secret" }
        return IncomingCalls(store, scope, FakeNotifier(notices), api = { CallsApi(client, clock = { now.get() }) }, deviceId = { me },
            inCall = { inCall }, dndActive = { false }, clock = { now.get() }, utcOffsetMinutes = { 0 })
    }

    @Test fun theRealAnswerAndDeclineIntentsAreValidInANewProcess() {
        allow(); notice(1)
        val (answer, decline) = realIntents(1)
        val afterRestart = CallsStore(prefs)
        assertTrue(IncomingCallIntents.valid(answer, afterRestart))
        assertTrue(IncomingCallIntents.valid(decline, afterRestart))
        assertEquals(id(1), IncomingCallIntents.id(answer))
        assertEquals(origin, IncomingCallIntents.origin(answer))
    }

    @Test fun aColdDeclineFromTheShadeReachesTheHostAndAForgedOneDoesNot() {
        allow(); notice(1)
        val (_, decline) = realIntents(1)
        val fresh = restarted()
        reports.clear()
        val forged = android.content.Intent(decline).putExtra(IncomingCallIntents.EXTRA_NONCE, "00".repeat(16))
        assertFalse(runBlocking { IncomingCallIntents.decline(forged, store, fresh) })
        val stranger = android.content.Intent(decline).putExtra(IncomingCallIntents.EXTRA_ID, id(2))
        assertFalse(runBlocking { IncomingCallIntents.decline(stranger, store, fresh) })
        assertTrue(reports.isEmpty())
        assertTrue(runBlocking { IncomingCallIntents.decline(decline, store, fresh) })
        waitFor("declined") { states() == listOf("declined") }
        assertFalse("the buttons stop working once the call is over", IncomingCallIntents.valid(decline, store))
    }

    @Test fun aColdAnswerDrivenByTheRealIntentRunsEveryCheckAgainAndThenWorks() {
        allow(); notice(1)
        val (answer, _) = realIntents(1)
        val fresh = restarted()
        assertTrue(IncomingCallIntents.valid(answer, store))
        // After the restart the activity fetches the invitation again, then answers: consent is checked once more.
        store.setEnabled(false)
        assertTrue(runBlocking { fresh.answer(IncomingCallIntents.origin(answer), IncomingCallIntents.id(answer)) } is AnswerResult.Gone)
        store.setEnabled(true)
        val result = runBlocking { fresh.answer(IncomingCallIntents.origin(answer), IncomingCallIntents.id(answer)) }
        assertTrue(result is AnswerResult.Answered)
        assertFalse("the nonce is spent by the answer", IncomingCallIntents.valid(answer, store))
    }

    @Test fun anIntentWithoutTheNonceOrFromTheOldPerProcessSchemeIsRefused() {
        allow(); notice(1)
        val (answer, _) = realIntents(1)
        val bare = android.content.Intent().putExtra(IncomingCallIntents.EXTRA_ID, id(1)).putExtra(IncomingCallIntents.EXTRA_ORIGIN, origin)
        assertFalse(IncomingCallIntents.valid(bare, store))
        assertFalse(IncomingCallIntents.valid(android.content.Intent(answer).apply { removeExtra(IncomingCallIntents.EXTRA_NONCE) }, store))
        assertFalse(IncomingCallIntents.valid(android.content.Intent(answer).putExtra("launch_nonce", "anything"), store.also { it.revokeNonce(id(1)) }))
    }

    // ---- cold declines and misses, the answer race, cancellation, restarts ------------------------------------------

    @Test fun aColdDeclineIsCountedLocallySoTheCooldownApplies() {
        allow(); notice(1)
        val (_, decline) = realIntents(1)
        val fresh = restarted()
        assertTrue(runBlocking { IncomingCallIntents.decline(decline, store, fresh) })
        waitFor("declined") { states() == listOf("ringing", "declined") }
        assertEquals("declined", store.history().first { it.id == id(1) }.outcome)
        reports.clear(); now.addAndGet(60_000)
        runBlocking { fresh.onNotice(origin, id(2)) }
        assertEquals(listOf("cancelled:cooldown"), states())
    }

    @Test fun aRingThatRanOutWhileTheAppWasDeadIsCountedAsAMissAtTheNextStart() {
        allow()
        invitationJson = { invitation(it, expiresIn = 30_000) }
        notice(1)
        now.addAndGet(31_000)            // the process died, the ring timed out unseen
        val fresh = restarted()
        runBlocking { fresh.recoverAfterRestart() }
        assertEquals("missed", store.history().first { it.id == id(1) }.outcome)
        waitFor("missed reported") { states().contains("missed") }
        assertTrue(notices.contains("missed:${id(1)}"))
        // Twice is not counted twice, and two such misses pause the agent like any other.
        runBlocking { fresh.recoverAfterRestart() }
        assertEquals(1, store.history().count { it.id == id(1) })
    }

    @Test fun answeringClaimsTheRingBeforeTheHostIsAskedSoTheTimerCannotRecordAMiss() {
        allow()
        invitationJson = { invitation(it, expiresIn = 700) }
        notice(1)
        stateDelayMs = 1_200  // the host takes longer than the ring has left
        val result = runBlocking { calls.answer(origin, id(1)) }
        assertTrue(result is AnswerResult.Answered)
        runBlocking { delay(300) }
        assertTrue("no missed notification", notices.none { it.startsWith("missed") })
        assertFalse("no miss recorded", store.history().any { it.outcome == "missed" })
        assertEquals("answered", store.history().first { it.id == id(1) }.outcome)
    }

    @Test fun anAnswerThatLostTheRaceToTheTimerEndsInsteadOfStartingACall() {
        allow()
        invitationJson = { invitation(it, expiresIn = 300) }
        notice(1)
        waitFor("missed") { store.history().any { it.outcome == "missed" } }
        assertTrue(runBlocking { calls.answer(origin, id(1)) } is AnswerResult.Gone)
        assertNull(calls.answeredCall())
    }

    @Test fun cancellingAnAnswerRethrowsAndFreesThePhone() {
        allow(); notice(1)
        stateDelayMs = 3_000
        val job = scope.async { calls.answer(origin, id(1)) }
        runBlocking { delay(300); job.cancel() }
        try { runBlocking { job.await() }; fail("should have been cancelled") } catch (e: kotlinx.coroutines.CancellationException) { }
        runBlocking { delay(100) }
        assertNull(calls.answeredCall())
        assertFalse(calls.busy)
    }

    @Test fun anAnsweredCallThatWasKilledIsEndedOnTheHostAtTheNextStart() {
        allow(); notice(1)
        // The state a killed process leaves behind: Answer was pressed (and reported), nothing watches the call any more.
        store.setAnswered(calls.ringing.value!!, now.get())
        assertEquals(id(1), store.answeredSnapshot()?.first?.id)
        // A call that really is running is left alone...
        reports.clear(); inCall = true
        runBlocking { restarted().recoverAfterRestart() }
        runBlocking { delay(200) }
        assertTrue(reports.none { it.second.has("ended_at_ms") })
        assertEquals(id(1), store.answeredSnapshot()?.first?.id)
        // ...and one that is not (the app was killed) frees the host.
        inCall = false; now.addAndGet(5_000)
        runBlocking { restarted().recoverAfterRestart() }
        waitFor("ended") { reports.any { it.second.has("ended_at_ms") } }
        val end = reports.last { it.second.has("ended_at_ms") }.second
        assertEquals("app_restarted", end.getString("reason"))
        assertNull(store.answeredSnapshot())
    }

    @Test fun aSlowStartIsWaitedForWhileItIsVisiblyConnectingButNotForever() {
        allow(); notice(1)
        assertTrue(runBlocking { calls.answer(origin, id(1)) } is AnswerResult.Answered)
        calls.setStarting(true)               // conversation / speech model still loading
        now.addAndGet(IncomingCalls.START_TIMEOUT_MS + 5_000)
        runBlocking { delay(2_500) }
        assertTrue("still waiting at 25 s", calls.busy)
        assertTrue(reports.none { it.second.has("ended_at_ms") })
        connectingFlag = true; calls.setStarting(false)
        now.addAndGet(20_000)                 // 45 s in, voice reports it is connecting
        runBlocking { delay(2_500) }
        assertTrue("still waiting at 45 s while connecting", calls.busy)
        now.addAndGet(20_000)                 // past the 60 s bound
        waitFor("gives up") { !calls.busy }
        waitFor("ended reported") { reports.any { it.second.has("ended_at_ms") } }
    }

    @Test fun aStartHandedToTheVoiceSessionGetsItsOwnTwentySeconds() {
        allow(); notice(1)
        assertTrue(runBlocking { calls.answer(origin, id(1)) } is AnswerResult.Answered)
        calls.setStarting(true)
        now.addAndGet(30_000)                 // preparing the conversation took 30 s
        calls.setStarting(false)              // then it was handed over
        runBlocking { delay(2_500) }
        assertTrue("20 s counted from the hand-over, not from Answer", calls.busy)
    }

    @Test fun restoringARingAfterARestartDoesNotRingAgainOrIssueANewNonce() {
        allow(); notice(1)
        val nonce = nonces.getValue(id(1))
        val ringsBefore = notices.count { it.startsWith("ring:") }
        val fresh = restarted()
        val restored = runBlocking { fresh.restoreRing(origin, id(1)) }
        assertEquals(id(1), restored?.id)
        assertEquals(id(1), fresh.ringing.value?.id)
        assertEquals(ringsBefore, notices.count { it.startsWith("ring:") })
        assertTrue("the notification's own nonce still works", store.nonceValid(id(1), nonce))
        // Every check runs again: with consent off the screen restores nothing.
        store.setEnabled(false)
        assertNull(runBlocking { restarted().restoreRing(origin, id(1)) })
        assertNull("unknown ids never restore", runBlocking { restarted().restoreRing(origin, id(7)) })
    }
}
