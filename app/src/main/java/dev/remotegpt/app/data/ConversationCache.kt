package dev.remotegpt.app.data

import dev.remotegpt.client.Conversation
import dev.remotegpt.client.TimelineItem
import dev.remotegpt.client.wireJson
import kotlinx.serialization.encodeToString

private const val MAX_CACHED_EDITS = 8
private const val MAX_CACHED_TAIL_CHARS = 8_192
private const val CHUNK_PREFIX = "remote-gpt-cache-v3\n"
private const val OLD_CHUNK_PREFIX = "remote-gpt-cache-v2\n"

/** Split serialized data, not Markdown. Cutting the start of a reply can remove
 * fences/table headers and makes the cached answer render differently after reopening. */
internal fun encodeConversationCache(conversation: Conversation): List<String> {
    val compact = compactConversation(conversation)
    return splitCacheText(wireJson.encodeToString(compact)).map { CHUNK_PREFIX + it }
}

private fun String.cacheTail(): String {
    if (length <= MAX_CACHED_TAIL_CHARS) return this
    var start = length - MAX_CACHED_TAIL_CHARS
    // Stay within the UTF-16 budget without leaving half a character for SQLite's UTF-8 encoder.
    if (this[start].isLowSurrogate() && this[start - 1].isHighSurrogate()) start++
    return substring(start)
}

internal const val MAX_CACHE_ITEMS = 64

private fun TimelineItem.forCache(): TimelineItem {
    val body = when (kind) {
        "agentMessage", "userMessage", "plan" -> text
        else -> text.cacheTail()
    }
    if (body === text && imagePaths.size <= 8 && fileEdits.size <= MAX_CACHED_EDITS &&
        fileEdits.none { it.diff.length > MAX_CACHED_TAIL_CHARS }) return this
    return copy(
        text = body,
        imagePaths = imagePaths.take(8),
        fileEditsTruncated = fileEditsTruncated || fileEdits.size > MAX_CACHED_EDITS,
        fileEdits = fileEdits.take(MAX_CACHED_EDITS).map { edit ->
            val diff = edit.diff.cacheTail()
            edit.copy(diff = diff, truncated = edit.truncated || diff.length < edit.diff.length)
        },
        commandExecution = commandExecution?.let {
            it.copy(outputTruncated = it.outputTruncated || body.length < text.length)
        },
    )
}

/** Keep a suffix of entire turns, including empty turns. Only inspect a bounded tail
 * on streaming checkpoints. A single huge turn falls back to its question and last
 * answer, so it can be expanded from the start without fabricating item boundaries. */
internal fun compactConversation(conversation: Conversation): Conversation {
    require(conversation.baselineLoaded) { "Cannot persist a conversation without its body baseline" }
    val items = conversation.items
    val index = conversation.historyTurns
    var turns = index.takeLast(MAX_CACHE_ITEMS)
    var window = items.takeLast(MAX_CACHE_ITEMS)
    val incomplete = mutableSetOf<String>()
    if (window.size < items.size) {
        val cut = items[items.size - window.size - 1].turnId
        if (cut == window.first().turnId) {
            window = window.dropWhile { it.turnId == cut }
            if (window.isEmpty()) {
                val start = items.indexOfLast { it.turnId != cut } + 1
                val turn = items.subList(start, items.size)
                window = listOfNotNull(turn.firstOrNull { it.kind == "userMessage" },
                    turn.lastOrNull { it.kind == "agentMessage" })
                incomplete += cut
            }
        }
        val boundary = turns.indexOfFirst { it.id == cut }
        if (boundary >= 0) turns = turns.drop(if (cut in incomplete) boundary else boundary + 1)
    }
    if (index.size > MAX_CACHE_ITEMS) {
        // Empty turns can consume the whole turn window even with fewer than 64 items.
        val kept = turns.mapTo(mutableSetOf()) { it.id }
        window = window.filter { it.turnId in kept }
    }
    val compact = window.map { item ->
        item.forCache().also { if (it !== item) incomplete += item.turnId }
    }
    val truncated = conversation.historyTruncated || compact.size < items.size || turns.size < index.size
    val cachedTurns = turns.map { turn ->
        // A cursor in the middle of a turn belongs to the old server read. Keep the
        // visible prefix offline but fetch fresh details from the start on reconnect.
        if (turn.nextCursor != null || turn.detailCount != 0) incomplete += turn.id
        if (turn.id in incomplete) turn.copy(summary = true, nextCursor = null, detailCount = 0) else turn
    }
    return conversation.copy(items = compact, historyTurns = cachedTurns, historyTruncated = truncated,
        nextCursor = conversation.nextCursor.takeUnless { truncated },
        itemsRevision = conversation.itemsRevision.takeUnless { truncated || incomplete.isNotEmpty() })
}

internal fun splitCacheText(json: String): List<String> {
    return buildList {
        var start = 0
        while (start < json.length) {
            var end = minOf(start + 32_768, json.length)
            // SQLite stores UTF-8: never split a UTF-16 surrogate pair between rows.
            if (end < json.length && json[end - 1].isHighSurrogate()) end--
            add(json.substring(start, end))
            start = end
        }
    }
}

internal fun decodeConversationCache(chunks: List<String>): Conversation? {
    if (chunks.isEmpty()) return null
    return runCatching {
        if (chunks.first().startsWith(CHUNK_PREFIX) || chunks.first().startsWith(OLD_CHUNK_PREFIX)) {
            val prefix = if (chunks.first().startsWith(CHUNK_PREFIX)) CHUNK_PREFIX else OLD_CHUNK_PREFIX
            require(chunks.all { it.startsWith(prefix) })
            val restored = wireJson.decodeFromString<Conversation>(chunks.joinToString("") { it.removePrefix(prefix) })
            // Old versions did not record whether the 64-item window was truncated.
            if (prefix == OLD_CHUNK_PREFIX || restored.historyTruncated) restored.copy(historyTruncated = true, nextCursor = null) else restored
        } else {
            // Existing installed versions stored one complete Conversation per row.
            chunks.map { wireJson.decodeFromString<Conversation>(it) }.reduce { first, next ->
                first.copy(items = first.items + next.items, activeTurn = next.activeTurn,
                    nextCursor = next.nextCursor, status = next.status)
            }.copy(historyTruncated = true, nextCursor = null)
        }
    }.getOrNull()
}
