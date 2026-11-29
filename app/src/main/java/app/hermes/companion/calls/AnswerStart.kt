package app.hermes.companion.calls

import app.hermes.companion.domain.CallInvitation
import kotlinx.coroutines.CancellationException

/**
 * Takes an answered call into its conversation and starts voice. Every way it can fail ends the same way: the phone is no longer
 * busy, the host hears the call is over, the history says it didn't connect, and the user reads one plain reason.
 */
internal suspend fun startAnsweredCall(
    invitation: CallInvitation,
    calls: IncomingCalls,
    /** Opens the conversation the invitation names; false when it can't be opened. */
    prepare: suspend () -> Boolean,
    voiceActive: () -> Boolean,
    /** True, after saying why, when the phone can't do voice yet (the speech model is missing). */
    speechBlocked: () -> Boolean,
    startVoice: () -> Unit,
    showReason: (String) -> Unit,
) {
    fun fail(reason: String) { calls.setStarting(false); calls.abortAnswer(invitation, reason); showReason(reason) }
    calls.setStarting(true)
    try {
        if (!prepare()) return fail("That call's conversation isn't available on this phone.")
        if (voiceActive()) return fail("You're already in a voice conversation.")
        if (speechBlocked()) return fail("The call couldn't start because speech isn't ready on this phone yet.")
        calls.armAnswer(invitation)
        startVoice()
        calls.setStarting(false)  // handed to the voice session: from here the usual 20 s clock applies unless it reports it is still connecting
    } catch (e: CancellationException) {
        calls.setStarting(false); calls.abortAnswer(invitation, "cancelled"); throw e
    } catch (e: Exception) {
        fail(e.message?.takeIf { it.isNotBlank() } ?: "The call couldn't start.")
    }
}

/** True when the open conversation is the one this answered call is pinned to (same host, agent and, when it names one, session). */
internal fun CallInvitation.opensIn(state: app.hermes.companion.CompanionState): Boolean =
    state.origin?.let(app.hermes.companion.domain.OriginPolicy::canonicalize) == app.hermes.companion.domain.OriginPolicy.canonicalize(origin) &&
        state.activeProfileId == profile && (sessionId.isBlank() || state.openSessionId == sessionId)
