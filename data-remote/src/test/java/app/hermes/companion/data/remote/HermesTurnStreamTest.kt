package app.hermes.companion.data.remote

import app.companion.backend.AgentEvent
import app.hermes.companion.model.ChatEvent
import app.hermes.companion.model.ChatMessage
import app.hermes.companion.model.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Studio stream fidelity: every answer segment and tool call gets its own row, in order. */
class HermesTurnStreamTest {
    /** Mirrors BackendCoordinator: replace by id, otherwise append. */
    private fun fold(events: List<ChatEvent>): List<ChatMessage> {
        val stream = HermesTurnStream("op", "question", "coder")
        var rows = emptyList<ChatMessage>()
        events.flatMap(stream::map).filterIsInstance<AgentEvent.Message>().forEach { event ->
            rows = if (rows.any { it.id == event.message.id }) rows.map { if (it.id == event.message.id) event.message else it } else rows + event.message
        }
        return rows
    }

    @Test fun textAfterAToolCallStartsANewSegmentBelowTheTool() {
        val rows = fold(listOf(
            ChatEvent.Accepted("streaming"),
            ChatEvent.AssistantDelta("Let me check. "),
            ChatEvent.ToolStarted("terminal", "ls"),
            ChatEvent.ToolCompleted("terminal", "3 files"),
            ChatEvent.AssistantDelta("There are "),
            ChatEvent.AssistantDelta("three files."),
            ChatEvent.Final(text = "There are three files.", status = "complete"),
            ChatEvent.Completed,
        ))
        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT, MessageRole.TOOL, MessageRole.ASSISTANT), rows.map { it.role })
        assertEquals("Let me check. ", rows[1].text)
        assertEquals("There are three files.", rows[3].text)
        assertEquals(rows.size, rows.map { it.id }.toSet().size)
        assertTrue(rows.none { it.streaming || it.toolRunning })
    }

    @Test fun twoCallsToTheSameToolKeepTheirOwnRowsAndCompletions() {
        val rows = fold(listOf(
            ChatEvent.ToolStarted("terminal", "first"),
            ChatEvent.ToolStarted("terminal", "second"),
            ChatEvent.ToolCompleted("terminal", "second done"),
            ChatEvent.ToolCompleted("terminal", "first done"),
            ChatEvent.ToolStarted("search", "query"),
            ChatEvent.ToolCompleted("search", ""),
        ))
        val tools = rows.filter { it.role == MessageRole.TOOL }
        assertEquals(3, tools.size)
        assertEquals(3, tools.map { it.id }.toSet().size)
        assertTrue(tools.none { it.toolRunning })
        // A blank completion keeps the start detail rather than wiping it.
        assertEquals("query", tools[2].toolDetail)
        assertEquals(setOf("first done", "second done"), tools.take(2).map { it.text }.toSet())
    }

    @Test fun aFinalWithoutStreamedTextStillProducesOneAnswer() {
        val rows = fold(listOf(ChatEvent.Final(text = "Done.", status = "complete"), ChatEvent.Completed))
        assertEquals(listOf("Done."), rows.filter { it.role == MessageRole.ASSISTANT }.map { it.text })
    }

    @Test fun aFinalAfterAToolAndNoTextAppendsBelowTheTool() {
        val rows = fold(listOf(
            ChatEvent.AssistantDelta("Checking."),
            ChatEvent.ToolStarted("terminal", "ls"),
            ChatEvent.ToolCompleted("terminal", "ok"),
            ChatEvent.Final(text = "All good.", status = "complete"),
        ))
        assertEquals(listOf("Checking.", "ok", "All good."), rows.map { it.text })
        assertFalse(rows.any { it.streaming })
    }

    @Test fun separateTurnsNeverShareIds() {
        val a = HermesTurnStream("op-a", "q", "coder").map(ChatEvent.AssistantDelta("x"))
        val b = HermesTurnStream("op-b", "q", "coder").map(ChatEvent.AssistantDelta("x"))
        val idA = (a.single() as AgentEvent.Message).message.id
        val idB = (b.single() as AgentEvent.Message).message.id
        assertTrue(idA != idB)
    }
}
