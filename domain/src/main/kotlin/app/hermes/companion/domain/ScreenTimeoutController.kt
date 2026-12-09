package app.hermes.companion.domain

/**
 * Serializes the durable compare-and-restore transaction around [ScreenTimeoutPolicy]. Platform
 * storage and Settings.System access are callbacks so the race behavior is JVM-testable.
 */
class ScreenTimeoutController(
    private val readCurrent: () -> Int?,
    private val writeCurrent: (Int) -> Boolean,
    private val loadOwed: () -> ScreenTimeoutPolicy.OwedRestore?,
    private val saveOwed: (ScreenTimeoutPolicy.OwedRestore) -> Boolean,
    private val clearOwed: () -> Boolean,
) {
    enum class Result {
        NONE,
        APPLIED,
        RESTORED,
        DROPPED_NOT_APPLIED,
        DROPPED_USER_CHANGED,
        READ_UNAVAILABLE,
        PERSIST_FAILED,
        WRITE_FAILED,
        RESTORE_PENDING,
    }

    companion object {
        const val MAX_RESTORE_RETRIES = 3
        private const val RETRY_BASE_MS = 2_000L

        /** Pure bounded retry decision; [retriesScheduled] excludes the initial attempt. */
        fun restoreRetryDelayMs(result: Result, retriesScheduled: Int): Long? =
            if (
                result in setOf(Result.RESTORE_PENDING, Result.READ_UNAVAILABLE) &&
                retriesScheduled in 0 until MAX_RESTORE_RETRIES
            ) RETRY_BASE_MS * (retriesScheduled + 1L) else null
    }

    @Synchronized
    fun arm(enabled: Boolean): Result {
        val current = readCurrent() ?: return Result.READ_UNAVAILABLE
        return when (val decision = ScreenTimeoutPolicy.onArm(enabled, current)) {
            is ScreenTimeoutPolicy.Decision.Apply -> {
                if (!saveOwed(decision.owed)) return Result.PERSIST_FAILED
                if (writeCurrent(decision.valueMs)) Result.APPLIED
                else {
                    clearOwed()
                    Result.WRITE_FAILED
                }
            }
            else -> Result.NONE
        }
    }

    @Synchronized
    fun reconcile(): Result {
        val owed = loadOwed() ?: return Result.NONE
        val current = readCurrent() ?: return Result.READ_UNAVAILABLE
        return when (val decision = ScreenTimeoutPolicy.reconcile(owed, current)) {
            is ScreenTimeoutPolicy.Decision.Restore -> {
                if (writeCurrent(decision.valueMs)) {
                    clearOwed()
                    Result.RESTORED
                } else Result.RESTORE_PENDING
            }
            ScreenTimeoutPolicy.Decision.DropOwedNotApplied -> {
                clearOwed()
                Result.DROPPED_NOT_APPLIED
            }
            ScreenTimeoutPolicy.Decision.DropOwedUserChanged -> {
                clearOwed()
                Result.DROPPED_USER_CHANGED
            }
            else -> Result.NONE
        }
    }
}
