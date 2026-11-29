package app.hermes.companion.voice.route

import android.media.AudioDeviceInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Chooses and applies where call audio goes. Main thread only, like the audio session that owns it.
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
    fun clearNotice()
    /** The microphone that belongs to the active route, or null for the platform default. */
    fun preferredInput(): AudioDeviceInfo?
}

class AudioManagerRouter(
    private val port: AudioPort,
    private val scope: CoroutineScope,
    private val settleMs: Long = 2_000,
    private val bluetoothSettleMs: Long = 4_000,
) : CallAudioRouter {
    private val mutable = MutableStateFlow(RouteState())
    override val state: StateFlow<RouteState> = mutable.asStateFlow()
    private var listener: AutoCloseable? = null
    private var running = false
    private var userChoice: Int? = null
    private var weChangedPlatform = false
    private var settleJob: Job? = null
    /** A route the platform refused or never switched to: not retried until the device list changes. */
    private var blockedId: Int? = null
    private var lastIds: Set<Int> = emptySet()

    override fun start(): Boolean {
        if (running) return true
        running = true
        listener = try { port.listen { if (running) evaluate() } } catch (e: RuntimeException) { null }
        evaluate(initial = true)
        return true
    }

    override fun stop() {
        if (!running) return
        running = false
        settleJob?.cancel(); settleJob = null
        runCatching { listener?.close() }; listener = null
        if (weChangedPlatform) runCatching { port.clearCommunicationDevice() }
        weChangedPlatform = false
        userChoice = null; blockedId = null; lastIds = emptySet()
        mutable.value = RouteState()
    }

    override fun select(id: Int): Boolean {
        if (!running) return false
        if (mutable.value.available.none { it.id == id }) return false
        userChoice = id; blockedId = null
        mutable.value = mutable.value.copy(problem = null, notice = null)
        evaluate()
        return true
    }

    override fun automatic(): Boolean {
        if (!running) return false
        userChoice = null; blockedId = null
        mutable.value = mutable.value.copy(problem = null)
        evaluate()
        return true
    }

    override fun refresh() { if (running) evaluate() }

    override fun clearNotice() { if (mutable.value.notice != null) mutable.value = mutable.value.copy(notice = null) }

    override fun preferredInput(): AudioDeviceInfo? = mutable.value.active?.let { runCatching { port.inputDeviceFor(it) }.getOrNull() }

    private fun evaluate(initial: Boolean = false) {
        val routes = RouteRules.routes(guarded(emptyList()) { port.communicationDevices() }, guarded(emptyList()) { port.outputDevices() })
        val ids = routes.map { it.id }.toSet()
        if (ids != lastIds) { blockedId = null; lastIds = ids }
        val before = mutable.value
        val choice = userChoice?.let { id -> routes.firstOrNull { it.id == id } }
        if (userChoice != null && choice == null) userChoice = null // The route the caller picked is gone.
        val target = choice ?: RouteRules.automatic(routes)

        val active = before.active
        val headsetGone = !initial && active != null && active.isHeadset && routes.none { it.id == active.id }
        var notice = before.notice
        if (headsetGone) notice = RouteNotice.HEADSET_REMOVED
        else if (!initial && choice == null && target != null && target.isHeadset && target.id != active?.id && target.id != before.pending?.id)
            notice = RouteNotice.HEADSET_CONNECTED
        val needsPermission = routes.none { it.kind == RouteKind.BLUETOOTH } && guarded(false) { !port.hasBluetoothPermission() && port.bluetoothPresent() }
        mutable.value = before.copy(available = routes, automatic = userChoice == null, notice = notice,
            needsBluetoothPermission = needsPermission, active = active?.takeIf { a -> routes.any { it.id == a.id } })

        // The platform confirmed a pending switch: settle without waiting for the poll.
        val pending = mutable.value.pending
        if (pending != null && platformActiveId() == pending.id) {
            settleJob?.cancel()
            mutable.value = mutable.value.copy(active = pending, pending = null)
        }
        if (target == null || blockedId == target.id) return
        if (mutable.value.pending?.id == target.id) return
        val there = if (target.viaCommunicationDevice) platformActiveId() == target.id else mutable.value.active?.id == target.id
        if (there) {
            if (mutable.value.active?.id != target.id) mutable.value = mutable.value.copy(active = target, pending = null)
            return
        }
        apply(target)
    }

    private fun apply(route: AudioRoute) {
        settleJob?.cancel()
        val previous = mutable.value.active
        if (!route.viaCommunicationDevice) {
            // Bluetooth headphones without a microphone: let the platform use its default output.
            guarded(Unit) { port.clearCommunicationDevice() }
            weChangedPlatform = false
            mutable.value = mutable.value.copy(active = route, pending = null, problem = null)
            return
        }
        if (!guarded(false) { port.setCommunicationDevice(route.id) }) {
            blockedId = route.id
            mutable.value = mutable.value.copy(pending = null, problem = RouteProblem.SWITCH_FAILED)
            if (userChoice == route.id) { userChoice = null; mutable.value = mutable.value.copy(automatic = true) }
            return
        }
        weChangedPlatform = true
        if (platformActiveId() == route.id) {
            // Most switches complete before the call returns; only a slow Bluetooth link needs the wait.
            mutable.value = mutable.value.copy(active = route, pending = null, problem = null)
            return
        }
        mutable.value = mutable.value.copy(pending = route, problem = null)
        settleJob = scope.launch {
            val limit = if (route.kind == RouteKind.BLUETOOTH) bluetoothSettleMs else settleMs
            var waited = 0L
            while (waited < limit && platformActiveId() != route.id) { delay(POLL_MS); waited += POLL_MS }
            if (platformActiveId() == route.id) {
                mutable.value = mutable.value.copy(active = route, pending = null)
            } else {
                // Never became active: put the old route back and say so. The call carries on.
                blockedId = route.id
                if (previous != null && previous.viaCommunicationDevice) guarded(false) { port.setCommunicationDevice(previous.id) }
                else guarded(Unit) { port.clearCommunicationDevice() }
                if (userChoice == route.id) userChoice = null
                mutable.value = mutable.value.copy(pending = null, problem = RouteProblem.SWITCH_FAILED, automatic = userChoice == null)
            }
        }
    }

    private fun platformActiveId(): Int? = guarded(null) { port.activeCommunicationDevice()?.id }

    /** The port promises not to throw; a platform that does anyway reads as "nothing available", never a crash. */
    private inline fun <T> guarded(default: T, block: () -> T): T = try { block() } catch (e: RuntimeException) { default }

    private companion object { const val POLL_MS = 50L }
}
