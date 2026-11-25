package app.hermes.companion.data.remote

import app.companion.backend.AgentEvent
import app.hermes.companion.model.ChatEvent
import app.hermes.companion.model.ChatMessage
import app.hermes.companion.model.MessageDelivery
import app.hermes.companion.model.MessageRole

/**
 * Maps one Hermes turn onto Studio rows. A tool call closes the open answer segment, so text after
 * it lands in a new row below the tool (`answer-op`, `answer-op.2`, …) instead of reordering the
 * transcript; every tool call gets its own id even when the same tool runs twice. This mirrors the
 * classic reducer (`applyEvent`) so both chat stacks read the same.
 */
internal class HermesTurnStream(private val operation: String, private val text: String, private val speaker: String) {
    private var segments = 0
    private var openSegment: String? = null
    private val reply = StringBuilder()
    /** True while the most recent row of this turn is an answer segment (not a tool). */
    private var answerIsLast = false
    private var tools = 0
    private val runningTools = mutableListOf<Pair<String, ChatMessage>>()

    fun map(event: ChatEvent): List<AgentEvent> = when (event) {
        is ChatEvent.Accepted -> listOf(AgentEvent.Message(ChatMessage(operation, MessageRole.USER, text, delivery = MessageDelivery.SENT)))
        is ChatEvent.AssistantDelta -> {
            val id = openSegment ?: nextSegment()
            reply.append(event.text)
            answerIsLast = true
            listOf(answer(id, streaming = true))
        }
        is ChatEvent.ToolStarted -> {
            val closed = closeSegment()
            val id = "tool-$operation-${++tools}"
            val row = ChatMessage(id, MessageRole.TOOL, "", toolName = event.name, toolDetail = event.detail, toolRunning = true)
            runningTools += event.name to row
            answerIsLast = false
            closed + AgentEvent.Message(row)
        }
        is ChatEvent.ToolCompleted -> {
            val index = runningTools.indexOfFirst { it.first == event.name }.takeIf { it >= 0 } ?: runningTools.indices.firstOrNull()
            if (index == null) emptyList() else {
                val started = runningTools.removeAt(index).second
                val detail = event.detail.ifBlank { started.toolDetail.orEmpty() }
                listOf(AgentEvent.Message(started.copy(text = detail, toolDetail = detail, toolRunning = false)))
            }
        }
        is ChatEvent.Final -> {
            if (event.error.isNotBlank()) error(event.error)
            when {
                event.text.isNotBlank() && answerIsLast -> {
                    val id = openSegment ?: "answer-$operation.$segments".takeIf { segments > 1 } ?: "answer-$operation"
                    reply.clear(); reply.append(event.text); openSegment = null
                    listOf(answer(id, streaming = false))
                }
                event.text.isNotBlank() -> {
                    val id = nextSegment()
                    reply.clear(); reply.append(event.text); openSegment = null; answerIsLast = true
                    listOf(answer(id, streaming = false))
                }
                else -> closeSegment()
            }
        }
        is ChatEvent.Approval -> listOf(AgentEvent.Approval(event.prompt))
        ChatEvent.Completed -> closeSegment() + AgentEvent.Complete
        else -> emptyList()
    }

    private fun nextSegment(): String {
        segments++
        val id = if (segments == 1) "answer-$operation" else "answer-$operation.$segments"
        openSegment = id
        reply.clear()
        return id
    }

    private fun closeSegment(): List<AgentEvent> {
        val id = openSegment ?: return emptyList()
        openSegment = null
        return listOf(answer(id, streaming = false))
    }

    private fun answer(id: String, streaming: Boolean) =
        AgentEvent.Message(ChatMessage(id, MessageRole.ASSISTANT, reply.toString(), streaming = streaming, speaker = speaker))
}
