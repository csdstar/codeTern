package dev.remotegpt.app.ui

import dev.remotegpt.app.ConnectionStatus
import dev.remotegpt.app.HostWorkspace
import dev.remotegpt.app.R
import dev.remotegpt.app.ResultReceipt
import dev.remotegpt.app.ThreadProblem
import dev.remotegpt.client.*
import org.junit.Assert.*
import org.junit.Test

class CodexStatusPresentationTest {
    private val usage = CodexContextUsage("turn", usedTokens = 44_000L, windowTokens = 112_000L)
    private val online = HostWorkspace(connection = ConnectionStatus.ONLINE, selectedThread = "a",
        contextUsage = mapOf("a" to usage))
    private val observer = online.copy(threadProblems = mapOf("a" to ThreadProblem("busy", writerConflict = true)))
    private val thread = ThreadSummary("a", "Example", "", status = "active")

    @Test fun interruptedObserverSnapshotOnlyMasksTheLatestMatchingHeader() {
        val headers = listOf(
            HistoryTurn("older", "interrupted", summary = false),
            HistoryTurn("failed", "failed", summary = true, error = "sample failure"),
            HistoryTurn("turn", "interrupted", summary = true, nextCursor = "cursor", detailCount = 1),
        )
        val item = TimelineItem("call", "turn", "dynamicToolCall", "", true, executionStatus = "completed")
        val ws = observer.copy(conversations = mapOf("a" to Conversation("a", listOf(item), historyTurns = headers)),
            results = mapOf("a" to ResultReceipt("turn", "unknown")))
        val rows = buildConversationRows(listOf(item).groupBy { it.turnId }.entries.toList(), emptyMap(), null,
            null, ws.displayTurnStatus("a")).withHistoryControls(headers, null, ws.unconfirmedHistoryTurn("a"))
            .filterIsInstance<ConversationRow.Execution>()
        assertEquals(headers.take(2), rows.take(2).map { it.header })
        assertEquals(headers.last().copy(status = "unknown"), rows.last().header)
        assertSame(item, rows.last().items.single())
        assertEquals("interrupted", ws.conversations.getValue("a").historyTurns.last().status)
        assertEquals("unknown", ws.copy(results = emptyMap()).displayTurnStatus("a"))
        assertNull(ws.copy(results = mapOf("a" to ResultReceipt("newer", "unknown"))).unconfirmedHistoryTurn("a"))
        val resumed = ws.copy(threadProblems = emptyMap(), results = mapOf("a" to ResultReceipt("turn", "interrupted")))
        assertNull(resumed.unconfirmedHistoryTurn("a"))
        assertEquals("interrupted", resumed.displayTurnStatus("a"))
    }

    @Test fun oldThreadListActivityCannotReviveAnUnconfirmedOrDisconnectedTask() {
        assertEquals(TaskStatus.RUNNING, online.projectTask(thread))
        val pending = observer.copy(results = mapOf("a" to ResultReceipt("turn", "unknown")))
        assertEquals(TaskStatus.UNKNOWN, pending.projectTask(thread))
        assertEquals(TaskStatus.APPROVAL, pending.projectTask(thread, approval = true))
        assertEquals(TaskStatus.QUESTION, pending.projectTask(thread, question = true))
        val running = observer.copy(results = mapOf("a" to ResultReceipt("turn", "inProgress")))
        assertEquals(TaskStatus.RUNNING, running.projectTask(thread))
        val failed = running.copy(threadProblems = mapOf("a" to ThreadProblem("busy", writerConflict = true, syncFailed = true)))
        assertEquals(R.string.observer_sync_failed, failed.observerStatusNote("a"))
        for (ws in listOf(running.copy(connection = ConnectionStatus.OFFLINE),
            running.copy(connection = ConnectionStatus.RECONNECTING), running.copy(staleHistory = setOf("a")), failed)) {
            assertEquals(TaskStatus.UNKNOWN, ws.projectTask(thread))
            assertEquals(TaskStatus.UNKNOWN, ws.statusPanelTask("a", ws.displayTurnStatus("a")))
        }
    }

