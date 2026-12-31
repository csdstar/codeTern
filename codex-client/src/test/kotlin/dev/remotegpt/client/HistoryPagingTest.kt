package dev.remotegpt.client

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Test
import kotlin.test.*

class HistoryPagingTest {
    private fun item(id: String, text: String = id, type: String = "agentMessage") = buildJsonObject {
        put("id", id); put("type", type)
        when (type) {
            "userMessage" -> putJsonArray("content") { addJsonObject { put("type", "text"); put("text", text) } }
            "commandExecution" -> {
                put("command", "echo done"); put("status", "completed"); put("exitCode", 0); put("aggregatedOutput", text)
            }
            "mcpToolCall" -> putJsonObject("result") {
                putJsonArray("content") { if (text.isNotEmpty()) addJsonObject { put("type", "text"); put("text", text) } }
            }
            else -> put("text", text)
        }
    }

    private fun turn(id: String, status: String = "completed", view: String? = "summary",
        items: List<JsonObject> = listOf(item("answer", id))) = buildJsonObject {
        put("id", id); put("status", status); put("items", JsonArray(items))
        if (view != null) put("itemsView", view)
        if (status == "failed") putJsonObject("error") { put("message", "Task failed") }
    }

    private fun history(vararg turns: JsonObject, cursor: String? = null, revision: String? = null,
        summary: Boolean = true) = Timeline.history("t", jsonObject(
        "data" to JsonArray(turns.toList().asReversed()), "nextCursor" to str(cursor),
        "itemsRevision" to str(revision),
    ), summary)

    private fun headers(vararg ids: String, revision: String? = "rev", cursor: String? = null) =
        history(*ids.map { turn(it, view = "notLoaded", items = emptyList()) }.toTypedArray(),
            cursor = cursor, revision = revision)

    private fun entry(turn: String, item: JsonObject, deferred: Boolean = false) = buildJsonObject {
        put("turnId", turn); put("item", item)
        if (deferred) put("outputDeferred", true)
    }

    private fun details(vararg entries: JsonObject, cursor: String? = null) =
        jsonObject("data" to JsonArray(entries.toList()), "nextCursor" to str(cursor))

    private fun event(id: String, status: String) = jsonObject("threadId" to str("t"),
        "turn" to turn(id, status, "notLoaded", emptyList()))

    private fun delta(turn: String, text: String) = buildJsonObject {
        put("threadId", "t"); put("turnId", turn); put("itemId", "answer"); put("delta", text)
    }

    @Test fun firstResetKeepsPushesThatPrecedeThePageRequestEvenWhenThePollIsBehind() {
        val cached = history(turn("a", "inProgress", "full", listOf(item("obsolete", "stale"))))
        val started = Timeline.notification(cached, "turn/started", event("b", "inProgress"))
        val streamed = Timeline.notification(started, "item/agentMessage/delta", delta("b", "first "))
        val stalePoll = streamed.copy(activeTurn = null, status = "completed", stateRevision = streamed.stateRevision + 1)
        for (page in listOf(history(turn("a")), history(turn("a"), turn("b", "inProgress", items = emptyList())))) {
            val merged = Timeline.refresh(cached, stalePoll, page, reset = true)
            assertEquals("b", merged.activeTurn)
            assertEquals(listOf("a", "b"), merged.historyTurns.map { it.id })
            assertEquals(listOf("a", "first "), merged.items.map { it.text })
            val next = Timeline.notification(merged, "item/agentMessage/delta", delta("b", "second"))
            assertEquals("first second", next.items.last().text)
        }
    }

    @Test fun firstResetIgnoresPolledStatusAndNeverRevivesCachedOrRolledBackTurns() {
        val cached = history(turn("a"), turn("removed", "inProgress", "full", listOf(item("partial", "old"))))
        val page = history(turn("a"))
        for (before in listOf(cached, cached.copy(historyTurns = emptyList()))) {
            val stale = before.copy(status = "active", activeTurn = "ghost", stateRevision = 7)
            val reset = Timeline.refresh(before, stale, page, reset = true)
            assertNull(reset.activeTurn)
            assertEquals("idle", reset.status)
            assertEquals(page.historyTurns, reset.historyTurns)
            assertEquals(page.items, reset.items)
        }
        val owner = history(turn("a"), turn("live", "inProgress", items = emptyList()))
        val poll = cached.copy(activeTurn = null, status = "interrupted", stateRevision = 1)
        assertEquals("live", Timeline.refresh(cached, poll, owner, reset = true).activeTurn)
    }

