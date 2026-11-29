package app.hermes.companion.voice.route

import android.media.AudioDeviceInfo
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Chooses and applies where call audio goes. Every method may be called from any thread; the router does its
 * work on one dispatcher (main on a phone), so its state is never touched by two threads at once.
 *
 * Rules: a connected Bluetooth or wired headset wins; with none the loudspeaker is used (as before), and the
 * earpiece only when the caller picks it. A manual pick holds for the rest of the call. If the chosen device
 * disappears the call falls back to the rules and says so; no route change ever ends the call.
 */
interface CallAudioRouter {
    val state: StateFlow<RouteState>
    /** Begin routing: applies the rules and starts following device changes. */
    fun start(): Boolean
    /** Stop following devices and give the platform its default communication route back. */
    fun stop()
    /** The caller picked [id] for this call. False when that route is not available. */
    fun select(id: Int): Boolean
    /** Back to the rules (headset when connected, else speaker). */
    fun automatic(): Boolean
    /** Re-read devices, e.g. after the Bluetooth permission was granted. */
    fun refresh()
    /** Clears the headset notice and any switch problem once they have been shown. */
    fun clearNotice()
    /** The headset microphone that belongs to the active route, or null for the platform default. */
    fun preferredInput(): AudioDeviceInfo?
}

