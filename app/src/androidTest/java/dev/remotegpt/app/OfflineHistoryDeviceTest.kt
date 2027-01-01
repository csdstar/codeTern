package dev.remotegpt.app

import android.os.SystemClock
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.remotegpt.app.data.*
import dev.remotegpt.app.ui.ChatScreen
import dev.remotegpt.app.ui.WorkbenchTheme
import dev.remotegpt.client.*
import java.util.UUID
import kotlin.math.abs
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real QA Room + Keystore, without starting MainActivity, foreground reconnect or an SSH fixture. */
@RunWith(AndroidJUnit4::class)
class OfflineHistoryDeviceTest {
    @get:Rule val compose = createComposeRule()

    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as RemoteApplication
    private val models = ViewModelStore()
    private val displayed = mutableStateOf<WorkbenchViewModel?>(null)
    private val profile = HostProfile(name = "Offline test", defaultCwd = "/fixture",
        endpoint = SshEndpoint("offline.invalid", username = "fixture", auth = AuthKind.INTERACTIVE))
    private val scope = ConversationScope.forProfile(profile, "fixture")

    private fun fixture(count: Int): Conversation {
        val turns = (1..count).map { HistoryTurn("turn-$it", "completed", summary = false) }
        val messages = turns.flatMapIndexed { index, turn ->
            listOf(TimelineItem("q", turn.id, "userMessage", "Offline prompt ${index + 1}", true),
                TimelineItem("a", turn.id, "agentMessage", "Offline answer ${index + 1}", true))
        }
        return Conversation(UUID.randomUUID().toString(), messages, historyTurns = turns)
    }

    private fun newOwner(): WorkbenchViewModel =
        ViewModelProvider(models, ViewModelProvider.AndroidViewModelFactory(app))[WorkbenchViewModel::class.java]
            .also { displayed.value = it }

    private data class Line(val text: String, val top: Float, val distanceFromCenter: Float)

    /** The list extends behind the dock. A node there is composed, but unreadable. */
    private fun visibleAnswers(banner: String): List<Line> {
        val bottom = compose.onAllNodesWithText(banner, useUnmergedTree = true)
            .fetchSemanticsNodes().firstOrNull()?.boundsInRoot?.top ?: return emptyList()
        return compose.onAllNodesWithText("Offline answer ", substring = true, useUnmergedTree = true)
            .fetchSemanticsNodes().mapNotNull { node ->
                // LazyColumn may still expose an unplaced row at (0, 0) in the
                // semantics tree. It is not a valid reading-position reference.
                if (generateSequence(node.layoutInfo) { it.parentInfo }.any { !it.isAttached || !it.isPlaced })
                    return@mapNotNull null
                val bounds = node.boundsInRoot
                if (bounds.isEmpty || bounds.top < 0 || bounds.bottom > bottom || bounds.height < node.size.height)
                    return@mapNotNull null
                val text = node.config[SemanticsProperties.Text].firstOrNull()?.text ?: return@mapNotNull null
                Line(text.trim(), bounds.top, abs(bounds.center.y - bottom / 2))
            }
    }

    private fun heap() = Runtime.getRuntime().run { totalMemory() - freeMemory() }