    @Test fun rollbackToZeroRemovesOldItemsAndCursorsButKeepsAnInFlightTurn() {
        val old = history(turn("past"), turn("active", "inProgress"), cursor = "removed")
        val empty = history()
        for (reset in listOf(false, true)) {
            assertEquals(empty, Timeline.refresh(old, old, empty, reset = reset))
            val started = Timeline.notification(old, "turn/started", event("new", "inProgress"))
            val live = Timeline.notification(started, "item/agentMessage/delta", delta("new", "live"))
            val merged = Timeline.refresh(old, live, empty, reset = reset)
            assertNull(merged.nextCursor)
            assertEquals("new", merged.activeTurn)
            assertEquals(listOf("new"), merged.historyTurns.map { it.id })
            assertEquals(listOf("live"), merged.items.map { it.text })
        }
    }

    @Test fun turnCompletionDuringResumeDoesNotCertifyTheOldProvisionalBody() {
        val cached = history(turn("a"), turn("b", "inProgress", "full", listOf(item("partial", "obsolete"))))
        val failed = Timeline.notification(cached, "turn/completed", event("b", "failed"))
        val page = history(turn("a"), turn("b", "inProgress", items = emptyList()))
        val reset = Timeline.refresh(cached, failed, page, reset = true)
        assertNull(reset.activeTurn)
        assertEquals("failed", reset.status)
        assertEquals("Task failed", reset.historyTurns.last().error)
        assertEquals(listOf("a"), reset.items.map { it.text })
        val rolledBack = Timeline.refresh(cached, failed, history(turn("a")), reset = true)
        assertEquals(listOf("a"), rolledBack.historyTurns.map { it.id })
    }

    @Test fun metadataWithOutstandingContinuationsDoesNotAuthorizeResumeReuse() {
        val row = JsonObject(turn("a") + ("metadata" to jsonObject("nextCursor" to str("unread"))))
        val cache = history(row, revision = "rev")
        assertNull(cache.itemsRevision)
        assertFalse(Timeline.canReuse(cache, headers("a")))
    }

    @Test fun activeDetailCursorSurvivesCompletionAndStableSummaryButNotAnEditedReply() {
        val prompt = item("user", "question", "userMessage")
        val answer = item("answer", "finished")
        val initial = history(turn("a", "inProgress", items = listOf(prompt)))
        val first = Timeline.mergeTurnItems(initial, initial, "a", details(entry("a", prompt),
            entry("a", item("cmd", "inline", "commandExecution")), cursor = "more"))
        val live = Timeline.notification(first, "item/completed",
            jsonObject("threadId" to str("t"), "turnId" to str("a"), "item" to answer))
        val completed = Timeline.notification(live, "turn/completed", event("a", "completed"))
        val summary = history(turn("a", items = listOf(prompt, answer)))
        val refreshed = Timeline.refresh(completed, completed, summary)
        assertEquals("more", refreshed.historyTurns.single().nextCursor)
        assertEquals(listOf("user", "cmd", "answer"), refreshed.items.map { it.id })
        val all = Timeline.mergeTurnItems(refreshed, refreshed, "a", details(entry("a", answer)))
        assertFalse(all.historyTurns.single().summary)
        assertEquals(all, Timeline.refresh(all, all, summary))
        val edited = history(turn("a", items = listOf(prompt, item("answer", "replaced"))))
        val changed = Timeline.refresh(all, all, edited)
        assertEquals(edited.items, changed.items)
        assertTrue(changed.historyTurns.single().summary)
    }

