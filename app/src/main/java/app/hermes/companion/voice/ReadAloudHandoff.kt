package app.hermes.companion.voice

import app.companion.backend.BackendWorkspaceState
import app.hermes.companion.CompanionState
import app.hermes.companion.StudioVoiceTarget
import app.hermes.companion.model.ChatMessage
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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

internal enum class ReadAloudReleaseResult { PLAYED, RETIRED, TIMED_OUT }

/** A timeout leaves the application's call teardown running so a later retry can await it. */
internal suspend fun playAfterVoiceRelease(
    awaitRelease: suspend () -> Unit,
    isCurrent: () -> Boolean,
    play: () -> Unit,
): ReadAloudReleaseResult {
    val released = withTimeoutOrNull(2_000) { awaitRelease(); true } ?: false
    currentCoroutineContext().ensureActive()
    if (!released) return ReadAloudReleaseResult.TIMED_OUT
    if (!isCurrent()) return ReadAloudReleaseResult.RETIRED
    play()
    return ReadAloudReleaseResult.PLAYED
}

/** Main-thread owner of pending feedback and a retry tied to the original message selection. */
internal class ReadAloudHandoff(
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<CompanionState>,
    private val awaitRelease: suspend () -> Unit,
) {
    private var job: Job? = null
    private var retry: (() -> Unit)? = null
    private var generation = 0L

    fun showPendingIfActive(): Boolean {
        if (job?.isActive != true) return false
        state.update { it.copy(voiceNotice = "Starting Read aloud…", voiceNoticeRetryAvailable = false) }
        return true
    }

    fun start(
        messageId: String,
        voiceWasActive: Boolean,
        stopVoice: () -> Unit,
        isCurrent: () -> Boolean,
        play: () -> Unit,
        onRetry: () -> Unit,
        canRetry: () -> Boolean = isCurrent,
    ) {
        if (showPendingIfActive()) return
        val selectedGeneration = ++generation
        retry = null
        var endedNotice: String? = null
        endVoiceForReadAloud(voiceWasActive, stopVoice) { endedNotice = it }
        state.update { it.copy(readAloudPendingMessageId = messageId,
            voiceNotice = "Starting Read aloud…", voiceNoticeRetryAvailable = false) }
        job = scope.launch {
            try {
                // Preparation may already have stopped voice. Always join its real release job.
                when (playAfterVoiceRelease(awaitRelease, isCurrent, play)) {
                    ReadAloudReleaseResult.TIMED_OUT -> {
                        retry = { if (canRetry()) onRetry() else dismissNotice() }
                        state.update { it.copy(voiceNotice = "Couldn't start Read aloud", voiceNoticeRetryAvailable = true) }
                    }
                    ReadAloudReleaseResult.RETIRED -> dismissNotice()
                    ReadAloudReleaseResult.PLAYED -> state.update { it.copy(
                        voiceNotice = endedNotice,
                        voiceNoticeRetryAvailable = false) }
                }
            } finally {
                if (generation == selectedGeneration) state.update { current ->
                    current.copy(readAloudPendingMessageId = null,
                        voiceNotice = current.voiceNotice.takeUnless { it == "Starting Read aloud…" })
                }
            }
        }
    }

    fun retry() {
        if (showPendingIfActive()) return
        val action = retry ?: return
        retry = null
        state.update { it.copy(voiceNoticeRetryAvailable = false) }
        action()
    }

    fun dismissNotice() {
        retry = null
        state.update { it.copy(voiceNotice = null, voiceNoticeRetryAvailable = false) }
    }

    fun cancel() {
        generation++
        job?.cancel()
        state.update { it.copy(readAloudPendingMessageId = null) }
        dismissNotice()
    }
}

internal fun CompanionState.withReadAloudPlayback(messageId: String?): CompanionState = copy(
    readAloudMessageId = messageId,
    error = if (messageId != null && error == ACTIVE_CALL_READ_ALOUD_ERROR) null else error,
)
