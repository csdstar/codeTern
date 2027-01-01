package dev.remotegpt.app.ui

import dev.remotegpt.app.ConnectionStatus
import dev.remotegpt.app.HostWorkspace
import dev.remotegpt.app.R
import dev.remotegpt.app.observing
import dev.remotegpt.app.snapshotStatus
import dev.remotegpt.client.AccountRateLimits
import dev.remotegpt.client.CodexContextUsage
import dev.remotegpt.client.RateLimitWindow
import dev.remotegpt.client.ThreadSummary

internal fun HostWorkspace.staleSessionStatus(thread: String): Boolean =
    connection != ConnectionStatus.ONLINE || loadingHistory || thread in staleHistory || thread in threadProblems

/** A saved terminal result is still useful offline. A running indicator needs a fresh observation. */
internal fun HostWorkspace.displayTurnStatus(thread: String, fallback: String? = null): String? {
    val body = conversations[thread]
    val observer = observing(thread)
    val status = results[thread]?.status?.takeIf(String::isNotBlank)
        ?: if (observer) body?.historyTurns?.lastOrNull()?.status ?: "unknown" else body?.status ?: fallback
    if ((status == "inProgress" || status == "active") &&
        (connection != ConnectionStatus.ONLINE || thread in staleHistory || threadProblems[thread]?.syncFailed == true)
    ) return "unknown"
    return if (observer) status?.let(::snapshotStatus) else status
}

/** Only the latest observed turn can still be open in the other writer's process.
 * A status-only poll may already have moved the receipt beyond this history page. */
internal fun HostWorkspace.unconfirmedHistoryTurn(thread: String): String? {
    val latest = conversations[thread]?.historyTurns?.lastOrNull() ?: return null
    val receipt = results[thread]
    if (receipt != null && receipt.turnId.isNotBlank() && receipt.turnId != latest.id) return null
    return when (latest.status) {
        "interrupted" -> latest.id.takeIf { observing(thread) || receipt?.status == "unknown" }
        "inProgress" -> latest.id.takeIf { observing(thread) || connection != ConnectionStatus.ONLINE || thread in staleHistory }
        else -> null
    }
}

internal fun HostWorkspace.projectTask(thread: ThreadSummary, approval: Boolean = false, question: Boolean = false): TaskStatus? {
    val status = displayTurnStatus(thread.id, thread.status)
    val active = !observing(thread.id) && status != "unknown" && connection == ConnectionStatus.ONLINE &&
        thread.id !in staleHistory && thread.status == "active"
    return taskStatus(status, active, approval, question) ?: TaskStatus.UNKNOWN.takeIf { status == "unknown" }
}

internal fun HostWorkspace.statusPanelTask(thread: String, status: String?): TaskStatus? = when {
    observing(thread) -> taskStatus(status) ?: TaskStatus.UNKNOWN
    staleSessionStatus(thread) -> TaskStatus.UNKNOWN
    else -> taskStatus(status, conversations[thread]?.activeTurn != null,
        approval = approvals.any { it.request.threadId == thread && !it.submitted },
        question = pendingQuestions.any { it.request.threadId == thread && !it.submitted })
}

internal fun HostWorkspace.observerStatusNote(thread: String) = when {
    connection != ConnectionStatus.ONLINE -> R.string.observer_offline
    threadProblems[thread]?.syncFailed == true -> R.string.observer_sync_failed
    threadProblems[thread]?.providerConflict == true -> R.string.session_provider_missing
    else -> R.string.observer_detail
}

/** Snapshots can outlive both their connection and their turn. A read-only history poll
 * does not subscribe to token notifications, even when reading the history succeeded. */
internal fun HostWorkspace.statusContext(): CodexContextUsage? {
    val thread = selectedThread ?: return null
    val usage = contextUsage[thread] ?: return null
    val turn = conversations[thread]?.activeTurn ?: results[thread]?.turnId?.takeIf(String::isNotBlank)
    val outdated = staleSessionStatus(thread) || (turn != null && turn != usage.turnId)
    return if (outdated && !usage.stale) usage.copy(stale = true) else usage
}

internal fun HostWorkspace.staleQuota(): Boolean =
    connection != ConnectionStatus.ONLINE || rateLimitsStale || accountRateLimitError

internal fun RateLimitWindow.expiredAt(nowSeconds: Long) = resetsAt?.let { it <= nowSeconds } == true

/** A reset time is not evidence of a refill. Wait for a new read or push instead of guessing 100%. */
internal fun AccountRateLimits.nextQuotaReset(nowSeconds: Long): Long? {
    var next: Long? = null
    fun check(window: RateLimitWindow?) {
        val reset = window?.resetsAt ?: return
        if (reset > nowSeconds && reset < (next ?: Long.MAX_VALUE)) next = reset
    }
    check(primary)
    check(secondary)
    additionalBuckets.forEach { check(it.primary); check(it.secondary) }
    return next
}

// Never show a raw authentication object, account identifier or unknown authentication mode.
// For the remaining server-reported fields (e.g. a model slug), also reject obvious credentials.
private val sensitiveStatusText = Regex("""(?i)@|://|\b(?:sk-|gh[pousr]_|github_pat_|bearer\b|eyJ[\w-]+\.)""")
internal fun String?.statusText(): String? = this?.takeIf { value ->
    value.length in 1..4096 && value.isNotBlank() && !sensitiveStatusText.containsMatchIn(value) &&
        value.none { it.isISOControl() || it.category == CharCategory.FORMAT }
}
