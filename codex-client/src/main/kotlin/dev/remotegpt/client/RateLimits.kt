package dev.remotegpt.client

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A single usage window. Reset times are Unix seconds, as supplied by the App Server. */
data class UsageWindow(
    val bucket: String,
    val secondary: Boolean,
    val usedPercent: Int,
    val minutes: Int?,
    val resetsAt: Long?,
)

fun parseRateLimits(raw: JsonObject): List<UsageWindow> = buildList {
    fun addBucket(id: String, snapshot: JsonObject) {
        for (field in listOf("primary", "secondary")) {
            val window = snapshot[field] as? JsonObject ?: continue
            val percent = window.integer("usedPercent")?.takeIf { it in 0L..100L } ?: continue
            val minutes = window.integer("windowDurationMins")?.takeIf { it in 1L..Int.MAX_VALUE.toLong() }
            // Leave enough room for conversion to milliseconds when displaying a local date.
            val reset = window.integer("resetsAt")?.takeIf { it in 1L..(Long.MAX_VALUE / 1000) }
            add(UsageWindow(id, field == "secondary", percent.toInt(), minutes?.toInt(), reset))
        }
    }

    val buckets = raw.obj("rateLimitsByLimitId")
    for (id in buckets.keys.sortedWith(compareBy<String>({ it != "codex" }, { it }))) {
        if (!validBucketId(id)) continue
        addBucket(id, buckets[id] as? JsonObject ?: continue)
    }
    // The legacy snapshot usually repeats the default bucket. Never count it twice.
    if (isEmpty()) {
        val legacy = raw["rateLimits"] as? JsonObject ?: return@buildList
        val id = (legacy["limitId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        addBucket(id?.takeIf(::validBucketId) ?: "codex", legacy)
    }
}

private fun validBucketId(id: String) = id.isNotBlank() && id.none(Char::isISOControl)

private fun JsonObject.integer(key: String): Long? =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toLongOrNull()
