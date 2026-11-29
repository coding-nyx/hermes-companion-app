package app.hermes.companion.calls

import android.content.Context
import android.app.NotificationManager
import app.hermes.companion.data.remote.CallsApi
import app.hermes.companion.data.remote.HostCallView
import app.hermes.companion.domain.CallGuard
import app.hermes.companion.domain.CallInvitation
import app.hermes.companion.domain.CallRecord
import app.hermes.companion.domain.CallState
import app.hermes.companion.domain.CallTrigger
import app.hermes.companion.domain.CallVerdict
import app.hermes.companion.domain.IncomingCallLimits
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.TimeZone

/** The first thing said to the agent when the user picks up, and the background that goes with it. */
data class CallOpening(val text: String, val context: String)

sealed interface AnswerResult {
    data class Answered(val invitation: CallInvitation) : AnswerResult
    /** The call is gone (expired, answered elsewhere, refused by a limit). [message] is plain words for the screen. */
    data class Gone(val message: String) : AnswerResult
}

/**
 * Receives call notices (lane or push), checks them against the phone's own consent and limits, and rings.
 * A notice is only an id: the invitation is fetched from the authenticated host, and nothing rings unless
 * [CallGuard] says so. The host cannot change what this decides.
 */
class IncomingCalls(
    private val store: CallsStore,
    private val scope: CoroutineScope,
    private val notifier: CallNotifier,
    /** The host API for an origin this phone is paired with, with its device credential applied; null when unpaired. */
    private val api: (origin: String) -> CallsApi?,
    private val deviceId: (origin: String) -> String?,
    /** True while a voice call runs on this phone. */
    private val inCall: () -> Boolean,
    private val dndActive: () -> Boolean,
    /** Ends the running voice call (the call length cap). */
    private val endCall: () -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val utcOffsetMinutes: () -> Int = { TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60_000 },
    /** True while the voice session of an answered call is connecting (host, speech model): the phone waits longer before giving up on it. */
    private val connecting: () -> Boolean = { false },
) {
    private val _ringing = MutableStateFlow<CallInvitation?>(null)
    /** The invitation that is ringing now; the call screen observes it. */
    val ringing: StateFlow<CallInvitation?> = _ringing
    private val _history = MutableStateFlow(store.history())
    val history: StateFlow<List<CallRecord>> = _history
    // These cross the main thread and appScope coroutines.
    @Volatile private var answered: CallInvitation? = null
    @Volatile private var pendingAnswer: CallInvitation? = null
    @Volatile private var pendingAnswerAt = 0L
    @Volatile private var answeredAt = 0L
    @Volatile private var handoverAt = 0L
    @Volatile private var starting = false
    private val inFlight = HashSet<String>()
    /** The test call the user just asked for: its invitation id, once the host answers, and when. Only that id may ring as a test. */
    @Volatile private var testRequest: CompletableDeferred<String>? = null
    @Volatile private var testRequestedAt = 0L
    @Volatile private var ringTimer: Job? = null
    @Volatile private var callWatch: Job? = null

    val busy: Boolean get() = _ringing.value != null || answered != null || inCall()

    /** A notice arrived (lane or push). Safe to call twice for the same id. */
    suspend fun onNotice(origin: String, id: String, force: Boolean = false) {
        if (!id.startsWith("inv_")) return
        synchronized(inFlight) { if (!inFlight.add(id)) return }
        try {
            val deviceId = deviceId(origin) ?: return
            val host = api(origin) ?: return
            val fetched = try { host.fetch(origin, id) } catch (e: Exception) { return } ?: return
            if (!force && !store.markHandled(id)) return
            val now = clock()
            val testRequested = fetched.trigger == CallTrigger.TEST && isRequestedTest(fetched.id)
            val verdict = CallGuard.evaluate(fetched, deviceId, store.policy(), store.history(), now, utcOffsetMinutes(), dndActive(), busy, testRequested)
            // A call that cannot be shown must not "ring" (and later count as a miss toward the pause): refuse it with its own reason.
            val final = if (verdict == CallVerdict.RING && !notifier.notificationsAllowed()) CallVerdict.NOTIFICATIONS_OFF else verdict
            if (final == CallVerdict.RING && fetched.trigger == CallTrigger.TEST) testRequest = null
            if (final == CallVerdict.RING) ring(fetched) else refuse(fetched, final)
        } finally {
            synchronized(inFlight) { inFlight.remove(id) }
        }
    }

    private suspend fun refuse(invitation: CallInvitation, verdict: CallVerdict) {
        val reason = verdict.reportReason ?: return
        if (verdict != CallVerdict.INVALID && verdict != CallVerdict.EXPIRED) {
            addRecord(invitation, "blocked", detail = reason, rang = false)
        }
        if (verdict == CallVerdict.INVALID || verdict == CallVerdict.EXPIRED) return
        runCatching { api(invitation.origin)?.report(invitation.origin, invitation.id, "cancelled", reason) }
    }

    private suspend fun ring(invitation: CallInvitation) {
        _ringing.value = invitation
        // Kept with the nonce, so a Decline, a miss or an Answer after the process died is still counted.
        store.rememberRing(invitation)
        notifier.showRinging(invitation, store.issueNonce(invitation.id))
        runCatching { api(invitation.origin)?.report(invitation.origin, invitation.id, "ringing") }
        startRingTimer(invitation)
    }

    private fun startRingTimer(invitation: CallInvitation) {
        ringTimer?.cancel()
        ringTimer = scope.launch {
            delay(invitation.remainingMs(clock()).coerceAtLeast(0L))
            // Claim the ring first: an Answer that got there a moment earlier must not also be recorded as a miss.
            if (_ringing.compareAndSet(invitation, null)) finishMissed(invitation)
        }
    }

    private suspend fun finishMissed(invitation: CallInvitation) {
        store.revokeNonce(invitation.id)
        notifier.cancelRinging()
        addRecord(invitation, "missed")
        notifier.showMissed(invitation)
        runCatching { api(invitation.origin)?.report(invitation.origin, invitation.id, "missed") }
    }

    /**
     * After the process was killed: a call that was answered and never ended frees the host (it would stay busy for 20 minutes), and
     * rings that ran out unseen are counted as the misses they were, so the cooldown and the 2-miss pause stay honest.
     */
    suspend fun recoverAfterRestart() {
        store.answeredSnapshot()?.let { (invitation, startedAt) ->
            if (answered == null && !inCall()) {
                store.setAnswered(null)
                val end = clock()
                runCatching { api(invitation.origin)?.report(invitation.origin, invitation.id, "answered", reason = "app_restarted", endedAtMs = end, durationS = ((end - startedAt) / 1000).toInt().coerceAtLeast(0)) }
            }
        }
        for (invitation in store.unfinishedRings()) {
            if (_ringing.value?.id == invitation.id || synchronized(inFlight) { invitation.id in inFlight }) continue
            val remaining = invitation.remainingMs(clock())
            if (remaining > 0) {
                scope.launch { delay(remaining); if (_ringing.value?.id != invitation.id && store.ringSnapshot(invitation.id) != null) finishMissed(invitation) }
            } else finishMissed(invitation)
        }
    }

    /**
     * The call screen opened from a ring that survived a process restart. Fetches the invitation again and runs every check, but
     * does not ring again: the notification is already there, with its own nonce. Null when the call is over or no longer allowed.
     */
    suspend fun restoreRing(origin: String, id: String): CallInvitation? {
        _ringing.value?.takeIf { it.id == id }?.let { return it }
        store.ringSnapshot(id) ?: return null
        val me = deviceId(origin) ?: return null
        val host = api(origin) ?: return null
        val fetched = try { host.fetch(origin, id) } catch (e: CancellationException) { throw e } catch (e: Exception) { null } ?: return null
        val verdict = CallGuard.evaluate(fetched, me, store.policy(), store.history(), clock(), utcOffsetMinutes(), dndActive(), busy = answered != null || inCall(), testRequested = false)
        if (verdict != CallVerdict.RING) return null
        if (!_ringing.compareAndSet(null, fetched)) return _ringing.value?.takeIf { it.id == id }
        startRingTimer(fetched)
        return fetched
    }

    /** The host cancelled (kill switch, revoked, answered elsewhere): stop ringing, record nothing as a miss. */
    fun onCancel(id: String) {
        if (_ringing.value?.id != id) return
        store.revokeNonce(id)
        ringTimer?.cancel()
        _ringing.value = null
        notifier.cancelRinging()
    }

    /** The master switch went off: whatever is ringing stops now. It is not recorded as a miss. */
    fun onCancelAll() {
        val current = _ringing.value
        current?.let { store.revokeNonce(it.id) }
        ringTimer?.cancel()
        _ringing.value = null
        notifier.cancelRinging()
        if (current != null) scope.launch { runCatching { api(current.origin)?.report(current.origin, current.id, "cancelled", "consent_off") } }
    }

    suspend fun decline(origin: String, id: String) {
        val current = _ringing.value?.takeIf { it.id == id }
        // A decline after a restart has nothing ringing in memory: the saved snapshot still lets it be counted (cooldown) and reported.
        val invitation = current ?: store.ringSnapshot(id)
        store.revokeNonce(id)
        if (current != null) { ringTimer?.cancel(); _ringing.compareAndSet(current, null) }
        notifier.cancelRinging()
        invitation?.let { addRecord(it, "declined") }
        runCatching { api(origin)?.report(origin, id, "declined") }
    }

    /**
     * Picks up. Re-checks the invitation with the host first (the process may have restarted since it rang) and stops
     * if the host says it is over. The host's yes is final: a conflict means the call is gone.
     */
    suspend fun answer(origin: String, id: String): AnswerResult {
        val gone = AnswerResult.Gone("This call has ended.")
        val host = api(origin) ?: return AnswerResult.Gone("This call is no longer available.")
        val ringing = _ringing.value?.takeIf { it.id == id }
        val invitation: CallInvitation
        if (ringing != null) {
            // Claim the ring atomically before awaiting anything: the ring timer can no longer record a miss for a call being answered.
            if (!_ringing.compareAndSet(ringing, null)) return gone
            ringTimer?.cancel()
            invitation = ringing
        } else {
            // Cold answer after the process died: fetch again and run every check as if it had just arrived.
            val me = deviceId(origin) ?: return AnswerResult.Gone("This call is no longer available.")
            val fetched = try { host.fetch(origin, id) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
                ?: return AnswerResult.Gone("This call is no longer available.")
            val verdict = CallGuard.evaluate(fetched, me, store.policy(), store.history(), clock(), utcOffsetMinutes(), dndActive(), busy = answered != null || inCall())
            if (verdict != CallVerdict.RING) return gone
            invitation = fetched
        }
        if (invitation.remainingMs(clock()) <= 0) { finishMissed(invitation); return gone }
        store.revokeNonce(id)
        notifier.cancelRinging()
        answered = invitation
        answeredAt = clock()
        handoverAt = 0L
        val report = try { host.report(origin, id, "answered") }
        catch (e: CancellationException) { if (answered?.id == id) answered = null; throw e }
        catch (e: Exception) { null }
        // A refusal from the host (expired, cancelled, answered elsewhere) ends it. An unreachable host does not: the call can still happen.
        if (report != null && !report.accepted) {
            if (answered?.id == id) answered = null
            return gone
        }
        store.setAnswered(invitation, answeredAt)
        addRecord(invitation, "answered")
        // Busy until the call ends, or until it never starts: this clears itself if nothing takes the call over.
        watchCall(invitation)
        return AnswerResult.Answered(invitation)
    }

    /** The voice session of an answered call is being set up (conversation, host, speech model): the phone waits longer for it. */
    fun setStarting(on: Boolean) { starting = on; if (!on) handoverAt = clock() }

    /** Remembers which invitation the next voice session starts for; [VoiceCallService] takes it, within [ARM_WINDOW_MS]. */
    fun armAnswer(invitation: CallInvitation) {
        pendingAnswer = invitation
        pendingAnswerAt = clock()
    }

    /**
     * The invitation an answered call armed, only while it is fresh and [matches] the conversation that is open, so an ordinary
     * voice start later never says "Hello?" with old context.
     */
    fun consumeAnswer(matches: (CallInvitation) -> Boolean = { true }): CallInvitation? {
        val pending = pendingAnswer ?: return null
        pendingAnswer = null
        if (clock() - pendingAnswerAt > ARM_WINDOW_MS) return null
        return pending.takeIf(matches)
    }

    /**
     * The answered call could not start (conversation missing, speech not ready, already in a call, an error). Frees the phone,
     * tells the host the call is over and keeps the failure in the history. Safe to call more than once.
     */
    fun abortAnswer(invitation: CallInvitation, reason: String) {
        if (answered?.id != invitation.id && pendingAnswer?.id != invitation.id) return
        callWatch?.cancel()
        if (pendingAnswer?.id == invitation.id) pendingAnswer = null
        if (answered?.id == invitation.id) answered = null
        store.setAnswered(null)
        addRecord(invitation, "failed", detail = reason)
        val end = clock()
        scope.launch { runCatching { api(invitation.origin)?.report(invitation.origin, invitation.id, "answered", reason = "start_failed", endedAtMs = end, durationS = 0) } }
    }

    /** The call just answered, held for the activity that takes the user into the conversation. */
    fun answeredCall(): CallInvitation? = answered

    private fun watchCall(invitation: CallInvitation) {
        callWatch?.cancel()
        val started = answeredAt.takeIf { it != 0L } ?: clock()
        callWatch = scope.launch {
            var seenActive = false
            // The voice service starts a moment after Answer: wait for it, then for it to end, or for the length cap.
            while (true) {
                delay(1_000)
                val active = inCall()
                if (active) seenActive = true
                val now = clock()
                if (seenActive && !active) break
                if (!seenActive && now > startDeadline(started)) break
                if (active && now - started > invitation.maxCallSeconds * 1000L) { endCall(); break }
            }
            val end = clock()
            if (answered?.id == invitation.id) { answered = null; store.setAnswered(null) }
            if (pendingAnswer?.id == invitation.id) pendingAnswer = null
            runCatching { api(invitation.origin)?.report(invitation.origin, invitation.id, "answered", endedAtMs = end, durationS = ((end - started) / 1000).toInt()) }
        }
    }

    /** 20 s from Answer (or from handing the call to the voice session), longer, up to [MAX_START_MS], while it is still connecting. */
    private fun startDeadline(started: Long): Long {
        val longest = started + MAX_START_MS
        if (starting || connecting()) return longest
        return minOf(longest, maxOf(started, handoverAt) + START_TIMEOUT_MS)
    }

    /** What the agent hears first, and the background for the conversation. Display text stays plain. */
    fun opening(invitation: CallInvitation): CallOpening = CallOpening(
        text = "Hello?",
        context = buildString {
            append("This is a voice call that you, the agent, started (call: agent_initiated). The user just answered it. ")
            append("You called because: ").append(invitation.reason.ifBlank { "you wanted to talk" }).append(". ")
            if (invitation.context.isNotBlank()) append("Background you left for yourself: ").append(invitation.context).append(' ')
            append("Greet them briefly in natural spoken words, say why you called, and keep replies short. ")
            append("Answering gave you no extra authority.")
        },
    )

    // ---- consent changes: phone only -----------------------------------------------------------------

    /** Writes the phone's consent to every paired host. Failures are quiet: the next change or launch retries. */
    suspend fun syncPolicy(origins: List<String>) {
        val policy = store.policy()
        for (origin in origins) {
            val host = api(origin) ?: continue
            val view = runCatching { host.syncPolicy(origin, policy, dndActive(), utcOffsetMinutes()) }.getOrNull() ?: continue
            store.setHostView(origin, view)
        }
    }

    suspend fun requestTest(origin: String): Result<String> {
        val host = api(origin) ?: return Result.failure(IllegalStateException("This host isn't paired yet."))
        // Open the window before asking: the notice can reach the lane before the answer reaches us. Only the invitation id the host
        // answers with may ring as a test.
        val request = CompletableDeferred<String>()
        testRequest = request
        testRequestedAt = clock()
        return try {
            host.requestTest(origin).also { request.complete(it) }.let { Result.success(it) }
        } catch (e: CancellationException) {
            request.cancel(); if (testRequest === request) testRequest = null; throw e
        } catch (e: Exception) {
            request.cancel(); if (testRequest === request) testRequest = null
            Result.failure(e)
        }
    }

    /** True when [id] is the test call the user asked for within the last minute. Waits briefly for the host's answer if the notice got here first. */
    private suspend fun isRequestedTest(id: String): Boolean {
        val request = testRequest ?: return false
        if (clock() - testRequestedAt > TEST_WINDOW_MS) return false
        val expected = withTimeoutOrNull(10_000) { runCatching { request.await() }.getOrNull() }
        return expected == id && clock() - testRequestedAt <= TEST_WINDOW_MS
    }

    fun hostView(origin: String): HostCallView? = store.hostView(origin)

    private fun addRecord(invitation: CallInvitation, outcome: String, detail: String = "", rang: Boolean = true) {
        store.record(CallRecord(invitation.id, invitation.origin, invitation.profile, invitation.agent, invitation.reason,
            invitation.trigger, clock(), outcome, detail, rang))
        _history.update { store.history() }
    }

    fun refreshHistory() { _history.value = store.history() }

    companion object {
        /** How long after the user taps "Send a test call" a test invitation may ring. */
        const val TEST_WINDOW_MS = 60_000L
        /** How long an answered call may wait for its voice session to be taken over before it is forgotten. */
        const val ARM_WINDOW_MS = 15_000L
        /** How long after Answer the voice session may take to start before the phone stops counting itself busy. */
        const val START_TIMEOUT_MS = 20_000L
        /** The most it waits while the session is visibly still connecting (host, speech model loading). */
        const val MAX_START_MS = 60_000L

        /** Do Not Disturb is on (any filter other than "allow all"): never rung through. */
        fun dndActive(context: Context): Boolean = runCatching {
            context.getSystemService(NotificationManager::class.java).currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
        }.getOrDefault(false)
    }
}
