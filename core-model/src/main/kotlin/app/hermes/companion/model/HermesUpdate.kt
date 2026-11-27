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
    /** Epoch seconds, or 0 when the host did not say. */
    val atSec: Long = 0,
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

/** One thing the host says is still to do after an update (`followups[]` of the receipt). */
data class UpdateFollowUp(val step: String, val reason: String)

/** What the host asks the person to do next (`user_action` of the receipt): plain text, and a command when it gave one. */
data class UpdateUserAction(val text: String, val command: String = "")

/**
 * The host's durable record of an update run (`receipt` of the status route). It survives the dashboard restarting itself mid-update.
 * The host falls back to the LATEST receipt of any run when this action has none of its own, so [actionId] can belong to
 * another run or be null: a receipt only counts for an update when its id equals that update's id.
 */
data class UpdateReceipt(
    val actionId: String?,
    val outcome: Outcome,
    val postVersion: String?,
    val followUps: List<UpdateFollowUp> = emptyList(),
    val userAction: UpdateUserAction? = null,
) {
    /** `running | success | partial | failed | refused | interrupted`; anything else is [UNKNOWN] and never a verdict. */
    enum class Outcome { RUNNING, SUCCESS, PARTIAL, FAILED, REFUSED, INTERRUPTED, UNKNOWN }
}

/**
 * One read of `GET /api/actions/hermes-update/status`.
 * [running] and [exitCode] are null when the host did not say (after the dashboard restarts itself it says neither).
 * [markerIds] are the ids of every `=== hermes-update completed <id> ===` line in the tail; a marker is printed for any
 * completion, including a failed one, so it is never a verdict. [actionId] is the host's own id, present only when its
 * durable completion marker matched this action.
 */
data class HermesUpdateProgress(
    val running: Boolean?,
    val exitCode: Int?,
    val log: List<String>,
    val receipt: UpdateReceipt?,
    val markerIds: List<String>,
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
        /** Updating moves Hermes back to this release instead of forward. Blank for a normal update. */
        val rollbackTo: String = "",
        /** The host is holding this update back; its [message] says why. */
        val held: Boolean = false,
        val message: String = "",
    ) : HermesUpdateUi
    data class CantCheck(val reason: String) : HermesUpdateUi
    /** The host cannot update itself from here (container, package manager, managed runtime, refused). */
    data class ManagedElsewhere(
        val version: String,
        val message: String,
        /** Only a real command to run by hand; text such as "update via the desktop app" is folded into [message]. */
        val command: String,
        val updateAvailable: Boolean,
        val checkedAtMs: Long = 0,
    ) : HermesUpdateUi
    data class Updating(
        val actionId: String,
        val lastLine: String,
        val reconnecting: Boolean,
        /** False on an older host with no status route: we can only wait and re-check the version. */
        val canFollow: Boolean,
        val startedAtMs: Long,
    ) : HermesUpdateUi
    /**
     * [version] is blank when the host did not say which version it is on now; the old version is never shown here.
     * [followUps] are the host's own words for what is still to do: a non-empty list is never plain success.
     */
    data class Updated(
        val version: String,
        val probing: Boolean,
        val probe: UpdateProbeReport?,
        val followUps: List<String> = emptyList(),
        val followUpCommand: String = "",
    ) : HermesUpdateUi
    data class Failed(val reason: String, val logTail: List<String>, val command: String?) : HermesUpdateUi
    /** Companion stopped waiting without a verdict from the host. The update may still have finished; Check now looks again. */
    data class Unconfirmed(val startedAtMs: Long) : HermesUpdateUi

    /**
     * A host that is behind gets the badge, whether Companion can apply the update or the user must do it by hand,
     * as long as the check is recent: an old record is a hint, not news.
     */
    fun offersUpdateBadge(now: Long = System.currentTimeMillis()): Boolean = when (this) {
        is Available -> isRecent(checkedAtMs, now)
        is ManagedElsewhere -> updateAvailable && isRecent(checkedAtMs, now)
        else -> false
    }

    companion object {
        const val BADGE_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
        /** A record from the future (the clock went back) counts as recent: better a stale badge than none. */
        private fun isRecent(checkedAtMs: Long, now: Long) = checkedAtMs <= 0 || now - checkedAtMs <= BADGE_MAX_AGE_MS
    }
}

/** Tells a command a person can run from words such as "Manage updates from within the desktop app". */
object UpdateCommandText {
    private val shellWords = setOf("hermes", "docker", "docker-compose", "podman", "apt", "apt-get", "nix", "nix-env", "nixos-rebuild", "git", "pip", "pip3", "pipx", "uv", "brew", "npm", "npx", "curl", "wget", "sh", "bash", "snap", "flatpak", "cd", "systemctl", "helm", "kubectl")
    fun isRunnable(text: String): Boolean {
        val t = text.trim().removePrefix("sudo ").trim()
        if (t.isEmpty()) return false
        val first = t.substringBefore(' ').lowercase()
        return first in shellWords || t.startsWith("./") || t.startsWith("/") || t.contains("&&")
    }
}
