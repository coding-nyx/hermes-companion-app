package app.hermes.companion

import app.companion.backend.AgentRuntime
import app.companion.backend.BackendWorkspaceState
import app.hermes.companion.domain.DraftThread
import app.hermes.companion.domain.OriginPolicy
import app.hermes.companion.model.SessionRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Captured before any suspension; never let a late connection start audio in a different workspace. */
internal data class StudioVoiceTarget(
    val owner: String, val origin: String, val profile: String, val session: SessionRef?, val newThread: Boolean,
) {
    fun stillSelected(workspace: BackendWorkspaceState): Boolean =
        workspace.visible && !workspace.sample && workspace.capabilities.voice && workspace.thread?.group != true &&
            workspace.connection?.runtime == AgentRuntime.HERMES && workspace.connection?.owner == owner &&
            (if (newThread) workspace.thread == null && workspace.selectedBotId == profile &&
                workspace.bots.any { it.id == profile && !it.group }
            else workspace.thread?.botId == profile && workspace.thread?.id == session?.id)
}

internal fun studioVoiceTarget(workspace: BackendWorkspaceState): StudioVoiceTarget {
    val connection = requireNotNull(workspace.connection) { "Connect a Hermes host before starting voice." }
    require(!workspace.sample && connection.runtime == AgentRuntime.HERMES && workspace.capabilities.voice) {
        "Voice is not enabled for this workspace."
    }
    require(workspace.thread?.group != true) { "Open an individual Bot Chat to start a voice conversation." }
    val thread = workspace.thread
    val profile = thread?.botId ?: workspace.selectedBotId?.takeIf { selected ->
        workspace.bots.any { it.id == selected && !it.group }
    }
    require(!profile.isNullOrBlank()) { "Choose a bot before starting voice." }
    return StudioVoiceTarget(connection.owner, OriginPolicy.canonicalize(connection.endpoint), profile,
        thread?.let { SessionRef(it.id, it.botId, it.title, 0) }, newThread = thread == null)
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
    newThread: () -> Unit,
): Boolean {
    if (!isCurrent()) return false
    if (current().origin != target.origin || current().activeProfileId == null || current().loading) connect(target.origin)
    if (!isCurrent()) return false
    check(current().origin == target.origin && current().activeProfileId != null) {
        current().error ?: "Could not connect to the Hermes voice host."
    }
    require(current().profiles.any { it.id == target.profile }) { "This agent is not available on the voice host." }
    if (current().activeProfileId != target.profile) selectProfile(target.profile)
    if (!isCurrent()) return false
    if (current().inRoom) closeConversation()
    val session = target.session
    if (target.newThread) {
        // ChatSessionManager replaces any hidden classic thread with a local draft. Voice promotes
        // that draft to a new host session; do not use the asynchronous createThread UI action.
        newThread()
        check(DraftThread.isDraft(current().openSession) && current().openSession?.profileId == target.profile) {
            "Could not prepare a new voice conversation."
        }
    } else if (session != null && current().openSessionId != session.id) openSession(session)
    // The classic group guard remains intact; Studio individual Bot Chats use the classic thread owner.
    return isCurrent() && current().origin == target.origin &&
        current().activeProfileId == target.profile
}

/** Shared ViewModel orchestration seam: capture before launching, prepare before starting audio. */
internal fun launchStudioAudio(
    scope: CoroutineScope,
    workspace: () -> BackendWorkspaceState,
    current: () -> CompanionState,
    connect: suspend (String) -> Unit,
    selectProfile: (String) -> Unit,
    openSession: (SessionRef) -> Unit,
    closeConversation: () -> Unit,
    newThread: () -> Unit,
    reportError: (String?) -> Unit,
    start: (StudioVoiceTarget) -> Unit,
): Job? {
    val target = try { studioVoiceTarget(workspace()) }
    catch (e: IllegalArgumentException) { reportError(e.message); return null }
    return scope.launch {
        try {
            val ready = prepareStudioVoiceContext(target, current, { target.stillSelected(workspace()) },
                connect, selectProfile, openSession, closeConversation, newThread)
            if (ready) start(target)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { reportError(e.message ?: "Voice could not start") }
    }
}
