package app.hermes.companion

import app.companion.backend.AgentRuntime
import app.companion.backend.BackendWorkspaceState
import app.hermes.companion.domain.OriginPolicy
import app.hermes.companion.model.SessionRef

/** Captured before any suspension; never let a late connection start audio in a different workspace. */
internal data class StudioVoiceTarget(val owner: String, val origin: String, val profile: String?, val session: SessionRef?) {
    fun stillSelected(workspace: BackendWorkspaceState): Boolean =
        workspace.visible && !workspace.sample && workspace.capabilities.voice && workspace.thread?.group != true &&
            workspace.connection?.runtime == AgentRuntime.HERMES && workspace.connection?.owner == owner &&
            workspace.thread?.botId == profile && workspace.thread?.id == session?.id
}

internal fun studioVoiceTarget(workspace: BackendWorkspaceState): StudioVoiceTarget {
    val connection = requireNotNull(workspace.connection) { "Connect a Hermes host before starting voice." }
    require(!workspace.sample && connection.runtime == AgentRuntime.HERMES && workspace.capabilities.voice) {
        "Voice is not enabled for this workspace."
    }
    require(workspace.thread?.group != true) { "Open an individual Bot Chat to start a voice conversation." }
    val thread = workspace.thread
    return StudioVoiceTarget(connection.owner, OriginPolicy.canonicalize(connection.endpoint), thread?.botId,
        thread?.let { SessionRef(it.id, it.botId, it.title, 0) })
}

/** Uses the classic host/profile/session owners without changing which shell is visible. */
internal suspend fun prepareStudioVoiceContext(
    target: StudioVoiceTarget,
    current: () -> CompanionState,
    isCurrent: () -> Boolean,
    connect: suspend (String) -> Unit,
    selectProfile: (String) -> Unit,
    openSession: (SessionRef) -> Unit,
    closeConversation: () -> Unit,
): Boolean {
    if (!isCurrent()) return false
    if (current().origin != target.origin || current().activeProfileId == null || current().loading) connect(target.origin)
    if (!isCurrent()) return false
    check(current().origin == target.origin && current().activeProfileId != null) {
        current().error ?: "Could not connect to the Hermes voice host."
    }
    target.profile?.let { profile ->
        require(current().profiles.any { it.id == profile }) { "This agent is not available on the voice host." }
        if (current().activeProfileId != profile) selectProfile(profile)
    }
    if (!isCurrent()) return false
    if (current().inRoom) closeConversation()
    val session = target.session
    if (session != null && current().openSessionId != session.id) openSession(session)
    // The classic group guard remains intact; Studio individual Bot Chats use the classic thread owner.
    return isCurrent() && current().origin == target.origin &&
        (target.profile == null || current().activeProfileId == target.profile)
}
