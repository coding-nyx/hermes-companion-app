package app.hermes.companion.domain

/**
 * Pure lifetime policy for the display wake lock held while a device lane is armed.
 *
 * A lane teardown releases the physical hold but preserves the original arm timestamp. A later
 * command (including lane reopen) may reacquire only inside that original arm's hard cap.
 */
object ScreenHoldPolicy {
    /** A forgotten arm may keep the display awake for at most thirty minutes. */
    const val HARD_CAP_MS = 30 * 60 * 1_000L
    const val HOLD_WINDOW_MS = DeviceLanePolicy.IDLE_DISARM_MS

    data class State(
        val active: Boolean = false,
        val armedAtMs: Long? = null,
        val holdUntilMs: Long? = null,
    )

    sealed interface Event {
        data class Arm(val nowMs: Long) : Event
        data class Command(val nowMs: Long) : Event
        data object Disarm : Event
        data object IdleExpiry : Event
        data object LaneTeardown : Event
        data class TimeReached(val nowMs: Long) : Event
    }

    enum class Decision { ACQUIRE, EXTEND, RELEASE, NONE }

    data class Transition(val state: State, val decision: Decision)

    fun decide(state: State, event: Event): Decision = transition(state, event).decision

    fun transition(state: State, event: Event): Transition = when (event) {
        is Event.Arm -> {
            val cap = event.nowMs + HARD_CAP_MS
            val until = minOf(event.nowMs + HOLD_WINDOW_MS, cap)
            Transition(State(active = true, armedAtMs = event.nowMs, holdUntilMs = until), Decision.ACQUIRE)
        }
        is Event.Command -> {
            val cap = state.armedAtMs?.plus(HARD_CAP_MS)
            when {
                cap == null || event.nowMs >= cap -> Transition(state.copy(active = false, holdUntilMs = cap), Decision.NONE)
                !state.active -> Transition(
                    state.copy(active = true, holdUntilMs = minOf(event.nowMs + HOLD_WINDOW_MS, cap)),
                    Decision.ACQUIRE,
                )
                else -> Transition(state.copy(holdUntilMs = minOf(event.nowMs + HOLD_WINDOW_MS, cap)), Decision.EXTEND)
            }
        }
        Event.Disarm, Event.IdleExpiry -> {
            val decision = if (state.active) Decision.RELEASE else Decision.NONE
            Transition(State(), decision)
        }
        Event.LaneTeardown -> {
            val decision = if (state.active) Decision.RELEASE else Decision.NONE
            Transition(state.copy(active = false, holdUntilMs = null), decision)
        }
        is Event.TimeReached -> {
            val expired = state.active && state.holdUntilMs?.let { event.nowMs >= it } == true
            if (expired) Transition(State(), Decision.RELEASE) else Transition(state, Decision.NONE)
        }
    }
}