    @Test fun expandedSnapshotHidesStaleCommandSpinnersButKeepsIndependentToolResults() {
        val command = TimelineItem("cmd", "turn", "commandExecution", "", executionStatus = "inProgress")
        assertEquals(TaskStatus.UNKNOWN, itemTaskStatus(command.displayStep("unknown")))
        assertTrue(command.displayStep("inProgress").isRunningCommand())
        assertEquals("inProgress", command.executionStatus)
        for (terminal in listOf(command.copy(failed = true), command.copy(executionStatus = "completed"),
            command.copy(executionStatus = "interrupted"))) {
            assertSame(terminal, terminal.displayStep("unknown"))
        }
    }

    @Test fun readonlyPanelKeepsConfirmedOutcomesAndSeparatelyMarksSnapshotsStale() {
        for ((status, expected) in listOf("completed" to TaskStatus.COMPLETED, "failed" to TaskStatus.FAILED)) {
            val saved = observer.copy(results = mapOf("a" to ResultReceipt("turn", status)))
            val offline = saved.copy(connection = ConnectionStatus.OFFLINE)
            assertEquals(R.string.observer_detail, saved.observerStatusNote("a"))
            assertEquals(R.string.observer_offline, offline.observerStatusNote("a"))
            for (ws in listOf(saved, offline)) {
                assertTrue(ws.staleSessionStatus("a"))
                assertTrue(requireNotNull(ws.statusContext()).stale)
                assertEquals(expected, ws.statusPanelTask("a", ws.displayTurnStatus("a")))
                assertEquals(expected, ws.projectTask(thread))
            }
        }
    }

    @Test fun providerRefusalKeepsSavedDataStaleWithItsOwnRecoveryAdvice() {
        val problem = ThreadProblem("missing", providerConflict = true)
        val saved = online.copy(threadProblems = mapOf("a" to problem))
        assertTrue(saved.staleSessionStatus("a"))
        assertEquals(R.string.session_provider_missing, saved.observerStatusNote("a"))
        assertEquals(R.string.observer_offline, saved.copy(connection = ConnectionStatus.OFFLINE).observerStatusNote("a"))
        val failed = saved.copy(threadProblems = mapOf("a" to problem.copy(syncFailed = true)))
        assertEquals(R.string.observer_sync_failed, failed.observerStatusNote("a"))
    }

    @Test fun onlyCurrentAndSubscribedSamplesAppearAsLive() {
        assertSame(usage, online.statusContext())
        assertNull(online.copy(selectedThread = "b").statusContext())
        for (ws in listOf(
            online.copy(connection = ConnectionStatus.RECONNECTING),
            online.copy(loadingHistory = true),
            online.copy(staleHistory = setOf("a")),
            online.copy(threadProblems = mapOf("a" to ThreadProblem("busy", writerConflict = true))),
            online.copy(conversations = mapOf("a" to Conversation("a", activeTurn = "different"))),
        )) {
            val sample = requireNotNull(ws.statusContext())
            assertTrue(sample.stale)
            assertNull(sample.remainingPercent)
            assertEquals(usage.usedTokens, sample.usedTokens)
        }
        assertFalse(usage.stale)
        assertTrue(online.copy(loadingHistory = true).staleSessionStatus("a"))
        assertFalse(online.staleSessionStatus("a"))
    }

    @Test fun resetBoundariesAndRefreshFailureAreNeverInferredAsFullQuota() {
        val window = RateLimitWindow(80, 300, 20)
        val limits = AccountRateLimits(window, RateLimitWindow(60, 10080, 50), additionalBuckets =
            listOf(AccountRateLimitBucket("model", null, null, RateLimitWindow(15, null, 30))))
        assertEquals(20L, limits.nextQuotaReset(19))
        assertFalse(window.expiredAt(19))
        assertTrue(window.expiredAt(20))
        assertEquals(30L, limits.nextQuotaReset(20))
        assertEquals(50L, limits.nextQuotaReset(30))
        assertNull(limits.nextQuotaReset(50))
        assertFalse(online.staleQuota())
        assertTrue(online.copy(accountRateLimitError = true).staleQuota())
        assertTrue(online.copy(rateLimitsStale = true).staleQuota())
        assertTrue(online.copy(connection = ConnectionStatus.OFFLINE).staleQuota())
    }

    @Test fun opaqueMetadataDoesNotEchoCredentialsOrDirectionalText() {
        for (value in listOf("user@example.com", "sk-sample", "Bearer sample", "http://host", "a\u202eb", "api\nkey")) {
            assertNull(value.statusText())
        }
        assertEquals("example-model", "example-model".statusText())
        assertEquals("/tmp/test", "/tmp/test".statusText())
    }
}
