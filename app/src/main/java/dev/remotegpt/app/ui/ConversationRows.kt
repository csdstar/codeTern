package dev.remotegpt.app.ui

import dev.remotegpt.client.HistoryTurn
import dev.remotegpt.client.TimelineItem

/** A conversation row is the unit measured by the outer LazyColumn. */
internal sealed interface ConversationRow {
    val key: String
    val contentType: String
    val turnId: String

    data class User(val item: TimelineItem) : ConversationRow {
        override val key = "user:${item.identityKey}"
        override val contentType = "user"
        override val turnId = item.turnId
    }

    data class AssistantBlock(
        val item: TimelineItem,
        val source: String,
        val index: Int,
        val showSync: Boolean,
        val isLastBlock: Boolean = true,
        val preparsed: PreparsedMarkdownBlock? = null,
    ) : ConversationRow {
        override val key = "assistant:${item.identityKey}:$index"
        override val contentType = "assistant-markdown"
        override val turnId = item.turnId
    }

    data class AssistantFallback(val item: TimelineItem, val showSync: Boolean) : ConversationRow {
        override val key = "assistant:${item.identityKey}:fallback"
        override val contentType = "assistant"
        override val turnId = item.turnId
    }

    data class Question(val item: TimelineItem) : ConversationRow {
        override val key = "question:${item.identityKey}"
        override val contentType = "question"
        override val turnId = item.turnId
    }

    data class Execution(
        override val turnId: String,
        val items: List<TimelineItem>,
        val active: Boolean,
        val header: HistoryTurn? = null,
    ) : ConversationRow {
        val imageCount = items.count { it.kind == "imageView" }
        override val key = "execution:$turnId"
        override val contentType = "execution"
    }

    data class Image(val item: TimelineItem) : ConversationRow {
        override val key = "image:${item.identityKey}"
        override val contentType = "image"
        override val turnId = item.turnId
    }

    data class Files(override val turnId: String, val items: List<TimelineItem>) : ConversationRow {
        override val key = "files:$turnId"
        override val contentType = "files"
    }

    data class Reply(override val turnId: String, val item: TimelineItem, val completed: Boolean) : ConversationRow {
        override val key = "reply:$turnId"
        override val contentType = "reply-actions"
    }
}

/**
 * Turns remain the protocol grouping, while rows become the rendering grouping.
 * Assistant messages are deliberately emitted in their original order. Tool
 * events stay in one compact execution row, so progress text never disappears
 * when a later assistant message arrives.
 */
internal fun buildConversationRows(
    turns: List<Map.Entry<String, List<TimelineItem>>>,
    markdownBlocks: Map<String, List<String>>,
    activeTurn: String?,
    completedTurn: String?,
    turnStatus: String?,
): List<ConversationRow> = buildConversationRowsFromPreparsed(
    turns = turns,
    markdownBlocks = markdownBlocks.mapValues { (_, blocks) -> blocks.map { source -> source to null } },
    activeTurn = activeTurn,
    completedTurn = completedTurn,
    turnStatus = turnStatus,
)

internal fun buildConversationRowsWithAst(
    turns: List<Map.Entry<String, List<TimelineItem>>>,
    markdownBlocks: Map<String, List<PreparsedMarkdownBlock>>,
    activeTurn: String?,
    completedTurn: String?,
    turnStatus: String?,
): List<ConversationRow> = buildConversationRowsFromPreparsed(
    turns = turns,
    markdownBlocks = markdownBlocks.mapValues { (_, blocks) -> blocks.map { preparsed -> preparsed.block.source to preparsed } },
    activeTurn = activeTurn,
    completedTurn = completedTurn,
    turnStatus = turnStatus,
)

private fun buildConversationRowsFromPreparsed(
    turns: List<Map.Entry<String, List<TimelineItem>>>,
    markdownBlocks: Map<String, List<Pair<String, PreparsedMarkdownBlock?>>>,
    activeTurn: String?,
    completedTurn: String?,
    turnStatus: String?,
): List<ConversationRow> = buildList {
    turns.forEach { (turnId, items) ->
        items.filter { it.kind == "userMessage" }.forEach { add(ConversationRow.User(it)) }

        items.filter { it.kind != "userMessage" && it.questions.isNotEmpty() }
            .forEach { add(ConversationRow.Question(it)) }

        val steps = items.filter {
            it.kind != "userMessage" && it.kind != "agentMessage" && it.kind != "plan" &&
                it.kind != "fileChange" && it.kind != "imageGeneration" && it.questions.isEmpty()
        }
        val active = activeTurn == turnId
        val answer = items.lastOrNull { (it.kind == "agentMessage" || it.kind == "plan") && it.questions.isEmpty() }
        fun emitAssistant(item: TimelineItem) {
            val showSync = item === answer && steps.isEmpty() && !active
            val blocks = markdownBlocks[item.identityKey]
            if (blocks.isNullOrEmpty()) add(ConversationRow.AssistantFallback(item, showSync))
            else blocks.forEachIndexed { index, (source, preparsed) ->
                add(ConversationRow.AssistantBlock(item, source, index, showSync,
                    isLastBlock = index == blocks.lastIndex, preparsed = preparsed))
            }
        }
        // Anchor the disclosure at the first call. Appending tools must not move it
        // across already visible progress messages or discard its saved state.
        val firstStep = steps.firstOrNull()
        items.forEach { item ->
            when {
                item === firstStep -> add(ConversationRow.Execution(turnId, steps, active))
                (item.kind == "agentMessage" || item.kind == "plan") && item.questions.isEmpty() -> emitAssistant(item)
            }
        }
        if (active && steps.isEmpty()) add(ConversationRow.Execution(turnId, steps, active))
        items.filter { it.kind == "imageGeneration" }.forEach { add(ConversationRow.Image(it)) }
        val files = items.filter { it.kind == "fileChange" }
        if (files.isNotEmpty()) add(ConversationRow.Files(turnId, files))

        // Reply actions belong to the final complete assistant message or proposed plan.
        if (answer?.complete == true && !active) {
            add(ConversationRow.Reply(turnId, answer, completed = turnStatus == "completed" && completedTurn == turnId))
        }
    }
}

/** Keep placeholders in the same row model used for search, selection and pending-card offsets.
 * A turn with no summary items must remain discoverable, including failed and tool-only turns. */
internal fun List<ConversationRow>.withHistoryControls(
    headers: List<HistoryTurn>, streaming: String?, unconfirmed: String? = null,
): List<ConversationRow> {
    if (headers.isEmpty()) return this
    val groups = groupBy { it.turnId }.toMutableMap()
    return buildList {
        for (raw in headers) {
            val id = raw.id
            // Only adjust the presentation. Keep the original status for paging and reconciliation.
            val header = if (id == unconfirmed) raw.copy(status = "unknown") else raw
            val group = groups.remove(id).orEmpty()
            val hasExecution = group.any { it is ConversationRow.Execution }
            val needsControl = header.summary || header.error != null ||
                header.status == "failed" || header.status == "interrupted" || (id == unconfirmed && hasExecution) || group.isEmpty()
            if (!needsControl) {
                addAll(group)
            } else if (hasExecution) {
                group.forEach { add(if (it is ConversationRow.Execution) it.copy(header = header) else it) }
            } else {
                val prompts = group.takeWhile { it is ConversationRow.User }
                addAll(prompts)
                add(ConversationRow.Execution(id, emptyList(), id == streaming, header))
                addAll(group.drop(prompts.size))
            }
        }
        groups.values.forEach { addAll(it) }
    }
}
