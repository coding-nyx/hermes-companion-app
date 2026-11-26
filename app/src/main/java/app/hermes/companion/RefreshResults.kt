package app.hermes.companion

import app.hermes.companion.model.CronJob
import app.hermes.companion.model.GitStatus

/** Shown when a refresh fails but an earlier list is still on screen. */
internal const val REFRESH_FAILED_KEPT = "Couldn’t refresh. Showing the last saved list."

/**
 * A failed refresh never empties a list that is already on screen: the rows stay and an error line
 * says they may be stale. Only a first load with nothing to show reports the failure on its own.
 */
internal fun CompanionState.withCronResult(result: Result<List<CronJob>>): CompanionState = result.fold(
    { jobs -> copy(cronJobs = jobs, cronLoading = false, cronError = null) },
    { copy(cronLoading = false, cronError = if (cronJobs.isNotEmpty()) REFRESH_FAILED_KEPT else "Couldn’t load schedules.") },
)

internal fun CompanionState.withGitResult(result: Result<GitStatus>): CompanionState = result.fold(
    { status -> copy(gitStatus = status, gitLoading = false, gitError = null) },
    { copy(gitLoading = false, gitError = if (gitStatus != null) REFRESH_FAILED_KEPT else "Couldn’t read changes from the host.") },
)

/**
 * [unsupported]: the host plugin has no agent sessions at all, so an empty list is the truth.
 * [fallback]: the message for a failure with nothing to keep.
 */
internal fun CompanionState.withAgentSessionsFailure(unsupported: Boolean, fallback: String): CompanionState = copy(
    agentSessionsLoading = false,
    agentSessions = if (unsupported) emptyList() else agentSessions,
    agentError = when {
        unsupported -> "host plugin has no agent sessions · update hermes-companion"
        agentSessions.isNotEmpty() -> REFRESH_FAILED_KEPT
        else -> fallback
    },
)
