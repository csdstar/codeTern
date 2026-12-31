package dev.remotegpt.client

import kotlinx.serialization.json.*
import org.junit.jupiter.api.Test
import kotlin.test.*

class TimelineSyncTest {
    private fun delta(value: String) = buildJsonObject {
        put("threadId", "thread"); put("turnId", "turn"); put("itemId", "answer"); put("delta", value)
    }
    private fun lifecycle(id: String, status: String = "inProgress") = buildJsonObject {
        put("threadId", "thread"); putJsonObject("turn") { put("id", id); put("status", status) }
    }

    private fun turns(range: IntRange) = range.map { TimelineItem("answer", "t$it", "agentMessage", "body$it", true) }

    @Test fun `live overlap cannot bridge a gap in history or hide the new cursor`() {
        val before = Conversation("thread", turns(1..1))
        val latest = turns(100..100).single().copy(complete = false)
        val live = before.copy(items = before.items + latest, activeTurn = "t100", status = "active")
        val page = Conversation("thread", turns(81..99) + latest.copy(text = "body"), "t100", "before81", "active")
        var merged = Timeline.refresh(before, live, page)
        assertEquals("before81", merged.nextCursor)
        assertEquals(turns(81..99) + latest, merged.items)
        for (start in listOf(61, 41, 21, 1)) {
            merged = Timeline.older(merged, Conversation("thread", turns(start..(start + 20)),
                nextCursor = if (start == 1) null else "before$start"))
            assertEquals(turns(start..99) + latest, merged.items)
        }
        assertNull(merged.nextCursor)
        assertEquals("t100", merged.activeTurn)
    }

    @Test fun `a cached recent event alone cannot connect missing turns to the old prefix`() {
        val before = Conversation("thread", turns(1..1) + turns(100..100), nextCursor = "stale")
        val page = Conversation("thread", turns(81..100), nextCursor = "before81")
        val merged = Timeline.refresh(before, before, page)
        assertEquals(page.items, merged.items)
        assertEquals("before81", merged.nextCursor)
    }

    @Test fun `overlap at the oldest returned turn preserves all earlier loaded pages`() {
        val before = Conversation("thread", turns(21..90), nextCursor = "before21")
        val page = Conversation("thread", turns(81..100), nextCursor = "before81")
        val merged = Timeline.refresh(before, before, page)
        assertEquals(turns(21..100), merged.items)
        assertEquals("before21", merged.nextCursor)
    }

    @Test fun `late message and plan starts retain streamed prefixes and accept longer snapshots`() {
        for (kind in listOf("agentMessage", "plan")) {
            fun started(text: String) = buildJsonObject {
                put("threadId", "thread"); put("turnId", "turn")
                putJsonObject("item") { put("id", "answer"); put("type", kind); put("text", text) }
            }
            var state = Timeline.notification(Conversation("thread"), "item/$kind/delta", delta("hello"))
            state = Timeline.notification(state, "item/started", started("hel"))
            state = Timeline.notification(state, "item/$kind/delta", delta(" world"))
            assertEquals("hello world", state.items.single().text)
            state = Timeline.notification(state, "item/started", started("hello world!"))
            assertEquals("hello world!", state.items.single().text)
        }
    }

    @Test fun `late reasoning start preserves both the partial summary and its part index`() {
        fun summary(index: Int, text: String) = buildJsonObject {
            put("threadId", "thread"); put("turnId", "turn"); put("itemId", "answer")
            put("summaryIndex", index); put("delta", text)
        }
        fun started(vararg parts: String) = buildJsonObject {
            put("threadId", "thread"); put("turnId", "turn")
            putJsonObject("item") {
                put("id", "answer"); put("type", "reasoning")
                putJsonArray("summary") { parts.forEach { add(it) } }
            }
        }
        val first = Timeline.notification(Conversation("thread"), "item/reasoning/summaryTextDelta", summary(0, "first"))
        val emptyStart = Timeline.notification(first, "item/started", started())
        val nextPart = Timeline.notification(emptyStart, "item/reasoning/summaryTextDelta", summary(1, "second"))
        assertEquals("first\nsecond", nextPart.items.single().text)

        val longerStart = Timeline.notification(first, "item/started", started("first", "sec"))
        val samePart = Timeline.notification(longerStart, "item/reasoning/summaryTextDelta", summary(1, "ond"))
        assertEquals("first\nsecond", samePart.items.single().text)
    }

