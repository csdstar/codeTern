package dev.remotegpt.app

import dev.remotegpt.app.data.payloadChars
import dev.remotegpt.client.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

internal val Conversation.hasKnownTurns: Boolean
    get() = historyTurns.isNotEmpty() || items.isNotEmpty() || activeTurn != null

/** Revalidate a nearby reading position in the same request. A deep scroll or
 * an unknown anchor never turns an automatic reconnect into a bulk download. */
internal fun Conversation.initialPageLimit(readingTurn: String?): Int {
    if (readingTurn == null) return 4
    val index = historyTurns.indexOfLast { it.id == readingTurn }
    if (index < 0) return 4
    val distance = historyTurns.size - index
    return if (distance in 5..16) (distance + 2).coerceAtMost(16) else 4
}

internal data class HistoryPage(
    val body: Conversation, val verified: Boolean = false, val recheckDetails: String? = null,
) {
    fun recoverDetails(polling: Boolean): String? {
        val latest = body.historyTurns.lastOrNull()?.takeIf { it.summary } ?: return null
        return latest.id.takeIf { it == recheckDetails ||
            !polling && latest.status in setOf("inProgress", "failed", "interrupted") }
    }

    fun refresh(before: Conversation, live: Conversation, reset: Boolean): Conversation {
        val merged = Timeline.refresh(before, live, body, verified = verified, reset = reset)
        val last = merged.historyTurns.lastOrNull() ?: return merged
        if (last.id != recheckDetails || last.summary) return merged
        // A stable summary says nothing about newly saved tools. Keep the visible
        // rows, but reopen the detail action so a failed read stays retryable.
        return merged.copy(historyTurns = merged.historyTurns.dropLast(1) + last.copy(summary = true, recheckingDetails = true),
            itemsRevision = null)
    }
}

/** Belongs to exactly one connection. No cursor or subscription proof survives replacement. */
internal class HistoryWindow(private val api: CodexApi) {
    private val synced = mutableMapOf<String, Long>()
    private val proofs = mutableMapOf<String, Conversation>()
    private val prior = mutableMapOf<String, Conversation>()

    fun startAttachment(thread: String, cached: Conversation) {
        invalidate(thread)
        prior[thread] = cached
    }

    fun baseline(thread: String, fallback: Conversation): Conversation = prior[thread] ?: fallback

    fun invalidate(thread: String) {
        prior.remove(thread)
        synced.remove(thread)
        proofs.remove(thread)
    }

    fun clear() {
        prior.clear()
        synced.clear()
        proofs.clear()
    }

    fun sameGeneration(id: String, subscription: Long) = synced[id] == subscription
    fun applied(id: String, subscription: Long) {
        prior.remove(id)
        synced[id] = subscription
    }

    // Check every cached turn used by the viewport, up to the bounded disk window.
    // Small replies cost less to re-read than two extra round trips and two header pages.
    suspend fun beforeResume(cached: Conversation?): Conversation? {
        if (cached == null || cached.itemsRevision.isNullOrBlank() || cached.historyTruncated ||
            cached.activeTurn != null || cached.historyTurns.isEmpty() ||
            cached.historyTurns.takeLast(4).any { !it.summary || it.status != "completed" }) return null
        val size = cached.items.sumOf { it.text.length.toLong() }
        if (size < 8_192 && cached.historyTurns.size <= 4) return null
        return headers(cached.threadId, cached.historyTurns.size.coerceIn(4, 64))?.takeIf {
            Timeline.canReuse(cached, it)
        }
    }

    fun resumed(thread: String, before: Conversation?, revision: String?) {
        proofs.remove(thread)
        if (before != null && revision != null && revision == before.itemsRevision && before.threadId == thread)
            proofs[thread] = before
    }

