package dev.remotegpt.client

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Test
import kotlin.test.*

class HistoryProtocolTest {
    private fun FixtureTransport.fail(code: Int, message: String) {
        incoming(jsonObject("id" to sent.last()["id"], "error" to buildJsonObject {
            put("code", code); put("message", message)
        }).toString())
    }

    @Test fun summaryFallbackReadsOnlyOneTurnAndIsNeverTriggeredByPollingOrOtherErrors() = runTest {
        val transport = FixtureTransport()
        RpcClient(transport).use { rpc ->
            rpc.connect()
            val api = CodexApi(rpc)
            val refusal = "Invalid request: unknown variant `summary`, expected one of `full`, `notLoaded`"
            val request = async { api.historySummary("t", "prev", limit = 8) }
            testScheduler.runCurrent()
            transport.fail(-32600, refusal)
            testScheduler.runCurrent()
            val fallback = transport.sent.last()
            assertEquals("thread/turns/list", fallback.string("method"))
            assertEquals("full", fallback.obj("params").string("itemsView"))
            assertEquals("1", fallback.obj("params").string("limit"))
            assertEquals("prev", fallback.obj("params").string("cursor"))
            transport.respond(fallback, jsonObject("data" to JsonArray(emptyList())))
            request.await()
            for ((poll, reason) in listOf(true to refusal,
                false to "Invalid request: unknown variant `other`, expected one of `summary`, `full`",
                false to "Invalid cursor", false to "thread t already has an active writer")) {
                val n = transport.sent.size
                val read = async {
                    runCatching { api.savedHistory("t", Conversation("t"), append = false, polling = poll, summary = true) }
                }
                testScheduler.runCurrent()
                transport.fail(-32600, reason)
                assertIs<RpcException>(read.await().exceptionOrNull())
                assertEquals(n + 1, transport.sent.size)
            }
        }
    }

    @Test fun missingItemListSeeksAnExactTurnUsingOnlyValidatedOpaqueHeaderCursors() = runTest {
        val transport = FixtureTransport()
        RpcClient(transport).use { rpc ->
            rpc.connect()
            val api = CodexApi(rpc)
            val known = Conversation("t", historyTurns = listOf("a", "b", "c").map { HistoryTurn(it, "completed", true) })
            fun headers(vararg ids: String) = buildJsonObject {
                put("nextCursor", "opaque")
                putJsonArray("data") { ids.forEach { id -> addJsonObject {
                    put("id", id); put("status", "completed"); put("itemsView", "notLoaded"); putJsonArray("items") {}
                } } }
            }
            fun full(id: String) = buildJsonObject {
                put("nextCursor", "turns-only")
                putJsonArray("data") { addJsonObject {
                    put("id", id); put("status", "completed"); put("itemsView", "full")
                    putJsonArray("items") { addJsonObject {
                        put("id", "i"); put("type", "agentMessage"); put("text", "stored")
                    } }
                } }
            }
            fun start() = async { runCatching { api.turnItems("t", "a", known = known) } }.also {
                testScheduler.runCurrent()
                assertEquals("thread/items/list", transport.sent.last().string("method"))
                transport.fail(-32600, "Invalid request: unknown variant `thread/items/list`, expected one of `initialize`")
                testScheduler.runCurrent()
                val params = transport.sent.last().obj("params")
                assertEquals("notLoaded", params.string("itemsView"))
                assertEquals("2", params.string("limit"))
            }
            val ok = start()
            transport.respond(transport.sent.last(), headers("c", "b"))
            testScheduler.runCurrent()
            val params = transport.sent.last().obj("params")
            assertEquals("full", params.string("itemsView"))
            assertEquals("opaque", params.string("cursor"))
            assertEquals("1", params.string("limit"))
            transport.respond(transport.sent.last(), full("a"))
            val merged = Timeline.mergeTurnItems(known, known, "a", ok.await().getOrThrow())
            assertEquals("stored", merged.items.single().text)
            assertFalse(merged.historyTurns.first().summary)
            assertNull(merged.historyTurns.first().nextCursor)

            for (invalid in listOf(headers("b", "c"), headers("c"), headers("c", "other"))) {
                val refused = start()
                transport.respond(transport.sent.last(), invalid)
                assertIs<IllegalStateException>(refused.await().exceptionOrNull())
                assertEquals("notLoaded", transport.sent.last().obj("params").string("itemsView"))
            }
            val rollback = start()
            transport.respond(transport.sent.last(), headers("c", "b"))
            testScheduler.runCurrent()
            transport.respond(transport.sent.last(), full("wrong"))
            assertIs<IllegalStateException>(rollback.await().exceptionOrNull())

            val tooOld = known.copy(historyTurns = known.historyTurns + (0..64).map { HistoryTurn("t$it", "completed", true) })
            for (state in listOf(known.copy(historyTruncated = true), tooOld, known.copy(threadId = "other"))) {
                val n = transport.sent.size
                val refused = async { runCatching { api.turnItems("t", "a", known = state) } }
                testScheduler.runCurrent()
                transport.fail(-32601, "Method not found")
                assertIs<RpcException>(refused.await().exceptionOrNull())
                assertEquals(n + 1, transport.sent.size)
            }
            assertTrue(transport.sent.drop(2).all { it.string("method") in setOf("thread/items/list", "thread/turns/list") })
        }
    }

