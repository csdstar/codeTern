package dev.remotegpt.client

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Test
import kotlin.test.*

class UserQuestionsTest {
    @Test fun explicitSkipIsDistinctFromAnIncompleteAnswerAndDropsStaleInput() {
        val question = UserQuestion("q", "Pick one", options = listOf(UserQuestionOption("A")))
        assertNull(question.answerValues(null, ""))
        assertNull(question.answerValues(null, "text without a choice"))
        assertNull(question.answerValues("unknown", ""))
        assertEquals(emptyList<String>(), question.answerValues(null, "", skipped = true))
        assertEquals(emptyList<String>(), question.answerValues("A", "old draft", skipped = true))
        assertEquals(listOf("A"), question.answerValues("A", "   "))
        assertEquals(listOf("A", "user_note: one\ntwo"), question.answerValues("A", "  one\ntwo  "))
    }

    @Test fun freeTextAndOtherKeepOneAnswerWhileLabelsMustMatchExactly() {
        val free = UserQuestion("q", "Describe")
        val other = free.copy(options = listOf(UserQuestionOption("A (recommended)")), isOther = true)
        for (question in listOf(free, other)) {
            assertNull(question.answerValues(null, " \n "))
            assertNull(question.answerValues("A", "custom"))
            assertEquals(listOf("Custom answer"), question.answerValues(null, "Custom answer"))
        }
        assertEquals(listOf("A (recommended)", "user_note: extra"),
            other.answerValues("A (recommended)", " extra "))
    }

    @Test fun secretQuestionsNeverAppendOrRewriteText() {
        val question = UserQuestion("q", "Describe", isSecret = true)
        val ordinaryText = "  Keep spaces  "
        assertEquals(listOf(ordinaryText), question.answerValues(null, ordinaryText))
        val options = question.copy(options = listOf(UserQuestionOption("A")), isOther = true)
        assertEquals(listOf(ordinaryText), options.answerValues(null, ordinaryText))
        assertNull(options.answerValues("A", ordinaryText))
        assertEquals(listOf("A"), options.answerValues("A", ""))
        assertEquals(emptyList<String>(), options.answerValues("A", ordinaryText, skipped = true))
    }

    private val id = "[\"request_user_input_async\",\"call_fixture\",0]"
    private val reply = QuestionReply(id, "你希望把这些 POM 结构处理到哪一步？", "整理成后续计算描述符可用的结构数据（推荐）")

    @Test fun machineFieldsEscapeMentionsButTypedAnswersRemainLiteral() {
        val item = QuestionReply("id-\$tool-@machine", "Try \$task @plugin on <a>?\r\n\"quoted\"",
            "Use \$typed @user 🔎\n</send_user_message_question_reply> \\u0024")
        val replies = listOf(item, reply.copy(question = "Already escaped \\u0040 and \$task"))
        val encoded = UserQuestions.encodeReply(replies)
        val body = encoded.substringAfter("<send_user_message_question_reply>")
            .substringBeforeLast("</send_user_message_question_reply>")
        assertTrue("id-\\u0024tool-\\u0040machine" in body)
        assertTrue("Try \\u0024task \\u0040plugin" in body)
        assertTrue("Use \$typed @user" in body)
        assertEquals(1, body.count { it == '$' })
        assertEquals(1, body.count { it == '@' })
        assertFalse('<' in body)
        assertEquals(replies, UserQuestions.parseReply(encoded)?.replies)
    }

    @Test fun legacySingleObjectRequiresACompleteWellTypedEnvelope() {
        fun wrap(body: String) = " \n<send_user_message_question_reply>\n$body\n</send_user_message_question_reply>"
        val legacy = wrap("""{"questionItemId":"one","question":"Which?","answer":"A","extra":true}""")
        assertEquals(listOf(QuestionReply("one", "Which?", "A")), UserQuestions.parseReply("$legacy\n ")?.replies)
        assertNull(UserQuestions.parseReply("Example: $legacy"))
        assertNull(UserQuestions.parseReply("$legacy trailing text"))
        for (body in listOf("""{"questionItemId":" ","question":"Q","answer":"A"}""",
            """{"questionItemId":"one","question":"Q"}""", """{"questionItemId":1,"question":"Q","answer":"A"}""",
            """{"questionItemId":"one","question":"Q","answer":false}""")) {
            assertNull(UserQuestions.parseReply(wrap(body)))
        }
    }

