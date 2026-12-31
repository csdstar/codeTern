package dev.remotegpt.client

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** Refresh the latest turn, including newly flushed items even if its status did not change.
 * A different turn or missing baseline needs the usual page so we can reconcile earlier messages. */
suspend fun CodexApi.savedHistory(
    thread: String, current: Conversation, append: Boolean, polling: Boolean, summary: Boolean = false,
    latestLimit: Int = 4,
): JsonObject {
    require(current.threadId == thread)
    val last = current.historyTurns.lastOrNull()?.id ?: current.items.lastOrNull()?.turnId
    val cursor = if (append) current.nextCursor else null
    val peek = polling && !append && current.baselineLoaded && !current.historyTruncated && last != null
    if (peek) {
        val one = if (summary) historySummary(thread, limit = 1, allowFullFallback = false) else history(thread, limit = 1)
        val latest = one.array("data").singleOrNull() as? JsonObject
        val hasOlder = current.historyTurns.size > 1 || current.items.firstOrNull()?.turnId?.let { it != last } == true ||
            current.nextCursor != null
        // A failed/tool-only turn can have an empty summary, and the newest active
        // turn need not have flushed any messages yet. Keep its ID as the polling anchor.
        val emptyKnown = summary && current.items.lastOrNull()?.turnId != last
        if (latest != null && latest.string("id") == last && latest["items"] is JsonArray &&
            (emptyKnown || latest.array("items").isNotEmpty()) &&
            (!hasOlder || !one.string("nextCursor").isNullOrBlank())) return one
    }
    val page = if (summary) historySummary(thread, cursor, limit = if (append) 8 else latestLimit.coerceIn(4, 16), allowFullFallback = !polling)
        else history(thread, cursor)
    // A missing body is not an authoritative deletion of the cached conversation.
    val turns = page["data"] as? JsonArray ?: error("Missing saved turns")
    check(append || (current.items.isEmpty() && current.historyTurns.isEmpty()) ||
        turns.any { it is JsonObject && it.array("items").isNotEmpty() } ||
        (summary && turns.isNotEmpty() && current.items.isEmpty())) {
        "No saved messages available yet"
    }
    check(turns.all { it is JsonObject && !it.string("id").isNullOrBlank() && it["items"] is JsonArray }) {
        "Incomplete saved turns"
    }
    return page
}
