package dev.remotegpt.client

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

data class RateLimitWindow(val usedPercent: Int, val durationMinutes: Long?, val resetsAt: Long?)

data class AccountRateLimitBucket(
    val id: String,
    val name: String?,
    val primary: RateLimitWindow?,
    val secondary: RateLimitWindow?,
)

data class AccountRateLimits(
    val primary: RateLimitWindow?,
    val secondary: RateLimitWindow?,
    val planType: String? = null,
    val additionalBuckets: List<AccountRateLimitBucket> = emptyList(),
)

private const val CODEX_LIMIT_ID = "codex"

internal fun parseAccountRateLimits(response: JsonObject): AccountRateLimits? {
    val modern = response.obj("rateLimitsByLimitId").entries.mapNotNull { (key, value) ->
        val snapshot = value as? JsonObject ?: return@mapNotNull null
        val id = snapshot.bucketId(key) ?: return@mapNotNull null
        RateLimitSnapshot(id, snapshot, mapKey = key)
    }.sortedWith(compareByDescending<RateLimitSnapshot> { it.mapKey == it.id }.thenBy { it.mapKey })
    val legacy = response.singleRateLimit()
    // When the Codex bucket is absent, current servers mirror an independent bucket here.
    val snapshots = modern + listOfNotNull(legacy)
    val codex = snapshots.filter { it.id == CODEX_LIMIT_ID }
    val standard = codex.firstNotNullOfOrNull { it.toBucket() }
    val additional = snapshots.asSequence().filter { it.id != CODEX_LIMIT_ID }
        .mapNotNull { it.toBucket() }.distinctBy { it.id }.sortedBy { it.id }.toList()
    val planType = codex.firstNotNullOfOrNull { it.planType } ?: snapshots.firstNotNullOfOrNull { it.planType }
    if (standard == null && additional.isEmpty() && planType == null) return null
    return AccountRateLimits(standard?.primary, standard?.secondary, planType, additional)
}

private fun JsonObject.singleRateLimit(): RateLimitSnapshot? {
    val snapshot = this["rateLimits"] as? JsonObject ?: return null
    return RateLimitSnapshot(snapshot.bucketId(CODEX_LIMIT_ID) ?: return null, snapshot)
}

// Only absence implies a default. A malformed independent ID must not overwrite the Codex quota.
private fun JsonObject.bucketId(default: String): String? = when (this["limitId"]) {
    null, JsonNull -> default.cleanLabel()
    else -> nonBlankString("limitId")
}

/**
 * account/rateLimits/updated is a sparse change to one bucket. Nulls do not clear the
 * other window or account metadata. A full account/rateLimits/read replaces the snapshot.
 */
fun mergeAccountRateLimits(previous: AccountRateLimits?, params: JsonObject): AccountRateLimits? {
    val update = params.singleRateLimit() ?: return previous
    val limits = previous ?: AccountRateLimits(null, null)
    val plan = knownCodexPlan(update.planType) ?: limits.planType
    val bucket = update.toBucket() ?: return if (plan == limits.planType) previous else limits.copy(planType = plan)
    if (bucket.id == CODEX_LIMIT_ID) {
        val primary = bucket.primary.merge(limits.primary)
        val secondary = bucket.secondary.merge(limits.secondary)
        if (primary == limits.primary && secondary == limits.secondary && plan == limits.planType) return previous
        return limits.copy(primary = primary, secondary = secondary, planType = plan)
    }
    val old = limits.additionalBuckets.firstOrNull { it.id == bucket.id }
    val merged = bucket.copy(name = bucket.name ?: old?.name,
        primary = bucket.primary.merge(old?.primary), secondary = bucket.secondary.merge(old?.secondary))
    if (merged == old && plan == limits.planType) return previous
    val others = limits.additionalBuckets.filterNot { it.id == bucket.id }
    return limits.copy(planType = plan, additionalBuckets = (others + merged).sortedBy { it.id })
}

private fun RateLimitWindow?.merge(previous: RateLimitWindow?): RateLimitWindow? {
    if (this == null) return previous
    if (previous == null || (durationMinutes != null && durationMinutes != previous.durationMinutes)) return this
    return copy(durationMinutes = durationMinutes ?: previous.durationMinutes, resetsAt = resetsAt ?: previous.resetsAt)
}

// Keep forward-compatible enum IDs in a full protocol response. Display and account state
// separately use knownCodexPlan so an unrecognized identifier is never user-facing.
private val planIdentifier = Regex("[a-z][a-z0-9_]{0,63}")
private data class RateLimitSnapshot(val id: String, val fields: JsonObject, val mapKey: String? = null) {
    val planType: String? get() = fields.nonBlankString("planType")?.takeIf { it != "unknown" && planIdentifier.matches(it) }

    fun toBucket(): AccountRateLimitBucket? {
        val primary = parseWindow(fields.obj("primary"))
        val secondary = parseWindow(fields.obj("secondary"))
        if (primary == null && secondary == null) return null
        return AccountRateLimitBucket(id, fields.nonBlankString("limitName"), primary, secondary)
    }
}

private fun JsonObject.nonBlankString(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.cleanLabel()

// The server supplies public bucket IDs and model names. Reject credential-shaped, opaque,
// multiline and directional text before storing or rendering it. Never fall back to a raw payload.
private val privateLabel = Regex("""(?i)\b(?:sk-|gh[pousr]_|github_pat_|bearer\b|eyJ[\w-]+\.)|[a-z0-9_]{32,}""")
private fun String.cleanLabel(): String? {
    if (length !in 1..96 || any { !it.isLetterOrDigit() && it !in " ._:/()+-" }) return null
    return trim().takeIf { it.isNotEmpty() && !privateLabel.containsMatchIn(it) }
}

private fun JsonObject.integer(key: String): Long? =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

private fun parseWindow(window: JsonObject): RateLimitWindow? {
    val used = window.integer("usedPercent")?.takeIf { it in 0L..100L }?.toInt() ?: return null
    val duration = window.integer("windowDurationMins")?.takeIf { it in 1L..Int.MAX_VALUE.toLong() }
    val resetsAt = window.integer("resetsAt")?.takeIf { it in 1L..Long.MAX_VALUE / 1000 }
    return RateLimitWindow(used, duration, resetsAt)
}
