package dev.remotegpt.app

import dev.remotegpt.client.Conversation
import dev.remotegpt.app.data.payloadChars

/** Budgets inactive history only; active work and unsent drafts must never be discarded. */
internal class ConversationMemoryBudget {
    private val recency = linkedSetOf<String>()
    fun touch(thread: String) { recency.remove(thread); recency.add(thread) }
    fun evictions(conversations: Map<String, Conversation>, pinned: Set<String>, aggressive: Boolean = false): List<String> {
        recency.retainAll(conversations.keys)
        conversations.keys.filterNot { it in recency }.forEach { recency.add(it) }
        val inactive = recency.filter { it !in pinned && conversations[it]?.activeTurn == null }
        var count = inactive.size
        var characters = inactive.sumOf { size(conversations.getValue(it)) }
        return inactive.filter { thread ->
            if (aggressive || count > 8 || characters > 4_000_000L) {
                count--; characters -= size(conversations.getValue(thread)); true
            } else false
        }
    }
    private fun size(c: Conversation) = c.items.sumOf { 128L + it.payloadChars() }
}

/** Bound automatic multi-page reads without removing visible turns. Leave headroom for
 * transport strings, parsed JSON, Markdown spans, Compose and other active workspaces.
 * A user can always request a single page or a single saved output independently. */
internal fun Conversation.withinBulkBudget(maxHeap: Long): Boolean {
    val allowance = (maxHeap / 12).coerceIn(4L shl 20, 24L shl 20)
    var used = historyTurns.size * 160L
    for (item in items) {
        used += 384L + item.payloadChars()
        if (used >= allowance) return false
    }
    return used < allowance
}
