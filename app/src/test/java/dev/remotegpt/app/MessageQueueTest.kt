package dev.remotegpt.app

import dev.remotegpt.client.Conversation
import dev.remotegpt.client.SessionSync
import dev.remotegpt.client.ThreadSummary
import dev.remotegpt.client.UncertainDelivery
import dev.remotegpt.client.wireJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class MessageQueueTest {
    private val first = QueuedInput("first", MessageInput("A: queued", model = "chosen", mode = "plan"))
    private val next = QueuedInput("next", MessageInput("A: second"))
    private val privateDraft = Draft("B: unfinished", attachments = listOf(Attachment("image", "pending", state = "ready")))
    private val initial = HostWorkspace(
        selectedThread = "B", loadingHistory = true, connection = ConnectionStatus.ONLINE,
        drafts = mapOf("A" to Draft(queued = listOf(first, next)), "B" to privateDraft),
        results = mapOf("A" to ResultReceipt("t1", "completed")),
        conversations = mapOf("A" to Conversation("A"), "B" to Conversation("B")),
    )
    private val local = LocalQueue(SessionSync().apply { created("A") }).apply {
        for (item in listOf(first, next)) add(item.id, trigger("A", "t1"))
    }

    @Test fun routePreservesCustomSettingsAndPreventsReorderingAcrossTwoQueues() {
        val plain = Draft("plain")
        val remote = next.copy(remoteId = "server")
        assertEquals(QueueRoute.REMOTE, plain.queueRoute(null))
        assertEquals(QueueRoute.REMOTE, plain.copy(queued = listOf(remote)).queueRoute(true))
        assertEquals(QueueRoute.LOCAL, plain.queueRoute(false))
        for (draft in listOf(plain.copy(model = "custom"), plain.copy(effort = "max"),
            plain.copy(mode = "plan"), plain.copy(queued = listOf(next)))) {
            assertEquals(QueueRoute.LOCAL, draft.queueRoute(true))
            assertEquals(QueueRoute.WAIT_FOR_REMOTE, draft.copy(queued = draft.queued + remote).queueRoute(true))
        }
    }

    @Test fun explicitAppendAfterACompletedTurnKeepsTheHeadAndClearsOnlyTheOriginalComposer() {
        val draft = Draft(text = "latest", effort = "max", queued = listOf(first, next))
        val settings = ModelSettings(null, "visible-model", "max", "max")
        val after = requireNotNull(draft.appendToLocalQueue("last", settings))
        assertEquals(listOf("first", "next", "last"), after.queued.map { it.id })
        assertEquals(MessageInput("latest", model = "visible-model", effort = "max"), after.queued.last().input)
        assertEquals(MessageInput(effort = "max"), after.input())
        assertEquals(first, ThreadQueue("A").claim(initial.copy(drafts = mapOf("A" to after)), "t1", local)?.item)
        assertNull(draft.copy(queued = emptyList()).appendToLocalQueue("last", settings))
        assertNull(draft.copy(queued = listOf(first.copy(remoteId = "r"))).appendToLocalQueue("last", settings))
        assertNull(after.appendToLocalQueue("again", settings))
    }

    @Test fun successfulLocalDispatchPreservesNewComposerSettingsAndTheSentSnapshot() {
        val before = Draft(model = "other", effort = "xhigh", mode = "default", queued = listOf(first, next))
        val submitted = first.input.copy(effort = "persistent")
        val sending = before.beginQueuedSend(first)
        val after = sending.acceptQueuedSend(first, before, submitted, "t2")
        assertEquals(before.input(), after.input())
        assertEquals(submitted, after.lastSubmission?.input)
        assertEquals(listOf(next), after.queued)
        assertEquals("draft", after.delivery)
        assertNull(after.pendingId)
        assertSame(after, after.acceptQueuedSend(first, before, submitted, "t2"))
    }

    @Test fun unsupportedQueuedEffortStaysEditableAndDoesNotSkipToTheSecondMessage() {
        val before = initial.drafts.getValue("A")
        val blocked = before.blockQueuedSend(first, "unavailable")
        assertEquals("unavailable", blocked.queued.first().error)
        assertEquals(first.input, blocked.queued.first().input)
        assertEquals(next, blocked.queued.last())
        assertEquals(before.input(), blocked.input())
        assertSame(before, before.blockQueuedSend(next, "not head"))
        assertNull(ThreadQueue("A").claim(initial.copy(drafts = mapOf("A" to blocked)), "t1", local))
    }

    @Test fun backgroundDrainBelongsToTheCompletedThreadEvenWhileAnotherThreadLoads() {
        val queue = ThreadQueue("A")
        val target = requireNotNull(queue.claim(initial, "t1", local))
        assertEquals("A", target.thread)
        assertEquals(first, target.item)
        val staged = initial.drafts.getValue(target.thread).beginQueuedSend(target.item)
        assertEquals(first.input, staged.input())
        assertEquals("sending", staged.delivery)
        assertEquals(listOf(next), staged.queued)
        val accepted = staged.acceptedSubmission(first.input, "t2", first.id, edited = false)
        val after = initial.copy(drafts = initial.drafts + (target.thread to accepted))
        local.accepted(target.after, "t2")
        assertSame(privateDraft, after.drafts["B"])
        assertNull(queue.claim(after, "t1", local))
        assertEquals(next, queue.claim(after.copy(results = mapOf("A" to ResultReceipt("t2", "completed"))), "t2", local)?.item)
    }

    @Test fun storageDelayMustNotEnqueueIntoAnotherTurnOrInvalidateASeenReceipt() {
        val pending = privateDraft.beginQueueAdd(first.id)!!
        val sending = initial.copy(drafts = mapOf("A" to pending),
            conversations = mapOf("A" to Conversation("A", activeTurn = "t1")))
        assertTrue(sending.canEnqueue("A", "t1", first.id, localOnly = false))
        for (blocked in listOf(sending.copy(staleHistory = setOf("A")), sending.copy(updatingPermissions = setOf("A")))) {
            assertFalse(blocked.canEnqueue("A", "t1", first.id, localOnly = false))
            assertFalse(blocked.canEnqueue("A", "t1", first.id, localOnly = true))
        }
        assertFalse(sending.canEnqueue("A", "other", first.id, localOnly = true))
        assertFalse(sending.canEnqueue("A", "t1", "unrelated", localOnly = true))
        val done = sending.copy(conversations = emptyMap())
        assertFalse(done.canEnqueue("A", "t1", first.id, localOnly = false))
        assertTrue(done.canEnqueue("A", "t1", first.id, localOnly = true))
        assertTrue(done.results.getValue("A").copy(seenTurnId = "t1", updatedAt = 15).completed("t1"))
        assertFalse(done.results["A"].completed("t2"))
        assertFalse(done.results["missing"].completed(null))
    }

    @Test fun noImplicitSendsOnInterruptFailureSyncOrWhileComposing() {
        val before = initial.drafts.getValue("A")
        fun check(ws: HostWorkspace, turn: String = "t1") = assertNull(ThreadQueue("A").claim(ws, turn, local))
        check(initial, "old-turn")
        for (status in listOf("interrupted", "failed", "unknown", "inProgress", ""))
            check(initial.copy(results = mapOf("A" to ResultReceipt("t1", status))))
        check(initial.copy(historySyncingThreads = setOf("A")))
        check(initial.copy(archivingThreads = setOf("A")))
        check(initial.copy(selectedThread = "A"))
        check(initial.copy(threadProblems = mapOf("A" to ThreadProblem("occupied", writerConflict = true))))
        check(initial.copy(threads = listOf(ThreadSummary("A", "", "", archived = true))))
        check(initial.copy(stoppingTurns = mapOf("A" to "t1")))
        check(initial.copy(conversations = mapOf("A" to Conversation("A", activeTurn = "t2"))))
        for (draft in listOf(before.copy(text = "in progress"), before.copy(text = " "), before.copy(delivery = "uncertain"),
            before.copy(queued = listOf(first.copy(remoteId = "remote"))),
            before.copy(queued = listOf(first.copy(error = "rejected"), next))))
            check(initial.copy(drafts = mapOf("A" to draft)))
        // Failed checks must not consume the trigger. Only the later unblocked claim is valid.
        assertEquals(first, ThreadQueue("A").claim(initial, "t1", local)?.item)
    }

    @Test fun timeoutsAndLateStorageFailuresNeverReturnAnAcceptedItemToTheQueue() {
        val before = initial.drafts.getValue("A")
        val staged = before.beginQueuedSend(first)
        val timeout = staged.failQueuedSend(first, before, "timeout", uncertain = true)
        assertEquals("uncertain", timeout.delivery)
        assertEquals(first.input, timeout.input())
        assertEquals(first.id, timeout.pendingId)
        assertEquals(listOf(next), timeout.queued)
        val accepted = staged.acceptedSubmission(first.input, "t2", first.id, edited = false)
        assertSame(accepted, accepted.failQueuedSend(first, before, "disk", uncertain = false))
        val retry = staged.failQueuedSend(first, before, "declined", uncertain = false)
        assertEquals(listOf(first.copy(error = "declined"), next), retry.queued)
        assertEquals(before.input(), retry.input())
        assertNull(retry.pendingId)
    }

    @Test fun remoteEditIsBoundToTheOriginalQueueRowAndNeedsAConfirmedRemoval() {
        val remote = first.copy(remoteId = "q1")
        val before = Draft(queued = listOf(remote, next), model = "previous")
        val pending = before.beginQueuedEdit(remote)
        assertEquals(first.input, pending.input())
        assertNull(pending.beginQueueAdd("other"))
        val after = pending.finishQueuedEdit(remote, before, deleted = true)
        assertEquals("draft", after.delivery)
        assertEquals(first.input, after.input())
        assertEquals(listOf(next), after.queued)
        val alreadySent = pending.finishQueuedEdit(remote, before, deleted = false)
        assertEquals(before.copy(queued = listOf(next)), alreadySent)
        assertSame(privateDraft, privateDraft.finishQueuedEdit(remote, before, deleted = true))
        val echo = remote.copy(id = "q1", input = first.input.copy(mode = null))
        assertEquals(before, before.mergeRemoteQueue(listOf(echo, echo)))
        assertEquals(listOf(next), before.mergeRemoteQueue(emptyList()).queued)
    }

    @Test fun remoteQueueWaitsForAcceptanceAndBlocksDoubleTap() = runTest {
        val previous = privateDraft.copy(queued = listOf(next))
        var draft = previous
        val release = CompletableDeferred<Unit>()
        var calls = 0
        suspend fun tap(id: String) {
            val before = draft
            val pending = before.beginQueueAdd(id) ?: return
            draft = pending
            calls++
            release.await()
            draft = draft.acceptQueueAdd(QueuedInput(id, before.input(), remoteId = "server"))
        }
        val job = launch { tap("id") }
        testScheduler.runCurrent()
        assertEquals("sending", draft.delivery)
        assertEquals("uncertain", wireJson.decodeFromString<Draft>(wireJson.encodeToString(draft)).restored().delivery)
        tap("other")
        release.complete(Unit)
        job.join()
        assertEquals(1, calls)
        assertEquals("draft", draft.delivery)
        assertTrue(draft.text.isEmpty())
        assertEquals(listOf("id", "next"), draft.queued.map { it.id })
        assertEquals(previous.input(), draft.queued.first().input)
    }

    @Test fun remoteQueueDoesNotClearAReplacementInputOrDuplicateAnEcho() {
        val waiting = requireNotNull(privateDraft.beginQueueAdd("id"))
        val added = QueuedInput("id", privateDraft.input(), remoteId = "server")
        val changed = waiting.copy(text = "new", queued = listOf(added.copy(id = "server")))
        val accepted = changed.acceptQueueAdd(added)
        assertEquals("new", accepted.text)
        assertEquals(privateDraft.attachments, accepted.attachments)
        assertEquals(listOf(added), accepted.queued)
        assertSame(privateDraft, privateDraft.acceptQueueAdd(added))
        assertEquals("uncertain", waiting.rejectQueueAdd("id", UncertainDelivery("queue", Exception())).delivery)
        assertEquals(privateDraft, waiting.rejectQueueAdd("id", IllegalStateException()))
    }
}