    @Test fun legacyItemListRefusalAllowsOnlyAnExplicitFirstPageToReadOneFullTurn() = runTest {
        val transport = FixtureTransport()
        RpcClient(transport).use { rpc ->
            rpc.connect()
            val api = CodexApi(rpc)
            val known = Conversation("t", historyTurns = listOf(HistoryTurn("turn", "completed", true)))
            val refusal = "thread/items/list is not supported yet"
            fun request(state: Conversation?, cursor: String? = null, code: Int = -32601, reason: String = refusal) =
                async { runCatching { api.turnItems("t", "turn", cursor, known = state) } }.also {
                    testScheduler.runCurrent()
                    assertEquals("thread/items/list", transport.sent.last().string("method"))
                    transport.fail(code, reason)
                    testScheduler.runCurrent()
                }
            val manual = request(known)
            val fallback = transport.sent.last()
            assertEquals("thread/turns/list", fallback.string("method"))
            assertEquals("full", fallback.obj("params").string("itemsView"))
            assertEquals("1", fallback.obj("params").string("limit"))
            transport.respond(fallback, buildJsonObject {
                putJsonArray("data") { addJsonObject {
                    put("id", "turn"); put("status", "completed"); put("itemsView", "full")
                    putJsonArray("items") { addJsonObject {
                        put("id", "a"); put("type", "agentMessage"); put("text", "legacy")
                    } }
                } }
            })
            val stored = Timeline.mergeTurnItems(known, known, "turn", manual.await().getOrThrow())
            assertEquals("legacy", stored.items.single().text)
            assertFalse(stored.historyTurns.single().summary)
            assertIs<RpcException>(request(null).await().exceptionOrNull())
            assertIs<RpcException>(request(known, cursor = "next").await().exceptionOrNull())
            assertIs<RpcException>(request(known, code = -32603).await().exceptionOrNull())
            assertIs<RpcException>(request(known, reason = "list_turns is not supported yet").await().exceptionOrNull())
            assertIs<RpcException>(request(known, reason = "$refusal: malformed cursor").await().exceptionOrNull())
            assertEquals(1, transport.sent.count { it.string("method") == "thread/turns/list" })
        }
    }

