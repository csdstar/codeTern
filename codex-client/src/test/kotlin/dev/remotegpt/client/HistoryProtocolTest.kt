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
