package dev.remotegpt.app

import android.os.Debug
import android.os.SystemClock.elapsedRealtimeNanos
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.remotegpt.app.ui.*
import dev.remotegpt.client.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** One synthetic history RPC after initialize. No SSH, daemon, disk, or account traffic.
 * Model only the requested tail of a long thread, never allocate the unseen prefix. */
@RunWith(AndroidJUnit4::class)
class HistoryWireDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val displayed = mutableStateOf<List<ConversationRow>>(emptyList())

    private class Link(val scope: CoroutineScope, val total: Int, val summary: Boolean) : MessageTransport {
        val view = if (summary) "summary" else "full"
        val limit = if (summary) 4 else 20
        val count = minOf(total, limit)
        val commands = if (total > 20 && !summary) 2 else 0
        val cursor = if (total > count) "older-${total - count}" else null
        private lateinit var receive: (String) -> Unit
        private lateinit var reply: String
        var tx = 0L
        var rx = 0L
        var delayMs = 0L
        var sentAt = 0L
        var arrivedAt = 0L

        override suspend fun connect(onMessage: (String) -> Unit, onClosed: (Throwable?) -> Unit) {
            receive = onMessage
        }

        private fun page(id: Long): String = buildJsonObject {
            put("id", id)
            putJsonObject("result") {
                cursor?.let { put("nextCursor", it) }
                putJsonArray("data") {
                    val output = if (commands > 0) "x".repeat(32 * 1024) else ""
                    for (n in total downTo (total - count + 1)) addJsonObject {
                        put("id", "t$n"); put("status", "completed"); put("itemsView", view)
                        putJsonArray("items") {
                            addJsonObject {
                                put("id", "q$n"); put("type", "userMessage")
                                putJsonArray("content") { addJsonObject { put("type", "text"); put("text", "问题 $n") } }
                            }
                            repeat(commands) { i ->
                                addJsonObject {
                                    put("id", "c$n-$i"); put("type", "commandExecution")
                                    put("command", "fixture"); put("status", "completed")
                                    put("exitCode", 0); put("aggregatedOutput", output)
                                }
                            }
                            addJsonObject {
                                put("id", "a$n"); put("type", "agentMessage"); put("text", "**Wire answer $n**")
                            }
                        }
                    }
                }
            }
        }.toString()

        override fun send(text: String) {
            val message = wireJson.parseToJsonElement(text).jsonObject
            when (val method = message.string("method")) {
                "initialize" -> {
                    val id = message.getValue("id").jsonPrimitive.long
                    // Encode the synthetic server reply before starting the client measurement.
                    reply = page(id + 1)
                    rx = reply.toByteArray().size.toLong()
                    receive("""{"id":$id,"result":{"userAgent":"fixture"}}""")
                }
                "initialized" -> Unit
                "thread/turns/list" -> {
                    check(tx == 0L)
                    val p = message.obj("params")
                    assertEquals("thread", p.string("threadId"))
                    assertEquals("desc", p.string("sortDirection"))
                    assertEquals(view, p.string("itemsView"))
                    assertEquals(limit, p.getValue("limit").jsonPrimitive.int)
                    assertNull(p.string("cursor"))
                    tx = text.toByteArray().size.toLong()
                    val rate = 256 * 1024L
                    delayMs = 150L + ((tx + rx) * 1000 + rate - 1) / rate
                    sentAt = elapsedRealtimeNanos()
                    scope.launch {
                        delay(delayMs)
                        arrivedAt = elapsedRealtimeNanos()
                        receive(reply)
                    }
                }
                else -> error("Unexpected RPC $method")
            }
        }

        override fun close() = Unit
    }

    private fun heap() = Runtime.getRuntime().run { totalMemory() - freeMemory() }
    private fun allocated() = Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull()

    private suspend fun measure(total: Int, summary: Boolean, warmup: Boolean = false): Long = coroutineScope {
        val link = Link(this, total, summary)
        val traffic = mutableMapOf<String, Long>()
        RpcClient(link, onTraffic = { direction, bytes -> traffic[direction] = traffic.getOrDefault(direction, 0L) + bytes })
            .use { rpc ->
                rpc.connect()
                traffic.clear()
                val api = CodexApi(rpc)
                val window = HistoryWindow(api)
                val empty = Conversation("thread")
                val heapBefore = heap()
                val allocatedBefore = allocated()
                val start = elapsedRealtimeNanos()
                val page = if (summary) window.read(empty, false, false, false, false).body else {
                    val raw = api.history("thread")
                    withContext(Dispatchers.Default) { Timeline.history("thread", raw) }
                }
                val body = withContext(Dispatchers.Default) { Timeline.refresh(empty, empty, page, reset = true) }
                val parsed = elapsedRealtimeNanos()
                val rows = withContext(Dispatchers.Default) {
                    val markdown = body.items.filter { it.kind == "agentMessage" }.associate { item ->
                        val result = ChatMarkdownParser().parse(item.text)
                        item.identityKey to (result.node as ChatMarkdownRoot).blocks.map {
                            PreparsedMarkdownBlock(it, result.referenceLinkHandler)
                        }
                    }
                    buildConversationRowsWithAst(body.items.groupBy { it.turnId }.entries.toList(), markdown,
                        null, body.historyTurns.last().id, "completed").withHistoryControls(body.historyTurns, null)
                }
                val prepared = elapsedRealtimeNanos()
                compose.runOnUiThread { displayed.value = rows }
                val answer = "Wire answer $total"
                compose.waitUntil(15_000) {
                    compose.onAllNodesWithText(answer, useUnmergedTree = true).fetchSemanticsNodes()
                        .any { it.boundsInRoot.height > 0 && it.boundsInRoot.width > 0 }
                }
                val visible = elapsedRealtimeNanos()
                val heapAfter = heap()
                val allocatedBytes = allocatedBefore?.let { allocated()?.minus(it) }
                compose.onNodeWithText(answer, useUnmergedTree = true).assertIsDisplayed()
                assertEquals(mapOf("tx" to link.tx, "rx" to link.rx), traffic)
                val range = (total - link.count + 1)..total
                assertEquals(range.map { "t$it" }, body.historyTurns.map { it.id })
                assertTrue(body.historyTurns.all { it.summary == summary && it.status == "completed" })
                assertEquals(link.cursor, body.nextCursor)
                assertEquals(range.flatMap { n ->
                    listOf("q$n") + List(link.commands) { "c$n-$it" } + "a$n"
                }, body.items.map { it.id })
                assertEquals(range.map { "**Wire answer $it**" }, body.items.filter { it.kind == "agentMessage" }.map { it.text })
                val outputBytes = link.count * link.commands * 32_768L
                assertEquals(outputBytes, body.items.filter { it.kind == "commandExecution" }.sumOf { it.text.length.toLong() })
                assertTrue(link.rx > outputBytes)
                if (!warmup) println("RESULT wire total=$total view=${link.view} turns=${link.count} items=${body.items.size} " +
                    "tx_bytes=${link.tx} rx_bytes=${link.rx} output_bytes=$outputBytes simulated_kib_s=256 rtt_ms=150 " +
                    "delay_ms=${link.delayMs} wait_ms=${(link.arrivedAt - link.sentAt) / 1e6} " +
                    "decode_merge_ms=${(parsed - link.arrivedAt) / 1e6} markdown_rows_ms=${(prepared - parsed) / 1e6} " +
                    "compose_ms=${(visible - prepared) / 1e6} visible_ms=${(visible - start) / 1e6} " +
                    "heap_before=$heapBefore heap_after=$heapAfter allocated_bytes=$allocatedBytes")
                compose.runOnIdle { displayed.value = emptyList() }
                compose.waitForIdle()
                link.rx + link.tx
            }
    }

    @Test fun compareFirstPageOnSimulatedMobileLink() = runBlocking {
        println("BENCHMARK wire max_heap_bytes=${Runtime.getRuntime().maxMemory()}")
        compose.setContent {
            WorkbenchTheme("dark") {
                val rows = displayed.value
                if (rows.isNotEmpty()) {
                    val state = rememberLazyListState(initialFirstVisibleItemIndex = rows.lastIndex)
                    val actions = HistoryActions(true, null) { _, _ -> error("Unexpected detail read") }
                    LazyColumn(Modifier.fillMaxSize(), state = state) {
                        items(rows, key = { it.key }, contentType = { it.contentType }) { row ->
                            ConversationRowContent(row, {}, "completed", false, true, emptyMap(), emptySet(), {}, null,
                                history = actions)
                        }
                    }
                }
            }
        }
        measure(1, summary = false, warmup = true)
        measure(1, summary = true, warmup = true)
        for (total in listOf(3, 1000)) {
            val full = measure(total, summary = false)
            val summary = measure(total, summary = true)
            if (total > 20) assertTrue(full - summary >= 20L * 2 * 32_768)
        }
    }
}
