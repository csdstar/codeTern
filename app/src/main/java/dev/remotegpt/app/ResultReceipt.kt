package dev.remotegpt.app

import kotlinx.serialization.Serializable

/** Per-host, per-thread observations. Completion and viewing are separate facts. */
@Serializable data class ResultReceipt(
    val turnId: String = "", val status: String = "", val updatedAt: Long = 0,
    val completedTurnId: String? = null, val seenTurnId: String? = null,
) {
    val unread: Boolean get() = completedTurnId != null && completedTurnId != seenTurnId
}

fun observeResult(previous: ResultReceipt?, turnId: String, status: String, updatedAt: Long, liveEvent: Boolean = false): ResultReceipt {
    val completed = turnId.takeIf { it.isNotBlank() && status == "completed" }
    return ResultReceipt(turnId, status, updatedAt,
        completedTurnId = completed ?: previous?.completedTurnId,
        // First synchronization establishes a baseline, not a backlog of unread history.
        seenTurnId = if (previous == null && !liveEvent) completed else previous?.seenTurnId)
}

// Only a selected read-only thread needs a message body. Off-screen results use the
// same bounded metadata scheduler as other sessions and must never acquire a writer.
internal enum class ResultRead { NORMAL, READ_ONLY_BODY, READ_ONLY_STATUS, DEFER }

internal fun WorkbenchState.chatVisible(host: String, foreground: Boolean) =
    foreground && activeHost == host && tab == WorkspaceTab.SESSIONS

internal fun HostWorkspace.resultRead(thread: String, subscribed: Boolean, chatVisible: Boolean = true): ResultRead = when {
    threadProblems[thread]?.readOnly != true -> ResultRead.NORMAL
    subscribed || thread in historySyncingThreads || selectedThread == thread && loadingHistory -> ResultRead.DEFER
    selectedThread == thread && chatVisible -> ResultRead.READ_ONLY_BODY
    else -> ResultRead.READ_ONLY_STATUS
}

internal fun HostWorkspace.unresolvedReadOnlyThreads() = threadProblems.keys.filter { id ->
    threadProblems[id]?.readOnly == true && results[id]?.status == "unknown"
}

// With a writer in another process, a partially flushed rollout can look interrupted.
internal fun observedTurnStatus(status: String, readOnly: Boolean) =
    if (readOnly && status == "interrupted") "unknown" else status

internal fun HostWorkspace.recordTurnEvent(thread: String, turn: String, status: String): HostWorkspace {
    if (turn.isBlank()) return this
    val active = conversations[thread]?.activeTurn
    val previous = results[thread]
    // A late completion can still supply missing items, but must not mark a newer turn idle.
    if (status != "inProgress" && active != null && active != turn) return this
    val receipt = observeResult(previous, turn, status, 0, liveEvent = true)
    return copy(results = results + (thread to receipt),
        threads = threads.map { if (it.id == thread) it.copy(status = if (status == "inProgress") "active" else "idle") else it })
}
