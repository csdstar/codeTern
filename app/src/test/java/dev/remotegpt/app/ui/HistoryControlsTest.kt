package dev.remotegpt.app.ui

import dev.remotegpt.app.ReadingAnchor
import dev.remotegpt.client.HistoryTurn
import dev.remotegpt.client.TimelineItem
import org.junit.Assert.*
import org.junit.Test

class HistoryControlsTest {
    private val user = TimelineItem("user", "a", "userMessage", "Question", true)
    private val answer = TimelineItem("answer", "a", "agentMessage", "Reply", true)
    private val tool = TimelineItem("command", "a", "commandExecution", "", true, outputDeferred = true)
    private val header = HistoryTurn("a", "completed", summary = true)
    private val failed = HistoryTurn("b", "failed", summary = true, error = "sample failure")

    private fun rows(items: List<TimelineItem>, turns: List<HistoryTurn>) =
        buildConversationRows(items.groupBy { it.turnId }.entries.toList(), emptyMap(), null, "a", "completed")
            .withHistoryControls(turns, null)

    @Test fun placeholdersDoNotHideEmptyFailuresAndReconcileWithAStableExecutionKey() {
        val first = rows(listOf(user, answer), listOf(header, failed))
        assertEquals(listOf("user", "execution", "assistant", "reply-actions", "execution"), first.map { it.contentType })
        val loaded = rows(listOf(user, tool, answer), listOf(header.copy(summary = false), failed))
        assertEquals(first.map { it.key }, loaded.map { it.key })
        assertTrue((loaded[1] as ConversationRow.Execution).items.single().outputDeferred)
        assertEquals(failed, (loaded.last() as ConversationRow.Execution).header)
        assertTrue(loaded.searchableHistoryIsUnique())
    }

    @Test fun anchorSurvivesPrependsAndWaitsForMarkdownParsingBeforeFallingBackToTheTurn() {
        val old = rows(listOf(user, answer), listOf(header))
        val key = ReadingAnchor(old[2].key, 88, "a")
        val loaded = rows(listOf(user, answer), listOf(failed, header))
        assertEquals(3, loaded.resolveAnchor(key, false))
        assertEquals(-1, loaded.resolveAnchor(key.copy(itemKey = "assistant:block:2"), true))
        assertEquals(1, loaded.resolveAnchor(key.copy(itemKey = "assistant:block:2"), false))
        assertEquals(-1, loaded.resolveAnchor(ReadingAnchor("lost", 0, "rolled-back"), false))
    }

    private fun List<ConversationRow>.searchableHistoryIsUnique() = map { it.key }.distinct().size == size
}
