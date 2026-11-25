package app.hermes.companion.voice

import app.companion.backend.BackendWorkspaceState
import app.hermes.companion.CompanionState
import app.hermes.companion.StudioVoiceTarget
import app.hermes.companion.model.ChatMessage
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

internal const val ACTIVE_CALL_READ_ALOUD_ERROR = "Finish the active call before reading aloud"

internal fun classicReadAloudStillCurrent(
    message: ChatMessage,
    snapshot: CompanionState,
    current: CompanionState,
    selectedEpoch: Long,
    currentEpoch: Long,
    voiceActive: Boolean,
): Boolean = !voiceActive && currentEpoch == selectedEpoch &&
    current.tab == snapshot.tab && current.chatMinimized == snapshot.chatMinimized &&
    current.messages.any { it.id == message.id && it.text == message.text }

/** Studio owns its selection and transcript independently of the classic shell. */
internal fun studioReadAloudStillCurrent(
    message: ChatMessage,
    target: StudioVoiceTarget,
    workspace: BackendWorkspaceState,
    voiceActive: Boolean,
): Boolean = !voiceActive && !workspace.sample && target.stillSelected(workspace) &&
    workspace.messages.any { it.id == message.id && it.text == message.text }

/** Keep the call and message playback exclusive, and explain the disappearing call controls. */
internal fun endVoiceForReadAloud(
    voiceActive: Boolean,
    stopVoice: () -> Unit,
    showNotice: (String) -> Unit,
) {
    stopVoice()
    if (voiceActive) showNotice("Voice ended so this message can be read aloud.")
}

/** A timeout abandons playback without cancelling the application's call teardown. */
internal suspend fun playAfterVoiceRelease(
    awaitRelease: suspend () -> Unit,
    isCurrent: () -> Boolean,
    play: () -> Unit,
) {
    val released = withTimeoutOrNull(2_000) { awaitRelease(); true } ?: false
    currentCoroutineContext().ensureActive()
    if (released && isCurrent()) play()
}

internal fun CompanionState.withReadAloudPlayback(messageId: String?): CompanionState = copy(
    readAloudMessageId = messageId,
    error = if (messageId != null && error == ACTIVE_CALL_READ_ALOUD_ERROR) null else error,
)
