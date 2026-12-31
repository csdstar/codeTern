package dev.remotegpt.app

import dev.remotegpt.client.UncertainDelivery
import kotlinx.coroutines.sync.Mutex

internal enum class QueueRoute { REMOTE, LOCAL, WAIT_FOR_REMOTE }

/** thread/queue/add has no model, effort or mode fields. Do not let a later message overtake a local one. */
internal fun Draft.queueRoute(serverSupported: Boolean?): QueueRoute {
    val local = serverSupported == false || model != null || effort != null || mode != null ||
        queued.any { it.remoteId == null }
    return when {
        !local -> QueueRoute.REMOTE
        queued.any { it.remoteId != null } -> QueueRoute.WAIT_FOR_REMOTE
        else -> QueueRoute.LOCAL
    }
}

/** One per live connection and thread. The visible composer may belong to a different thread. */
internal class ThreadQueue(private val thread: String) {
    val remote = Mutex()
    private var lastClaimedTurn: String? = null

    data class Dispatch(val thread: String, val item: QueuedInput)

    fun claim(ws: HostWorkspace, completedTurn: String): Dispatch? {
        if (completedTurn.isBlank() || lastClaimedTurn == completedTurn) return null
        val receipt = ws.results[thread] ?: return null
        if (!receipt.completed(completedTurn)) return null
        if (ws.conversations[thread]?.activeTurn != null || thread in ws.stoppingTurns ||
            thread in ws.historySyncingThreads || thread in ws.threadProblems ||
            thread in ws.archivingThreads || ws.selectedThread == thread && ws.loadingHistory) return null
        if (ws.threads.any { it.id == thread && it.archived } ||
            ws.selectedSummary?.let { it.id == thread && it.archived } == true) return null
        val draft = ws.drafts[thread] ?: return null
        if (!draft.canReceiveQueuedInput() || draft.queued.any { it.remoteId != null }) return null
        val item = draft.queued.firstOrNull()?.takeIf { it.error == null } ?: return null
        lastClaimedTurn = completedTurn
        return Dispatch(thread, item)
    }
}

internal fun ResultReceipt?.completed(turn: String?) = this != null && status == "completed" &&
    !turn.isNullOrBlank() && turnId == turn

internal fun HostWorkspace.canEnqueue(thread: String, turn: String, id: String, localOnly: Boolean): Boolean {
    val draft = drafts[thread] ?: return false
    if (draft.pendingId != id || draft.delivery != "sending" || thread in threadProblems ||
        thread in stoppingTurns || thread in archivingThreads) return false
    // Storage or queue reconciliation may have suspended while the original turn ended.
    val active = conversations[thread]?.activeTurn
    return active == turn || localOnly && active == null && results[thread].completed(turn)
}

internal fun Draft.canReceiveQueuedInput() = delivery == "draft" && edit == null && text.isEmpty() && attachments.isEmpty()

/** Move only the head to the recoverable composer. A crash after this write restores it as uncertain. */
internal fun Draft.beginQueuedSend(item: QueuedInput): Draft {
    check(canReceiveQueuedInput() && queued.firstOrNull() == item && item.remoteId == null)
    return withInput(item.input).copy(queued = queued.drop(1), delivery = "sending", pendingId = item.id)
}

internal fun Draft.acceptQueuedSend(item: QueuedInput, before: Draft, submitted: MessageInput, turnId: String): Draft {
    if (pendingId != item.id || delivery != "sending") return this
    return acceptedSubmission(submitted, turnId, item.id, edited = false).withInput(before.input())
}

internal fun Draft.blockQueuedSend(item: QueuedInput, error: String): Draft {
    if (item.remoteId != null || queued.firstOrNull() != item) return this
    return copy(queued = listOf(item.copy(error = error)) + queued.drop(1))
}

internal fun Draft.failQueuedSend(item: QueuedInput, before: Draft, error: String, uncertain: Boolean): Draft {
    if (pendingId != item.id || delivery != "sending") return this
    if (uncertain) return copy(delivery = "uncertain")
    return withInput(before.input()).copy(delivery = "draft", pendingId = null,
        queued = listOf(item.copy(error = error)) + queued)
}

internal fun Draft.beginQueueAdd(id: String): Draft? {
    if (delivery != "draft" || edit != null || attachments.any { it.state != "ready" } ||
        (text.isBlank() && attachments.isEmpty())) return null
    return copy(delivery = "sending", pendingId = id)
}

internal fun Draft.acceptQueueAdd(item: QueuedInput, original: MessageInput = item.input): Draft {
    if (pendingId != item.id || delivery != "sending") return this
    val items = if (item.remoteId == null) queued + item else {
        val remote = queued.filter { it.remoteId != null }
        val echoed = remote.any { it.remoteId == item.remoteId }
        val updated = if (echoed) remote.map { if (it.remoteId == item.remoteId) item else it } else remote + item
        updated + queued.filter { it.remoteId == null }
    }
    val next = copy(delivery = "draft", pendingId = null, queued = items)
    return if (input() == original) next.copy(text = "", attachments = emptyList(), mode = null) else next
}

/** An explicit user choice to append while idle, e.g. the previous turn ended during composition. */
internal fun Draft.appendToLocalQueue(id: String, settings: ModelSettings): Draft? {
    if (queued.isEmpty() || queued.any { it.remoteId != null }) return null
    val pending = beginQueueAdd(id) ?: return null
    return pending.acceptQueueAdd(QueuedInput(id, input().forQueue(settings)), input())
}

internal fun Draft.rejectQueueAdd(id: String, problem: Exception): Draft {
    if (pendingId != id || delivery != "sending") return this
    return if (problem is UncertainDelivery) copy(delivery = "uncertain")
    else copy(delivery = "draft", pendingId = null)
}

/** While removing a remote item for editing keep a recoverable, locked copy in the composer. */
internal fun Draft.beginQueuedEdit(item: QueuedInput): Draft {
    check(canReceiveQueuedInput() && item in queued)
    return withInput(item.input).copy(delivery = "sending", pendingId = item.id)
}

internal fun Draft.finishQueuedEdit(item: QueuedInput, before: Draft, deleted: Boolean): Draft {
    if (pendingId != item.id || delivery != "sending") return this
    val ready = copy(delivery = "draft", pendingId = null, queued = queued.filterNot { it.id == item.id })
    return if (deleted || input() != item.input) ready else ready.withInput(before.input())
}

/** Server order is authoritative. Preserve client-only metadata for submissions we know. */
internal fun Draft.mergeRemoteQueue(remote: List<QueuedInput>): Draft {
    val known = queued.filter { it.remoteId != null }.associateBy { it.remoteId }
    val items = remote.distinctBy { it.remoteId }.map { row ->
        val old = known[row.remoteId]
        if (old != null && old.input.text == row.input.text &&
            old.input.attachments.map { it.remotePath } == row.input.attachments.map { it.remotePath }) old else row
    }
    return copy(queued = items + queued.filter { it.remoteId == null })
}
