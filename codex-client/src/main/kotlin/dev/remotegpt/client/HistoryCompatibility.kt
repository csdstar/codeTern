package dev.remotegpt.client

import kotlinx.serialization.json.*

/** The 0.165 and 0.180 protocol decoders report an unknown enum case or method as
 * "Invalid request", with the rejected value first, followed by every valid value.
 * Matching anywhere in the message would also match unrelated malformed requests. */
internal fun RpcException.unknownVariant(rpc: String, variant: String): Boolean {
    if (method != rpc || (code != -32600 && code != -32602)) return false
    val reason = message?.removePrefix("Invalid request: ")?.removePrefix("Invalid params: ") ?: return false
    val prefix = "unknown variant `$variant`"
    return reason == prefix || reason.startsWith("$prefix, expected ")
}

internal fun RpcException.missingItemList(): Boolean {
    val name = "thread/items/list"
    if (unknownVariant(name, name)) return true
    if (method != name || code != -32601) return false
    // Codex 0.180.0 recognizes this RPC but cannot serve it for legacy rollouts.
    return message == "$name is not supported yet" ||
        message?.trim()?.lowercase() in setOf("method not found", "method not found: $name", "unknown method: $name")
}

/** Old/custom servers without thread/items/list can still return a single full turn.
 * Seek by validating the known newer IDs, never by inventing a cursor or downloading
 * every earlier body. A changed window fails closed so the caller can refresh it. */
internal suspend fun CodexApi.singleTurnItems(id: String, turnId: String, known: Conversation): JsonObject? {
    if (known.threadId != id || !known.baselineLoaded || known.historyTruncated) return null
    val latest = known.historyTurns.asReversed()
    val index = latest.indexOfFirst { it.id == turnId }
    if (index !in 0..64 || latest[index].nextCursor != null || !latest[index].summary) return null
    val cursor = if (index == 0) null else {
        val headers = historyHeaders(id, limit = index)
        val rows = headers.historyRows()
        check(rows.size == index && rows.indices.all { i ->
            val row = rows[i].jsonObject
            row.historyId("id") == latest[i].id && row["items"] is JsonArray && row.array("items").isEmpty()
        }) { "History changed while locating a turn" }
        headers.historyCursor() ?: error("Turn is no longer available")
    }
    val turn = history(id, cursor, limit = 1).historyRows().singleOrNull() as? JsonObject
        ?: error("Missing requested turn")
    check(turn.historyId("id") == turnId && turn.string("status") == latest[index].status &&
        (turn["itemsView"] == null || turn.string("itemsView") == "full") && turn["items"] is JsonArray) {
        "History changed while reading a turn"
    }
    // Convert to item rows locally. The turns cursor belongs to a different pagination domain.
    return buildJsonObject {
        putJsonArray("data") {
            turn.array("items").forEach { item -> addJsonObject { put("turnId", turnId); put("item", item) } }
        }
    }
}