    @Test fun aSavedFinalReplyFollowsLoadedToolsAndKeepsTheCurrentDetailCursor() {
        val prompt = item("user", "question", "userMessage")
        val first = entry("t", item("cmd1", "first", "commandExecution"))
        val second = entry("t", item("cmd2", "second", "commandExecution"))
        val reply = item("answer", "final")
        val completed = history(turn("t", items = listOf(prompt, reply)))
        for (status in listOf("interrupted", "inProgress")) {
            val initial = history(turn("t", status, items = listOf(prompt)))
            val part = Timeline.mergeTurnItems(initial, initial, "t", details(entry("t", prompt), first, cursor = "next"))
            val poll = Timeline.refresh(part, part, completed)
            assertEquals(listOf("user", "cmd1", "answer"), poll.items.map { it.id })
            assertEquals("next", poll.historyTurns.single().nextCursor)
            assertEquals(2, poll.historyTurns.single().detailCount)
            assertNull(poll.activeTurn)
            assertEquals(poll, Timeline.refresh(poll, poll, completed))
            val loaded = Timeline.mergeTurnItems(poll, poll, "t", details(second, entry("t", reply)))
            assertEquals(listOf("user", "cmd1", "cmd2", "answer"), loaded.items.map { it.id })
            assertFalse(loaded.historyTurns.single().summary)
            assertEquals(completed, Timeline.refresh(part, part, completed, reset = true))

            val expanded = Timeline.mergeTurnItems(initial, initial, "t", details(entry("t", prompt), first))
            val recheck = Timeline.refresh(expanded, expanded, completed)
            assertEquals(poll.items, recheck.items)
            assertTrue(recheck.historyTurns.single().summary)
            assertTrue(recheck.historyTurns.single().recheckingDetails)
            assertEquals(recheck, Timeline.refresh(recheck, recheck, completed))
            val reread = details(entry("t", prompt), first, second, entry("t", reply))
            assertEquals(loaded, Timeline.mergeTurnItems(recheck, recheck, "t", reread))
        }
    }

    @Test fun aReplacedPromptCannotReuseAnObserverContinuation() {
        val prompt = item("user", "question", "userMessage")
        val initial = history(turn("t", "interrupted", items = listOf(prompt)))
        val part = Timeline.mergeTurnItems(initial, initial, "t", details(entry("t", prompt),
            entry("t", item("cmd", "partial", "commandExecution")), cursor = "next"))
        val edited = history(turn("t", items = listOf(item("user", "edited", "userMessage"), item("new", "reply"))))
        assertEquals(edited, Timeline.refresh(part, part, edited))
    }

    @Test fun lazyOutputPreservesUnicodeAnsiAndLineEndingsAndInlineFailures() {
        val text = "命令结果🙂\tvalue\u001b[32m✓\u001b[0m\r\n".repeat(2600) + "tail\n"
        assertEquals(93_605, text.toByteArray().size)
        val good = item("ok", text, "commandExecution")
        val failed = JsonObject(item("bad", text, "commandExecution") + mapOf(
            "exitCode" to JsonPrimitive(3), "status" to JsonPrimitive("failed")))
        val shell = history(turn("a", items = emptyList()))
        val deferred = JsonObject(good + ("aggregatedOutput" to JsonNull))
        fun wire(value: JsonObject) = wireJson.parseToJsonElement(value.toString()).jsonObject
        val pending = Timeline.mergeTurnItems(shell, shell, "a", wire(details(
            entry("a", deferred, deferred = true), entry("a", failed))))
        assertTrue(pending.items.last().failed)
        assertEquals(text, pending.items.last().text)
        val restored = Timeline.mergeOutput(pending, pending, "a", "ok", wire(details(entry("a", good))))
        assertEquals(text, restored.items.first().text)
        val legacy = Timeline.mergeTurnItems(shell, shell, "a", wire(details(entry("a", good), entry("a", failed))))
        assertEquals(legacy.items, restored.items)
        val mismatch = JsonObject(good + ("command" to JsonPrimitive("echo other")))
        for (invalid in listOf(deferred, mismatch, JsonObject(good + ("aggregatedOutput" to JsonPrimitive(4))))) {
            assertFailsWith<IllegalStateException> {
                Timeline.mergeOutput(pending, pending, "a", "ok", details(entry("a", invalid)))
            }
        }
    }

