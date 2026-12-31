package dev.remotegpt.app

import dev.remotegpt.client.Conversation
import dev.remotegpt.client.ServerRequest
import dev.remotegpt.client.SessionSync
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.*
import org.junit.Test

class LocalQueueTest {
    private val first = QueuedInput("first", MessageInput("from A"))
    private val second = QueuedInput("second", MessageInput("then A"))
    private val draft = Draft(queued = listOf(first, second))
    private val state = HostWorkspace(connection = ConnectionStatus.ONLINE, selectedThread = "a",
        results = mapOf("a" to ResultReceipt("one", "completed")),
        drafts = mapOf("a" to draft, "b" to Draft("unrelated draft")))
    private val sync = SessionSync().apply { created("a") }
    private val queue = LocalQueue(sync).apply {
        for (item in draft.queued) add(item.id, trigger("a", "one"))
    }

    @Test fun pendingAndUncertainPolicyNeverAdvanceTheLocalQueue() {
        val pending = state.copy(updatingPermissions = setOf("a"))
        assertFalse(pending.canEditSession("a", false))
        assertNull(queue.claim(pending, "a", "one"))
        assertNull(queue.claim(pending.copy(selectedThread = "b"), "a", "one"))
        val failure = pending.pendingPolicyUnknown("a", "check permissions")
        assertTrue(failure.updatingPermissions.isEmpty())
        assertTrue("a" in failure.staleHistory)
        assertTrue(failure.threadProblems.getValue("a").syncFailed)
        assertNull(queue.claim(failure, "a", "one"))
        assertEquals(state.drafts, failure.drafts)
        assertNotNull(queue.claim(state.copy(updatingPermissions = setOf("b")), "a", "one"))
    }

    @Test fun changingAccountWhilePersistingADraftRevokesAllLocalDispatchAuthority() {
        val waiting = requireNotNull(queue.waitingAfter(state, "a"))
        sync.verifiedEmpty("empty", sync.subscriptionVersion("empty"))
        assertTrue(sync.canSend("empty", 0, firstMessage = true))
        sync.revokeAccess()
        queue.revokeAccess()
        assertFalse(sync.canSend("empty", 0, firstMessage = true))
        assertFalse(sync.canSend("a", waiting.subscription))
        sync.created("a")
        assertFalse(queue.ready(state, waiting))
        assertNull(queue.claim(state.copy(selectedThread = "b"), "a", "one"))
        assertEquals(listOf(first, second), state.drafts.getValue("a").queued)
    }

    @Test fun selectedCompletionWaitsForHistoryAndAdvancesOnlyOncePerAcceptedTurn() = runTest {
        sync.dirty("a")
        val reading = state.copy(historySyncingThreads = setOf("a"))
        sync.history("a") {
            assertNull(queue.claim(reading, "a", "one"))
            true
        }
        val after = requireNotNull(queue.claim(state, "a", "one"))
        assertNull(queue.claim(state, "a", "one"))
        queue.accepted(after, "two")
        val next = state.copy(drafts = mapOf("a" to Draft(queued = listOf(second))))
        assertNull(queue.claim(next, "a", "one"))
        val done = next.copy(results = mapOf("a" to ResultReceipt("two", "completed")))
        assertNotNull(queue.claim(done, "a", "two"))
    }

    @Test fun loadingAnotherConversationNeverTargetsItsDraft() {
        val other = state.copy(selectedThread = "b", loadingHistory = true)
        assertNull(queue.claim(other, "b", "one"))
        assertEquals("a", queue.claim(other, "a", "one")?.thread)
        assertEquals("unrelated draft", other.drafts.getValue("b").text)
    }

    @Test fun sendFirstRebindsOnlyTheLiveFifoAndNeverTheSavedOne() {
        val typed = state.copy(drafts = mapOf("a" to draft.copy(text = "send me first")))
        assertNull(queue.claim(typed, "a", "one"))
        val waiting = requireNotNull(queue.waitingAfter(typed, "a"))
        assertNull(LocalQueue(sync).waitingAfter(typed, "a"))
        queue.accepted(waiting, "two")
        assertNull(queue.claim(state, "a", "one"))
        val completed = state.copy(results = mapOf("a" to ResultReceipt("two", "completed")))
        assertNotNull(queue.claim(completed, "a", "two"))
        assertNull(queue.claim(completed, "a", "two"))
        sync.closed("a")
        sync.created("a")
        assertNull(queue.waitingAfter(typed, "a"))
    }

