package dev.remotegpt.app.ui

import dev.remotegpt.client.AsyncUserQuestion
import dev.remotegpt.client.UserQuestion
import dev.remotegpt.client.UserQuestionOption
import org.junit.Assert.*
import org.junit.Test

class QuestionFormTest {
    private val options = listOf(UserQuestionOption("first"), UserQuestionOption("second"))
    private val pick = UserQuestion("pick", "Which?", options = options, isOther = true)
    private val explain = UserQuestion("details", "Why?")
    private val questions = listOf(pick, explain)

    @Test fun localRecoveryOnlyShowsClosedUnconfirmedNonSecretAnswersInQuestionOrder() {
        val secret = UserQuestion("private", "Private", isSecret = true)
        val form = QuestionForm()
            .withAnswer("private", QuestionDraft(text = "not for history"))
            .withAnswer("details", QuestionDraft(text = "  line 1\nline 2  "))
            .withAnswer("pick", QuestionDraft(selected = "second"))
        val all = questions + secret
        val expected = listOf(pick to "second", explain to "  line 1\nline 2  ")
        assertEquals(expected, form.recoverable(all, emptyList(), emptySet()))
        assertEquals(expected.drop(1), form.recoverable(all, listOf(pick), emptySet()))
        assertEquals(expected.take(1), form.recoverable(all, emptyList(), setOf("details")))
        assertTrue(form.recoverable(all, listOf(pick), setOf("details")).isEmpty())
        val skipped = form.withAnswer("details", QuestionDraft(text = "intentional skip", skipped = true))
        assertTrue(skipped.recoverable(all, listOf(pick), emptySet()).isEmpty())
        assertEquals(expected, QuestionForm.restore(form.saved(all), all).recoverable(all, emptyList(), emptySet()))
    }

    @Test fun noImplicitAnswerAndNoMissingPages() {
        assertNull(QuestionForm().response(questions))
        val first = QuestionForm().withAnswer("pick", QuestionDraft().select("second", allowNote = true))
        assertNull(first.response(questions))
        val both = first.withAnswer("details", QuestionDraft(text = "more"))
        assertEquals(mapOf("pick" to listOf("second"), "details" to listOf("more")), both.response(questions))
        assertEquals(both.response(questions), both.copy(collapsed = true).response(questions))
        assertEquals(1, both.current(questions))
        assertEquals(0, both.copy(page = "pick").current(questions))
    }

    @Test fun skippingIsExplicitAndEditingAgainRevokesIt() {
        val first = QuestionDraft(selected = "first", skipped = true)
        val form = QuestionForm().withAnswer("pick", first).withAnswer("details", QuestionDraft(text = "why"))
        assertEquals(emptyList<String>(), form.response(questions)?.get("pick"))
        val edited = first.type(" note ", allowNote = true)
        assertEquals(listOf("first", "user_note: note"), form.withAnswer("pick", edited).response(questions)?.get("pick"))
        assertNull(edited.select("first", allowNote = true).type(" ", allowNote = true).answer(pick))
    }

    @Test fun asynchronousChoicesDoNotSendASecondStringOrAStaleChoice() {
        val typed = QuestionDraft(selected = "first").type("other", allowNote = false)
        assertEquals(listOf("other"), typed.answer(pick))
        val selected = typed.select("second", allowNote = false)
        assertEquals(listOf("second"), selected.answer(pick))
        assertNull(selected.select("second", allowNote = false).answer(pick))
        assertNull(typed.answer(pick.copy(isOther = false)))
    }

    @Test fun savedPagesDoNotContainSecretChoicesOrTextAndReturnToTheFirstMissingPage() {
        val prompt = explain.copy(id = "hidden", isSecret = true)
        val pages = listOf(pick, prompt, explain)
        val answered = QuestionForm().withAnswer(pick.id, QuestionDraft(selected = "first"))
            .withAnswer(prompt.id, QuestionDraft(text = "ephemeral sample")).withAnswer(explain.id, QuestionDraft(text = "detail"))
            .copy(collapsed = true)
        val saved = answered.saved(pages)
        assertFalse(saved.contains("ephemeral sample"))
        val restored = QuestionForm.restore(saved, pages)
        assertEquals(1, restored.current(pages))
        assertEquals("detail", restored.draft(explain.id).text)
        assertEquals("first", restored.draft(pick.id).selected)
        assertEquals(QuestionDraft(), restored.draft(prompt.id))
        assertTrue(restored.collapsed)
        assertNull(restored.response(pages))
        val hidden = pick.copy(isSecret = true)
        assertFalse(answered.saved(listOf(hidden)).contains("first"))
        assertNull(QuestionForm.restore(saved, listOf(hidden)).draft(pick.id).selected)
    }

    @Test fun invalidatedOptionsAndOversizeAnswersCannotSurviveAsUnexpectedChoices() {
        val first = QuestionForm().withAnswer("pick", QuestionDraft(selected = "second"))
            .withAnswer("details", QuestionDraft(text = "x".repeat(40_000)))
        val changed = questions.map { it.copy(options = it.options.take(1)) }
        val restored = QuestionForm.restore(first.saved(questions), changed)
        assertEquals(0, restored.current(changed))
        assertNull(restored.response(changed))
        assertEquals("", restored.draft("details").text)
    }

    @Test fun repeatedQuestionTextIsRemovedOnlyWhenNoOtherContextIsPresent() {
        val questions = listOf(AsyncUserQuestion("Where?", listOf("A", "B")))
        assertEquals("", questionContext("Where?\n1. A\n2. B", questions))
        assertEquals("", questionContext("Where?", questions))
        val extra = "Keep this context.\nWhere?\n- A\n- B"
        assertEquals(extra, questionContext(extra, questions))
    }
}
