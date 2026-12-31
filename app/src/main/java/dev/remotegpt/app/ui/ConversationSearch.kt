package dev.remotegpt.app.ui

import dev.remotegpt.app.R
import dev.remotegpt.client.UserQuestions
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val SEARCH_LIMIT = 80
internal const val MAX_SEARCH_LENGTH = 160

internal data class ConversationHit(
    val key: String, val label: Int, val before: String, val matched: String, val after: String,
    val reply: String? = null,
    // Resolve the event, not a page number: history reconciliation can change its position.
    val executionItem: String? = null,
)

internal data class ConversationHits(val matches: List<ConversationHit>, val more: Boolean)

private fun Char.excerptChar() = if (this == '\n' || this == '\r' || this == '\t') ' ' else this

private fun String.singleLine() = replace('\n', ' ').replace('\r', ' ').replace('\t', ' ')

// Use the same single-line comparison for a search and its later jump. Keep the
// original UTF-16 offsets and avoid copying entire multiline command outputs.
private fun String.matchIndex(needle: String): Int {
    if (' ' !in needle) return indexOf(needle, ignoreCase = true)
    var from = 0
    while (from <= length - needle.length) {
        val start = indexOf(needle.first(), from, ignoreCase = true)
        if (start < 0 || start > length - needle.length) break
        if (needle.indices.all { this[start + it].excerptChar().equals(needle[it], ignoreCase = true) }) return start
        from = start + 1
    }
    return -1
}

private fun String.plainCommandText(): String =
    if (any { (it < ' ' && it != '\n' && it != '\t') || it in '\u007f'..'\u009f' }) cleanCommandOutput(this) else this

/** One excerpt per displayed block, newest first. Never index raw RPC payloads or the duplicate reply actions. */
internal suspend fun searchConversation(rows: List<ConversationRow>, query: String): ConversationHits {
    val trimmed = query.trim()
    if (trimmed.length !in 1..MAX_SEARCH_LENGTH || trimmed.first().isLowSurrogate() || trimmed.last().isHighSurrogate())
        return ConversationHits(emptyList(), false)
    val needle = trimmed.singleLine()
    val hits = ArrayList<ConversationHit>()
    val context = currentCoroutineContext()
    for (row in rows.asReversed()) {
        context.ensureActive()
        fun match(text: String?, label: Int, reply: String? = null): ConversationHit? {
            context.ensureActive()
            if (text.isNullOrEmpty()) return null
            val start = text.matchIndex(needle)
            if (start < 0) return null
            val end = start + needle.length
            var left = (start - 28).coerceAtLeast(0)
            var right = (end + 60).coerceAtMost(text.length)
            if (left > 0 && text[left].isLowSurrogate()) left--
            if (right < text.length && text[right].isLowSurrogate()) right++
            fun part(from: Int, to: Int) = text.substring(from, to).singleLine()
            return ConversationHit(row.key, label,
                (if (left > 0) "…" else "") + part(left, start), part(start, end),
                part(end, right) + (if (right < text.length) "…" else ""), reply)
        }
        val hit = when (row) {
            is ConversationRow.User -> {
                val answers = UserQuestions.parseReply(row.item.text)
                if (answers == null) match(row.item.text, R.string.search_you)
                else answers.replies.firstNotNullOfOrNull {
                    match(it.question, R.string.search_you) ?: match(it.answer, R.string.search_you)
                } ?: match(answers.remainingText, R.string.search_you)
            }
            is ConversationRow.AssistantBlock -> match(row.source, R.string.search_reply, row.item.identityKey)
            is ConversationRow.AssistantFallback -> match(row.item.text, R.string.search_reply, row.item.identityKey)
            is ConversationRow.Question -> row.item.questions.firstNotNullOfOrNull { question ->
                match(question.title, R.string.search_question)
                    ?: question.options.firstNotNullOfOrNull { match(it, R.string.search_question) }
            }
            is ConversationRow.Execution -> row.items.asReversed().firstNotNullOfOrNull { item ->
                context.ensureActive()
                val event = match(item.commandExecution?.command?.plainCommandText(), R.string.ui_command_execution)
                    ?: item.imagePaths.firstNotNullOfOrNull { match(it, R.string.search_execution) }
                    ?: match(item.dynamicToolCall?.displayName, R.string.search_execution)
                    ?: if (item.kind == "commandExecution") {
                        match(item.text.plainCommandText(), R.string.ui_command_output)
                    } else null
                event?.copy(executionItem = item.identityKey)
            }
            is ConversationRow.Files -> row.items.asReversed().firstNotNullOfOrNull { item ->
                item.fileEdits.firstNotNullOfOrNull { match(it.path, R.string.ui_file_changes) }
            }
            is ConversationRow.Image -> row.item.imagePaths.firstNotNullOfOrNull { match(it, R.string.ui_image) }
            is ConversationRow.Reply -> null
        } ?: continue
        if (hits.size >= SEARCH_LIMIT) return ConversationHits(hits, true)
        hits.add(hit)
    }
    return ConversationHits(hits, false)
}

/** Resolve against current rows. Markdown may have finished parsing, or older pages arrived, since the search. */
internal fun ConversationHit.resolve(rows: List<ConversationRow>): Int {
    val exact = rows.indexOfFirst { it.key == key }
    if (executionItem != null) {
        val row = rows.getOrNull(exact) as? ConversationRow.Execution ?: return -1
        return if (row.items.any { it.identityKey == executionItem }) exact else -1
    }
    if (reply == null) return exact
    fun matches(row: ConversationRow) = when (row) {
        is ConversationRow.AssistantBlock -> row.item.identityKey == reply && row.source.matchIndex(matched) >= 0
        is ConversationRow.AssistantFallback -> row.item.identityKey == reply && row.item.text.matchIndex(matched) >= 0
        else -> false
    }
    if (exact >= 0 && matches(rows[exact])) return exact
    val moved = rows.indexOfFirst(::matches)
    if (moved >= 0 || ' ' !in matched || !key.endsWith(":fallback")) return moved

    // A match in the unparsed reply may straddle a paragraph break. Anchor
    // it to the block containing its first character, never to reply actions.
    var start: Int? = null
    var next = 0
    for ((index, row) in rows.withIndex()) {
        if (row !is ConversationRow.AssistantBlock || row.item.identityKey != reply) continue
        val offset = start ?: row.item.text.matchIndex(matched).also { start = it }
        if (offset < 0) return -1
        val from = row.preparsed?.block?.offset ?: row.item.text.indexOf(row.source, next)
        if (from < 0) continue
        next = from + row.source.length
        if (offset in from until next && offset + matched.length > next) return index
    }
    return -1
}
