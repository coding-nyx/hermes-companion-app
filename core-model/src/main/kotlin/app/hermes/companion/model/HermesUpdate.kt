package app.hermes.companion.model

import kotlinx.serialization.Serializable

/**
 * Hermes update (U1–U4). Types shared by the client, the update controller and the host screen.
 * Nothing here touches the network; the wire parsing lives in data-remote.
 */

/** One change the host reports it is behind by (`commits[]` of `GET /api/hermes/update/check`). */
@Serializable
data class UpdateCommit(
    val sha: String = "",
    val summary: String = "",
    val author: String = "",
    val at: String = "",
)

/** Answer of `POST /api/hermes/update`. A refusal arrives as HTTP 200 with `ok:false`, so it is a normal result, never dropped. */
sealed interface HermesUpdateStart {
    data class Started(val actionId: String, val pid: Int?) : HermesUpdateStart
    data class AlreadyRunning(val actionId: String?) : HermesUpdateStart
    /** The host said no in its own words. [command] is what to run by hand, when it gave one. */
    data class Refused(val code: String, val message: String, val command: String) : HermesUpdateStart
    /** HTTP, network or unreadable-answer failure. [code] is `http_NNN`, `network`, `bad_response` or `host_dashboard_down`. */
    data class Failed(val code: String, val message: String) : HermesUpdateStart
}

/** The host's durable record of how the last update ended. It survives the dashboard restarting itself mid-update. */
data class UpdateReceipt(
    val actionId: String?,
    val outcome: Outcome,
    val version: String?,
    val message: String?,
) {
    enum class Outcome { SUCCEEDED, FAILED, UNKNOWN }
}

/**
 * One read of `GET /api/actions/hermes-update/status`.
 * [running] is null when the host did not say. [completed] means the host's own completion marker
 * (`=== hermes-update completed <id> ===`) was in the log tail.
 */
data class HermesUpdateProgress(
    val running: Boolean?,
    val log: List<String>,
    val receipt: UpdateReceipt?,
    val completed: Boolean,
    val actionId: String?,
)

sealed interface HermesUpdateProgressResult {
    data class Progress(val progress: HermesUpdateProgress) : HermesUpdateProgressResult
    /** 404/405: an older host with no status route. We cannot follow progress there. */
    data object Unsupported : HermesUpdateProgressResult
    /** Expected while Hermes restarts. [code] is `http_NNN`, `network` or `bad_response`. */
    data class Failed(val code: String, val message: String) : HermesUpdateProgressResult
}

/** One read-only check run after an update to see whether Companion still works with the new version. */
data class UpdateProbeItem(
    val id: String,
    val label: String,
    val result: Result,
    val detail: String = "",
) {
    enum class Result { OK, FAILED, SKIPPED }
}

data class UpdateProbeReport(val items: List<UpdateProbeItem>) {
    val failed: List<UpdateProbeItem> get() = items.filter { it.result == UpdateProbeItem.Result.FAILED }
    val works: Boolean get() = failed.isEmpty()
}

/** What the Software section shows for one host. */
sealed interface HermesUpdateUi {
    data object Unknown : HermesUpdateUi
    data class Checking(val previous: HermesUpdateStatus? = null) : HermesUpdateUi
    data class UpToDate(val version: String, val checkedAtMs: Long) : HermesUpdateUi
    data class Available(
        val version: String,
        val behind: Int,
        val summary: String,
        val commits: List<UpdateCommit>,
        val checkedAtMs: Long,
    ) : HermesUpdateUi
    data class CantCheck(val reason: String) : HermesUpdateUi
    /** The host cannot update itself from here (container, package manager, managed runtime, refused). */
    data class ManagedElsewhere(
        val version: String,
        val message: String,
        val command: String,
        val updateAvailable: Boolean,
    ) : HermesUpdateUi
    data class Updating(
        val actionId: String,
        val lastLine: String,
        val reconnecting: Boolean,
        /** False on an older host with no status route: we can only wait and re-check the version. */
        val canFollow: Boolean,
        val startedAtMs: Long,
    ) : HermesUpdateUi
    data class Updated(val version: String, val probing: Boolean, val probe: UpdateProbeReport?) : HermesUpdateUi
    data class Failed(val reason: String, val logTail: List<String>, val command: String?) : HermesUpdateUi

    /** A host that is behind gets the badge, whether Companion can apply the update or the user must do it by hand. */
    val offersUpdateBadge: Boolean get() = this is Available || (this is ManagedElsewhere && updateAvailable)
}
