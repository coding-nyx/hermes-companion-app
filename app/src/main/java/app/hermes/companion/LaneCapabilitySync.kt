package app.hermes.companion

import app.hermes.companion.domain.DeviceLanePolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Registers the device lane again when Hands reports a different set of tools than the one the host was given
 * (Hands was updated, or it answered after the lane opened).
 *
 * Debounced: a Hands that is restarting can report a partial list for a moment, so the change must hold for
 * [settleMs] and is checked again against the latest report before acting. It never interrupts an agent session:
 * while Companion holds control it waits, and applies the change once the holders are released.
 */
internal class LaneCapabilitySync(
    private val scope: CoroutineScope,
    private val settleMs: Long,
    private val latestReport: () -> Collection<String>,
    private val hasOpenLane: () -> Boolean,
    /** Registering again closes the lane and releases whatever an agent holds, so it waits for that to end. */
    private val hasHolders: suspend () -> Boolean,
    private val holderRecheckMs: Long = 5_000L,
    private val reregister: () -> Unit,
) {
    @Volatile private var registered: List<String>? = null
    private var job: Job? = null

    /** What the host was just given (after [DeviceLanePolicy.filterCapabilities]). */
    fun registered(capabilities: Collection<String>) { registered = DeviceLanePolicy.filterCapabilities(capabilities.toList()) }

    /** Hands reported [reported]. */
    @Synchronized fun onReport(reported: Collection<String>) {
        val before = registered ?: return
        if (DeviceLanePolicy.filterCapabilities(reported.toList()).toSet() == before.toSet()) { job?.cancel(); job = null; return }
        if (!hasOpenLane()) return
        job?.cancel()
        job = scope.launch {
            delay(settleMs)
            while (hasHolders()) delay(holderRecheckMs)
            val current = registered ?: return@launch
            if (DeviceLanePolicy.filterCapabilities(latestReport().toList()).toSet() != current.toSet()) reregister()
        }
    }
}