    /** Wall time to the first observable Compose semantics match. Recreating the owner exercises
     * disk hydration without resetting the process, the OS page cache or the Android test runner. */
    private fun measure(
        stage: String, expected: Conversation, line: String, open: () -> WorkbenchViewModel,
    ): WorkbenchViewModel {
        val banner = tr(if (expected.historyTruncated) R.string.history_truncated else R.string.history_local)
        val before = heap()
        val (start, vm) = compose.runOnIdle { SystemClock.elapsedRealtimeNanos() to open() }
        compose.waitUntil(30_000) {
            val workspace = vm.state.value.workspace
            workspace.selectedThread == expected.threadId && expected.threadId in workspace.staleHistory &&
                visibleAnswers(banner).any { it.text == line }
        }
        val elapsed = SystemClock.elapsedRealtimeNanos() - start
        val after = heap()
        compose.onNodeWithText(banner, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText(line, substring = true, useUnmergedTree = true).assertIsDisplayed()
        val state = vm.state.value
        assertEquals(profile.id, state.activeHost)
        assertEquals(ConnectionStatus.OFFLINE, state.workspace.connection)
        assertEquals(expected, state.conversation)
        assertNotNull(state.workspace.lastHistorySync[expected.threadId])
        val traffic = vm.syncTimings.total("rpc_tx_messages") + vm.syncTimings.total("rpc_rx_messages")
        assertEquals(0L, traffic)
        println("RESULT offline stage=$stage elapsed_ms=${elapsed / 1_000_000.0} heap_before=$before heap_after=$after " +
            "turns=${expected.historyTurns.size} items=${expected.items.size} truncated=${expected.historyTruncated} rpc_messages=$traffic")
        return vm
    }

    @Test fun encryptedHistoryIsReadableOfflineAndUserScrollSurvivesReentryAndOwnerRecreation() = runBlocking {
        check(app.packageName == "dev.codetern.qa")
        val dao = app.database.workbench()
        // Do not cause global eviction of other tests' data by adding two small synthetic entries.
        val limits = HistoryLimits(maxEntries = 126, maxBytes = 63L * 1024 * 1024)
        check(limits.evictions(dao.historyBudget(), System.currentTimeMillis() + 120_000).isEmpty())
        val previous = app.settings.activeHost.first()
        val disk = ConversationStore(app.database)
        val long = fixture(48)
        val short = fixture(3)
        val thread = long.threadId
        try {
            disk.activate(scope)
            val tail = checkNotNull(disk.save(scope, thread, null, long)).snapshot
            assertTrue(tail.historyTruncated)
            assertEquals(long.items.takeLast(64), tail.items)
            assertEquals(short, checkNotNull(disk.save(scope, short.threadId, null, short)).snapshot)
            dao.putThreads(listOf(long, short).map {
                val summary = ThreadSummary(it.threadId, "Offline test", profile.defaultCwd)
                ThreadRow(profile.id, it.threadId, wireJson.encodeToString(summary))
            })
            app.settings.location(profile.id, profile.defaultCwd, thread)
            app.settings.activeHost(profile.id)
            dao.putHost(HostRow(profile.id, wireJson.encodeToString(profile)))

            compose.setContent {
                WorkbenchTheme {
                    Box(Modifier.fillMaxSize()) {
                        displayed.value?.let { vm ->
                            key(vm) {
                                val state by vm.state.collectAsState()
                                if (state.activeHost == profile.id) key(state.workspace.selectedThread) {
                                    ChatScreen(state, vm, {}, {}, {})
                                }
                            }
                        }
                    }
                }
            }
            val vm = measure("initial", tail, long.items.last().text, ::newOwner)
            repeat(2) {
                compose.onNode(hasScrollToIndexAction()).performTouchInput {
                    swipe(Offset(center.x, center.y * .35f), Offset(center.x, center.y * 1.15f), durationMillis = 600L)
                }
                compose.waitForIdle()
            }
            compose.waitUntil(10_000) { vm.state.value.workspace.readingAnchors[thread] != null }
            val anchor = checkNotNull(vm.state.value.workspace.readingAnchors[thread])
            val banner = tr(R.string.history_truncated)
            val rows = visibleAnswers(banner)
            assertTrue(rows.isNotEmpty())
            // Semantics order need not match the visual order after recycling.
            val reference = rows.minBy { it.distanceFromCenter }
            assertNotEquals(long.items.last().text, reference.text)
            val position = ReadingPosition(anchor.itemKey, anchor.offset, anchor.turnId)
            withTimeout(15_000) {
                while (disk.load(scope, thread)?.position != position) delay(100)
            }
            val drift = 18f * app.resources.displayMetrics.density
            fun assertRestored(owner: WorkbenchViewModel) {
                compose.waitForIdle()
                val restored = checkNotNull(owner.state.value.workspace.readingAnchors[thread])
                assertEquals(anchor.itemKey, restored.itemKey)
                assertEquals(anchor.turnId, restored.turnId)
                val line = visibleAnswers(banner).single { it.text == reference.text }
                // Allow the 12 dp row gap when the anchor starts between two messages.
                assertTrue("Changed reading position", abs(reference.top - line.top) <= drift)
            }

            compose.runOnIdle { vm.backToThreads() }
            compose.waitUntil(10_000) { vm.state.value.workspace.selectedThread == null }
            withTimeout(10_000) { while (app.settings.lastThread(profile.id) != null) delay(30) }
            measure("reentry", tail, reference.text) { vm.openThread(thread); vm }
            assertRestored(vm)
            withTimeout(10_000) { while (app.settings.lastThread(profile.id) != thread) delay(30) }

            compose.runOnIdle { displayed.value = null }
            compose.runOnIdle { models.clear() }
            val reopened = measure("recreated", tail, reference.text, ::newOwner)
            assertRestored(reopened)
            measure("short", short, short.items.last().text) { reopened.openThread(short.threadId); reopened }
        } finally {
            withContext(Dispatchers.Main) { displayed.value = null; models.clear() }
            dao.deleteWorkspace(profile.id)
            app.settings.removeHost(profile.id)
            if (previous != null) app.settings.activeHost(previous)
        }
        Unit
    }
}
