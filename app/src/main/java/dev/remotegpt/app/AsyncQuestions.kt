package dev.remotegpt.app

import dev.remotegpt.client.Conversation
import dev.remotegpt.client.QuestionReply
import dev.remotegpt.client.TimelineItem
import dev.remotegpt.client.UserQuestion
import dev.remotegpt.client.UserQuestionOption
import dev.remotegpt.client.UserQuestions
import dev.remotegpt.client.string
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray

internal data class AsyncQuestionBatch(val itemId: String, val turnId: String, val questions: List<UserQuestion>)

/** Identifiers address the original positions, before blank or answered pages are filtered out. */
internal fun TimelineItem.asyncUserQuestions(): List<UserQuestion> = questions.mapIndexedNotNull { index, question ->
    if (question.title.isBlank()) return@mapIndexedNotNull null
    val key = buildJsonArray { add("request_user_input_async"); add(id); add(index) }.toString()
    UserQuestion(key, question.title, isOther = true,
        options = question.options.filter { it.isNotBlank() }.distinct().map { UserQuestionOption(it) })
}

/** A completed agent message can still ask questions while its owning turn runs. */
internal fun pendingAsyncQuestions(
    conversation: Conversation?,
    dismissed: Set<String> = emptySet(),
    pending: Collection<AsyncDelivery> = emptyList(),
): List<AsyncQuestionBatch> {
    val turn = conversation?.activeTurn?.takeIf { it.isNotBlank() } ?: return emptyList()
    val requests = conversation.items.filter {
        it.turnId == turn && it.kind == "agentMessage" && !it.failed &&
            it.id.isNotBlank() && it.id !in dismissed && it.questions.isNotEmpty()
    }
    if (requests.isEmpty()) return emptyList()

    // Streaming deltas revisit this function. Avoid decoding receipts from unrelated turns.
    val fromHistory = mutableSetOf<String>()
    for (item in conversation.items) {
        if (item.turnId != turn || item.kind != "userMessage") continue
        UserQuestions.parseReply(item.text)?.replies?.forEach { fromHistory.add(it.questionItemId) }
    }
    val answered = (dismissed + fromHistory).toMutableSet()
    // A response may reach history even if the connection dropped before its ACK. Honor the
    // accompanying local skips only once every answered page is visible. Never infer who sent it.
    for (delivery in pending) {
        if (delivery.answeredIds.isNotEmpty() && fromHistory.containsAll(delivery.answeredIds)) {
            answered.addAll(delivery.skippedIds)
        }
    }
    val seen = mutableSetOf<String>()
    return requests.mapNotNull { item ->
        // A legacy receipt can address the whole message instead of a single question.
        if (item.id in answered || !seen.add(item.id)) return@mapNotNull null
        val questions = item.asyncUserQuestions().filterNot { it.id in answered }
        if (questions.isEmpty()) null else AsyncQuestionBatch(item.id, turn, questions)
    }
}

/** Async answers travel as one ordinary user message. Explicit skips stay local. */
internal fun AsyncQuestionBatch.encodeResponse(answers: Map<String, List<String>>): String? {
    require(questions.isNotEmpty() && answers.size == questions.size && answers.keys == questions.map { it.id }.toSet())
    val replies = questions.mapNotNull { question ->
        val values = answers.getValue(question.id)
        if (values.isEmpty()) return@mapNotNull null
        require(values.size == 1 && values.single().isNotBlank())
        QuestionReply(question.id, question.question, values.single())
    }
    return if (replies.isEmpty()) null else UserQuestions.encodeReply(replies)
}

/** Per thread, one turn only. No answer text or ordinary composer fields enter this receipt. */
@Serializable data class AsyncQuestionReceipt(
    val turnId: String,
    val dismissed: Set<String> = emptySet(),
    val pending: Map<String, AsyncDelivery> = emptyMap(),
)

@Serializable data class AsyncDelivery(
    val clientId: String,
    val uncertain: Boolean = false,
    val answeredIds: Set<String> = emptySet(),
    val skippedIds: Set<String> = emptySet(),
)

internal fun HostWorkspace.asyncBatches(thread: String): List<AsyncQuestionBatch> {
    val conversation = conversations[thread] ?: return emptyList()
    val progress = drafts[thread]?.asyncQuestions?.takeIf { it.turnId == conversation.activeTurn }
    val batches = pendingAsyncQuestions(conversation, progress?.dismissed.orEmpty(), progress?.pending?.values.orEmpty())
    // A live request has its own RPC response channel. Do not offer a second submission surface.
    if (batches.isEmpty() || pendingQuestions.isEmpty()) return batches
    return batches.filterNot { batch ->
        pendingQuestions.any { it.request.threadId == thread && it.request.params.string("itemId") == batch.itemId }
    }
}

internal fun HostWorkspace.canAnswerAsync(thread: String, batch: AsyncQuestionBatch): Boolean {
    if (thread !in drafts || connection != ConnectionStatus.ONLINE || thread in threadProblems || thread in stoppingTurns ||
        thread in historySyncingThreads || thread in archivingThreads || selectedThread == thread && loadingHistory ||
        conversations[thread]?.baselineLoaded != true || threads.any { it.id == thread && it.archived } ||
        selectedSummary?.let { it.id == thread && it.archived } == true) return false
    return batch in asyncBatches(thread)
}

internal fun Draft.asyncDelivery(batch: AsyncQuestionBatch) =
    asyncQuestions?.takeIf { it.turnId == batch.turnId }?.pending?.get(batch.itemId)

internal fun Draft.beginAsyncAnswer(
    batch: AsyncQuestionBatch, clientId: String, skippedIds: Set<String> = emptySet(),
): Draft? {
    val progress = asyncQuestions?.takeIf { it.turnId == batch.turnId } ?: AsyncQuestionReceipt(batch.turnId)
    if (batch.itemId in progress.pending || batch.questions.any { it.id in progress.dismissed }) return null
    val ids = batch.questions.mapTo(mutableSetOf()) { it.id }
    require(ids.containsAll(skippedIds))
    val delivery = AsyncDelivery(clientId, answeredIds = ids - skippedIds, skippedIds = skippedIds.toSet())
    return copy(asyncQuestions = progress.copy(pending = progress.pending + (batch.itemId to delivery)))
}

internal enum class AnswerDelivery { ACCEPTED, REJECTED, UNCERTAIN }

internal fun Draft.finishAsyncAnswer(batch: AsyncQuestionBatch, id: String, delivery: AnswerDelivery): Draft {
    val progress = asyncQuestions ?: return this
    val pending = asyncDelivery(batch)?.takeIf { it.clientId == id } ?: return this
    val next = when (delivery) {
        AnswerDelivery.ACCEPTED -> progress.copy(
            dismissed = progress.dismissed + batch.questions.map { it.id }, pending = progress.pending - batch.itemId)
        AnswerDelivery.REJECTED -> progress.copy(pending = progress.pending - batch.itemId)
        AnswerDelivery.UNCERTAIN -> progress.copy(pending = progress.pending + (batch.itemId to pending.copy(uncertain = true)))
    }
    return copy(asyncQuestions = next)
}
