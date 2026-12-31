package dev.remotegpt.client

import kotlinx.serialization.json.*

/** Structured events without a dedicated renderer. Keep their details available on demand. */
val structuredToolKinds = setOf(
    "mcpToolCall", "webSearch", "collabAgentToolCall", "subAgentActivity", "functionCallOutput",
    "hookPrompt", "sleep", "enteredReviewMode", "exitedReviewMode",
)

object Timeline {
    /** These events need a body baseline before they can be applied or persisted. */
    fun needsBaseline(method: String): Boolean = method in setOf(
        "turn/started", "turn/completed", "item/started", "item/completed",
        "item/agentMessage/delta", "item/commandExecution/outputDelta", "item/plan/delta",
        "item/reasoning/summaryTextDelta", "item/reasoning/summaryPartAdded",
    )

    /** Collapse repeated records of the same turn/item, preserving their first position. */
    fun normalized(conversation: Conversation): Conversation {
        val items = linkedMapOf<String, TimelineItem>()
        conversation.items.forEach { item ->
            val previous = items[item.identityKey]
            if (previous == null || !previous.complete || item.complete) items[item.identityKey] = item
        }
        val indices = conversation.streamingSummaryIndices.filterKeys { key ->
            items[key]?.let { it.kind == "reasoning" && !it.complete } == true
        }
        return conversation.copy(items = items.values.toList(), streamingSummaryIndices = indices)
    }

    fun parseItem(raw: JsonObject, turn: String, complete: Boolean): TimelineItem {
        val type = raw.string("type") ?: "unknown"
        val text = when (type) {
            "agentMessage" -> raw.string("text").orEmpty()
            "userMessage" -> raw.array("content").mapNotNull { (it as? JsonObject)?.string("text") }.joinToString("\n")
            "commandExecution" -> raw.string("aggregatedOutput").orEmpty()
            "fileChange" -> raw.array("changes").joinToString("\n\n") { c -> c.jsonObject.string("path").orEmpty() + "\n" + c.jsonObject.string("diff").orEmpty() }
            "imageView", "dynamicToolCall", "contextCompaction" -> ""
            "imageGeneration" -> raw["failure"]?.takeUnless { it == JsonNull }?.toString() ?: raw.string("revisedPrompt").orEmpty()
            in structuredToolKinds -> JsonObject(raw.filterKeys { it != "id" && it != "type" }).toString()
            "plan" -> raw.string("text").orEmpty()
            "reasoning" -> raw.array("summary").joinToString("\n") { (it as? JsonPrimitive)?.contentOrNull.orEmpty() }
            else -> "Unsupported item: $type"
        }
        val images = buildList {
            raw.array("content").mapNotNull { (it as? JsonObject)?.takeIf { v -> v.string("type") == "localImage" }?.string("path") }
                .forEach(::add)
            raw.string("path")?.takeIf { type == "imageView" }?.let(::add)
            raw.string("savedPath")?.takeIf { type == "imageGeneration" && it.isNotBlank() }?.let(::add)
        }
        val files = if (type == "fileChange") raw.array("changes").mapNotNull { change ->
            val entry = change as? JsonObject ?: return@mapNotNull null
            entry.string("path")?.let { FileEdit(it, entry.string("diff").orEmpty(),
                kind = entry.obj("kind").string("type") ?: entry.string("kind")) }
        } else emptyList()
        val failed = raw.string("status") in setOf("failed", "declined") ||
            (type == "mcpToolCall" && raw["error"]?.let { it != JsonNull } == true) ||
            (type == "imageGeneration" && raw["failure"]?.let { it != JsonNull } == true) ||
            (type == "dynamicToolCall" && (raw["success"] as? JsonPrimitive)?.booleanOrNull == false) ||
            (raw["exitCode"] as? JsonPrimitive)?.intOrNull?.let { it != 0 } == true
        return TimelineItem(raw.string("id") ?: error("Item without ID"), turn, type, text, complete, images, files, failed,
            executionStatus = raw.string("status"),
            dynamicToolCall = if (type == "dynamicToolCall") DynamicToolCallDetails(
                tool = raw.string("tool").orEmpty(), namespace = raw.string("namespace"),
                arguments = raw["arguments"] ?: JsonNull,
                contentItems = (raw["contentItems"] as? JsonArray)?.mapNotNull { it as? JsonObject },
                success = (raw["success"] as? JsonPrimitive)?.booleanOrNull,
                durationMs = (raw["durationMs"] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 },
            ) else null,
            commandExecution = if (type == "commandExecution") CommandExecutionDetails(
                command = raw.string("command"),
                workingDirectory = raw.string("cwd"),
                exitCode = (raw["exitCode"] as? JsonPrimitive)?.intOrNull,
                durationMs = (raw["durationMs"] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 },
            ) else null,
            // An async reply ID embeds the original array index. Never renumber later questions.
            questions = if (type == "agentMessage") raw.array("questions").map { value ->
                val question = value as? JsonObject
                val title = (question?.get("title") as? JsonPrimitive)?.takeIf { it.isString }?.content
                AsyncUserQuestion(title.orEmpty(), question?.array("options").orEmpty().mapNotNull {
                    (it as? JsonPrimitive)?.takeIf { option -> option.isString }?.content
                })
            }.takeIf { questions -> questions.any { it.title.isNotBlank() } }.orEmpty() else emptyList())
    }

