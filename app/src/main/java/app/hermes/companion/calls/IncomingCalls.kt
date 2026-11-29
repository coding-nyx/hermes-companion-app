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
import kotlinx.coroutines.CoroutineScope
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
) {
    private val _ringing = MutableStateFlow<CallInvitation?>(null)
    /** The invitation that is ringing now; the call screen observes it. */
    val ringing: StateFlow<CallInvitation?> = _ringing
    private val _history = MutableStateFlow(store.history())
    val history: StateFlow<List<CallRecord>> = _history
    private var answered: CallInvitation? = null
    private var pendingAnswer: CallInvitation? = null
    private var pendingAnswerAt = 0L
    private val inFlight = HashSet<String>()
    /** When the user last asked for a test call; a test invitation rings only inside this window, once. */
    @Volatile private var testRequestedAt = 0L
    private var ringTimer: Job? = null
    private var callWatch: Job? = null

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
            val testRequested = testRequestedAt != 0L && now - testRequestedAt <= TEST_WINDOW_MS
            val verdict = CallGuard.evaluate(fetched, deviceId, store.policy(), store.history(), now, utcOffsetMinutes(), dndActive(), busy, testRequested)
            // A call that cannot be shown must not "ring" (and later count as a miss toward the pause): refuse it with its own reason.
            val final = if (verdict == CallVerdict.RING && !notifier.notificationsAllowed()) CallVerdict.NOTIFICATIONS_OFF else verdict
            if (final == CallVerdict.RING && fetched.trigger == CallTrigger.TEST) testRequestedAt = 0L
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
        notifier.showRinging(invitation, store.issueNonce(invitation.id))
        runCatching { api(invitation.origin)?.report(invitation.origin, invitation.id, "ringing") }
        ringTimer?.cancel()
        ringTimer = scope.launch {
            delay(invitation.remainingMs(clock()).coerceAtLeast(0L))
            if (_ringing.value?.id == invitation.id) missed(invitation)
        }
    }

    private suspend fun missed(invitation: CallInvitation) {
        store.revokeNonce(invitation.id)
        _ringing.value = null
        notifier.cancelRinging()
        addRecord(invitation, "missed")
        notifier.showMissed(invitation)
        runCatching { api(invitation.origin)?.report(invitation.origin, invitation.id, "missed") }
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
        store.revokeNonce(id)
        ringTimer?.cancel()
        _ringing.value = null
        notifier.cancelRinging()
        // After a process restart nothing is ringing in memory: the user's Decline still tells the host, so it doesn't wait for a miss.
        val invitation = current ?: run { runCatching { api(origin)?.report(origin, id, "declined") }; return }
        addRecord(invitation, "declined")
        runCatching { api(origin)?.report(origin, id, "declined") }
    }

    /**
     * Picks up. Re-checks the invitation with the host first (the process may have restarted since it rang) and stops
     * if the host says it is over. The host's yes is final: a conflict means the call is gone.
     */
    suspend fun answer(origin: String, id: String): AnswerResult {
        val host = api(origin) ?: return AnswerResult.Gone("This call is no longer available.")
        var invitation = _ringing.value?.takeIf { it.id == id }
        if (invitation == null) {
            // Cold answer from the shade after the process died: fetch again and run every check as if it had just arrived.
            val me = deviceId(origin) ?: return AnswerResult.Gone("This call is no longer available.")
            val fetched = try { host.fetch(origin, id) } catch (e: Exception) { null } ?: return AnswerResult.Gone("This call is no longer available.")
            val verdict = CallGuard.evaluate(fetched, me, store.policy(), store.history(), clock(), utcOffsetMinutes(), dndActive(), busy = answered != null || inCall())
            if (verdict != CallVerdict.RING) return AnswerResult.Gone("This call has ended.")
            invitation = fetched
        }
        if (invitation.remainingMs(clock()) <= 0) return AnswerResult.Gone("This call has ended.")
        store.revokeNonce(id)
        val report = try { host.report(origin, id, "answered") } catch (e: Exception) { null }
        // A refusal from the host (expired, cancelled, answered elsewhere) ends it. An unreachable host does not: the call can still happen.
        if (report != null && !report.accepted) {
            ringTimer?.cancel(); _ringing.value = null; notifier.cancelRinging()
            return AnswerResult.Gone("This call has ended.")
        }
        ringTimer?.cancel()
        _ringing.value = null
        notifier.cancelRinging()
        answered = invitation
        addRecord(invitation, "answered")
        // Busy until the call ends, or until it never starts: this clears itself if nothing takes the call over.
        watchCall(invitation)
        return AnswerResult.Answered(invitation)
    }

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
        addRecord(invitation, "failed", detail = reason)
        val end = clock()
        scope.launch { runCatching { api(invitation.origin)?.report(invitation.origin, invitation.id, "answered", reason = "start_failed", endedAtMs = end, durationS = 0) } }
    }

    /** The call just answered, held for the activity that takes the user into the conversation. */
    fun answeredCall(): CallInvitation? = answered

    private fun watchCall(invitation: CallInvitation) {
        callWatch?.cancel()
        val started = clock()
        callWatch = scope.launch {
            var seenActive = false
            // The voice service starts a moment after Answer: wait for it, then for it to end, or for the length cap.
            while (true) {
                delay(1_000)
                val active = inCall()
                if (active) seenActive = true
                val elapsed = clock() - started
                if (seenActive && !active) break
                if (!seenActive && elapsed > START_TIMEOUT_MS) break
                if (active && elapsed > invitation.maxCallSeconds * 1000L) { endCall(); break }
            }
            val end = clock()
            if (answered?.id == invitation.id) answered = null
            if (pendingAnswer?.id == invitation.id) pendingAnswer = null
            runCatching { api(invitation.origin)?.report(invitation.origin, invitation.id, "answered", endedAtMs = end, durationS = ((end - started) / 1000).toInt()) }
        }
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

    suspend fun requestTest(origin: String): Result<String> = runCatching {
        val host = api(origin) ?: error("This host isn't paired yet.")
        // Open the window before asking: the notice can reach the lane before the answer reaches us.
        testRequestedAt = clock()
        host.requestTest(origin)
    }.onFailure { testRequestedAt = 0L }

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

        /** Do Not Disturb is on (any filter other than "allow all"): never rung through. */
        fun dndActive(context: Context): Boolean = runCatching {
            context.getSystemService(NotificationManager::class.java).currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
        }.getOrDefault(false)
    }
}