    @Test fun historyReadsRequestExactViewsAndScopeWithoutWriting() = runTest {
        val transport = FixtureTransport()
        RpcClient(transport).use { rpc ->
            rpc.connect()
            val api = CodexApi(rpc)
            suspend fun params(method: String, read: suspend () -> JsonObject): JsonObject {
                val request = async { read() }
                testScheduler.runCurrent()
                val sent = transport.sent.last()
                assertEquals(method, sent.string("method"))
                assertEquals("t", sent.obj("params").string("threadId"))
                transport.respond(sent, jsonObject("data" to JsonArray(emptyList())))
                request.await()
                return sent.obj("params")
            }
            val headers = params("thread/turns/list") { api.historyHeaders("t") }
            assertEquals("notLoaded", headers.string("itemsView"))
            assertEquals("4", headers.string("limit"))
            val summary = params("thread/turns/list") { api.historySummary("t", "older", 8) }
            assertEquals("desc", summary.string("sortDirection"))
            assertEquals("summary", summary.string("itemsView"))
            assertEquals("older", summary.string("cursor"))
            assertEquals("8", summary.string("limit"))
            val detail = params("thread/items/list") { api.turnItems("t", "a", "continue") }
            assertEquals("asc", detail.string("sortDirection"))
            assertEquals("a", detail.string("turnId"))
            assertEquals("continue", detail.string("cursor"))
            assertEquals("40", detail.string("limit"))
            assertEquals(jsonObject("commandExecution" to JsonPrimitive(true), "mcpToolCall" to JsonPrimitive(true)),
                detail.obj("deferOutput"))
            val legacy = params("thread/items/list") { api.turnItems("t", "b", deferOutput = false) }
            assertFalse("deferOutput" in legacy)
            assertFalse("cursor" in legacy)
            val output = params("thread/items/read") { api.readOutput("t", "a", "cmd") }
            assertEquals("a", output.string("turnId"))
            assertEquals(JsonArray(listOf(JsonPrimitive("cmd"))), output.array("itemIds"))
            assertFalse("deferOutput" in output)
            assertEquals(5, transport.sent.drop(2).size)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun onlyTheKnownTransientResumeErrorAllowsOneDelayedSubscriptionRetry() = runTest {
        val transport = FixtureTransport()
        RpcClient(transport).use { rpc ->
            rpc.connect()
            val api = CodexApi(rpc)
            val readiness = "list_turns is not supported yet"
            val result = async { api.resumeOrReadEmpty("t") }
            testScheduler.runCurrent()
            transport.fail(-32601, readiness)
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(299)
            assertEquals(1, transport.sent.drop(2).size)
            testScheduler.advanceTimeBy(1)
            testScheduler.runCurrent()
            assertEquals(2, transport.sent.drop(2).size)
            assertEquals(transport.sent[2].obj("params"), transport.sent[3].obj("params"))
            assertEquals(JsonPrimitive(true), transport.sent.last().obj("params")["excludeTurns"])
            transport.respond(transport.sent.last(), buildJsonObject {
                put("itemsRevision", "r"); putJsonObject("thread") { put("id", "t") }
            })
            val resumed = result.await()
            assertEquals("r", resumed.resumeItemsRevision)
            assertFalse("resumeItemsRevision" in wireJson.encodeToString(resumed))
            for ((code, message) in listOf(-32601 to readiness, -32601 to "$readiness!",
                -32600 to readiness, -32600 to "thread t already has an active writer")) {
                val start = transport.sent.size
                val refused = async { runCatching { api.resumeOrReadEmpty("t") } }
                testScheduler.runCurrent()
                transport.fail(code, message)
                val retry = code == -32601 && message == readiness
                if (retry) {
                    testScheduler.advanceTimeBy(301)
                    transport.fail(code, message)
                }
                assertIs<RpcException>(refused.await().exceptionOrNull())
                assertEquals(if (retry) 2 else 1, transport.sent.size - start)
            }
            assertTrue(transport.sent.drop(2).all { it.string("method") == "thread/resume" })
            val send = async { runCatching { api.send("t", "test", emptyList(), null, "message") } }
            testScheduler.runCurrent()
            transport.fail(-32601, readiness)
            assertIs<RpcException>(send.await().exceptionOrNull())
            assertEquals(1, transport.sent.count { it.string("method") == "turn/start" })
        }
    }

    @Test fun latestHeaderDistinguishesAnExhaustedWindowFromMalformedData() = runTest {
        val transport = FixtureTransport()
        RpcClient(transport).use { rpc ->
            rpc.connect()
            val api = CodexApi(rpc)
            suspend fun latest(response: JsonObject): Result<JsonObject?> {
                val read = async { runCatching { api.latestTurnStatus("t") } }
                testScheduler.runCurrent()
                val request = transport.sent.last()
                assertEquals("thread/turns/list", request.string("method"))
                assertEquals("notLoaded", request.obj("params").string("itemsView"))
                assertEquals("1", request.obj("params").string("limit"))
                transport.respond(request, response)
                return read.await()
            }
            val row = jsonObject("id" to str("one"), "status" to str("completed"))
            val empty = JsonArray(emptyList())
            for (bad in listOf(jsonObject(), jsonObject("data" to JsonNull),
                jsonObject("data" to JsonArray(listOf(JsonNull))),
                jsonObject("data" to JsonArray(listOf(row, row))),
                jsonObject("data" to empty, "nextCursor" to str("more")))) {
                assertIs<IllegalStateException>(latest(bad).exceptionOrNull())
            }
            assertNull(latest(jsonObject("data" to empty, "nextCursor" to JsonNull)).getOrThrow())
            assertEquals(row, latest(jsonObject("data" to JsonArray(listOf(row)))).getOrThrow())
        }
    }

    @Test fun observerOnlyDropsTheLastBodyWhenAnIndependentHeaderReadConfirmsZeroTurns() = runTest {
        val transport = FixtureTransport()
        RpcClient(transport).use { rpc ->
            rpc.connect()
            val api = CodexApi(rpc)
            val old = Conversation("t", listOf(TimelineItem("i", "a", "agentMessage", "known")),
                activeTurn = "a", nextCursor = "old", historyTurns = listOf(HistoryTurn("a", "inProgress", true)))
            val empty = jsonObject("data" to JsonArray(emptyList()), "nextCursor" to JsonNull)
            val conflicting = buildJsonObject {
                putJsonArray("data") { addJsonObject { put("id", "a"); putJsonArray("items") {} } }
            }
            fun respond(view: String, result: JsonObject) {
                testScheduler.runCurrent()
                val request = transport.sent.last()
                assertEquals("thread/turns/list", request.string("method"))
                assertEquals(view, request.obj("params").string("itemsView"))
                assertEquals(if (view == "summary") "4" else "1", request.obj("params").string("limit"))
                transport.respond(request, result)
            }
            fun refresh() = async { runCatching {
                val page = api.savedHistory("t", old, append = false, polling = false, summary = true)
                Timeline.refresh(old, old, Timeline.history("t", page, summary = true))
            } }
            val retry = refresh()
            respond("summary", empty)
            respond("notLoaded", conflicting)
            assertIs<IllegalStateException>(retry.await().exceptionOrNull())
            val rolledBack = refresh()
            respond("summary", empty)
            respond("notLoaded", empty)
            assertEquals(Conversation("t"), rolledBack.await().getOrThrow())
        }
    }

    @Test fun observerValidatesEmptyProjectedTurnsIndependentlyOfNeighboringMessages() = runTest {
        val transport = FixtureTransport()
        RpcClient(transport).use { rpc ->
            rpc.connect()
            val api = CodexApi(rpc)
            fun page(olderReply: Boolean = false, latestView: String = "summary") = buildJsonObject {
                putJsonArray("data") {
                    for (id in listOf("b", "a")) addJsonObject {
                        put("id", id); put("status", "completed")
                        put("itemsView", if (id == "b") latestView else "summary")
                        putJsonArray("items") {
                            if (id == "a" && olderReply) addJsonObject {
                                put("id", "reply"); put("type", "agentMessage"); put("text", "older")
                            }
                        }
                    }
                }
            }
            suspend fun refresh(current: Conversation, response: JsonObject): Result<Conversation> {
                val read = async { runCatching {
                    val raw = api.savedHistory("t", current, append = false, polling = false, summary = true)
                    Timeline.refresh(current, current, Timeline.history("t", raw, summary = true))
                } }
                testScheduler.runCurrent()
                transport.respond(transport.sent.last(), response)
                return read.await()
            }
            val tools = Conversation("t",
                items = listOf("a", "b").map { TimelineItem("cmd", it, "commandExecution", "done", true) },
                historyTurns = listOf("a", "b").map { HistoryTurn(it, "completed", summary = false) })
            assertEquals(tools, refresh(tools, page()).getOrThrow())
            val replies = tools.copy(items = tools.items.map { it.copy(kind = "agentMessage") })
            assertIs<IllegalStateException>(refresh(replies, page(olderReply = true)).exceptionOrNull())
            assertIs<IllegalStateException>(refresh(tools, page(true, "full")).exceptionOrNull())
            assertEquals(List(3) { "thread/turns/list" }, transport.sent.drop(2).map { it.string("method") })
        }
    }

    @Test fun savedSummariesPollEmptyTurnByIdAndRetainKnownBodyWhenRolloutIsMissing() = runTest {
        val transport = FixtureTransport()
        RpcClient(transport).use { rpc ->
            rpc.connect()
            val api = CodexApi(rpc)
            fun page(id: String, text: String? = null, status: String = "inProgress") = buildJsonObject {
                put("nextCursor", "earlier")
                putJsonArray("data") {
                    addJsonObject {
                        put("id", id); put("status", status)
                        putJsonArray("items") {
                            if (text != null) addJsonObject {
                                put("id", "item"); put("type", "agentMessage"); put("text", text)
                            }
                        }
                    }
                }
            }
            fun respond(size: Int, result: JsonObject, cursor: String? = null) {
                testScheduler.runCurrent()
                val request = transport.sent.last()
                assertEquals("thread/turns/list", request.string("method"))
                val params = request.obj("params")
                assertEquals("summary", params.string("itemsView"))
                assertEquals(size.toString(), params.string("limit"))
                assertEquals(cursor, params.string("cursor"))
                transport.respond(request, result)
            }
            var current = Conversation("t")
            fun load(polling: Boolean = true, append: Boolean = false) = async {
                runCatching { Timeline.history("t", api.savedHistory("t", current, append, polling, summary = true), true) }
            }
            val initial = load(polling = false)
            respond(4, page("a"))
            current = initial.await().getOrThrow()
            assertEquals("a", current.activeTurn)
            assertTrue(current.items.isEmpty())
            val empty = load()
            respond(1, page("a"))
            assertEquals(current, empty.await().getOrThrow())
            val written = load()
            respond(1, page("a", "saved"))
            current = written.await().getOrThrow()
            assertEquals("saved", current.items.single().text)
            val missing = load()
            respond(1, page("a"))
            respond(4, page("a"))
            assertIs<IllegalStateException>(missing.await().exceptionOrNull())
            val changed = load()
            respond(1, page("b"))
            respond(4, page("b", "new", status = "completed"))
            current = changed.await().getOrThrow()
            assertNull(current.activeTurn)
            val earlier = load(append = true)
            respond(8, page("a", "saved", status = "completed"), "earlier")
            assertEquals("a", earlier.await().getOrThrow().items.single().turnId)
            assertEquals(List(8) { "thread/turns/list" }, transport.sent.drop(2).map { it.string("method") })
        }
    }
}