    /** thread/turns/list is descending, but the UI, cache and item continuations are chronological. */
    fun history(threadId: String, page: JsonObject, summary: Boolean = false): Conversation {
        val turns = ArrayList<HistoryTurn>()
        val seen = HashSet<String>()
        val items = ArrayList<TimelineItem>()
        val indices = mutableMapOf<String, Int>()
        var revision = page.revisionOrNull()
        for (element in page.historyRows().asReversed()) {
            val turn = element.jsonObject
            val id = turn.historyId("id")
            check(seen.add(id)) { "Repeated history turn" }
            val status = turn.string("status") ?: "unknown"
            // This client does not fetch experimental metadata continuations.
            // Their presence disqualifies the snapshot from reuse across resume.
            if (turn.obj("metadata")["nextCursor"]?.let { it != JsonNull } == true) revision = null
            val partial = when (turn.string("itemsView")) {
                "full" -> false
                null -> summary // Older App Servers may omit itemsView.
                else -> true // summary, notLoaded, or a newer projection
            }
            turns += HistoryTurn(id, status, partial, turn.historyError())
            val body = turn["items"] as? JsonArray ?: error("Missing turn items")
            for (row in body) {
                val raw = row.jsonObject
                raw.historyId("id")
                val item = parseItem(raw, id, status != "inProgress" || raw.historyItemComplete())
                if (!item.complete && item.kind == "reasoning") {
                    val index = raw.array("summary").lastIndex
                    if (index >= 0) indices[item.identityKey] = index
                }
                items += item
            }
        }
        val active = turns.lastOrNull { it.status == "inProgress" }?.id
        return normalized(Conversation(threadId, items, active, page.historyCursor(),
            if (active != null) "active" else "idle", streamingSummaryIndices = indices,
            historyTurns = turns, itemsRevision = revision))
    }

    /** Also used before updating status, receipts or quota indicators. */
    fun ended(state: Conversation?, id: String): Boolean =
        state?.turnIndex()?.lastOrNull { it.id == id }?.terminal == true