    @Test fun activeReasoningRefreshRetainsTheIndexOfTheChosenSummary() {
        fun history(vararg parts: String, status: String = "inProgress") =
            Timeline.history("thread", buildJsonObject {
                putJsonArray("data") {
                    addJsonObject {
                        put("id", "turn"); put("status", status)
                        putJsonArray("items") {
                            addJsonObject {
                                put("id", "answer"); put("type", "reasoning")
                                putJsonArray("summary") { parts.forEach { add(it) } }
                            }
                        }
                    }
                }
            })
        fun append(state: Conversation, index: Int, text: String) =
            Timeline.notification(state, "item/reasoning/summaryTextDelta", buildJsonObject {
                put("threadId", "thread"); put("turnId", "turn"); put("itemId", "answer")
                put("summaryIndex", index); put("delta", text)
            })
        val first = history("first")
        val live = append(first, 1, "sec")
        assertEquals("first\nsec", live.items.single().text)
        val ahead = Timeline.refresh(first, live, history("first", "second", "thi"))
        assertEquals("first\nsecond\nthird", append(ahead, 2, "rd").items.single().text)
        val behind = Timeline.refresh(first, live, history("first"))
        assertEquals("first\nsecond", append(behind, 1, "ond").items.single().text)
        val done = Timeline.refresh(live, live, history("finished", status = "completed"))
        assertTrue(done.streamingSummaryIndices.isEmpty())
    }

    @Test fun `active history omitting unfinished message preserves stream before and during read`() {
        val prompt = TimelineItem("user", "turn", "userMessage", "Stream output.", true)
        val before = Conversation("thread", listOf(prompt, TimelineItem("answer", "turn", "agentMessage", "hello ")),
            "turn", status = "active")
        val page = Conversation("thread", listOf(prompt.copy(complete = false)), "turn", status = "active")
        assertEquals("hello ", Timeline.refresh(before, before, page).items.last().text)
        val live = Timeline.notification(before, "item/agentMessage/delta", delta("world"))
        val merged = Timeline.refresh(before, live, page)
        assertEquals("hello world", merged.items.last().text)
        assertEquals(2, merged.items.size)
        assertEquals("hello world!", Timeline.notification(merged, "item/agentMessage/delta", delta("!")).items.last().text)
    }

    @Test fun `completion during a read cannot be resurrected even when active turn returns to null`() {
        val before = Conversation("thread")
        val started = Timeline.notification(before, "turn/started", lifecycle("turn"))
        val streamed = Timeline.notification(started, "item/agentMessage/delta", delta("complete answer"))
        val finished = Timeline.notification(streamed, "turn/completed", lifecycle("turn", "completed"))
        val stalePage = Conversation("thread", listOf(TimelineItem("answer", "turn", "agentMessage", "complete")), "turn", status = "active")
        val merged = Timeline.refresh(before, finished, stalePage)
        assertNull(merged.activeTurn)
        assertEquals("completed", merged.status)
        assertEquals("complete answer", merged.items.single().text)
        assertTrue(merged.items.single().complete)
        assertEquals(finished.stateRevision, merged.stateRevision)
    }

    @Test fun `omitted live messages keep their position before later snapshot items`() {
        val prompt = TimelineItem("user", "turn", "userMessage", "Run checks.", true)
        val commentary = TimelineItem("answer", "turn", "agentMessage", "Checking now.")
        val command = TimelineItem("command", "turn", "commandExecution", "running")
        val before = Conversation("thread", listOf(prompt, commentary, command), "turn", status = "active")
        val page = before.copy(items = listOf(prompt, command.copy(text = "running checks")))
        val merged = Timeline.refresh(before, before, page)
        assertEquals(listOf("user", "answer", "command"), merged.items.map { it.id })
        assertEquals("Checking now.", merged.items[1].text)
        assertEquals("running checks", merged.items[2].text)
    }