    private suspend fun headers(thread: String, limit: Int) = try {
        // The optional round trip has a deadline. Parsing an already received page is local work.
        withTimeoutOrNull(2_000) { api.historyHeaders(thread, limit = limit) }
            ?.let { parse(thread, it, summary = true) }
    } catch (e: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        null
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { null } // Optional preflight. Only an authoritative page can replace history.

    suspend fun read(
        cached: Conversation, append: Boolean, observing: Boolean, polling: Boolean, full: Boolean,
        readingTurn: String? = null, reset: Boolean = false,
    ): HistoryPage {
        val id = cached.threadId
        val before = proofs.remove(id)
        if (!append && !observing && before != null && cached.itemsRevision == before.itemsRevision) {
            val after = headers(id, before.historyTurns.size.coerceAtLeast(4))
            if (after != null && Timeline.canReuse(cached, before, before.itemsRevision, after))
                return HistoryPage(after, verified = true)
        }
        val latest = if (append || polling) 4 else cached.initialPageLimit(readingTurn)
        val whole = full && append
        val raw = when {
            whole -> api.history(id, cached.nextCursor, limit = 2)
            observing -> api.savedHistory(id, cached, append, polling, summary = true, latestLimit = latest,
                allowPeek = !reset)
            else -> api.historySummary(id, if (append) cached.nextCursor else null, limit = if (append) 8 else latest,
                allowFullFallback = !polling)
        }
        val page = parse(id, raw, summary = !whole)
        if (!append && !observing && page.historyTurns.isEmpty()) {
            // A shared server can be rolled back by another client. As for savedHistory,
            // never retire the cached body based on a single empty response.
            check(page.nextCursor == null) { "Incomplete empty history page" }
            check(!cached.hasKnownTurns || api.latestTurnStatus(id) == null) { "History changed during rollback" }
        }
        val recheck = if (observing && !append && (!polling || reset)) {
            val previous = cached.historyTurns.lastOrNull()
            page.historyTurns.lastOrNull()?.takeIf { latest ->
                latest.summary && previous != null && previous.id == latest.id &&
                    (!previous.summary || previous.recheckingDetails) &&
                    // The writer may have finished offline. A new connection has no poll stamp.
                    // Use the prior rows only to request one fresh page, never to reuse its cursor.
                    (!reset || latest.status == "completed" && cached.savedCheck(requireTool = true) != null &&
                        page.smallLatestPage(latest.id))
            }?.id
        } else null
        return HistoryPage(page, recheckDetails = recheck)
    }

    private suspend fun parse(id: String, raw: JsonObject, summary: Boolean) = withContext(Dispatchers.Default) {
        Timeline.history(id, raw, summary)
    }
}

/**
 * A second server can report a live writer as interrupted and leave the summary unchanged
 * while tools arrive. Re-read at most one small page on a foreground poll. A manual
 * continuation belongs to the reader, and large turns must not be downloaded on a timer.
 */
internal fun Conversation.savedCheck(requireTool: Boolean = false): DetailRequest.Items? {
    if (!baselineLoaded || historyTruncated) return null
    val last = historyTurns.lastOrNull() ?: return null
    if (last.nextCursor != null || last.detailCount != 0 ||
        last.status != "interrupted" && last.status != "inProgress" && !last.recheckingDetails) return null
    if (!smallLatestPage(last.id, requireTool)) return null
    return DetailRequest.Items(last.id, cursor = null, defer = true, savedCheck = true)
}

private fun Conversation.smallLatestPage(turn: String, requireTool: Boolean = false): Boolean {
    var size = 0L
    var count = 0
    var hasDetails = false
    for (i in items.indices.reversed()) {
        val row = items[i]
        if (row.turnId != turn) break
        if (row.kind != "userMessage" && row.kind != "agentMessage") hasDetails = true
        size += row.payloadChars()
        if (++count > 16 || size > 12 * 1024) return false
    }
    return !requireTool || hasDetails
}

internal class SavedDetailPoll {
    private data class Stamp(val thread: String, val turn: String, val status: String, val lastItem: String?)
    private var previous: Stamp? = null
    private var checked = 0L
    private var interval = 0L
    private var unsupported = false
    fun unsupported() { unsupported = true }

    fun next(current: Conversation, now: Long): DetailRequest.Items? {
        if (unsupported) return null
        val request = current.savedCheck() ?: return null
        val status = current.historyTurns.last().status
        val stamp = Stamp(current.threadId, request.turn, status, current.items.lastOrNull()?.id)
        // One last look when a reply follows a tool. Otherwise completed turns stay manual.
        if (status != "interrupted" && status != "inProgress" &&
            (previous?.thread != stamp.thread || previous?.turn != stamp.turn || previous?.status == status)) return null
        if (stamp == previous && now - checked < interval) return null
        interval = if (stamp != previous) 12_000L else minOf(interval * 2, 60_000L)
        checked = now
        previous = stamp
        return request
    }
}

/** One explicit read. Only identifiers from the selected, synchronized snapshot are accepted. */
internal sealed interface DetailRequest {
    val turn: String
    data class Items(override val turn: String, val cursor: String?, val defer: Boolean,
        val savedCheck: Boolean = false) : DetailRequest
    data class Output(override val turn: String, val item: String) : DetailRequest
}

internal fun Conversation.detailRequest(turn: String, item: String? = null, defer: Boolean = true): DetailRequest? {
    if (!baselineLoaded || historyTruncated) return null
    val header = historyTurns.singleOrNull { it.id == turn } ?: return null
    if (item == null) return if (header.summary) DetailRequest.Items(turn, header.nextCursor, defer) else null
    if (items.none { it.turnId == turn && it.id == item && it.outputDeferred }) return null
    return DetailRequest.Output(turn, item)
}

internal suspend fun CodexApi.readDetail(
    before: Conversation, request: DetailRequest, automatic: Boolean = false,
): JsonObject =
    when (request) {
        is DetailRequest.Items -> turnItems(before.threadId, request.turn, request.cursor, limit = 16,
            deferOutput = request.defer, known = before.takeUnless { automatic })
        is DetailRequest.Output -> readOutput(before.threadId, request.turn, request.item)
    }

internal fun DetailRequest.merge(before: Conversation, live: Conversation, response: JsonObject): Conversation =
    when (this) {
        is DetailRequest.Items -> Timeline.mergeTurnItems(before, live, turn, response)
        is DetailRequest.Output -> Timeline.mergeOutput(before, live, turn, item, response)
    }

/** Most recent first, with exact continuation across interruptions. */
internal fun Conversation.nextDetail(): DetailRequest? {
    val turn = historyTurns.lastOrNull { it.summary }
    if (turn != null) return detailRequest(turn.id, defer = false)
    val missing = items.lastOrNull { it.outputDeferred } ?: return null
    return detailRequest(missing.turnId, missing.id)
}