    fun notification(state: Conversation, method: String, params: JsonObject): Conversation {
        if (params.string("threadId") != state.threadId) return state
        if (!needsBaseline(method)) return applyNotification(state, method, params)
        val turn = params.obj("turn")
        val id = (if (method.startsWith("turn/")) turn.string("id") else params.string("turnId"))
            ?.takeIf { it.isNotBlank() } ?: return state
        val index = state.turnIndex()
        val position = index.indexOfLast { it.id == id }
        val previous = index.getOrNull(position)
        // A late start or delta cannot revive a terminal turn, including an empty failed turn.
        val terminalEvent = method == "turn/completed" || method == "item/completed"
        if (!terminalEvent && previous?.terminal == true) return state
        if (method == "turn/completed" && previous?.terminal == true && turn.array("items").isEmpty() &&
            previous.status == turn.string("status") && (turn.historyError() ?: previous.error) == previous.error) return state
        val result = applyNotification(state, method, params)
        if (result === state || (result.items === state.items && method.startsWith("item/"))) return state
        val header = if (method == "turn/completed") {
            // The notification usually contains no items. It does not invalidate a
            // continuation already loaded by the user on this same subscription.
            val full = turn.string("itemsView") == "full" && turn.array("items").isNotEmpty()
            val known = previous?.takeUnless { full } ?: HistoryTurn(id, "completed", summary = !full)
            known.copy(status = turn.string("status") ?: "completed", error = turn.historyError())
        } else previous ?: HistoryTurn(id, "inProgress", summary = true)
        val late = previous == null && terminalEvent && state.activeTurn != null && state.activeTurn != id
        val turns = when {
            late && index.lastOrNull()?.id == state.activeTurn -> index.dropLast(1) + header + index.last()
            previous == null -> index + header
            previous == header -> index
            else -> index.toMutableList().also { it[position] = header }
        }
        // Avoid regrouping the conversation on the ordinary hot path (one token at a time).
        val ordered = if ((late || previous != null && position < index.lastIndex) && result.items.size > state.items.size) {
            val bodies = result.items.groupBy { it.turnId }
            turns.flatMap { bodies[it.id].orEmpty() }
        } else result.items
        val event = if (method.startsWith("turn/") && result.stateRevision != state.stateRevision)
            result.stateRevision to id else state.lastTurnEvent
        return result.copy(items = ordered, historyTurns = turns, itemsRevision = null, lastTurnEvent = event)
    }

    private fun applyNotification(state: Conversation, method: String, params: JsonObject): Conversation {
        return when (method) {
            "turn/started" -> state.copy(activeTurn = params.obj("turn").string("id"), status = "active", stateRevision = state.stateRevision + 1)
            "turn/completed" -> {
                val turn = params.obj("turn")
                val id = turn.string("id")
                var items = state.items.map { if (it.turnId == id) it.copy(complete = true) else it }
                turn.array("items").forEach { raw -> items = upsert(items, parseItem(raw.jsonObject, id.orEmpty(), true)) }
                val completedKeys = items.filter { it.complete }.mapTo(hashSetOf()) { it.identityKey }
                val indices = if (state.streamingSummaryIndices.isEmpty()) state.streamingSummaryIndices
                else state.streamingSummaryIndices.filterKeys { it !in completedKeys }
                // An older turn finishing must not clear a newer active turn.
                if (state.activeTurn != null && state.activeTurn != id) state.copy(items = items, streamingSummaryIndices = indices)
                else state.copy(items = items, activeTurn = null, status = turn.string("status") ?: "completed",
                    stateRevision = state.stateRevision + 1, streamingSummaryIndices = indices)
            }
            "thread/status/changed" -> state.copy(status = params.obj("status").string("type") ?: state.status,
                stateRevision = state.stateRevision + 1)
            "item/started", "item/completed" -> {
                val raw = params.obj("item")
                val parsed = parseItem(raw, params.string("turnId").orEmpty(), method == "item/completed")
                val items = upsert(state.items, parsed, started = !parsed.complete)
                val key = parsed.identityKey
                val indices = state.streamingSummaryIndices
                val updated = when {
                    parsed.complete -> if (key in indices) indices - key else indices
                    // A delayed start may carry an older summary than the deltas already applied.
                    parsed.kind == "reasoning" && raw.array("summary").isNotEmpty() && items.any { it === parsed } ->
                        indices + (key to raw.array("summary").lastIndex)
                    else -> indices
                }
                state.copy(items = items, streamingSummaryIndices = updated)
            }
            "item/reasoning/summaryPartAdded" -> {
                val id = params.string("itemId") ?: return state
                val turn = params.string("turnId").orEmpty()
                val summaryIndex = (params["summaryIndex"] as? JsonPrimitive)?.intOrNull
                val current = state.items.firstOrNull { it.id == id && it.turnId == turn }
                    ?: TimelineItem(id, turn, "reasoning", "")
                if (current.complete) state else {
                    val previousIndex = state.streamingSummaryIndices[current.identityKey]
                    val needsNewline = summaryIndex != null && summaryIndex > 0 &&
                        previousIndex != summaryIndex &&
                        current.text.isNotEmpty() && !current.text.endsWith('\n')
                    val updated = if (needsNewline) current.copy(text = current.text + "\n") else current
                    val nextIndex = summaryIndex ?: previousIndex
                    val indices = if (nextIndex != null) state.streamingSummaryIndices + (updated.identityKey to nextIndex)
                    else state.streamingSummaryIndices
                    state.copy(items = upsert(state.items, updated), streamingSummaryIndices = indices)
                }
            }
            "item/agentMessage/delta", "item/commandExecution/outputDelta", "item/plan/delta", "item/reasoning/summaryTextDelta" -> {
                val id = params.string("itemId") ?: return state
                val turn = params.string("turnId").orEmpty()
                val kind = when (method) {
                    "item/commandExecution/outputDelta" -> "commandExecution"
                    "item/plan/delta" -> "plan"
                    "item/reasoning/summaryTextDelta" -> "reasoning"
                    else -> "agentMessage"
                }
                val summaryIndex = if (kind == "reasoning") (params["summaryIndex"] as? JsonPrimitive)?.intOrNull else null
                val current = state.items.firstOrNull { it.id == id && it.turnId == turn }
                    ?: TimelineItem(id, turn, kind, "",
                        commandExecution = if (kind == "commandExecution") CommandExecutionDetails() else null)
                if (current.complete) state else {
                    val previousIndex = state.streamingSummaryIndices[current.identityKey]
                    val separator = if (kind == "reasoning" && summaryIndex != null &&
                        previousIndex != null && summaryIndex != previousIndex &&
                        current.text.isNotEmpty() && !current.text.endsWith('\n')) "\n" else ""
                    val updated = current.copy(text = current.text + separator + params.string("delta").orEmpty())
                    val nextIndex = summaryIndex ?: previousIndex
                    val indices = if (kind == "reasoning" && nextIndex != null) {
                        state.streamingSummaryIndices + (updated.identityKey to nextIndex)
                    } else state.streamingSummaryIndices
                    state.copy(items = upsert(state.items, updated), streamingSummaryIndices = indices)
                }
            }
            else -> state
        }
    }

