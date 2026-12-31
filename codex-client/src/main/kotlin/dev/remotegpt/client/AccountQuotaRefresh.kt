package dev.remotegpt.client

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * One connection, one state dispatcher. While a full read is pending, the caller keeps
 * showing live quota events. Replay those events over the read so a newer primary does
 * not hide the secondary or independent buckets present only in the response.
 */
class AccountQuotaRefresh {
    class Ticket internal constructor()

    /** Null limits mean the caller should keep its last visible snapshot and mark it stale. */
    data class Outcome(val limits: AccountRateLimits?)

    private var pending: Ticket? = null
    private val changes = mutableListOf<AccountRateLimits>()
    private var overflow = false
    val reading: Boolean get() = pending != null

    fun begin(): Ticket {
        reset()
        return Ticket().also { pending = it }
    }

    /** Record even events equal to the current display. They can supersede an older read. */
    fun observe(params: JsonObject) {
        if (!reading || overflow) return
        // Keep only the parser's bounded public fields, never the original JSON.
        val delta = mergeAccountRateLimits(null, params) ?: return
        if (changes.lastOrNull() == delta) return
        if (changes.size >= 128) {
            // Even on an event flood the caller has the live view. Do not regress to a stale read.
            overflow = true
            changes.clear()
        } else changes += delta
    }

    /** A reset, account switch or newer read invalidates an old ticket without touching the new one. */
    fun finish(ticket: Ticket, limits: AccountRateLimits?): Outcome? {
        if (pending !== ticket) return null
        val snapshot = if (limits == null || overflow) null else changes.fold(limits) { current, change ->
            mergeAccountRateLimits(current, change.asRollingUpdate()) ?: current
        }
        reset()
        return Outcome(snapshot)
    }

    fun reset() {
        pending = null
        changes.clear()
        overflow = false
    }
}

// Reuse the wire merger, including its null and duration-change rules. A rolling
// update contains at most one bucket, so the projection below is lossless for it.
private fun AccountRateLimits.asRollingUpdate() = buildJsonObject {
    putJsonObject("rateLimits") {
        val bucket = additionalBuckets.singleOrNull()
        if (bucket != null) {
            put("limitId", bucket.id)
            bucket.name?.let { put("limitName", it) }
        }
        planType?.let { put("planType", it) }
        window("primary", bucket?.primary ?: primary)
        window("secondary", bucket?.secondary ?: secondary)
    }
}

private fun JsonObjectBuilder.window(key: String, value: RateLimitWindow?) {
    if (value == null) return
    putJsonObject(key) {
        put("usedPercent", value.usedPercent)
        value.durationMinutes?.let { put("windowDurationMins", it) }
        value.resetsAt?.let { put("resetsAt", it) }
    }
}