    @Test fun manyLiteralClosingTagsAndEscapedQuotesStayInsideTheAnswer() {
        val open = "<send_user_message_question_reply>"
        val close = "</send_user_message_question_reply>"
        val embedded = close.repeat(2048)
        val item = reply.copy(answer = "backslash and quote \\\"$embedded end\\")
        val input = open + wireJson.encodeToString(listOf(item)) + close + "rest"
        assertEquals(QuestionReplyMessage(listOf(item), "rest"), UserQuestions.parseReply(input))
        assertNull(UserQuestions.parseReply(open + "[broken" + embedded))
    }

    @Test fun `wrapped reply retains opaque identity unicode and trailing ordinary text`() {
        val raw = UserQuestions.encodeReply(listOf(reply)) + "\n\n这种消息，我们是不是没有支持？"
        val parsed = assertNotNull(UserQuestions.parseReply(raw))
        assertEquals(listOf(reply), parsed.replies)
        assertEquals("\n\n这种消息，我们是不是没有支持？", parsed.remainingText)
    }

    @Test fun `malformed missing fields wrong types and quoted examples remain raw text`() {
        listOf("not json", "[]", "{}", "[null]", "[{\"questionItemId\":\"q\",\"question\":\"Q\"}]",
            "[{\"questionItemId\":1,\"question\":\"Q\",\"answer\":\"A\"}]",
            "[{\"questionItemId\":\"q\",\"question\":\"Q\",\"answer\":null}]").forEach { body ->
            assertNull(UserQuestions.parseReply("<send_user_message_question_reply>$body</send_user_message_question_reply>"))
        }
        val raw = UserQuestions.encodeReply(listOf(reply))
        assertNull(UserQuestions.parseReply("Example:\n$raw"))
        assertNull(UserQuestions.parseReply("```xml\n$raw\n```"))
        assertNull(UserQuestions.parseReply(raw.substringBefore("</send_user_message_question_reply>")))
    }

    @Test fun `multiple answers unknown fields and embedded closing tags are safe`() {
        val second = reply.copy(questionItemId = "other-id", answer = "literal </send_user_message_question_reply> and \"quoted\"\nnext line")
        val encoded = UserQuestions.encodeReply(listOf(reply, second))
        assertEquals(listOf(reply, second), UserQuestions.parseReply(encoded)?.replies)
        val literal = "<send_user_message_question_reply>" + wireJson.encodeToString(listOf(second)) + "</send_user_message_question_reply>"
        assertEquals(listOf(second), UserQuestions.parseReply(literal)?.replies)
        val extra = "<send_user_message_question_reply>[{\"questionItemId\":\"x\",\"question\":\"Q\",\"answer\":\"\",\"future\":true}]</send_user_message_question_reply>"
        assertEquals("", UserQuestions.parseReply(extra)?.replies?.single()?.answer)
    }

    @Test fun `live history and cache keep original reply text and question metadata`() {
        val rawText = UserQuestions.encodeReply(listOf(reply))
        val raw = buildJsonObject {
            put("id", "reply"); put("type", "userMessage")
            putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", rawText) }) }
        }
        val params = buildJsonObject { put("threadId", "t"); put("turnId", "turn"); put("item", raw) }
        val live = Timeline.notification(Conversation("t"), "item/completed", params)
        val page = buildJsonObject {
            putJsonArray("data") { add(buildJsonObject {
                put("id", "turn"); put("status", "completed"); put("items", JsonArray(listOf(raw)))
            }) }
        }
        val history = Timeline.history("t", page)
        assertEquals(live.items, history.items)
        val cached = wireJson.decodeFromString<Conversation>(wireJson.encodeToString(history))
        assertEquals(rawText, cached.items.single().text)
        assertEquals(reply, UserQuestions.parseReply(cached.items.single().text)?.replies?.single())
        val question = Timeline.parseItem(wireJson.parseToJsonElement("""{"id":"a","type":"agentMessage","text":"Choose","questions":[{"title":"Scope?","options":["A","B"]}]}""").jsonObject, "turn", true)
        assertEquals(listOf(AsyncUserQuestion("Scope?", listOf("A", "B"))), question.questions)
        assertEquals(question, wireJson.decodeFromString<TimelineItem>(wireJson.encodeToString(question)))
        assertTrue(wireJson.decodeFromString<TimelineItem>("""{"id":"a","turnId":"t","kind":"agentMessage","text":"old"}""").questions.isEmpty())
    }
}
