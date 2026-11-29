package app.hermes.companion

import app.hermes.hands.client.HandsEventStream
import app.hermes.hands.client.StreamHealth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * Turns Hands' event stream into "check now" nudges, and tells the notification relay when it may poll less.
 *
 * - The stream runs only while it is wanted ([sync]): Hands is connected and notification forwarding is on.
 *   Otherwise nothing is connected at all. It is one loopback socket: no wake lock, no foreground service.
 * - Events carry no payload here. A `notification` event only means "ask Hands now"; delivery still goes through the
 *   consented notification commands, so nothing new is trusted or stored.
 * - A refused token or a Hands without the route ends the stream. It is tried again when [reset] says the connection
 *   changed, when [sync] is given a different `handsKey` (Hands was updated), and otherwise on a slow timer
 *   (15, 30, then every 60 minutes). Polling carries on meanwhile.
 * - Hands does not replay events missed while disconnected, so every change in stream health also nudges one ordinary poll.
 */
class HandsEventBridge(
    private val stream: HandsEventStream,
    private val scope: CoroutineScope,
    private val onNotification: () -> Unit,
    private val onHealthChange: () -> Unit,
    /** After a refusal or a missing route the stream is tried again on a timer too, slowly: each wait is the next entry, the last repeats. */
    private val retryDelaysMs: List<Long> = listOf(15 * 60_000L, 30 * 60_000L, 60 * 60_000L),
    private val sleep: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
) {
    private var job: Job? = null
    private var healthJob: Job? = null
    private var gaveUpFor: String? = null
    private var retryAfterReset = false
    private var retryJob: Job? = null
    private var retryCount = 0
    private var lastWanted = false
    private var lastKey = ""
    private val mutableLive = MutableStateFlow(false)

    /** True only while Hands has said `ready` on an open stream: events are arriving as they happen. */
    val live: StateFlow<Boolean> = mutableLive

    /**
     * [wanted]: whether anything needs the stream right now. [handsKey] identifies the installed Hands
     * (for example its version); a terminal refusal is retried once it changes.
     */
    @Synchronized fun sync(wanted: Boolean, handsKey: String) {
        lastWanted = wanted; lastKey = handsKey
        if (!wanted) { stop(); return }
        if (job?.isActive == true) return
        val health = stream.health.value
        val gaveUp = (health == StreamHealth.AUTH_FAILED || health == StreamHealth.NOT_OFFERED) && !retryAfterReset
        if (gaveUp) {
            if (gaveUpFor == null) gaveUpFor = handsKey
            if (gaveUpFor == handsKey) return
        }
        gaveUpFor = null
        retryAfterReset = false
        start()
    }

    /** The approved connection changed: a refusal no longer applies. */
    @Synchronized fun reset() { stop(); gaveUpFor = null; retryAfterReset = true; retryCount = 0 }

    @Synchronized fun stop() {
        retryJob?.cancel(); retryJob = null
        job?.cancel(); job = null
        healthJob?.cancel(); healthJob = null
        if (mutableLive.value) { mutableLive.value = false; onHealthChange() }
    }

    private fun start() {
        healthJob = scope.launch(Dispatchers.Default) {
            stream.health.collect { health ->
                val live = health == StreamHealth.LIVE
                if (live) synchronized(this@HandsEventBridge) { retryCount = 0 }
                if (mutableLive.value != live) mutableLive.value = live
                onHealthChange()
            }
        }
        job = scope.launch(Dispatchers.IO) {
            stream.events(setOf("notification")).collect { onNotification() }
            // The flow ended on its own (refusal, route missing, connection removed): the health flow holds the reason.
            val health = stream.health.value
            if (health == StreamHealth.AUTH_FAILED || health == StreamHealth.NOT_OFFERED) scheduleRetry()
        }
    }

    @Synchronized private fun scheduleRetry() {
        if (retryJob?.isActive == true || !lastWanted) return
        val wait = retryDelaysMs[retryCount.coerceIn(0, retryDelaysMs.lastIndex)]
        retryCount++
        retryJob = scope.launch {
            sleep(wait)
            synchronized(this@HandsEventBridge) { retryAfterReset = true; gaveUpFor = null }
            sync(lastWanted, lastKey)
        }
    }
}
