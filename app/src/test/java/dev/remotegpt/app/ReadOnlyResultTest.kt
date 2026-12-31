package dev.remotegpt.app

import dev.remotegpt.client.Conversation
import dev.remotegpt.client.ThreadSummary
import org.junit.Assert.*
import org.junit.Test

class ReadOnlyResultTest {
    private val ws = HostWorkspace(selectedThread = "other",
        threadProblems = mapOf("observed" to ThreadProblem("occupied", readOnly = true)),
        results = mapOf("observed" to ResultReceipt("t2", "inProgress", completedTurnId = "t1", seenTurnId = "t1")))

    @Test fun offscreenWriterGetsStatusOnlyAndChangingSelectionInvalidatesPendingRead() {
        assertEquals(ResultRead.READ_ONLY_STATUS, ws.resultRead("observed", subscribed = false))
        assertEquals(ResultRead.NORMAL, ws.resultRead("other", subscribed = true))
        val selected = ws.copy(selectedThread = "observed")
        assertEquals(ResultRead.READ_ONLY_BODY, selected.resultRead("observed", false))
        assertEquals(ResultRead.DEFER, selected.copy(loadingHistory = true).resultRead("observed", false))
        assertEquals(ResultRead.DEFER, ws.copy(historySyncingThreads = setOf("observed")).resultRead("observed", false))
        assertEquals(ResultRead.DEFER, selected.resultRead("observed", subscribed = true))
        assertEquals(ResultRead.NORMAL, selected.copy(threadProblems = emptyMap()).resultRead("observed", true))
    }

    @Test fun aRememberedSelectionOnAnotherHostOrTabChecksOnlyStatus() {
        val selected = ws.copy(selectedThread = "observed")
        val app = WorkbenchState(activeHost = "host", workspaces = mapOf("host" to selected))
        fun scope(state: WorkbenchState, foreground: Boolean = true) =
            selected.resultRead("observed", subscribed = false, chatVisible = state.chatVisible("host", foreground))
        assertEquals(ResultRead.READ_ONLY_BODY, scope(app))
        assertEquals(ResultRead.READ_ONLY_STATUS, scope(app.copy(activeHost = "other")))
        assertEquals(ResultRead.READ_ONLY_STATUS, scope(app.copy(tab = WorkspaceTab.FILES)))
        assertEquals(ResultRead.READ_ONLY_STATUS, scope(app.copy(tab = WorkspaceTab.TERMINAL)))
        assertEquals(ResultRead.READ_ONLY_STATUS, scope(app, foreground = false))
    }

    @Test fun incompleteWriterSnapshotStaysScheduledUntilCompletionCreatesUnreadResult() {
        val base = ws.results.getValue("observed")
        val intermediate = observeResult(base, "t2", observedTurnStatus("interrupted", readOnly = true), 2)
        assertEquals("unknown", intermediate.status)
        assertFalse(intermediate.unread)
        val pending = ws.copy(results = mapOf("observed" to intermediate))
        assertEquals(listOf("observed"), pending.unresolvedReadOnlyThreads())
        val done = observeResult(intermediate, "t2", observedTurnStatus("completed", readOnly = true), 2)
        assertTrue(done.unread)
        assertEquals("t1", done.seenTurnId)
        assertTrue(ws.copy(results = mapOf("observed" to done)).unresolvedReadOnlyThreads().isEmpty())
        assertEquals("interrupted", observedTurnStatus("interrupted", readOnly = false))
    }

    @Test fun lateCompletionDoesNotMarkNewerTurnIdleOrDrainItsQueue() {
        val current = ws.copy(conversations = mapOf("observed" to Conversation("observed", activeTurn = "t2")),
            threads = listOf(ThreadSummary("observed", "", "", status = "active")))
        assertSame(current, current.recordTurnEvent("observed", "t1", "completed"))
        assertSame(current, current.recordTurnEvent("observed", "", "completed"))
        val completed = current.recordTurnEvent("observed", "t2", "completed")
        assertEquals("idle", completed.threads.single().status)
        assertTrue(completed.results.getValue("observed").unread)
    }
}
