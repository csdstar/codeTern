package dev.remotegpt.client

import kotlinx.serialization.json.*

private fun JsonObject.historyEntry(turnId: String, terminal: Boolean, indices: MutableMap<String, Int>): TimelineItem {
    check(historyId("turnId") == turnId) { "History item belongs to a different turn" }
    val raw = obj("item")
    raw.historyId("id")
    val deferred = get("outputDeferred")?.let {
        check(it is JsonPrimitive && !it.isString) { "Invalid deferred output flag" }
        it.booleanOrNull ?: error("Invalid deferred output flag")
    } ?: false
    val complete = terminal || (get("completedAtMs") as? JsonPrimitive)?.longOrNull != null || raw.historyItemComplete()
    val parsed = Timeline.parseItem(raw, turnId, complete)
    if (!complete && parsed.kind == "reasoning") {
        val last = raw.array("summary").lastIndex
        if (last >= 0) indices[parsed.identityKey] = last
    }
    if (!deferred) return parsed
    check(!parsed.failed && (parsed.kind == "commandExecution" || parsed.kind == "mcpToolCall")) {
        "Unexpected deferred output"
    }
    return parsed.copy(outputDeferred = true)
}

/** Cursor and count refer to the leading ascending detail rows only. Summary messages and
 * stream events remain readable after that prefix until the continuation reaches them. */
internal fun mergeHistoryItems(before: Conversation, live: Conversation, turnId: String, page: JsonObject): Conversation {
    require(before.threadId == live.threadId && turnId.isNotBlank())
    val prior = before.historyTurns.singleOrNull { it.id == turnId } ?: return live
    val turns = live.historyTurns
    val index = turns.indexOfFirst { it.id == turnId }
    val target = turns.getOrNull(index) ?: return live // Rollback while the RPC was in flight.
    if (prior.nextCursor != target.nextCursor || prior.detailCount != target.detailCount ||
        prior.summary != target.summary || prior.terminal && prior.status != target.status) return live

    val old = before.items.filter { it.turnId == turnId }
    val current = live.items.filter { it.turnId == turnId }
    val count = target.detailCount
    check(count in 0..current.size && count <= old.size && (count == 0) == (target.nextCursor == null)) {
        "Incomplete detail baseline"
    }
    val prefix = current.take(count)
    if (prefix.map { it.id } != old.take(count).map { it.id }) return live
    val cursor = page.historyCursor()
    val partIndices = mutableMapOf<String, Int>()
    val entries = page.historyRows().map { it.jsonObject.historyEntry(turnId, target.terminal, partIndices) }
    check(cursor == null || (cursor != prior.nextCursor && entries.isNotEmpty())) { "Repeated item cursor" }
    val known = prefix.mapTo(hashSetOf()) { it.id }
    check(entries.all { known.add(it.id) }) { "Repeated turn item" }
    val active = !prior.terminal || !target.terminal
    // Persisted items can lag behind both summaries and turn/completed. Do not consume the
    // final cursor until all known rows are present. Only an already terminal turn can be empty.
    if (cursor == null) {
        val emptyTurn = !active && current.isEmpty()
        check((entries.isNotEmpty() || emptyTurn) && current.all { it.id in known }) {
            "Turn details are not available yet"
        }
    }
    val indices = live.streamingSummaryIndices.toMutableMap()
    val body = reconcileItems(old.drop(count), current.drop(count), entries, preserve = active || cursor != null,
        sameConnection = true, terminal = target.terminal, snapshotIndices = partIndices, indices = indices)
    // Reconciliation preserves stream positions. Only canonical rows may precede a cursor,
    // otherwise an out-of-order delta could be counted as a page the user already loaded.
    val rows = if (cursor == null) body else {
        val byId = body.associateBy { it.id }
        entries.map { byId.getValue(it.id) } + body.filterNot { it.id in known }
    }
    val expanded = target.copy(summary = cursor != null, nextCursor = cursor, recheckingDetails = false,
        detailCount = if (cursor == null) 0 else count + entries.size)
    val grouped = live.items.groupBy { it.turnId }
    val merged = turns.flatMap { if (it.id == turnId) prefix + rows else grouped[it.id].orEmpty() }
    // Item RPCs carry no itemsRevision. Do not authorize their reuse across resume.
    return Timeline.normalized(live.copy(
        items = merged, historyTurns = turns.toMutableList().also { it[index] = expanded },
        itemsRevision = null, streamingSummaryIndices = indices,
    ))
}

internal fun mergeHistoryOutput(before: Conversation, live: Conversation, turnId: String, itemId: String,
    page: JsonObject): Conversation {
    require(before.threadId == live.threadId && turnId.isNotBlank() && itemId.isNotBlank())
    val old = before.items.singleOrNull { it.turnId == turnId && it.id == itemId } ?: return live
    val index = live.items.indexOfFirst { it.turnId == turnId && it.id == itemId }
    if (!old.outputDeferred || live.items.getOrNull(index) != old) return live
    val entry = page.historyRows().singleOrNull() as? JsonObject ?: error("Missing saved output")
    val full = entry.historyEntry(turnId, old.complete, mutableMapOf())
    check(full.id == itemId && full.kind == old.kind && !full.outputDeferred && !full.failed) {
        "Mismatched saved output"
    }
    val raw = entry.obj("item")
    check(when (full.kind) {
        "commandExecution" -> (raw["aggregatedOutput"] as? JsonPrimitive)?.isString == true &&
            full.text.isNotEmpty() && old.commandExecution?.command == full.commandExecution?.command
        "mcpToolCall" -> raw.obj("result").array("content").isNotEmpty()
        else -> false
    }) { "Missing saved output" }
    return live.copy(items = live.items.toMutableList().also { it[index] = full }, itemsRevision = null)
}