    @Test fun turnProjectionIncludesFailuresEmptyTurnsAndLegacyResponses() {
        val baseline = history(turn("a", view = "full"), turn("b", "failed", items = emptyList()),
            turn("c", "inProgress", view = null, items = emptyList()), cursor = "p", revision = "v")
        assertEquals(listOf("a", "b", "c"), baseline.historyTurns.map { it.id })
        assertEquals(listOf(false, true, true), baseline.historyTurns.map { it.summary })
        assertEquals("Task failed", baseline.historyTurns[1].error)
        assertEquals("a", baseline.items.single().text)
        assertEquals("c", baseline.activeTurn)
        assertEquals("p", baseline.nextCursor)
        assertEquals("v", baseline.itemsRevision)
        assertFalse(history(turn("a", view = null), summary = false).historyTurns.single().summary)
        assertEquals(baseline, wireJson.decodeFromString<Conversation>(wireJson.encodeToString(baseline)))
        assertNull(jsonObject("itemsRevision" to JsonPrimitive(1)).revisionOrNull())
        assertNull(jsonObject("itemsRevision" to str(" ")).revisionOrNull())
        assertFailsWith<IllegalStateException> { history(turn("a"), turn("a")) }
        assertFailsWith<IllegalStateException> { Timeline.history("t", jsonObject()) }
        assertFailsWith<IllegalStateException> { history(turn("a"), cursor = " ") }
    }

    @Test fun reuseRequiresMatchingOpaqueRevisionAndOrderedCompletedSuffixOnBothSidesOfResume() {
        val cache = history(turn("past"), turn("a"), turn("b"), cursor = "expired", revision = "rev")
        val first = headers("a", "b", cursor = "before")
        val last = headers("a", "b", cursor = "fresh")
        assertTrue(Timeline.canReuse(cache, first))
        assertTrue(Timeline.canReuse(cache, first, "rev", last))
        val result = Timeline.refresh(cache, cache, last, verified = true, reset = true)
        assertEquals(listOf("a", "b"), result.items.map { it.text })
        assertEquals(last.historyTurns, result.historyTurns)
        assertEquals("fresh", result.nextCursor)
        assertEquals("rev", result.itemsRevision)
        assertFalse(Timeline.canReuse(cache, first, null, last))
        assertFalse(Timeline.canReuse(cache, first, "other", last))
        for (bad in listOf(first.copy(threadId = "elsewhere"), headers("b", "a"), headers("a", "b", revision = null),
            headers("a", "b", revision = "other"), first.copy(activeTurn = "b"), headers("b"))) {
            assertFalse(Timeline.canReuse(cache, bad, "rev", last))
            assertFalse(Timeline.canReuse(cache, first, "rev", bad))
        }
        for (bad in listOf(cache.copy(historyTruncated = true), cache.copy(baselineLoaded = false),
            cache.copy(items = cache.items.reversed()), cache.copy(activeTurn = "b"),
            cache.copy(historyTurns = cache.historyTurns.map { it.copy(nextCursor = "partial") }),
            cache.copy(historyTurns = cache.historyTurns.map { it.copy(status = "interrupted") }),
            cache.copy(items = cache.items.map { it.copy(fileEditsTruncated = true) }))) {
            assertFalse(Timeline.canReuse(bad, first))
            assertFailsWith<IllegalStateException> { Timeline.refresh(bad, bad, last, verified = true) }
        }
    }

    @Test fun onlyVerifiedSuffixSurvivesReconnectWhileNewEventsRemainVisible() {
        val cache = history(turn("past"), turn("a"), turn("b"), revision = "rev")
        val live = Timeline.notification(cache, "turn/started", event("c", "inProgress"))
        assertNull(live.itemsRevision)
        val result = Timeline.refresh(cache, live, headers("a", "b", cursor = "cursor"), verified = true, reset = true)
        assertEquals(listOf("a", "b", "c"), result.historyTurns.map { it.id })
        assertEquals("c", result.activeTurn)
        assertEquals(listOf("a", "b"), result.items.map { it.turnId })
        assertNull(result.itemsRevision)
    }