    @Test fun `old turn completion cannot stop a newer turn`() {
        val before = Conversation("thread", activeTurn = "old", status = "active")
        val newer = Timeline.notification(before, "turn/started", lifecycle("new"))
        val after = Timeline.notification(newer, "turn/completed", lifecycle("old", "completed"))
        assertEquals("new", after.activeTurn)
        assertEquals("active", after.status)
    }

    @Test fun `final item replaces partial text without duplication and late history keeps final item`() {
        val before = Timeline.notification(Conversation("thread", activeTurn = "turn"), "item/agentMessage/delta", delta("partial"))
        val completed = Timeline.notification(before, "item/completed", buildJsonObject {
            put("threadId", "thread"); put("turnId", "turn")
            putJsonObject("item") { put("id", "answer"); put("type", "agentMessage"); put("text", "final answer") }
        })
        val result = Timeline.refresh(before, completed, before)
        assertEquals("final answer", result.items.single().text)
        assertTrue(result.items.single().complete)
        assertEquals(result, Timeline.notification(result, "item/agentMessage/delta", delta("late")))
    }

    @Test fun `snapshot that extends a partial stream does not regress to the shorter live prefix`() {
        val before = Conversation("thread", listOf(TimelineItem("answer", "turn", "agentMessage", "hello")), "turn", status = "active")
        val live = Timeline.notification(before, "item/agentMessage/delta", delta(" world"))
        val page = before.copy(items = listOf(before.items.single().copy(text = "hello world!")))
        assertEquals("hello world!", Timeline.refresh(before, live, page).items.single().text)
    }

    @Test fun `known historical snapshot still replaces stale completed cache`() {
        val cached = Conversation("thread", listOf(TimelineItem("answer", "old", "agentMessage", "stale", true)))
        val page = cached.copy(items = listOf(cached.items.single().copy(text = "authoritative")))
        assertEquals("authoritative", Timeline.refresh(cached, cached, page).items.single().text)
    }

    @Test fun `active history restores a truncated completed command from disk`() {
        val cachedItem = TimelineItem("command", "turn", "commandExecution", "tail", true,
            executionStatus = "completed", commandExecution = CommandExecutionDetails(outputTruncated = true))
        val cached = Conversation("thread", listOf(cachedItem), activeTurn = "turn")
        val page = cached.copy(items = listOf(cachedItem.copy(text = "prefix tail", complete = false,
            commandExecution = CommandExecutionDetails(outputTruncated = false))))
        val result = Timeline.refresh(cached, cached, page).items.single()
        assertEquals("prefix tail", result.text)
        assertFalse(result.commandExecution!!.outputTruncated)
    }

    @Test fun `plan and reasoning deltas before item started preserve their true kind and summary line breaks`() {
        val start = Conversation("thread", activeTurn = "turn")
        val planDelta = buildJsonObject {
            put("threadId", "thread"); put("turnId", "turn"); put("itemId", "plan-1"); put("delta", "1. Inspect")
        }
        val afterPlan = Timeline.notification(start, "item/plan/delta", planDelta)
        assertEquals("plan", afterPlan.items.single().kind)
        assertEquals("1. Inspect", afterPlan.items.single().text)

        val reason0 = buildJsonObject {
            put("threadId", "thread"); put("turnId", "turn"); put("itemId", "reason-1")
            put("summaryIndex", 0); put("delta", "Checking transport")
        }
        val part1Added = buildJsonObject {
            put("threadId", "thread"); put("turnId", "turn"); put("itemId", "reason-1"); put("summaryIndex", 1)
        }
        val reason1 = buildJsonObject {
            put("threadId", "thread"); put("turnId", "turn"); put("itemId", "reason-1")
            put("summaryIndex", 1); put("delta", "Verifying cache")
        }
        var state = Timeline.notification(afterPlan, "item/reasoning/summaryTextDelta", reason0)
        state = Timeline.notification(state, "item/reasoning/summaryPartAdded", part1Added)
        state = Timeline.notification(state, "item/reasoning/summaryTextDelta", reason1)
        val reasoning = state.items.single { it.id == "reason-1" }
        assertEquals("reasoning", reasoning.kind)
        assertEquals("Checking transport\nVerifying cache", reasoning.text)
    }
}
