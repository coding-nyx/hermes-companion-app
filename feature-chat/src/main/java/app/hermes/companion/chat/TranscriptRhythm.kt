package app.hermes.companion.chat

import androidx.compose.ui.unit.dp
import app.hermes.companion.model.ChatMessage
import app.hermes.companion.model.MessageRole

/** Space belongs to the boundary, never both adjacent rows. Tool/reasoning steps share a turn. */
internal fun transcriptGap(previous: ChatMessage?, current: ChatMessage) = transcriptGap(previous, current.role, current.speaker)

internal fun transcriptGap(previous: ChatMessage?, role: MessageRole, speaker: String?) = when {
    previous == null -> 0.dp
    previous.role == MessageRole.USER || role == MessageRole.USER -> 20.dp
    previous.speaker != speaker -> 20.dp
    else -> 6.dp
}

/**
 * The speaker line opens a run: the first reply after the operator, or a change of speaker.
 * Tool and reasoning rows belong to the run around them and never reset it.
 */
internal fun opensSpeakerRun(transcript: List<ChatMessage>, index: Int): Boolean {
    val current = transcript.getOrNull(index) ?: return false
    for (i in index - 1 downTo 0) {
        val previous = transcript[i]
        if (previous.role == MessageRole.TOOL || previous.reasoning) continue
        return previous.role == MessageRole.USER || previous.speaker != current.speaker
    }
    return true
}

/**
 * Inline actions sit under one message only: the regenerable answer when there is one,
 * otherwise the newest finished reply. Every other message keeps its actions behind long-press.
 */
internal fun latestReplyId(transcript: List<ChatMessage>, regenerableId: String?): String? =
    regenerableId ?: transcript.lastOrNull {
        it.role == MessageRole.ASSISTANT && !it.reasoning && !it.streaming && !it.passed && it.text.isNotBlank()
    }?.id