    @Test fun revalidationDropsStaleActiveItemsAndNeverSplicesAReorderedWindow() {
        val cached = history(turn("old"), turn("a"), turn("b", "inProgress", "full",
            listOf(item("cmd", "old output", "commandExecution"), item("answer", "stale partial"))))
        val current = history(turn("a"), turn("b", "inProgress", items = emptyList()), cursor = "fresh")
        val reset = Timeline.refresh(cached, cached, current, reset = true)
        assertEquals(current, reset)
        assertEquals(current, Timeline.refresh(cached.copy(historyTruncated = true), cached, current))
        val reordered = history(turn("a"), turn("different"), turn("b"), cursor = "new")
        assertEquals(reordered, Timeline.refresh(cached, cached, reordered))
        val rollback = history(turn("old"), turn("a"))
        assertEquals(rollback, Timeline.refresh(cached, cached, rollback))
        val newer = history(turn("new"), cursor = "earlier")
        assertEquals(newer, Timeline.refresh(cached, cached, newer))
    }

    @Test fun metadataBoundariesHandleEmptyOverlapsAndRejectBrokenContinuations() {
        val empty = turn("empty", "failed", items = emptyList())
        val latest = history(empty, turn("latest"), cursor = "p")
        val prefix = history(turn("first"), empty, cursor = "q")
        val all = Timeline.older(latest, prefix)
        assertEquals(listOf("first", "empty", "latest"), all.historyTurns.map { it.id })
        assertEquals(listOf("first", "latest"), all.items.map { it.turnId })
        val fresh = history(empty, turn("latest"), cursor = "new")
        assertEquals(all, Timeline.refresh(all, all, fresh))
        assertFailsWith<IllegalStateException> { Timeline.older(latest, history(empty, cursor = "p")) }
        assertFailsWith<IllegalStateException> { Timeline.older(latest, history(turn("first"), cursor = "p")) }
        assertFailsWith<IllegalStateException> { Timeline.older(latest, history(cursor = "q")) }
        assertFailsWith<IllegalStateException> { Timeline.older(latest, history(turn("latest"), empty)) }
        assertFailsWith<IllegalArgumentException> { Timeline.older(latest, prefix.copy(threadId = "another")) }
    }

    @Test fun variablePageSizesRecoverEveryTurnIncludingEmptyAndRepeatedLocalItemIds() {
        val turns = (0..130).map {
            if (it % 6 == 0) turn("t$it", "interrupted", items = emptyList()) else turn("t$it")
        }
        val expected = history(*turns.toTypedArray())
        for (size in listOf(1, 4, 8, 20)) {
            var start = turns.size - size
            var state = history(*turns.drop(start).toTypedArray(), cursor = start.toString())
            while (start > 0) {
                val end = start
                start = (start - size).coerceAtLeast(0)
                state = Timeline.older(state, history(*turns.subList(start, end).toTypedArray(),
                    cursor = if (start == 0) null else start.toString()))
            }
            assertEquals(expected, state)
        }
    }

    @Test fun detailContinuationsPreserveSummaryThenReplaceItInCanonicalOrder() {
        val prompt = item("user", "question", "userMessage")
        val answer = item("answer", "result")
        val first = history(turn("past"), turn("a", items = listOf(prompt, answer)), turn("b"),
            cursor = "older", revision = "v")
        val part = details(entry("a", prompt), entry("a", item("cmd", "", "commandExecution"), true),
            cursor = "more")
        var state = Timeline.mergeTurnItems(first, first, "a", part)
        assertEquals(listOf("answer", "user", "cmd", "answer", "answer"), state.items.map { it.id })
        assertEquals(2, state.historyTurns[1].detailCount)
        assertEquals("more", state.historyTurns[1].nextCursor)
        assertTrue(state.historyTurns[1].summary)
        assertTrue(state.items[2].outputDeferred)
        assertNull(state.itemsRevision)
        assertEquals("older", state.nextCursor)
        assertEquals(state, Timeline.mergeTurnItems(first, state, "a", part)) // stale duplicate response
        state = Timeline.refresh(state, state, first)
        assertEquals("more", state.historyTurns[1].nextCursor)
        val done = Timeline.mergeTurnItems(state, state, "a",
            details(entry("a", item("cmd2", "ok", "commandExecution")), entry("a", answer)))
        assertEquals(listOf("answer", "user", "cmd", "cmd2", "answer", "answer"), done.items.map { it.id })
        assertFalse(done.historyTurns[1].summary)
        assertNull(done.historyTurns[1].nextCursor)
        assertEquals(0, done.historyTurns[1].detailCount)
        assertEquals(done, Timeline.refresh(done, done, first))
        assertEquals(first, Timeline.refresh(done, done, first, reset = true))
    }