class AudioManagerRouter(
    private val port: AudioPort,
    private val main: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val settleMs: Long = 2_000,
    private val bluetoothSettleMs: Long = 4_000,
    /** How long a vanished headset is waited for before the call falls back; a headset that returns changes nothing. */
    private val removalGraceMs: Long = 1_200,
    /** The longest a call from another thread waits for the router's thread. */
    private val hopTimeoutMs: Long = 3_000,
) : CallAudioRouter {
    private val scope = CoroutineScope(SupervisorJob() + main)
    /** Calls from other threads queue here, apart from [scope], so [stop] cancelling its jobs never strands a waiting caller. */
    private val hops = CoroutineScope(SupervisorJob() + main)
    private val mutable = MutableStateFlow(RouteState())
    override val state: StateFlow<RouteState> = mutable.asStateFlow()

    // Everything below is touched only on [main].
    private var listener: AutoCloseable? = null
    @Volatile private var running = false
    private val evaluating = AtomicBoolean(false)
    private var userChoice: Int? = null
    private var weChangedPlatform = false
    private var settleJob: Job? = null
    private var removalJob: Job? = null
    /** The active headset that just vanished; the call stays as it is until the grace period ends. */
    private var vanished: AudioRoute? = null
    /** Whether the switch now pending should be announced as a headset arriving, once the platform confirms it. */
    private var pendingAnnounce = false
    /** Routes the platform refused or never switched to: skipped until the device list changes. */
    private val blocked = HashSet<Int>()
    private var lastIds: Set<Int> = emptySet()

    // start and stop always run, even if their caller gave up waiting: a skipped stop would leak a running router,
    // and a late start is undone by the stop that follows it in the same queue.
    override fun start(): Boolean = onMain(false, mustRun = true) {
        if (running) return@onMain true
        running = true
        listener = try { port.listen { scheduleEvaluate() } } catch (e: RuntimeException) { null }
        evaluate(initial = true)
        true
    }

    override fun stop() = onMain(Unit, mustRun = true) {
        if (!running) return@onMain
        running = false
        evaluating.set(false)
        scope.coroutineContext.cancelChildren()
        settleJob = null; removalJob = null; vanished = null
        runCatching { listener?.close() }; listener = null
        if (weChangedPlatform) runCatching { port.clearCommunicationDevice() }
        weChangedPlatform = false
        userChoice = null; blocked.clear(); lastIds = emptySet()
        mutable.value = RouteState()
    }

    override fun select(id: Int): Boolean = onMain(false) {
        if (!running) return@onMain false
        if (mutable.value.available.none { it.id == id }) return@onMain false
        userChoice = id; blocked.remove(id)
        mutable.value = mutable.value.copy(problem = null, notice = null)
        evaluate()
        true
    }

    override fun automatic(): Boolean = onMain(false) {
        if (!running) return@onMain false
        userChoice = null; blocked.clear()
        mutable.value = mutable.value.copy(problem = null)
        evaluate()
        true
    }

    override fun refresh() = onMain(Unit) { if (running) evaluate() }

    override fun clearNotice() = onMain(Unit) {
        val now = mutable.value
        if (now.notice != null || now.problem != null) mutable.value = now.copy(notice = null, problem = null)
    }

    override fun preferredInput(): AudioDeviceInfo? = onMain(null) {
        mutable.value.active?.let { runCatching { port.inputDeviceFor(it) }.getOrNull() }
    }

    /**
     * Runs [block] on the router's thread: inline when already there, otherwise the caller waits (bounded) for it.
     * A caller that gave up is not served late and the queued block is skipped, unless it is [mustRun].
     */
    private fun <T> onMain(default: T, mustRun: Boolean = false, block: () -> T): T {
        if (!main.isDispatchNeeded(EmptyCoroutineContext)) return block()
        val gaveUp = AtomicBoolean(false)
        val result = CompletableDeferred<T>()
        hops.launch {
            if (gaveUp.get() && !mustRun) result.cancel()
            else try { result.complete(block()) } catch (e: Throwable) { result.completeExceptionally(e) }
        }
        return runBlocking { withTimeoutOrNull(hopTimeoutMs) { result.await() } ?: run { gaveUp.set(true); default } }
    }

    /** Device callbacks arrive in bursts (a headset connecting adds several devices); one evaluation covers them. */
    private fun scheduleEvaluate() {
        if (!evaluating.compareAndSet(false, true)) return
        scope.launch { evaluating.set(false); if (running) evaluate() }
    }

    private fun evaluate(initial: Boolean = false, forceApply: Boolean = false) {
        val routes = RouteRules.routes(guarded(emptyList()) { port.communicationDevices() }, guarded(emptyList()) { port.outputDevices() })
        val ids = routes.map { it.id }.toSet()
        if (ids != lastIds) { blocked.clear(); lastIds = ids }
        val before = mutable.value
        mutable.value = before.copy(available = routes, needsBluetoothPermission = guarded(false) { !port.hasBluetoothPermission() })

        val active = before.active
        var announce = !initial
        val away = vanished
        if (away != null) {
            // Waiting out a headset that may come straight back.
            val back = routes.firstOrNull { it.id == away.id } ?: routes.firstOrNull { RouteRules.sameDevice(it, away) }
            if (back != null) {
                removalJob?.cancel(); vanished = null
                announce = false // The same device returned: nothing to say.
            } else if (RouteRules.automatic(routes, blocked)?.let { it.isHeadset && it.viaCommunicationDevice } == true) {
                removalJob?.cancel(); vanished = null // A different headset arrived: use it at once.
            } else return
        } else if (!initial && removalGraceMs > 0 && active != null && active.isHeadset && routes.none { it.id == active.id }) {
            vanished = active
            mutable.value = mutable.value.copy(settling = true)
            removalJob = scope.launch {
                delay(removalGraceMs)
                val gone = vanished ?: return@launch
                vanished = null
                if (running) expire(gone)
            }
            return
        }
        if (vanished == null && mutable.value.settling) mutable.value = mutable.value.copy(settling = false)
        settle(routes, before, forceApply, announce)
    }

    /** The grace period passed and the headset is still gone: say so and fall back. */
    private fun expire(gone: AudioRoute) {
        val now = mutable.value
        if (now.active?.id == gone.id) mutable.value = now.copy(active = null, notice = RouteNotice.HEADSET_REMOVED)
        evaluate(forceApply = true)
    }

    private fun settle(routes: List<AudioRoute>, before: RouteState, forceApply: Boolean, announce: Boolean) {
        val choice = userChoice?.let { id -> routes.firstOrNull { it.id == id } }
        if (userChoice != null && choice == null) userChoice = null // The route the caller picked is gone.
        val target = choice ?: RouteRules.automatic(routes, blocked)
        val now = mutable.value
        mutable.value = now.copy(automatic = userChoice == null, active = now.active?.takeIf { a -> routes.any { it.id == a.id } })

        // The platform confirmed a pending switch: settle without waiting for the poll.
        val pending = mutable.value.pending
        if (pending != null && confirmed(pending)) {
            settleJob?.cancel()
            confirm(pending, announce = pendingAnnounce)
        }
        if (target == null) return
        if (mutable.value.pending?.id == target.id) return
        val loud = announce && choice == null && target.isHeadset
        if (!forceApply && mutable.value.active?.id == target.id && (!target.viaCommunicationDevice || confirmed(target))) return
        if (!forceApply && target.viaCommunicationDevice && confirmed(target)) {
            // The platform already moved there on its own (a headset connecting): adopt it.
            confirm(target, announce = loud && before.active?.id != target.id)
            return
        }
        apply(target, announce = loud)
    }

    /** Whether the platform is really on [route]: the communication device, or for headphones where playback verifiably goes. */
    private fun confirmed(route: AudioRoute): Boolean =
        if (route.viaCommunicationDevice) platformActiveId() == route.id
        else guarded<DeviceInfo?>(null) { port.voiceOutputRoute() }?.let { RouteRules.isBluetoothOutput(it.type) } ?: true

    private fun confirm(route: AudioRoute, announce: Boolean) {
        val now = mutable.value
        mutable.value = now.copy(active = route, pending = null,
            notice = if (announce && route.isHeadset) RouteNotice.HEADSET_CONNECTED else now.notice)
    }

    private fun apply(route: AudioRoute, announce: Boolean) {
        settleJob?.cancel()
        val accepted = if (route.viaCommunicationDevice) guarded(false) { port.setCommunicationDevice(route.id) }
        else {
            // Bluetooth headphones without a microphone: let the platform use its default output.
            guarded(Unit) { port.clearCommunicationDevice() }
            weChangedPlatform = false
            true
        }
        if (!accepted) { failed(route); return }
        if (route.viaCommunicationDevice) weChangedPlatform = true
        if (confirmed(route)) { confirm(route, announce); return } // Most switches finish before the call returns.
        mutable.value = mutable.value.copy(pending = route)
        pendingAnnounce = announce
        settleJob = scope.launch {
            try {
                val limit = if (route.kind == RouteKind.BLUETOOTH) bluetoothSettleMs else settleMs
                var waited = 0L
                while (waited < limit && !confirmed(route)) { delay(POLL_MS); waited += POLL_MS }
                if (confirmed(route)) confirm(route, announce) else failed(route)
            } catch (e: CancellationException) { throw e }
            catch (e: Throwable) { failed(route) }
        }
    }

    /**
     * The platform refused [route] or never switched to it. It is skipped, the problem is shown, and the next
     * candidate is applied (ending at the speaker) so the call is never left on whatever Android defaults to.
     */
    private fun failed(route: AudioRoute) {
        settleJob = null
        blocked += route.id
        if (userChoice == route.id) userChoice = null
        mutable.value = mutable.value.copy(pending = null, problem = RouteProblem.SWITCH_FAILED, automatic = userChoice == null)
        // A request that stalled may still land later: always re-assert the next route, even if it looks active.
        evaluate(forceApply = true)
        if (mutable.value.active == null && mutable.value.pending == null &&
            RouteRules.automatic(mutable.value.available, blocked) == null) {
            // Nothing else to try: hand audio back to Android rather than hold a half-made switch.
            guarded(Unit) { port.clearCommunicationDevice() }
            weChangedPlatform = false
        }
    }

    private fun platformActiveId(): Int? = guarded(null) { port.activeCommunicationDevice()?.id }

    /** The port promises not to throw; a platform that does anyway reads as "nothing available", never a crash. */
    private inline fun <T> guarded(default: T, block: () -> T): T = try { block() } catch (e: RuntimeException) { default }

    private companion object { const val POLL_MS = 50L }
}
