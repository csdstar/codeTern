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