    fun older(current: Conversation, page: Conversation): Conversation = prependHistory(current, page)

    /** Only a verified read on both sides of resume may promote cached summaries to live history. */
    fun canReuse(cached: Conversation, headers: Conversation): Boolean = canReuseSummaries(cached, headers)

    fun canReuse(cached: Conversation, before: Conversation, resumeRevision: String?, after: Conversation): Boolean =
        !resumeRevision.isNullOrBlank() && resumeRevision == cached.itemsRevision &&
            canReuse(cached, before) && canReuse(cached, after) &&
            before.historyTurns.map { it.id } == after.historyTurns.map { it.id }

    /** On reset, [before] is the hydrated cache captured BEFORE thread/resume, [live] includes all
     * intervening events. This keeps pushes received before the first page request identifiable. */
    fun refresh(before: Conversation, live: Conversation, page: Conversation, verified: Boolean = false,
        reset: Boolean = false): Conversation = refreshHistory(before, live, page, verified, reset)

    fun mergeTurnItems(before: Conversation, live: Conversation, turnId: String, page: JsonObject): Conversation =
        mergeHistoryItems(before, live, turnId, page)

    fun mergeOutput(before: Conversation, live: Conversation, turnId: String, itemId: String,
        page: JsonObject): Conversation = mergeHistoryOutput(before, live, turnId, itemId, page)

    private val streamingKinds = setOf("agentMessage", "commandExecution", "plan", "reasoning")

    private fun upsert(items: List<TimelineItem>, item: TimelineItem, started: Boolean = false): List<TimelineItem> {
        val index = items.indexOfFirst { it.identityKey == item.identityKey }
        if (index < 0) return items + item
        val current = items[index]
        if (current.complete && !item.complete) return items
        // A delayed start supplies metadata (e.g. command and cwd), but its
        // initial text can predate the deltas already on screen.
        val updated = if (started && current.kind == item.kind && item.kind in streamingKinds) {
            if (item.text.length > current.text.length && item.text.startsWith(current.text)) item
            else item.copy(text = current.text)
        } else item
        return items.toMutableList().also { it[index] = updated }
    }
}
