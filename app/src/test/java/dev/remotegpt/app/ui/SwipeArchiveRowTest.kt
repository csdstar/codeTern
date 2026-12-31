package dev.remotegpt.app.ui

import dev.remotegpt.app.*
import dev.remotegpt.client.Conversation
import dev.remotegpt.client.ServerRequest
import dev.remotegpt.client.ThreadSummary
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class SwipeArchiveRowTest {
    private val thread = ThreadSummary("a", "A", "/project")
    private val online = HostWorkspace(connection = ConnectionStatus.ONLINE, threads = listOf(thread))

    @Test fun partialAndReverseDragsCannotRevealOrCommitAnArchive() {
        val state = ArchiveRevealState()
        state.settle("a", -1f)
        assertNull(state.openId)
        state.settle("a", .4f)
        assertNull(state.openId)
        state.settle("a", 1f)
        assertEquals("a", state.openId)
        state.settle("a", .2f)
        assertNull(state.openId)
    }

    @Test fun aStaleButtonCannotCommitOrCloseAnotherRowsAction() {
        val state = ArchiveRevealState()
        state.settle("a", 1f)
        state.settle("b", 1f)
        assertFalse(state.dismiss("a"))
        assertEquals("b", state.openId)
        assertTrue(state.dismiss("b"))
        assertFalse(state.dismiss("b"))
        assertNull(state.openId)
    }

    @Test fun onlineReadOnlyUnavailableAndOtherThreadProblemsBlockArchiveOnlyForThatSession() {
        assertTrue(online.canSwipeArchive(thread))
        for (problem in listOf(ThreadProblem("occupied", readOnly = true),
            ThreadProblem("gone", unavailable = true), ThreadProblem("sync", syncFailed = true), ThreadProblem("other"))) {
            assertFalse(online.copy(threadProblems = mapOf("a" to problem)).canSwipeArchive(thread))
            assertTrue(online.copy(threadProblems = mapOf("other" to problem)).canSwipeArchive(thread))
        }
    }

    @Test fun busyArchivedAndOfflineSessionsKeepTheirExistingRestrictions() {
        val request = ServerRequest("connection", JsonPrimitive(1), "request", buildJsonObject { put("threadId", "a") })
        for (workspace in listOf(
            online.copy(connection = ConnectionStatus.OFFLINE),
            online.copy(archived = true),
            online.copy(archivingThreads = setOf("a")),
            online.copy(results = mapOf("a" to ResultReceipt(status = "inProgress"))),
            online.copy(conversations = mapOf("a" to Conversation("a", activeTurn = "turn"))),
            online.copy(approvals = listOf(PendingApproval(request))),
            online.copy(pendingQuestions = listOf(PendingQuestions(request))),
        )) assertFalse(workspace.canSwipeArchive(thread))
        assertFalse(online.canSwipeArchive(thread.copy(status = "active")))
        assertFalse(online.canSwipeArchive(thread.copy(archived = true)))
    }
}
