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
    check(page.nextCursor == null || incoming.isNotEmpty() && page.nextCursor != current.nextCursor) {
        "History cursor did not advance"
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

    // A metadata poll may have set activeTurn on an old cache while resume was in flight.
    // It cannot override the first authoritative page, or create an otherwise empty turn.
    val eventId = live.lastTurnEvent?.takeIf { it != before.lastTurnEvent }?.second
    val legacyUpdate = sameConnection && live.historyTurns.isEmpty() &&
        (live.stateRevision != before.stateRevision || live.activeTurn != before.activeTurn || live.status != before.status)
    var active = if (legacyUpdate) live.activeTurn else page.activeTurn
    var status = if (legacyUpdate) live.status else page.status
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
        val completedDuringRead = recent?.takeIf { it.terminal && it.status != oldById[id]?.status }
        val details = recent?.takeIf {
            continuous && header.summary &&
                (!it.summary || it.recheckingDetails || it.nextCursor != null || live.lastTurnEvent?.second == id) &&
                (before.itemsRevision == null || page.itemsRevision == null || before.itemsRevision == page.itemsRevision)
        }
        val expanded = details?.takeIf { it.status == header.status && snapshot.isSubsequenceOf(current) }
        // An independent writer's active rollout can appear interrupted. Completion adds the
        // final reply after the loaded tools. Keep their cursor only for an unchanged prompt.
        val finishing = details?.takeIf {
            completedDuringRead == null && header.status == "completed" &&
                (it.status == "inProgress" || it.status == "interrupted") && snapshot.appendsReplyTo(current)
        }
        val selected = when {
            completedDuringRead != null && (completedDuringRead.status != header.status ||
                header.error == null && completedDuringRead.error != null) ->
                header.copy(status = completedDuringRead.status, error = completedDuringRead.error)
            expanded != null -> expanded.copy(error = header.error)
            finishing != null -> header.copy(nextCursor = finishing.nextCursor, detailCount = finishing.detailCount,
                recheckingDetails = finishing.nextCursor == null)
            else -> header
        }
        if (id == active && selected.terminal && completedDuringRead != null) {
            active = null
            status = selected.status
        }
        val preserve = expanded != null || finishing != null || continuous &&
            (id == page.activeTurn || id == active || (header.summary && before.activeTurn == id))
        val projection = if (finishing != null) snapshot.dropLast(1) else snapshot
        val merged = reconcileItems(old, current, projection, preserve, continuous, selected.terminal,
            page.streamingSummaryIndices, indices)
        if (finishing != null || selected != header || merged != snapshot) exact = false
        turns += selected
        items += merged
        if (finishing != null) items += snapshot.last()
    }
    // A newly started turn can be empty, or already finished, by the time the response is applied.
    val visible = turns.mapTo(hashSetOf()) { it.id }
    for (turn in liveTurns) {
        if (turn.id in visible) continue
        val previousTurn = oldById[turn.id]
        if (previousTurn != null && (previousTurn.terminal || turn.id != before.activeTurn)) continue
        val old = previous[turn.id].orEmpty().associateBy { it.id }
        val additions = now[turn.id].orEmpty().filter { it.arrivedSince(old[it.id]) }
        if (turn.id != eventId && additions.isEmpty() &&
            (previousTurn != null || turn !in live.historyTurns)) continue
        if (previousTurn != null && additions.isEmpty() && turn.terminal) continue
        // Only newly arrived bodies can fill a tail absent from the authoritative page.
        // An old partial item cursor and a polled status do not survive a reset or rollback.
        turns += turn.copy(summary = true, nextCursor = null, detailCount = 0, recheckingDetails = false)
        items += additions
        if (turn.status == "inProgress" && additions.any { !it.complete }) {
            active = turn.id
            status = "active"
        }
        exact = false
    }
    val latest = turns.lastOrNull()
    if (latest != null && eventId == latest.id) {
        active = latest.id.takeIf { latest.status == "inProgress" }
        status = if (active != null) "active" else latest.status
    }
    return Timeline.normalized(page.copy(
        items = items, historyTurns = turns, nextCursor = if (prefix.isEmpty()) page.nextCursor else before.nextCursor,
        itemsRevision = page.itemsRevision.takeIf { exact }, activeTurn = active,
        status = status, stateRevision = live.stateRevision,
        lastTurnEvent = live.lastTurnEvent.takeIf { sameConnection || eventId != null },
        streamingSummaryIndices = indices,
    ))
}

private fun List<TimelineItem>.appendsReplyTo(current: List<TimelineItem>): Boolean {
    val reply = lastOrNull() ?: return false
    if (reply.kind != "agentMessage" || current.isEmpty() || current.any { it.id == reply.id }) return false
    val prompts = current.filter { it.kind == "userMessage" }
    return size == prompts.size + 1 && dropLast(1).isSubsequenceOf(prompts)
}

/** A projection is allowed to omit commands, but must not replace or reorder known messages. */
private fun List<TimelineItem>.isSubsequenceOf(full: List<TimelineItem>): Boolean {
    var index = 0
    for (item in full) {
        if (index == size) break
        val projected = this[index]
        if (item == projected || item.id == projected.id && item.copy(complete = projected.complete) == projected) index++
    }
    return index == size
}

/** turn/completed marks pending rows complete en masse. That alone does not validate a cached body. */
private fun TimelineItem.arrivedSince(old: TimelineItem?) =
    old == null || this != old && !(complete && !old.complete && copy(complete = false) == old)

// A turn can finish without an item/completed event. In that case a command's last delta
// or an MCP request with no result must not hide the action to fetch the saved output.
private fun TimelineItem.hasOutputFor(saved: TimelineItem): Boolean {
    if (!complete || executionStatus != "completed" || outputDeferred || failed || kind != saved.kind) return false
    return when (kind) {
        "commandExecution" -> {
            val details = commandExecution ?: return false
            text.isNotEmpty() && !details.outputTruncated &&
                details.command != null && details.command == saved.commandExecution?.command
        }
        "mcpToolCall" -> try {
            wireJson.parseToJsonElement(text).jsonObject.obj("result").array("content").isNotEmpty()
        } catch (_: IllegalArgumentException) { false }
        else -> false
    }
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
            if (preserve || item.arrivedSince(previous[item.id])) pending += item
        } else if (pending.isNotEmpty()) {
            preceding[item.id] = pending
            pending = mutableListOf()
        }
    }
    val result = buildList {
        for (saved in snapshot) {
            addAll(preceding[saved.id].orEmpty())
            val active = current[saved.id]?.takeIf { sameConnection || it.arrivedSince(previous[it.id]) }
            val changed = active?.arrivedSince(previous[saved.id]) == true
            val selected = when {
                active == null -> saved
                changed && active.complete && active.failed -> active
                saved.outputDeferred -> if (active.hasOutputFor(saved)) active else saved
                changed && active.complete && !active.outputDeferred &&
                    (active.kind != "commandExecution" && active.kind != "mcpToolCall" ||
                        !saved.complete || active.hasOutputFor(saved)) -> active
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