    @Test fun wrongTurnDuplicateMissingAndRepeatedCursorDoNotAdvanceTheDetailPage() {
        val saved = history(turn("a"))
        val cmd = entry("a", item("cmd", "ok", "commandExecution"))
        val first = Timeline.mergeTurnItems(saved, saved, "a", details(cmd, cursor = "m"))
        val answer = entry("a", item("answer", "a"))
        for (invalid in listOf(details(entry("b", item("answer"))), details(cmd), details(answer, answer),
            details(answer, cursor = "m"), details(cursor = "next"), details(), jsonObject())) {
            assertFailsWith<IllegalStateException> { Timeline.mergeTurnItems(first, first, "a", invalid) }
        }
        val removed = history(turn("b"))
        assertEquals(removed, Timeline.mergeTurnItems(saved, removed, "a", details(cmd)))
    }

    @Test fun completionFlagAloneMustNotOverwriteTheFinalReply() {
        val before = history(turn("a", "inProgress", items = listOf(item("answer", "abc"))))
        val done = Timeline.notification(before, "turn/completed", event("a", "completed"))
        val saved = history(turn("a", items = listOf(item("answer", "abcdef"))))
        assertEquals(saved.items, Timeline.refresh(before, done, saved).items)
    }

    @Test fun turnCompletionDoesNotPromoteACommandDeltaToFullOutput() {
        val running = JsonObject((item("answer", "abc", "commandExecution") - "exitCode") +
            ("status" to JsonPrimitive("inProgress")))
        val before = history(turn("a", "inProgress", items = listOf(running)))
        val extra = Timeline.notification(before, "item/commandExecution/outputDelta", delta("a", "d"))
        val full = entry("a", item("answer", "abcdef", "commandExecution"))
        val deferred = entry("a", item("answer", "", "commandExecution"), deferred = true)
        for (live in listOf(before, extra)) {
            val done = Timeline.notification(live, "turn/completed", event("a", "completed"))
            val inline = Timeline.mergeTurnItems(before, done, "a", details(full))
            assertEquals("abcdef", inline.items.single().text)
            val pending = Timeline.mergeTurnItems(before, done, "a", details(deferred))
            assertTrue(pending.items.single().outputDeferred)
            assertEquals(inline, Timeline.mergeOutput(pending, pending, "a", "answer", details(full)))
        }
    }

    @Test fun onlyRealOutputCanReplaceADeferredCommandOrMcpResult() {
        for (kind in listOf("commandExecution", "mcpToolCall")) {
            fun result(text: String) = JsonObject(item("tool", text, kind) + ("status" to JsonPrimitive("completed")))
            val initial = history(turn("a", "inProgress", items = emptyList()))
            val deferred = details(entry("a", result(""), deferred = true))
            for (text in listOf("", "output")) {
                val live = Timeline.notification(initial, "item/completed", jsonObject(
                    "threadId" to str("t"), "turnId" to str("a"), "item" to result(text)))
                val loaded = Timeline.mergeTurnItems(initial, live, "a", deferred)
                assertEquals(text.isEmpty(), loaded.items.single().outputDeferred)
                if (text.isNotEmpty()) assertEquals(live.items, loaded.items)
                val inline = Timeline.mergeTurnItems(initial, live, "a", details(entry("a", result("output"))))
                assertTrue("output" in inline.items.single().text)
            }
        }
    }

