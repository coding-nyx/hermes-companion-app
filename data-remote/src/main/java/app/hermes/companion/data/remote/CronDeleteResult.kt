package app.hermes.companion.data.remote

/**
 * What a `DELETE /api/cron/jobs/{id}` told us. The host answers 404 both for "no such job" and for a
 * host that has no such route, so [NotFound] is not a verdict: the caller re-reads the list and decides.
 */
sealed interface CronDeleteResult {
    /** The host removed the schedule. */
    data object Deleted : CronDeleteResult

    /** 404: the schedule is already gone, or this host has no delete route. Check the list to tell which. */
    data object NotFound : CronDeleteResult

    /** 405/501: the host has the path but does not allow deleting. */
    data object Unsupported : CronDeleteResult

    /** Anything else: authentication, the host being down, the network. [code] is `http_<status>` or `network`. */
    data class Failed(val code: String, val message: String) : CronDeleteResult
}