    @Test fun completionBeforeAcknowledgementCanAdvanceExactlyOnceAfterPersistence() {
        val owner = ThreadQueue("a")
        val claimed = requireNotNull(owner.claim(state, "one", queue))
        val pending = draft.beginQueuedSend(first)
        val early = state.copy(results = mapOf("a" to ResultReceipt("two", "completed")),
            drafts = mapOf("a" to pending))
        assertNull(owner.claim(early, "two", queue))
        queue.accepted(claimed.after, "two")
        val accepted = pending.acceptQueuedSend(first, draft, first.input, "two")
        val ready = early.copy(drafts = mapOf("a" to accepted))
        queue.pause("a", "one") // A delayed failure must not cancel the new predecessor.
        assertEquals(second, owner.claim(ready, "two", queue)?.item)
        assertNull(owner.claim(ready, "two", queue))
    }

    @Test fun explicitInsertDuringReconnectCannotArmOldMessages() {
        val waiting = requireNotNull(queue.waitingAfter(state, "a"))
        sync.closed("a")
        sync.created("a")
        queue.accepted(waiting, "two")
        val completed = state.copy(results = mapOf("a" to ResultReceipt("two", "completed")))
        assertNull(queue.claim(completed, "a", "two"))
        assertNull(queue.waitingAfter(completed, "a"))
    }

    @Test fun readOnlyRetryAndConnectionReplacementNeverReplaySavedQueue() {
        val conflict = state.copy(threadProblems = mapOf("a" to ThreadProblem("locked", writerConflict = true)))
        assertNull(queue.claim(conflict, "a", "one"))
        sync.closed("a")
        sync.created("a")
        assertNull(queue.claim(state, "a", "one"))
        val reconnect = LocalQueue(SessionSync().apply { created("a") })
        assertNull(reconnect.claim(state, "a", "one"))
    }

    @Test fun accessAndAttentionAreRecheckedAfterDraftPersistence() {
        val after = requireNotNull(queue.claim(state, "a", "one"))
        val params = buildJsonObject { put("threadId", JsonPrimitive("a")) }
        val request = ServerRequest("epoch", JsonPrimitive(1), "item/commandExecution/requestApproval", params)
        for (blocked in listOf(
            state.copy(connection = ConnectionStatus.RECONNECTING),
            state.copy(threadProblems = mapOf("a" to ThreadProblem("locked", writerConflict = true))),
            state.copy(approvals = listOf(PendingApproval(request))),
            state.copy(pendingQuestions = listOf(PendingQuestions(request))),
            state.copy(attentionSyncingThreads = setOf("a")),
            state.copy(stoppingTurns = mapOf("a" to "one")),
            state.copy(conversations = mapOf("a" to Conversation("a", activeTurn = "new"))),
            state.copy(results = mapOf("a" to ResultReceipt("new", "completed"))),
        )) assertFalse(queue.ready(blocked, after))
        sync.closed("a")
        sync.created("a")
        assertFalse(queue.ready(state, after))
    }

    @Test fun failedOrStoppedTurnsAndUncertainOrServerOwnedDraftsNeverAdvance() {
        for (status in listOf("failed", "interrupted", "inProgress", "unknown")) {
            assertNull(queue.claim(state.copy(results = mapOf("a" to ResultReceipt("one", status))), "a", "one"))
        }
        for (blocked in listOf(draft.copy(delivery = "uncertain", pendingId = "pending"),
            draft.copy(queued = listOf(first.copy(remoteId = "remote"))),
            draft.copy(queued = listOf(first.copy(error = "rejected"))),
            draft.copy(text = "user edit"))) {
            assertNull(queue.claim(state.copy(drafts = mapOf("a" to blocked)), "a", "one"))
        }
        queue.pause("a")
        assertNull(queue.claim(state, "a", "one"))
    }
}
