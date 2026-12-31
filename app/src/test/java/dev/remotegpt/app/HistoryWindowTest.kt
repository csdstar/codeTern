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
                requireNotNull(page)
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
