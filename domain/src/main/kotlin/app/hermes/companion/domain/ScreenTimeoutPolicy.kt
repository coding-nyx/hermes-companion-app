package app.hermes.companion.domain

/** Pure compare-and-restore policy for the opt-in system screen timeout override. */
object ScreenTimeoutPolicy {
    const val ARMED_TIMEOUT_MS = 30 * 60 * 1_000

    data class OwedRestore(val previousMs: Int, val appliedMs: Int)

    sealed interface Decision {
        data object None : Decision
        data class Apply(val valueMs: Int, val owed: OwedRestore) : Decision
        data class Restore(val valueMs: Int) : Decision
        data object DropOwedNotApplied : Decision
        data object DropOwedUserChanged : Decision
    }

    fun onArm(enabled: Boolean, currentMs: Int): Decision = when {
        !enabled -> Decision.None
        currentMs >= ARMED_TIMEOUT_MS -> Decision.None
        else -> Decision.Apply(
            valueMs = ARMED_TIMEOUT_MS,
            owed = OwedRestore(previousMs = currentMs, appliedMs = ARMED_TIMEOUT_MS),
        )
    }

    /** Used for disarm, disabling the opt-in, and startup recovery into a disarmed process. */
    fun reconcile(owed: OwedRestore?, currentMs: Int): Decision = when {
        owed == null -> Decision.None
        // A user selecting this exact applied value is inherently indistinguishable from our write.
        currentMs == owed.appliedMs -> Decision.Restore(owed.previousMs)
        currentMs == owed.previousMs -> Decision.DropOwedNotApplied
        else -> Decision.DropOwedUserChanged
    }
}
