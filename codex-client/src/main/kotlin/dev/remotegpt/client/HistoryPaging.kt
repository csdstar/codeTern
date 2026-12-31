package dev.remotegpt.client

import kotlinx.serialization.json.*

internal fun JsonObject.revisionOrNull(): String? =
    (get("itemsRevision") as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotBlank)

internal fun JsonObject.historyRows() = get("data") as? JsonArray ?: error("Missing history data")

internal fun JsonObject.historyId(key: String): String =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotBlank)
        ?: error("Missing history identifier")

internal fun JsonObject.historyCursor(): String? =
    get("nextCursor")?.takeUnless { it == JsonNull }?.let { historyId("nextCursor") }

internal fun JsonObject.historyError(): String? =
    (obj("error").string("message") ?: string("error"))?.takeIf(String::isNotBlank)

internal fun JsonObject.historyItemComplete() = (get("completedAtMs") as? JsonPrimitive)?.longOrNull != null ||
    string("status") in setOf("completed", "failed", "declined")

internal val HistoryTurn.terminal get() = status == "completed" || status == "failed" || status == "interrupted"

/** Legacy cached conversations only indexed non-empty turns, implicitly, via the flat item list. */
internal fun Conversation.turnIndex(): List<HistoryTurn> {
    if (historyTurns.isNotEmpty()) return historyTurns
    val ids = items.mapTo(linkedSetOf()) { it.turnId }
    activeTurn?.let { ids.add(it) }
    return ids.map { HistoryTurn(it, if (it == activeTurn) "inProgress" else "completed", summary = false) }
}

private val Conversation.intact get() = baselineLoaded && !historyTruncated

/** A revision is an opaque identity, not a sequence number. It never validates an unqueried prefix. */
internal fun canReuseSummaries(cached: Conversation, headers: Conversation): Boolean {
    if (!cached.intact || !headers.intact || cached.threadId != headers.threadId ||
        cached.itemsRevision.isNullOrBlank() || cached.itemsRevision != headers.itemsRevision ||
        cached.activeTurn != null || headers.activeTurn != null || headers.items.isNotEmpty()) return false
    val fresh = headers.historyTurns
    if (fresh.isEmpty() || fresh.size > cached.historyTurns.size) return false
    val start = cached.historyTurns.size - fresh.size
    val order = cached.historyTurns.mapIndexed { i, it -> it.id to i }.toMap()
    if (order.size != cached.historyTurns.size) return false
    for ((i, turn) in cached.historyTurns.takeLast(fresh.size).withIndex()) {
        if (turn.id.isBlank() || turn.id != fresh[i].id || !fresh[i].summary ||
            turn.status != "completed" || fresh[i].status != "completed" ||
            !turn.summary || turn.nextCursor != null || turn.detailCount != 0) return false
    }
    var last = -1
    val seen = hashSetOf<String>()
    for (item in cached.items) {
        val index = order[item.turnId] ?: return false
        if (index < last || !seen.add(item.identityKey) || !item.complete || item.outputDeferred || item.fileEditsTruncated ||
            item.fileEdits.any { it.truncated } || item.commandExecution?.outputTruncated == true) return false
        last = index
    }
    // An empty cache is indistinguishable from a metadata-only response. Refetch a summary.
    return last >= start
}

internal fun prependHistory(current: Conversation, page: Conversation): Conversation {
    require(current.threadId == page.threadId && current.intact && page.intact) {
        "Restore the latest history before paging a truncated cache"
    }
    val turns = current.turnIndex()
    val ids = turns.mapTo(hashSetOf()) { it.id }
    val incoming = page.turnIndex()
    val prefix = incoming.takeWhile { it.id !in ids }
    // Overlapping pages must meet exactly at the boundary. Never splice a reordered
    // page or resurrect a stale copy of a locally expanded/streaming turn.
    check(incoming.drop(prefix.size).map { it.id } == turns.take(incoming.size - prefix.size).map { it.id }) {
        "History changed while loading older turns"
    }
    check(prefix.isNotEmpty() || page.nextCursor == null || page.nextCursor != current.nextCursor) {
        "Repeated history cursor"
    }
    return Timeline.normalized(current.copy(
        items = page.items.filterNot { it.turnId in ids } + current.items,
        historyTurns = prefix + turns, nextCursor = page.nextCursor,
        itemsRevision = current.itemsRevision?.takeIf { it == page.itemsRevision },
        streamingSummaryIndices = page.streamingSummaryIndices + current.streamingSummaryIndices,
    ))
}

