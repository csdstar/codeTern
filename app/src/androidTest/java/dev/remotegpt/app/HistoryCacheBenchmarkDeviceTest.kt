package dev.remotegpt.app

import android.os.Debug
import android.os.Process
import android.os.SystemClock
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.remotegpt.app.data.*
import dev.remotegpt.client.*
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Synthetic, on-device cache probe. "reopen" closes Room and constructs a new store;
 * it does not purge the OS page cache or measure network/UI time. Allocation counters
 * and CPU are process-wide. Heap readings are samples, not a high-water mark.
 */
@RunWith(AndroidJUnit4::class)
class HistoryCacheBenchmarkDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val profile = HostProfile(id = "fixture")
    private val active = ConversationScope.forProfile(profile, "fixture")
    private val offline = ConversationScope.forProfile(profile, null)

    // Every complete turn contains exactly 1 MiB of printable ASCII message text.
    // A final streaming item makes the changed-payload size independent of history length.
    private fun corpus(mib: Int): Conversation {
        val turns = (1..mib).map { HistoryTurn("turn-$it", "completed", true) }
        val messages = turns.flatMap { turn ->
            val prompt = "Question " + turn.id
            listOf(TimelineItem("q", turn.id, "userMessage", prompt, true),
                TimelineItem("a", turn.id, "agentMessage", "x".repeat(1024 * 1024 - prompt.length), true))
        }
        return Conversation("thread", messages + TimelineItem("a", "live", "agentMessage", "start"),
            activeTurn = "live", historyTurns = turns + HistoryTurn("live", "inProgress", true))
    }

    private fun heap() = Runtime.getRuntime().run { totalMemory() - freeMemory() }
    private fun allocated() = Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull()

    private suspend fun <T> measure(
        mib: Int, stage: String, action: suspend () -> T, details: suspend (T) -> String,
    ): T {
        val initial = heap()
        val bytes = allocated()
        val cpu = Process.getElapsedCpuTime()
        val start = SystemClock.elapsedRealtimeNanos()
        val value = action()
        val us = (SystemClock.elapsedRealtimeNanos() - start) / 1000
        val cpuMs = Process.getElapsedCpuTime() - cpu
        val used = heap()
        val allocatedBytes = bytes?.let { before -> allocated()?.minus(before) }
        val result = details(value)
        println("RESULT cache input_mib=$mib stage=$stage elapsed_us=$us process_cpu_ms=$cpuMs " +
            "heap_before=$initial heap_after=$used allocated_bytes=$allocatedBytes $result")
        return value
    }

    @Test fun coldSaveReopenWarmHydrationAndStreamingCheckpoint() = runBlocking {
        println("BENCHMARK cache max_heap_bytes=${Runtime.getRuntime().maxMemory()}")
        for (mib in listOf(1, 10, 20)) exercise(mib)
    }

    private suspend fun exercise(mib: Int) {
        val name = "cache-probe-" + UUID.randomUUID() + ".db"
        val input = corpus(mib)
        val expected = compactConversation(input)
        val owner = checkNotNull(active.owner)
        fun open() = Room.databaseBuilder(context, AppDatabase::class.java, name).build()
        fun describe(c: Conversation) = "items=${c.items.size} turns=${c.historyTurns.size} truncated=${c.historyTruncated}"
        try {
            val first = open()
            try {
                val store = ConversationStore(first)
                store.activate(active)
                measure(mib, "save", { checkNotNull(store.save(active, "thread", null, input)) }) { patch ->
                    val bytes = checkNotNull(first.workbench().historyEntry(owner, "thread")).bytes
                    assertEquals(expected, patch.snapshot)
                    assertTrue(bytes in 1..HistoryLimits().maxEntryBytes)
                    describe(patch.snapshot) + " body_bytes=$bytes changed_items=${patch.changed.size}"
                }
            } finally { first.close() }

            val db = open()
            try {
                val store = ConversationStore(db)
                for (stage in listOf("reopen", "warm_read")) {
                    val saved = measure(mib, stage, { checkNotNull(store.load(offline, "thread")) }) {
                        assertEquals(expected, it.conversation)
                        describe(it.conversation)
                    }
                    if (stage != "warm_read") continue
                    val prior = saved.conversation
                    measure(mib, "unchanged", { checkNotNull(store.save(active, "thread", prior, input)) }) {
                        assertTrue(it.empty)
                        "changed_items=0 row_bytes=0"
                    }
                    val last = input.items.last().copy(text = "start" + "y".repeat(128))
                    val growing = input.copy(items = input.items.dropLast(1) + last)
                    measure(mib, "patch", { checkNotNull(store.save(active, "thread", prior, growing)) }) { patch ->
                        assertNull(patch.header)
                        assertEquals(setOf(last.identityKey), patch.changed.keys)
                        val row = db.workbench().itemStorageBytes(owner, "thread", listOf(cacheTag(last.identityKey)))
                        "changed_items=${patch.changed.size} row_bytes=$row"
                    }
                    assertEquals(compactConversation(growing), store.load(offline, "thread")?.conversation)
                }
            } finally { db.close() }
        } finally { context.deleteDatabase(name) }
    }
}
