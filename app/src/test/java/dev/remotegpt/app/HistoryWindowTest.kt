package dev.remotegpt.app

import dev.remotegpt.client.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class HistoryWindowTest {
    @Test fun firstPageRemainsSmallAndADeepAnchorRequiresExplicitPaging() {
        val base = Conversation("t", historyTurns = List(80) { HistoryTurn("t-$it", "completed", true) })
        assertEquals(4, base.initialPageLimit(null))
        assertEquals(4, base.initialPageLimit("t-79"))
        assertEquals(4, base.initialPageLimit("t-76"))
        assertEquals(7, base.initialPageLimit("t-75"))
        assertEquals(16, base.initialPageLimit("t-64"))
        assertEquals(4, base.initialPageLimit("t-63"))
        assertEquals(4, base.initialPageLimit("removed"))
        assertTrue(base.withinBulkBudget(64L shl 20))
        val large = base.copy(items = List(8) { TimelineItem("i-$it", "t-$it", "agentMessage", "a".repeat(550_000)) })
        assertFalse(large.withinBulkBudget(48L shl 20))
        assertTrue(large.withinBulkBudget(256L shl 20))
    }

    @Test fun recheckingAnAnchorUsesSummariesOnlyForOwnersAndObservers() = runTest {
        val mock = Replies()
        RpcClient(mock).use { rpc ->
            rpc.connect()
            val window = HistoryWindow(CodexApi(rpc))
            val cached = Timeline.history("t", fixture(true), summary = true).copy(
                historyTurns = List(12) { HistoryTurn("t-$it", "completed", true) })
            mock.page = fixture(true)
            for (observe in listOf(true, false)) window.read(cached, false, observe, false, false, "t-3")
            assertEquals(listOf("11", "11"), mock.sent.map { it.obj("params").string("limit") })
            assertTrue(mock.sent.all {
                it.string("method") == "thread/turns/list" && it.obj("params").string("itemsView") == "summary"
            })
        }
    }

    private class Replies : MessageTransport {
        lateinit var incoming: (String) -> Unit
        val sent = mutableListOf<JsonObject>()
        var page: JsonObject? = null
        var head: JsonObject? = null
        var drop = false
        override suspend fun connect(onMessage: (String) -> Unit, onClosed: (Throwable?) -> Unit) {
            incoming = onMessage
        }
        override fun send(text: String) {
            val msg = wireJson.parseToJsonElement(text).jsonObject
            if (msg.string("method") == "initialized") return
            val response = if (msg.string("method") == "initialize") buildJsonObject { put("userAgent", "codex/0.180.0") }
            else {
                sent += msg
                if (drop) return
                head?.takeIf { msg.obj("params").string("itemsView") == "notLoaded" } ?: requireNotNull(page)
            }
            incoming(jsonObject("id" to msg["id"], "result" to response).toString())
        }
        override fun close() = Unit
    }

    private fun fixture(content: Boolean, revision: String? = "opaque") = buildJsonObject {
        revision?.let { put("itemsRevision", it) }
        put("nextCursor", "more")
        putJsonArray("data") {
            addJsonObject {
                put("id", "last"); put("status", "completed")
                put("itemsView", if (content) "summary" else "notLoaded")
                putJsonArray("items") {
                    if (content) addJsonObject {
                        put("id", "a"); put("type", "agentMessage"); put("text", "text".repeat(5000))
                    }
                }
            }
        }
    }

    @Test fun warmHistoryNeedsSameOpaqueRevisionOnBothSidesOfResumeAndIdenticalHeaders() = runTest {
        val mock = Replies()
        RpcClient(mock).use { rpc ->
            rpc.connect()
            val window = HistoryWindow(CodexApi(rpc))
            val current = Timeline.history("t", fixture(true), summary = true)
            window.startAttachment("t", current)
            mock.page = fixture(false)
            val preflight = window.beforeResume(current)
            assertNotNull(preflight)
            window.resumed("t", preflight, "opaque")
            val page = window.read(current, append = false, observing = false, polling = false, full = false)
            assertTrue(page.verified)
            assertEquals(current.items, Timeline.refresh(current, current, page.body, verified = true, reset = true).items)
            assertEquals(listOf("notLoaded", "notLoaded"), mock.sent.map { it.obj("params").string("itemsView") })
            window.applied("t", 2)
            assertTrue(window.sameGeneration("t", 2))
            val preflight2 = window.beforeResume(current)
            window.resumed("t", preflight2, "different")
            mock.page = fixture(true, "different")
            assertFalse(window.read(current, false, false, false, false).verified)
            assertEquals("summary", mock.sent.last().obj("params").string("itemsView"))
            window.clear()
            assertFalse(window.sameGeneration("t", 2))
        }
    }

    @Test fun optionalHeadersNeverBlockFallbackOrTurnCancellationIntoSuccess() = runTest {
        val mock = Replies()
        RpcClient(mock, timeoutMs = 50).use { rpc ->
            rpc.connect()
            val window = HistoryWindow(CodexApi(rpc))
            val cached = Timeline.history("t", fixture(true), summary = true)
            mock.drop = true
            assertNull(window.beforeResume(cached.copy(itemsRevision = null)))
            assertTrue(mock.sent.isEmpty())
            assertNull(window.beforeResume(cached))
            assertEquals(1, mock.sent.size)
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) { window.beforeResume(cached) }
            cancelled.cancelAndJoin()
            assertTrue(cancelled.isCancelled)
            mock.drop = false
            mock.page = fixture(true, null)
            val page = window.read(cached, false, false, false, false)
            assertEquals(cached.items, page.body.items)
            assertFalse(page.verified)
            assertEquals("4", mock.sent.last().obj("params").string("limit"))
        }
    }

    @Test fun interruptedOlderReadUsesOnlyTheRevalidatedCursorAfterReconnect() = runTest {
        fun page(id: String, cursor: String?) = buildJsonObject {
            cursor?.let { put("nextCursor", it) }
            putJsonArray("data") { addJsonObject {
                put("id", id); put("status", "completed")
                putJsonArray("items") { addJsonObject {
                    put("id", "reply"); put("type", "agentMessage"); put("text", id)
                } }
            } }
        }
        val old = Timeline.history("t", page("rolled-back", "old"), summary = true)
        val first = Replies()
        RpcClient(first).use { rpc ->
            rpc.connect()
            first.drop = true
            val window = HistoryWindow(CodexApi(rpc))
            window.applied("t", 1)
            val read = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { window.read(old, true, true, false, false) }
            }
            assertEquals("old", first.sent.single().obj("params").string("cursor"))
            rpc.invalidate()
            assertTrue(read.await().exceptionOrNull() is ClientStateException)
        }
        val second = Replies()
        RpcClient(second).use { rpc ->
            rpc.connect()
            val window = HistoryWindow(CodexApi(rpc))
            assertFalse(window.sameGeneration("t", 1))
            second.page = page("latest", "fresh")
            val head = window.read(old, false, true, true, false, reset = true)
            val current = head.refresh(old, old, reset = true)
            window.applied("t", 1)
            second.page = page("earlier", null)
            val older = window.read(current, true, true, false, false)
            val restored = Timeline.older(current, older.body)
            assertEquals(listOf("earlier", "latest"), restored.items.map { it.text })
            assertNull(restored.nextCursor)
            assertEquals(listOf(null, "fresh"), second.sent.map { it.obj("params").string("cursor") })
            assertTrue(second.sent.all { it.string("method") == "thread/turns/list" })
        }
    }

    @Test fun ownerConfirmsAnEmptyRollbackBeforeReplacingKnownHistory() = runTest {
        val mock = Replies()
        RpcClient(mock).use { rpc ->
            rpc.connect()
            val window = HistoryWindow(CodexApi(rpc))
            val old = Timeline.history("t", fixture(true))
            val empty = jsonObject("data" to JsonArray(emptyList()))
            mock.page = empty
            mock.head = fixture(false)
            val rejected = runCatching { window.read(old, false, false, true, false) }
            assertTrue(rejected.exceptionOrNull() is IllegalStateException)
            mock.head = empty
            val confirmed = window.read(old, false, false, true, false)
            assertEquals(Conversation("t"), confirmed.refresh(old, old, reset = false))
            val blank = window.read(Conversation("t"), false, false, false, false)
            assertEquals(Conversation("t"), blank.body)
            assertEquals(listOf("summary", "notLoaded", "summary", "notLoaded", "summary"),
                mock.sent.map { it.obj("params").string("itemsView") })
            assertTrue(mock.sent.all { it.string("method") == "thread/turns/list" })
        }
    }

    @Test fun staleObserverRetryRebuildsTheWindowBeforeResumingSingleTurnPolling() = runTest {
        val mock = Replies()
        RpcClient(mock).use { rpc ->
            rpc.connect()
            val window = HistoryWindow(CodexApi(rpc))
            fun turns(n: Int) = buildJsonObject {
                put("nextCursor", "before-$n")
                putJsonArray("data") {
                    repeat(n) { i -> addJsonObject {
                        put("id", "t-$i"); put("status", "completed")
                        putJsonArray("items") { addJsonObject {
                            put("id", "a"); put("type", "agentMessage"); put("text", "body $i")
                        } }
                    } }
                }
            }
            val cached = Timeline.history("t", turns(4), summary = true)
            mock.page = jsonObject()
            val failed = runCatching { window.read(cached, false, true, true, false) }
            assertTrue(failed.exceptionOrNull() is IllegalStateException)
            mock.page = turns(4)
            val retry = window.read(cached, false, true, true, false, reset = true)
            val restored = retry.refresh(cached, cached, reset = true)
            assertEquals(cached, restored)
            mock.page = turns(1)
            val poll = window.read(restored, false, true, true, false)
            assertEquals(restored, poll.refresh(restored, restored, reset = false))
            assertEquals(listOf("1", "4", "4", "1"), mock.sent.map { it.obj("params").string("limit") })
            assertTrue(mock.sent.all { it.string("method") == "thread/turns/list" &&
                it.obj("params").string("itemsView") == "summary" })
        }
    }

    @Test fun observerRechecksOneSmallPreviouslyExpandedTurnAfterLossWithoutReusingStaleTools() = runTest {
        val mock = Replies()
        RpcClient(mock).use { rpc ->
            rpc.connect()
            val window = HistoryWindow(CodexApi(rpc))
            val oldTool = TimelineItem("tool", "last", "dynamicToolCall", "previous", true)
            val header = HistoryTurn("last", "interrupted", summary = false)
            val prior = Conversation("t", listOf(oldTool), historyTurns = listOf(header))
            fun completed(reply: String = "done") = buildJsonObject {
                putJsonArray("data") { addJsonObject {
                    put("id", "last"); put("itemsView", "summary"); put("status", "completed")
                    putJsonArray("items") { addJsonObject {
                        put("id", "reply"); put("type", "agentMessage"); put("text", reply)
                    } }
                } }
            }
            mock.page = completed()
            for (polling in listOf(true, false)) {
                val found = window.read(prior, false, true, polling, false, reset = true)
                assertEquals("last", found.recoverDetails(polling))
                val fresh = found.refresh(prior, prior, reset = true)
                assertEquals(listOf("reply"), fresh.items.map { it.id })
                assertEquals(DetailRequest.Items("last", null, defer = true), fresh.detailRequest("last"))
                for (other in listOf(
                    prior.copy(historyTruncated = true),
                    prior.copy(historyTurns = listOf(header.copy(nextCursor = "stale", detailCount = 1))),
                    prior.copy(historyTurns = listOf(header.copy(id = "different"))),
                    prior.copy(items = listOf(oldTool.copy(text = "x".repeat(13_000)))),
                    prior.copy(items = listOf(oldTool.copy(kind = "userMessage"))),
                    prior.copy(historyTurns = listOf(header.copy(status = "completed"))),
                )) {
                    assertNull(window.read(other, false, true, polling, false, reset = true).recoverDetails(polling))
                }
                assertNull(window.read(prior, false, false, polling, false, reset = true).recoverDetails(polling))
            }
            mock.page = completed("x".repeat(13_000))
            assertNull(window.read(prior, false, true, false, false, reset = true).recoverDetails(false))
            assertTrue(mock.sent.all { it.string("method") == "thread/turns/list" && it.obj("params")["cursor"] == null })
        }
    }

    @Test fun savedDetailPollBacksOffUntilAChangeAndNeverRestartsAnExistingCursor() {
        val first = TimelineItem("tool1", "last", "dynamicToolCall", "", true)
        val base = Conversation("t", listOf(first), historyTurns = listOf(HistoryTurn("last", "interrupted", false)))
        val poll = SavedDetailPoll()
        assertNull(base.detailRequest("last"))
        val request = DetailRequest.Items("last", cursor = null, defer = true, savedCheck = true)
        assertEquals(request, poll.next(base, 0))
        assertNull(poll.next(base, 6_000))
        assertEquals(request, poll.next(base, 12_000))
        assertNull(poll.next(base, 24_000))
        val changed = base.copy(items = listOf(first, first.copy(id = "tool2")))
        assertEquals(request, poll.next(changed, 24_001))
        val completed = changed.copy(historyTurns = listOf(HistoryTurn("last", "completed", true, recheckingDetails = true)))
        assertEquals(request, poll.next(completed, 25_000))
        assertNull(poll.next(completed, 125_000))
        assertNull(SavedDetailPoll().next(completed, 200_000))
        poll.unsupported()
        assertNull(poll.next(changed, 300_000))
        assertNull(base.copy(historyTruncated = true).savedCheck())
        assertNull(base.copy(baselineLoaded = false).savedCheck())
        assertNull(base.copy(historyTurns = listOf(HistoryTurn("last", "interrupted", true,
            nextCursor = "keep", detailCount = 1))).savedCheck())
        assertNull(base.copy(items = List(17) { first.copy(id = "tool$it") }).savedCheck())
        assertNull(base.copy(items = listOf(first.copy(text = "x".repeat(13_000)))).savedCheck())
    }

    @Test fun savedDetailProbeAddsNewItemsWithoutCollapsingOrDuplicatingExistingTools() = runTest {
        val mock = Replies()
        RpcClient(mock).use { rpc ->
            rpc.connect()
            val api = CodexApi(rpc)
            val old = TimelineItem("tool1", "last", "dynamicToolCall", "", true)
            val base = Conversation("t", listOf(old), historyTurns = listOf(HistoryTurn("last", "interrupted", false)))
            val check = requireNotNull(base.savedCheck())
            mock.page = buildJsonObject {
                putJsonArray("data") {
                    for (id in listOf("tool1", "tool2")) addJsonObject {
                        put("turnId", "last")
                        putJsonObject("item") {
                            put("id", id); put("type", "dynamicToolCall"); put("tool", "fixture"); put("success", true)
                        }
                    }
                }
            }
            val page = api.readDetail(base, check, automatic = true)
            val next = check.merge(base, base, page)
            assertEquals(listOf("tool1", "tool2"), next.items.map { it.id })
            assertFalse(next.historyTurns.single().summary)
            assertEquals(next, check.merge(next, next, page))
            val params = mock.sent.single().obj("params")
            assertEquals("16", params.string("limit"))
            assertEquals("true", params.obj("deferOutput").string("commandExecution"))
        }
    }

    @Test fun manualObserverRefreshFindsNewToolsBehindAnUnchangedSummaryAndCanRetry() = runTest {
        val mock = Replies()
        RpcClient(mock).use { rpc ->
            rpc.connect()
            val api = CodexApi(rpc)
            val window = HistoryWindow(api)
            fun details(vararg ids: String) = buildJsonObject {
                putJsonArray("data") {
                    ids.forEach { id -> addJsonObject {
                        put("turnId", "last")
                        putJsonObject("item") {
                            put("id", id); put("type", "commandExecution"); put("status", "completed")
                            put("command", "echo $id"); put("aggregatedOutput", id)
                        }
                    } }
                }
            }
            val summary = buildJsonObject {
                putJsonArray("data") { addJsonObject {
                    put("id", "last"); put("itemsView", "summary"); put("status", "completed")
                    putJsonArray("items") {}
                } }
            }
            val base = Timeline.history("t", summary, summary = true)
            val expanded = Timeline.mergeTurnItems(base, base, "last", details("first"))
            assertNull(expanded.detailRequest("last"))
            mock.page = summary
            for ((observer, polling) in listOf(false to false, true to true)) {
                val normal = window.read(expanded, false, observer, polling, false)
                assertNull(normal.recheckDetails)
                assertEquals(expanded, normal.refresh(expanded, expanded, reset = false))
            }
            val manual = window.read(expanded, false, true, false, false)
            assertEquals("last", manual.recheckDetails)
            val ready = manual.refresh(expanded, expanded, reset = false)
            assertEquals(expanded.items, ready.items)
            val request = requireNotNull(ready.detailRequest("last"))
            mock.page = details()
            val failed = runCatching { request.merge(ready, ready, api.readDetail(ready, request, automatic = true)) }
            assertTrue(failed.exceptionOrNull() is IllegalStateException)
            mock.page = summary
            val poll = window.read(ready, false, true, true, false)
            val afterPoll = poll.refresh(ready, ready, reset = false)
            assertEquals(expanded.items, afterPoll.items)
            assertEquals(request, afterPoll.detailRequest("last"))
            assertFalse(poll.refresh(ready, ready, reset = true).historyTurns.single().recheckingDetails)
            mock.page = details("first", "second")
            val refreshed = request.merge(afterPoll, afterPoll, api.readDetail(afterPoll, request))
            assertEquals(listOf("first", "second"), refreshed.items.map { it.id })
            assertFalse(refreshed.historyTurns.single().recheckingDetails)
            assertNull(refreshed.detailRequest("last"))
            assertEquals(List(3) { "thread/turns/list" } + listOf("thread/items/list", "thread/turns/list", "thread/items/list"),
                mock.sent.map { it.string("method") })
            assertEquals(listOf("4", "1", "4", "16", "1", "16"), mock.sent.map { it.obj("params").string("limit") })
        }
    }

    @Test fun readOnlyPollingAndDetailsUseOnlyHistoryMethodsAndNoReplayedWrites() = runTest {
        val mock = Replies()
        RpcClient(mock).use { rpc ->
            rpc.connect()
            val api = CodexApi(rpc)
            val window = HistoryWindow(api)
            val cached = Timeline.history("t", fixture(true), summary = true)
            mock.page = fixture(true)
            window.read(cached, false, true, true, false)
            assertEquals("1", mock.sent.last().obj("params").string("limit"))
            window.read(cached, true, true, false, false)
            assertEquals("8", mock.sent.last().obj("params").string("limit"))
            assertEquals("more", mock.sent.last().obj("params").string("cursor"))
            val request = requireNotNull(cached.detailRequest("last"))
            api.readDetail(cached, request)
            assertTrue(mock.sent.last().obj("params").obj("deferOutput").isNotEmpty())
            api.readDetail(cached, requireNotNull(cached.nextDetail()))
            assertFalse(mock.sent.last().obj("params").containsKey("deferOutput"))
            assertNull(cached.detailRequest("wrong"))
            assertNull(cached.detailRequest("last", "a"))
            assertNull(cached.copy(historyTruncated = true).detailRequest("last"))
            assertEquals(listOf("thread/turns/list", "thread/turns/list", "thread/items/list", "thread/items/list"),
                mock.sent.map { it.string("method") })
        }
    }
}