    @Test fun laggingDetailPageRemainsRetryableEvenWhenTheTurnJustCompleted() {
        val prompt = item("user", "question", "userMessage")
        val command = entry("a", item("cmd", "ok", "commandExecution"))
        val answer = item("answer", "result")
        val before = history(turn("a", "inProgress", items = listOf(prompt)))
        val done = Timeline.notification(before, "turn/completed", event("a", "completed"))
        for (state in listOf(before, done)) {
            for (lagging in listOf(details(), details(command))) {
                assertFailsWith<IllegalStateException> { Timeline.mergeTurnItems(before, state, "a", lagging) }
            }
        }
        val part = Timeline.mergeTurnItems(before, before, "a", details(entry("a", prompt), cursor = "more"))
        val live = Timeline.notification(part, "item/completed", jsonObject(
            "threadId" to str("t"), "turnId" to str("a"), "item" to answer))
        val finished = Timeline.notification(live, "turn/completed", event("a", "completed"))
        assertFailsWith<IllegalStateException> { Timeline.mergeTurnItems(part, finished, "a", details(command)) }
        assertEquals("more", finished.historyTurns.single().nextCursor)
        val retry = Timeline.mergeTurnItems(finished, finished, "a", details(command, entry("a", answer)))
        assertEquals(listOf("user", "cmd", "answer"), retry.items.map { it.id })
        assertFalse(retry.historyTurns.single().summary)

        val active = history(turn("a", "inProgress", items = emptyList()))
        assertFailsWith<IllegalStateException> { Timeline.mergeTurnItems(active, active, "a", details()) }
        val empty = history(turn("a", "failed", items = emptyList()))
        assertFalse(Timeline.mergeTurnItems(empty, empty, "a", details()).historyTurns.single().summary)
    }

    @Test fun deferredCommandAndMcpReadRequireTheExactTurnItemAndAnActualOutput() {
        for (kind in listOf("commandExecution", "mcpToolCall")) {
            val first = history(turn("a", items = emptyList()), turn("b", items = listOf(item("cmd"))))
            val deferred = details(entry("a", item("cmd", "", kind), deferred = true))
            val pending = Timeline.mergeTurnItems(first, first, "a", deferred)
            val response = details(entry("a", item("cmd", "full output", kind)))
            val loaded = Timeline.mergeOutput(pending, pending, "a", "cmd", response)
            assertFalse(loaded.items.first().outputDeferred)
            assertTrue("full output" in loaded.items.first().text)
            assertEquals(first.items.single(), loaded.items.last())
            assertEquals(loaded, Timeline.mergeOutput(pending, loaded, "a", "cmd", deferred))
            for (bad in listOf(details(), deferred, details(entry("b", item("cmd", "wrong", kind))),
                details(entry("a", item("other", "wrong", kind))), details(entry("a", item("cmd"))))) {
                assertFailsWith<IllegalStateException> { Timeline.mergeOutput(pending, pending, "a", "cmd", bad) }
            }
        }
    }

    @Test fun lateEventsRespectTerminalHeadersAndStayInsideTheirOwnTurn() {
        val failed = history(turn("a", "failed", items = emptyList()), turn("b", "inProgress"))
        assertSame(failed, Timeline.notification(failed, "turn/started", event("a", "inProgress")))
        assertSame(failed, Timeline.notification(failed, "item/agentMessage/delta", delta("a", "late")))
        val complete = Timeline.notification(failed, "item/completed",
            jsonObject("threadId" to str("t"), "turnId" to str("a"), "item" to item("answer", "done")))
        assertEquals(listOf("a", "b"), complete.items.map { it.turnId })
        assertEquals("b", complete.activeTurn)
        assertEquals("Task failed", complete.historyTurns.first().error)
    }

    @Test fun latePageKeepsTerminalEventAndNewerStreamWhenTheTurnWasStillRunning() {
        val initial = history(turn("a", "inProgress", items = emptyList()))
        val live = Timeline.notification(initial, "item/agentMessage/delta", delta("a", "done"))
        val done = Timeline.notification(live, "turn/completed", event("a", "completed"))
        val stale = history(turn("a", "inProgress", items = listOf(item("answer", "do"))))
        val restored = Timeline.refresh(initial, done, stale)
        assertNull(restored.activeTurn)
        assertEquals("completed", restored.historyTurns.single().status)
        assertEquals("done", restored.items.single().text)
        assertTrue(restored.items.single().complete)
        val expanded = Timeline.mergeTurnItems(initial, done, "a", details(entry("a", item("answer", "do"))))
        assertEquals("done", expanded.items.single().text)
        assertTrue(expanded.items.single().complete)
    }
}
