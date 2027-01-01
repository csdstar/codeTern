package dev.remotegpt.app

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class AttachmentOwnershipTest {
    private val file = Attachment("file", "example.png", "content://test/image", image = true)
    private val draft = Draft("working", attachments = listOf(file))
    private val edit = InterruptedInputEdit("edit", "turn", "item", MessageInput("correction", listOf(file)))
    private val host = "server"
    private val thread = "thread"
    private val initial = HostWorkspace(connection = ConnectionStatus.ONLINE, notificationNonce = "first-login",
        selectedThread = thread, drafts = mapOf(thread to draft, "other" to draft))
    private fun state(ws: HostWorkspace = initial) = WorkbenchState(activeHost = host,
        workspaces = mapOf(host to ws, "another" to initial))
    private fun editing(id: String) = state(initial.copy(drafts = mapOf(thread to draft.copy(edit = edit.copy(id = id)))))

    @Test fun unlockConfirmationCannotCarryOverToADifferentLoginEditorOrPendingSend() {
        val pending = draft.copy(delivery = "uncertain", pendingId = "send-one")
        fun workspace(current: Draft) = initial.copy(drafts = mapOf(thread to current, "other" to current))
        val ws = workspace(pending)
        val request = requireNotNull(state(ws).pendingDraftUnlock())
        assertEquals("send-one", request.pendingId)
        assertNull(state(ws).composerTarget())
        assertNull(state().pendingDraftUnlock())
        assertNull(state(ws.copy(threadProblems = mapOf(thread to ThreadProblem("busy", writerConflict = true)))).pendingDraftUnlock())
        val revision = draft.copy(edit = edit.copy(delivery = "uncertain", pendingId = "send-one"))
        for (other in listOf(
            ws.copy(notificationNonce = "replacement"), ws.copy(selectedThread = "other"),
            workspace(pending.copy(pendingId = "send-two")), workspace(revision),
        )) assertNotEquals(request, requireNotNull(state(other).pendingDraftUnlock()))
        val edited = requireNotNull(state(workspace(revision)).pendingDraftUnlock())
        assertEquals(edit.id, edited.target.editId)
        assertEquals("send-one", edited.pendingId)
        // Legacy drafts can be uncertain without a stored request ID.
        assertNotNull(state(workspace(pending.copy(pendingId = null))).pendingDraftUnlock())
    }

    @Test fun pickerResultMustStillBelongToTheOriginalHostLoginThreadAndEditor() {
        val transfers = AttachmentTransfers()
        val starting = state()
        for (changed in listOf(
            starting.copy(activeHost = "another"),
            state(initial.copy(notificationNonce = "second-login")),
            state(initial.copy(selectedThread = "other")),
            state(initial.copy(drafts = emptyMap())),
            state(initial.copy(drafts = mapOf(thread to draft.copy(delivery = "sending")))),
            state(initial.copy(threadProblems = mapOf(thread to ThreadProblem("busy", writerConflict = true)))),
            editing("new"),
        )) {
            val ticket = requireNotNull(transfers.pick(starting))
            assertNull(transfers.take(ticket, changed))
            assertNull(transfers.take(ticket, starting))
        }
        val pending = requireNotNull(transfers.pick(editing("one")))
        assertNull(transfers.take(pending, editing("two")))
        val ticket = requireNotNull(transfers.pick(editing("one")))
        assertNull(AttachmentTransfers().take(ticket, editing("one")))
        assertNull(transfers.take(pending, editing("one")))
        assertEquals("one", transfers.take(ticket, editing("one"))?.editId)
        assertNull(transfers.take(ticket, editing("one")))
        assertNull(transfers.pick(state(initial.copy(notificationNonce = ""))))
    }

    @Test fun replacingARoutedDraftOnlyRevokesTransfersInThatThread() {
        val transfers = AttachmentTransfers()
        val current = requireNotNull(state().composerTarget())
        val selected = Job()
        val other = Job()
        val ticket = requireNotNull(transfers.pick(state()))
        transfers.register("selected", current, selected)
        transfers.register("other", current.copy(thread = "different"), other)
        val interrupted = mutableListOf<String>()
        transfers.revoke(host, setOf(current.thread)) { _, id -> interrupted += id }
        assertNull(transfers.take(ticket, state()))
        assertEquals(listOf("selected"), interrupted)
        assertTrue(selected.isCancelled)
        assertTrue(other.isActive)
        other.cancel()
    }

    @Test fun revocationCancelsOnlyTheAffectedHostAndRejectsLateUploadCompletions() {
        val transfers = AttachmentTransfers()
        val a = requireNotNull(state().composerTarget())
        val b = requireNotNull(state().copy(activeHost = "another").composerTarget())
        val old = Job()
        val other = Job()
        val ticket = requireNotNull(transfers.pick(state()))
        transfers.register("file", a, old)
        transfers.register("second", b, other)
        assertTrue(a.uploading(state(), "file"))
        assertFalse(a.uploading(state(initial.copy(notificationNonce = "second-login")), "file"))
        assertFalse(a.uploading(state(), "removed"))
        val interrupted = mutableListOf<String>()
        transfers.revoke(host) { target, id -> assertEquals(a, target); interrupted += id }
        assertEquals(listOf("file"), interrupted)
        assertNull(transfers.take(ticket, state()))
        assertTrue(old.isCancelled)
        assertTrue(other.isActive)
        assertFalse(transfers.current("file", old))
        val retry = Job()
        transfers.register("file", a, retry)
        transfers.finish("file", old)
        assertTrue(transfers.current("file", retry))
        transfers.cancel("file")
        assertTrue(retry.isCancelled)
        transfers.cancel("second")
    }

    @Test fun interruptionLeavesOnlyTheOriginalSlotRetryableAndNeverArmsAQueue() {
        val failed = file.copy(id = "failed", state = "failed", error = "earlier failure")
        val ready = file.copy(id = "ready", state = "ready", remotePath = "/kept.png")
        val input = edit.input.copy(attachments = listOf(file, failed, ready))
        val queued = QueuedInput("queued", MessageInput("later"))
        val source = draft.copy(edit = edit.copy(input = input), queued = listOf(queued))
        val changed = input.interruptUpload("file", "interrupted")
        val expected = file.copy(state = "failed", error = "interrupted")
        assertEquals(listOf(expected, failed, ready), changed.attachments)
        assertEquals(input.text, changed.text)
        assertEquals(changed, changed.interruptUpload("file", "late failure"))
        assertEquals(changed, changed.interruptUpload("ready", "late failure"))
        val result = source.copy(edit = edit.copy(input = changed))
        assertEquals(source.input(), result.input())
        assertEquals(source.queued, result.queued)
        assertNull(result.composerDraft().beginQueueAdd("should-not-send"))
    }

    @Test fun lateProviderCannotTransferBytesOrRemoveANewerRetry() = runTest {
        val transfers = AttachmentTransfers()
        val target = requireNotNull(state().composerTarget())
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var writes = 0
        val original = launch(start = CoroutineStart.LAZY) {
            val owner = coroutineContext.job
            try {
                entered.complete(Unit)
                // A blocking content provider may return after cancel() and even after a retry.
                withContext(NonCancellable) {
                    release.await()
                    if (transfers.canTransfer("file", owner, state())) writes++
                }
            } finally {
                transfers.finish("file", owner)
            }
        }
        transfers.register("file", target, original)
        entered.await()
        val retry = Job()
        try {
            assertTrue(transfers.canTransfer("file", original, state()))
            assertFalse(transfers.canTransfer("file", original, state(initial.copy(selectedThread = "other"))))
            assertFalse(transfers.canTransfer("file", original, editing("edited")))
            transfers.revoke(host) { _, _ -> }
            transfers.register("file", target, retry)
        } finally {
            release.complete(Unit)
        }
        original.join()
        assertEquals(0, writes)
        assertTrue(transfers.canTransfer("file", retry, state()))
        retry.cancel()
        assertFalse(transfers.canTransfer("file", retry, state()))
    }
}
