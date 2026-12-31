package dev.remotegpt.app.ui

import dev.remotegpt.app.ConnectionStatus
import dev.remotegpt.app.HostWorkspace
import dev.remotegpt.client.AccountRateLimits
import dev.remotegpt.client.CodexContextUsage
import dev.remotegpt.client.RateLimitWindow

internal fun HostWorkspace.staleSessionStatus(thread: String): Boolean =
    connection != ConnectionStatus.ONLINE || loadingHistory || thread in staleHistory || thread in threadProblems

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
