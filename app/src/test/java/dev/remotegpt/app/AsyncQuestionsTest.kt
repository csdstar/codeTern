package dev.remotegpt.app

import dev.remotegpt.client.AsyncUserQuestion
import dev.remotegpt.client.Conversation
import dev.remotegpt.client.ServerRequest
import dev.remotegpt.client.QuestionReply
import dev.remotegpt.client.Timeline
import dev.remotegpt.client.TimelineItem
import dev.remotegpt.client.UserQuestionOption
import dev.remotegpt.client.UserQuestions
import dev.remotegpt.client.wireJson
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class AsyncQuestionsTest {
    private val first = AsyncUserQuestion("Pick one?", listOf("A", " ", "B", "A"))
    private val last = AsyncUserQuestion("Why?")
    private val request = TimelineItem("call", "turn", "agentMessage", "", complete = true,
        questions = listOf(first, AsyncUserQuestion("  "), last))
    private val firstId = """["request_user_input_async","call",0]"""
    private val lastId = """["request_user_input_async","call",2]"""

    private fun active(vararg items: TimelineItem) = Conversation("thread", items.toList(), activeTurn = "turn")

    private fun receipt(id: String) = TimelineItem("reply", "turn", "userMessage",
        UserQuestions.encodeReply(listOf(QuestionReply(id, "Pick one?", "A"))), complete = true)

    @Test fun malformedLeadingEntriesDoNotShiftQuestionIds() {
        val json = """{"id":"call","type":"agentMessage","questions":[null,{"title":false},{"title":"Why?"}]}"""
        val item = Timeline.parseItem(wireJson.parseToJsonElement(json).jsonObject, "turn", complete = true)
        val parsed = pendingAsyncQuestions(active(item)).single().questions.single()
        assertEquals(lastId, parsed.id)
        assertEquals("Why?", parsed.question)
    }

    @Test fun onlyAConnectedCurrentWritableQuestionCanBeAnswered() {
        val original = HostWorkspace(connection = ConnectionStatus.ONLINE, selectedThread = "thread",
            drafts = mapOf("thread" to Draft()),
            conversations = mapOf("thread" to active(request)))
        val batch = original.asyncBatches("thread").single()
        assertTrue(original.canAnswerAsync("thread", batch))
        for (ws in listOf(
            original.copy(drafts = emptyMap()),
            original.copy(connection = ConnectionStatus.OFFLINE),
            original.copy(loadingHistory = true),
            original.copy(historySyncingThreads = setOf("thread")),
            original.copy(threadProblems = mapOf("thread" to ThreadProblem("busy", writerConflict = true))),
            original.copy(stoppingTurns = mapOf("thread" to "turn")),
            original.copy(archivingThreads = setOf("thread")),
            original.copy(conversations = mapOf("thread" to active(request, receipt(firstId)))),
            original.copy(conversations = mapOf("thread" to active(request).copy(activeTurn = "new"))),
            original.copy(conversations = mapOf("thread" to active(request).copy(baselineLoaded = false))),
        )) assertFalse(ws.canAnswerAsync("thread", batch))
        assertFalse(original.canAnswerAsync("other", batch))
    }

    @Test fun restoringAnOldSnapshotDoesNotOverwriteAnInFlightAnswerOrAnEditedDraft() {
        val ws = HostWorkspace().installRestoredDraft("thread", Draft("original"))
        val batch = pendingAsyncQuestions(active(request)).single()
        val edited = requireNotNull(ws.drafts.getValue("thread").copy(text = "new").beginAsyncAnswer(batch, "pending"))
        val current = ws.copy(drafts = ws.drafts + ("thread" to edited))
        assertSame(current, current.installRestoredDraft("thread", Draft("old")))
        val another = current.installRestoredDraft("other", Draft("unrelated"))
        assertEquals(edited, another.drafts["thread"])
        assertEquals("unrelated", another.drafts["other"]?.text)
    }

    @Test fun lostAcknowledgementWithOneSkipIsReconciledFromHistoryWithoutLosingTheLock() {
        val batch = pendingAsyncQuestions(active(request)).single()
        val staged = requireNotNull(Draft().beginAsyncAnswer(batch, "local-1", setOf(lastId)))
        val restored = wireJson.decodeFromString<Draft>(wireJson.encodeToString(staged)).restored()
        val delivery = requireNotNull(restored.asyncDelivery(batch))
        assertTrue(delivery.uncertain)
        assertEquals(setOf(firstId), delivery.answeredIds)
        assertEquals(setOf(lastId), delivery.skippedIds)
        val ws = HostWorkspace(drafts = mapOf("thread" to restored), conversations = mapOf("thread" to active(request)))
        assertEquals(batch, ws.asyncBatches("thread").single())
        val delayed = ws.copy(conversations = mapOf("thread" to active(request, receipt(firstId))))
        assertTrue(delayed.asyncBatches("thread").isEmpty())
        assertEquals(delivery, delayed.drafts.getValue("thread").asyncDelivery(batch))
        val unrelated = receipt(firstId).copy(turnId = "other")
        assertEquals(batch, ws.copy(conversations = mapOf("thread" to active(request, unrelated))).asyncBatches("thread").single())
        assertEquals(AsyncDelivery("old"), wireJson.decodeFromString<AsyncDelivery>("""{"clientId":"old"}"""))
    }

    @Test fun partiallyVisibleAnswersDoNotApplyUnconfirmedSkips() {
        val pending = AsyncDelivery("local", uncertain = true, answeredIds = setOf(firstId, "missing"),
            skippedIds = setOf(lastId))
        val remaining = pendingAsyncQuestions(active(request, receipt(firstId)), pending = listOf(pending))
        assertEquals(lastId, remaining.single().questions.single().id)
        val batch = pendingAsyncQuestions(active(request)).single()
        assertThrows(IllegalArgumentException::class.java) { Draft().beginAsyncAnswer(batch, "id", setOf("unknown")) }
    }

    @Test fun aDuplicateLiveRequestMustWinOverAnAsynchronousCard() {
        val rpc = ServerRequest("epoch", JsonPrimitive(4), "item/tool/requestUserInput",
            wireJson.parseToJsonElement("""{"threadId":"thread","itemId":"call","turnId":"turn"}""").jsonObject)
        val active = HostWorkspace(conversations = mapOf("thread" to active(request)),
            pendingQuestions = listOf(PendingQuestions(rpc)))
        assertTrue(active.asyncBatches("thread").isEmpty())
        assertEquals(1, active.copy(pendingQuestions = emptyList()).asyncBatches("thread").size)
    }

    @Test fun uncertainRetryCannotUnlockAnotherCardOrANewerDelivery() {
        val batches = pendingAsyncQuestions(active(request, request.copy(id = "other")))
        val first = batches.first()
        val second = batches.last()
        val staged = requireNotNull(Draft().beginAsyncAnswer(first, "id1"))
        val uncertain = staged.finishAsyncAnswer(first, "id1", AnswerDelivery.UNCERTAIN)
        val sending = requireNotNull(uncertain.beginAsyncAnswer(second, "id2"))
        assertSame(sending, sending.finishAsyncAnswer(first, "id2", AnswerDelivery.REJECTED))
        val after = sending.finishAsyncAnswer(second, "id2", AnswerDelivery.ACCEPTED)
        assertEquals(true, after.asyncDelivery(first)?.uncertain)
        assertNull(after.asyncDelivery(second))
        assertFalse(wireJson.encodeToString(after).contains(first.questions.first().question))
        val next = requireNotNull(after.finishAsyncAnswer(first, "id1", AnswerDelivery.REJECTED).beginAsyncAnswer(first, "next"))
        assertSame(next, next.finishAsyncAnswer(first, "id1", AnswerDelivery.ACCEPTED))
        assertEquals("next", next.asyncDelivery(first)?.clientId)
    }

    @Test fun pendingAnswersLockOnlyTheirOwnCardAndLeaveMessageDraftsUntouched() {
        val batch = pendingAsyncQuestions(active(request)).single()
        val ordinary = Draft("unfinished", model = "chosen", effort = "max",
            queued = listOf(QueuedInput("waiting", MessageInput("next"))))
        val pending = requireNotNull(ordinary.beginAsyncAnswer(batch, "send-1"))
        assertEquals(ordinary.input(), pending.input())
        assertEquals(ordinary.queued, pending.queued)
        assertNull(pending.beginAsyncAnswer(batch, "double"))
        assertSame(pending, pending.finishAsyncAnswer(batch, "stale", AnswerDelivery.REJECTED))
        val stored = wireJson.encodeToString(pending)
        val recovered = wireJson.decodeFromString<Draft>(stored).restored()
        assertEquals(true, recovered.asyncDelivery(batch)?.uncertain)
        assertNull(recovered.beginAsyncAnswer(batch, "double"))
        val unlocked = recovered.finishAsyncAnswer(batch, "send-1", AnswerDelivery.REJECTED)
        assertNotNull(unlocked.beginAsyncAnswer(batch, "verified"))
        val done = pending.finishAsyncAnswer(batch, "send-1", AnswerDelivery.ACCEPTED)
        assertEquals(ordinary.input(), done.input())
        assertEquals(ordinary.queued, done.queued)
        assertNull(done.beginAsyncAnswer(batch, "again"))
        val ws = HostWorkspace(drafts = mapOf("thread" to done), conversations = mapOf("thread" to active(request)))
        assertTrue(ws.asyncBatches("thread").isEmpty())
        assertNotNull(done.beginAsyncAnswer(batch.copy(turnId = "later"), "new"))
        assertNull(wireJson.decodeFromString<Draft>("{}").asyncQuestions)
    }

    @Test fun onlyStructuredQuestionsOfTheActiveTurnAreInteractive() {
        val conversation = active(
            request.copy(id = "past", turnId = "old"),
            request.copy(id = "user", kind = "userMessage"),
            request.copy(id = "broken", failed = true),
            request.copy(id = "  "),
            request.copy(id = "empty", questions = emptyList()),
            request.copy(id = "blank", questions = listOf(AsyncUserQuestion(" "))),
            request, request,
            request.copy(id = "next", complete = false, questions = listOf(last)),
        )
        assertTrue(pendingAsyncQuestions(null).isEmpty())
        assertTrue(pendingAsyncQuestions(conversation.copy(activeTurn = null)).isEmpty())
        assertTrue(pendingAsyncQuestions(conversation.copy(activeTurn = "")).isEmpty())
        val batches = pendingAsyncQuestions(conversation)
        assertEquals(listOf("call", "next"), batches.map { it.itemId })
        assertEquals("turn", batches.first().turnId)
        val questions = batches.first().questions
        assertEquals(listOf(firstId, lastId), questions.map { it.id })
        assertEquals(listOf("Pick one?", "Why?"), questions.map { it.question })
        assertEquals(listOf(UserQuestionOption("A"), UserQuestionOption("B")), questions.first().options)
        assertTrue(questions.last().options.isEmpty())
        assertTrue(questions.all { it.isOther && !it.isSecret })
    }

    @Test fun completingAnItemLeavesItAnswerableButCompletingItsTurnRetiresIt() {
        val raw = """{"type":"agentMessage","id":"call","text":"Pick one?","delivery":"async",
            "questions":[{"title":"Pick one?","options":["A","B"]},null,{"title":"Why?"}]}"""
        val started = wireJson.parseToJsonElement("""{"threadId":"thread","turnId":"turn","item":$raw}""").jsonObject
        val live = Timeline.notification(active(), "item/completed", started)
        val page = wireJson.parseToJsonElement("""{"data":[{"id":"turn","status":"inProgress","items":[$raw]}]}""").jsonObject
        val restored = Timeline.history("thread", page)
        assertEquals(listOf(firstId, lastId), pendingAsyncQuestions(live).single().questions.map { it.id })
        assertEquals(pendingAsyncQuestions(live), pendingAsyncQuestions(restored))
        val done = wireJson.parseToJsonElement("""{"threadId":"thread","turn":{"id":"turn","status":"completed"}}""").jsonObject
        val history = Timeline.notification(restored, "turn/completed", done)
        assertTrue(pendingAsyncQuestions(history).isEmpty())
        assertEquals(restored.items.single().questions, history.items.single().questions)
    }

    @Test fun repliesAndLocalSkipsRemoveOnlyTheirOriginalQuestionIds() {
        val conversation = active(request, receipt(firstId))
        assertEquals(lastId, pendingAsyncQuestions(conversation).single().questions.single().id)
        assertTrue(pendingAsyncQuestions(conversation, setOf(lastId)).isEmpty())
        assertTrue(pendingAsyncQuestions(active(request, receipt("call"))).isEmpty())
        assertTrue(pendingAsyncQuestions(active(request), setOf("call")).isEmpty())
        val example = receipt("call")
        val ignored = active(request, example.copy(kind = "agentMessage"), example.copy(turnId = "old"),
            example.copy(text = "Example:\n" + example.text), example.copy(text = "ordinary"))
        assertEquals(listOf(firstId, lastId), pendingAsyncQuestions(ignored).single().questions.map { it.id })
    }

    @Test fun escapedIdsAndAnswersRoundTripInOriginalOrder() {
        val item = request.copy(id = "a\"b\\c")
        val batch = pendingAsyncQuestions(active(item)).single()
        val (one, two) = batch.questions
        assertEquals("""["request_user_input_async","a\"b\\c",0]""", one.id)
        val custom = "中文 😀\n</send_user_message_question_reply> \"ok\""
        val encoded = requireNotNull(batch.encodeResponse(linkedMapOf(two.id to listOf(custom), one.id to listOf("other"))))
        val response = requireNotNull(UserQuestions.parseReply(encoded))
        assertEquals(listOf(QuestionReply(one.id, one.question, "other"),
            QuestionReply(two.id, two.question, custom)), response.replies)
        assertTrue(pendingAsyncQuestions(active(item, receipt("unused").copy(text = encoded))).isEmpty())
    }

    @Test fun skipsAreNotSentAndInvalidOrIncompleteAnswersAreRejected() {
        val batch = pendingAsyncQuestions(active(request)).single()
        val skipped = mapOf(firstId to emptyList<String>(), lastId to emptyList<String>())
        assertNull(batch.encodeResponse(skipped))
        val partial = requireNotNull(batch.encodeResponse(skipped + (lastId to listOf("Because."))))
        assertEquals(listOf(QuestionReply(lastId, "Why?", "Because.")), UserQuestions.parseReply(partial)?.replies)
        for (invalid in listOf(
            skipped - firstId, skipped + ("extra" to emptyList<String>()), skipped + (lastId to listOf("  ")),
            skipped + (firstId to listOf("A", "user_note: note")),
        )) assertThrows(IllegalArgumentException::class.java) { batch.encodeResponse(invalid) }
    }
}
