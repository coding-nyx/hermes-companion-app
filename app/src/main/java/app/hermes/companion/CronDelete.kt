package app.hermes.companion

import app.hermes.companion.data.remote.CronDeleteResult
import app.hermes.companion.model.CronJob

/** Shown in a schedule's detail sheet when the host does not offer deleting at all. */
internal const val CRON_DELETE_UNSUPPORTED = "This host can’t delete schedules."

/** Shown when a delete did not go through for any other reason; the schedule is still there. */
internal const val CRON_DELETE_FAILED = "Couldn’t delete this schedule. Try again."

/** A delete that did not go through, kept against the schedule it was for. */
data class CronDeleteFailure(val jobId: String, val message: String)

internal enum class CronDeleteOutcome { DELETED, UNSUPPORTED, FAILED }

/**
 * Turns what the host said into what the person needs to know. A 404 is ambiguous (the schedule is
 * already gone, or the host has no delete route), so [reread] settles it: if the schedule is no longer
 * in the host's list it counts as deleted, if it is still there the host cannot delete it, and if the
 * list cannot be read nothing is known, so it is a failure.
 */
internal suspend fun cronDeleteOutcome(result: CronDeleteResult, jobId: String, reread: suspend () -> List<CronJob>?): CronDeleteOutcome =
    when (result) {
        CronDeleteResult.Deleted -> CronDeleteOutcome.DELETED
        CronDeleteResult.Unsupported -> CronDeleteOutcome.UNSUPPORTED
        is CronDeleteResult.Failed -> CronDeleteOutcome.FAILED
        CronDeleteResult.NotFound -> when (val jobs = reread()) {
            null -> CronDeleteOutcome.FAILED
            else -> if (jobs.none { it.id == jobId }) CronDeleteOutcome.DELETED else CronDeleteOutcome.UNSUPPORTED
        }
    }

/**
 * Only a delete the host confirmed removes the row, and only that row: the rest of the list, and any
 * refresh warning already on screen, stay as they were. A failed delete keeps every schedule.
 */
internal fun CompanionState.withCronDeleteOutcome(jobId: String, outcome: CronDeleteOutcome): CompanionState = when (outcome) {
    CronDeleteOutcome.DELETED -> copy(cronJobs = cronJobs.filterNot { it.id == jobId }, cronLoading = false, cronDeleteFailure = null)
    CronDeleteOutcome.UNSUPPORTED -> copy(cronLoading = false, cronDeleteFailure = CronDeleteFailure(jobId, CRON_DELETE_UNSUPPORTED))
    CronDeleteOutcome.FAILED -> copy(cronLoading = false, cronDeleteFailure = CronDeleteFailure(jobId, CRON_DELETE_FAILED))
}