internal fun refreshHistory(before: Conversation, live: Conversation, page: Conversation, verified: Boolean,
    reset: Boolean): Conversation {
    require(before.threadId == live.threadId && live.threadId == page.threadId && page.intact)
    if (verified) check(canReuseSummaries(before, page)) { "History revision no longer matches" }
    val oldTurns = before.turnIndex()
    val liveTurns = live.turnIndex()
    val fresh = page.turnIndex()
    val oldById = oldTurns.associateBy { it.id }
    val liveById = liveTurns.associateBy { it.id }
    val previous = before.items.groupBy { it.turnId }
    val now = if (before.items === live.items) previous else live.items.groupBy { it.turnId }
    val snapshots = if (verified) previous else page.items.groupBy { it.turnId }
    val sameConnection = !reset && !verified && before.intact && live.intact

    // Only an ordered overlap in the pre-request baseline can bridge a page boundary.
    // A stream event received during the read proves nothing about earlier, missing turns.
    val anchor = when {
        !sameConnection -> -1
        page.nextCursor == null -> 0
        fresh.isEmpty() -> -1
        else -> oldTurns.indexOfFirst { it.id == fresh.first().id }
    }
    val continuous = anchor >= 0 && oldTurns.drop(anchor).map { it.id } ==
        fresh.take(oldTurns.size - anchor).map { it.id }
    val prefix = if (continuous) oldTurns.take(anchor) else emptyList()

    val changed = live.stateRevision != before.stateRevision || live.activeTurn != before.activeTurn || live.status != before.status
    val active = if (changed) live.activeTurn else page.activeTurn
    val turns = ArrayList<HistoryTurn>()
    val items = ArrayList<TimelineItem>()
    val indices = live.streamingSummaryIndices.toMutableMap()
    fun keep(turn: HistoryTurn) {
        turns += turn
        items += now[turn.id].orEmpty()
    }
    prefix.forEach { keep(liveById[it.id] ?: it) }

    var exact = prefix.isEmpty() || before.itemsRevision == page.itemsRevision
    for (header in fresh) {
        val id = header.id
        val old = previous[id].orEmpty()
        val current = now[id].orEmpty()
        val snapshot = snapshots[id].orEmpty()
        val recent = liveById[id]
        val completedDuringRead = recent?.terminal == true && recent.status != oldById[id]?.status
        val expanded = continuous && header.summary && recent != null &&
            (!recent.summary || recent.nextCursor != null) && recent.status == header.status &&
            (before.itemsRevision == null || page.itemsRevision == null || before.itemsRevision == page.itemsRevision) &&
            snapshot.isSubsequenceOf(current)
        val selected = when {
            completedDuringRead && (recent?.status != header.status || header.error == null && recent.error != null) ->
                checkNotNull(recent)
            expanded -> checkNotNull(recent).copy(error = header.error)
            else -> header
        }
        val preserve = expanded || continuous &&
            (id == page.activeTurn || id == active || (header.summary && before.activeTurn == id))
        val merged = reconcileItems(old, current, snapshot, preserve, continuous, selected.terminal,
            page.streamingSummaryIndices, indices)
        if (selected != header || merged != snapshot) exact = false
        turns += selected
        items += merged
    }
    // A newly started turn can be empty, or already finished, by the time the response is applied.
    val visible = turns.mapTo(hashSetOf()) { it.id }
    for (turn in liveTurns) {
        if (turn.id !in visible && turn.id !in oldById) {
            keep(turn)
            exact = false
        }
    }
    return Timeline.normalized(page.copy(
        items = items, historyTurns = turns, nextCursor = if (prefix.isEmpty()) page.nextCursor else before.nextCursor,
        itemsRevision = page.itemsRevision.takeIf { exact }, activeTurn = active,
        status = if (changed) live.status else page.status, stateRevision = live.stateRevision,
        streamingSummaryIndices = indices,
    ))
}

/** A projection is allowed to omit commands, but must not replace or reorder known messages. */
private fun List<TimelineItem>.isSubsequenceOf(full: List<TimelineItem>): Boolean {
    var index = 0
    for (item in full) if (index < size && this[index] == item) index++
    return index == size
}

/** Choose a server snapshot or an in-flight event per item, retaining the reasoning index of
 * the chosen text. Missing stream items stay before the next known item, not at the end. */
internal fun reconcileItems(old: List<TimelineItem>, live: List<TimelineItem>, snapshot: List<TimelineItem>,
    preserve: Boolean, sameConnection: Boolean, terminal: Boolean, snapshotIndices: Map<String, Int>,
    indices: MutableMap<String, Int>): List<TimelineItem> {
    val previous = old.associateBy { it.id }
    val current = live.associateBy { it.id }
    val keys = snapshot.mapTo(hashSetOf()) { it.id }
    val preceding = mutableMapOf<String, List<TimelineItem>>()
    var pending = mutableListOf<TimelineItem>()
    for (item in live) {
        if (item.id !in keys) {
            if (preserve || item != previous[item.id]) pending += item
        } else if (pending.isNotEmpty()) {
            preceding[item.id] = pending
            pending = mutableListOf()
        }
    }
    val result = buildList {
        for (saved in snapshot) {
            addAll(preceding[saved.id].orEmpty())
            val active = current[saved.id]?.takeIf { sameConnection || it != previous[it.id] }
            val changed = active != null && active != previous[saved.id]
            val selected = when {
                active == null -> saved
                changed && active.complete -> active
                // A detail reload may defer a command whose full output already arrived via push.
                saved.outputDeferred && !active.outputDeferred && active.complete && !active.failed &&
                    active.kind == saved.kind && active.text.isNotEmpty() &&
                    active.commandExecution?.outputTruncated != true &&
                    active.commandExecution?.command == saved.commandExecution?.command -> active
                saved.complete -> saved
                saved.kind == "contextCompaction" && active.complete -> saved.copy(complete = true)
                saved.text.startsWith(active.text) -> saved
                changed || active.text.startsWith(saved.text) -> active
                else -> saved
            }
            if (selected === saved && !saved.complete && saved.kind == "reasoning") {
                val key = saved.identityKey
                val index = snapshotIndices[key]
                if (index != null) indices[key] = index else if (saved.text != active?.text) indices.remove(key)
            }
            add(selected)
        }
        addAll(pending)
    }
    return if (terminal && result.any { !it.complete }) result.map { if (it.complete) it else it.copy(complete = true) }
        else result
}
