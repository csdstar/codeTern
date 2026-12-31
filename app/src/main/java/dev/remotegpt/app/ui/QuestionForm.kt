package dev.remotegpt.app.ui

import dev.remotegpt.client.UserQuestion
import dev.remotegpt.client.answerValues

internal data class QuestionDraft(
    val selected: String? = null,
    val text: String = "",
    val skipped: Boolean = false,
) {
    fun select(label: String, allowNote: Boolean): QuestionDraft =
        QuestionDraft(label.takeUnless { it == selected }, if (allowNote) text else "")

    fun type(value: String, allowNote: Boolean): QuestionDraft =
        QuestionDraft(selected.takeIf { allowNote }, value)

    fun answer(question: UserQuestion): List<String>? = question.answerValues(selected, text, skipped)
}

/** Local to one request. Only the last page can submit, and an unanswered page is not a skip. */
internal data class QuestionForm(
    val page: String? = null,
    val drafts: Map<String, QuestionDraft> = emptyMap(),
    val collapsed: Boolean = false,
) {
    fun current(questions: List<UserQuestion>) = questions.indexOfFirst { it.id == page }.coerceAtLeast(0)

    fun draft(id: String) = drafts[id] ?: QuestionDraft()

    fun withAnswer(id: String, draft: QuestionDraft) = copy(page = id, drafts = drafts + (id to draft))

    fun response(questions: List<UserQuestion>): Map<String, List<String>>? {
        if (questions.isEmpty()) return null
        val result = linkedMapOf<String, List<String>>()
        for (question in questions) {
            result[question.id] = draft(question.id).answer(question) ?: return null
        }
        return result
    }

    /** The turn can end, or another client can answer, while this device is still editing. */
    fun recoverable(
        questions: List<UserQuestion>, active: List<UserQuestion>, dismissed: Set<String>,
    ): List<Pair<UserQuestion, String>> {
        if (drafts.isEmpty()) return emptyList()
        return questions.mapNotNull { question ->
            if (question.isSecret || question.id in dismissed || active.any { it.id == question.id }) return@mapNotNull null
            val draft = drafts[question.id]?.takeUnless { it.skipped } ?: return@mapNotNull null
            val value = draft.text.takeIf { it.isNotBlank() } ?: draft.selected ?: return@mapNotNull null
            question to value
        }
    }

    /** Save non-secret pages only. Back navigation in the same request can still revisit a secret in memory. */
    fun saved(questions: List<UserQuestion>): List<Any> = buildList {
        add(page.orEmpty())
        add(collapsed)
        var remaining = 32_768
        for (question in questions) {
            if (question.isSecret) continue
            val draft = drafts[question.id] ?: continue
            val size = question.id.length + draft.selected.orEmpty().length + draft.text.length
            if (size > remaining) continue
            remaining -= size
            add(question.id)
            add(draft.selected.orEmpty())
            add(draft.text)
            add(draft.skipped)
        }
    }

    companion object {
        fun restore(values: List<Any>, questions: List<UserQuestion>): QuestionForm {
            val allowed = questions.filterNot { it.isSecret }.associateBy { it.id }
            val drafts = values.drop(2).chunked(4).mapNotNull { part ->
                if (part.size != 4) return@mapNotNull null
                val question = allowed[part[0] as? String] ?: return@mapNotNull null
                val selected = (part[1] as? String)?.takeIf { label -> question.options.any { it.label == label } }
                question.id to QuestionDraft(selected, part[2] as? String ?: "", part[3] == true)
            }.toMap()
            val current = questions.indexOfFirst { it.id == values.firstOrNull() }.coerceAtLeast(0)
            // A secret or oversized answer may not have survived rotation. Never skip it implicitly.
            val page = questions.take(current).firstOrNull { drafts[it.id]?.answer(it) == null }
                ?: questions.getOrNull(current)
            return QuestionForm(page?.id, drafts, values.getOrNull(1) == true)
        }
    }
}

internal fun questionContext(text: String, questions: List<dev.remotegpt.client.AsyncUserQuestion>): String {
    if (text.isBlank()) return ""
    val lines = questions.flatMap { listOf(it.title) + it.options }.map { it.trim() }.toSet()
    val content = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }
    return if (content.all { it in lines || it.replaceFirst(questionBullet, "") in lines }) "" else text
}

private val questionBullet = Regex("""^(?:[-*•]|[0-9]+[.)、])\s+""")
