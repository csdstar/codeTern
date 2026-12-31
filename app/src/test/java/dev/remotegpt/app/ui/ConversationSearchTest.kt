package dev.remotegpt.app.ui

import dev.remotegpt.app.R
import dev.remotegpt.client.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ConversationSearchTest {
    private fun user(id: String, text: String) = ConversationRow.User(TimelineItem(id, "turn", "userMessage", text))

    @Test fun blankOversizedAndSplitSurrogateQueriesDoNotMatch() = runBlocking {
        val limit = "a".repeat(MAX_SEARCH_LENGTH)
        val rows = listOf(user("one", limit + "a😺"))
        for (query in listOf("", " \t\n　", limit + "a", "\uD83D", "\uDE3A", "a\uD83D")) {
            assertEquals(ConversationHits(emptyList(), false), searchConversation(rows, query))
        }
        assertEquals(limit, searchConversation(rows, limit).matches.single().matched)
    }

    @Test fun literalCaseInsensitiveSearchPreservesWholeEmojiAtBothClippedEdges() = runBlocking {
        val before = "😀" + "左".repeat(27)
        val after = "右".repeat(59) + "🚀"
        val term = "Ab😺中[.*]"
        val hit = searchConversation(listOf(user("one", "p$before$term$after!")), "  ab😺中[.*]\n").matches.single()
        assertEquals("…$before", hit.before)
        assertEquals(term, hit.matched)
        assertEquals("$after…", hit.after)
    }

    @Test fun repeatedWordsAndReplyActionsDoNotDuplicateRows() = runBlocking {
        val request = TimelineItem("q", "t", "userMessage", "find this")
        val answer = TimelineItem("a", "t", "agentMessage", "find FIND\n\nlast Find", complete = true)
        val turns = listOf(request, answer).groupBy { it.turnId }.entries.toList()
        val rows = buildConversationRows(turns, mapOf(answer.identityKey to listOf("find FIND", "last Find")),
            null, "t", "completed")
        assertTrue(rows.last() is ConversationRow.Reply)
        val hits = searchConversation(rows, "find")
        assertEquals(rows.dropLast(1).reversed().map { it.key }, hits.matches.map { it.key })
        assertEquals(listOf("Find", "find", "find"), hits.matches.map { it.matched })
        assertFalse(hits.more)
    }

    @Test fun limitFlagsOnlyAnAdditionalMatchAndKeepsTheNewestRows() = runBlocking {
        val rows = List(SEARCH_LIMIT + 1) { user("$it", "hit") }
        val atLimit = searchConversation(listOf(user("old", "miss")) + rows.drop(1), "hit")
        assertFalse(atLimit.more)
        val above = searchConversation(rows, "hit")
        assertTrue(above.more)
        assertEquals(SEARCH_LIMIT, above.matches.size)
        assertEquals(atLimit.matches, above.matches)
        assertEquals(rows.drop(1).reversed().map { it.key }, above.matches.map { it.key })
    }

    @Test fun prependedPagesAndReflowResolveAgainstTheSameReplyOnly() = runBlocking {
        val item = TimelineItem("answer", "current", "agentMessage", "Intro\n\nNew\tLine", true)
        val fallback = ConversationRow.AssistantFallback(item, false)
        val hit = searchConversation(listOf(fallback), "new line").matches.single()
        assertEquals("New Line", hit.matched)
        assertEquals(0, hit.resolve(listOf(fallback)))
        val old = ConversationRow.AssistantFallback(item.copy(turnId = "older"), false)
        val first = ConversationRow.AssistantBlock(item, "Intro", 0, false)
        val target = ConversationRow.AssistantBlock(item, "NEW\nLINE", 1, false)
        val page = listOf(old, first, target)
        assertEquals(2, hit.resolve(page))
        val parsedHit = searchConversation(page, "new\nline").matches.first()
        assertEquals(1, parsedHit.resolve(listOf(old, fallback)))
        assertEquals(2, parsedHit.resolve(listOf(old, first.copy(index = 1), target.copy(index = 2))))
        assertEquals(-1, parsedHit.resolve(listOf(old, first, ConversationRow.Reply("current", item, true))))
        val request = user("request", "new line")
        val requestHit = searchConversation(listOf(request), "line").matches.single()
        assertEquals(3, requestHit.resolve(page + request))
        assertEquals(-1, requestHit.resolve(page))
    }

    @Test fun fallbackMatchAcrossTwoParagraphsJumpsToItsFirstParsedBlock() = runBlocking {
        val source = "Intro\n\nStart here\n\ncontinue here"
        val item = TimelineItem("a", "t", "agentMessage", source, true)
        val hit = searchConversation(listOf(ConversationRow.AssistantFallback(item, false)), "here\n\ncontinue")
            .matches.single()
        val parsed = ChatMarkdownParser().parse(source)
        val blocks = (parsed.node as ChatMarkdownRoot).blocks.map { PreparsedMarkdownBlock(it, parsed.referenceLinkHandler) }
        val rows = buildConversationRowsWithAst(listOf(item).groupBy { it.turnId }.entries.toList(),
            mapOf(item.identityKey to blocks), null, "t", "completed")
        assertEquals(1, hit.resolve(rows))
    }

    @Test fun commandsAndOutputsMatchAcrossControlsWithoutExposingAnsiMetadata() = runBlocking {
        val output = "b\u001b[31mui\u001b[0mld\r\n\u001b]8;;hidden\u0007failed\u001b]8;;\u0007"
        val item = TimelineItem("cmd", "t", "commandExecution", output,
            commandExecution = CommandExecutionDetails("g\u001b[32mit\u001b[0m status"))
        val row = ConversationRow.Execution("t", listOf(item), false)
        val command = searchConversation(listOf(row), "git").matches.single()
        assertEquals(R.string.ui_command_execution, command.label)
        assertEquals("git status", command.matched + command.after)
        val result = searchConversation(listOf(row), "build failed").matches.single()
        assertEquals(R.string.ui_command_output, result.label)
        assertEquals("build failed", result.matched)
        for (query in listOf("31m", "hidden", "32m")) assertTrue(searchConversation(listOf(row), query).matches.isEmpty())
        val plain = row.copy(items = listOf(item.copy(text = "hel\u0007lo\u007f!")))
        assertEquals("hello!", searchConversation(listOf(plain), "hello!").matches.single().matched)
    }

    @Test fun executionHitFollowsTheMatchingItemAcrossPagesAndRejectsAStaleHit() = runBlocking {
        val items = List(23) { TimelineItem("event-$it", "turn", "imageView", "", true, listOf("/frame-$it.png")) }
        val row = ConversationRow.Execution("turn", items, false)
        val hit = searchConversation(listOf(row), "frame-22").matches.single()
        assertEquals(items.last().identityKey, hit.executionItem)
        assertEquals(1, hit.resolve(listOf(user("q", "Earlier"), row.copy(items = items.reversed()))))
        assertEquals(-1, hit.resolve(listOf(row.copy(items = items.dropLast(1)))))
    }

    @Test fun c1ControlPayloadsAreNotSearchable() = runBlocking {
        val output = "o\u009d8;;private\u009ck\u009b0m"
        val row = ConversationRow.Execution("t", listOf(TimelineItem("run", "t", "commandExecution", output)), false)
        assertEquals("ok", searchConversation(listOf(row), "ok").matches.single().matched)
        assertTrue(searchConversation(listOf(row), "private").matches.isEmpty())
    }

    @Test fun questionRepliesExposeRenderedFieldsWithoutWireIdentifiers() = runBlocking {
        val message = UserQuestions.encodeReply(listOf(QuestionReply("id-hidden", "Which color?", "Blue")))
        val rows = listOf(user("q", "$message\nMore details"))
        for (query in listOf("Which", "Blue", "details")) assertEquals(1, searchConversation(rows, query).matches.size)
        for (query in listOf("id-hidden", "questionItemId", "send_user_message")) {
            assertTrue(searchConversation(rows, query).matches.isEmpty())
        }
    }

    @Test fun groupedResultsIncludeVisibleMetadataButExcludePayloadsAndDiffContents() = runBlocking {
        val items = listOf(
            TimelineItem("q", "t", "agentMessage", "hidden", questions = listOf(AsyncUserQuestion("Question", listOf("Pick")))),
            TimelineItem("tool", "t", "dynamicToolCall", "hidden", dynamicToolCall = DynamicToolCallDetails("Pick", "tools")),
            TimelineItem("image", "t", "imageGeneration", "hidden", imagePaths = listOf("Pick.png")),
            TimelineItem("edit", "t", "fileChange", "hidden", fileEdits = listOf(FileEdit("Pick.kt", "+hidden"))),
        )
        val rows = buildConversationRows(items.groupBy { it.turnId }.entries.toList(), emptyMap(), null, null, null)
        assertEquals(rows.reversed().map { it.key }, searchConversation(rows, "pick").matches.map { it.key })
        assertTrue(searchConversation(rows, "hidden").matches.isEmpty())
    }
}
