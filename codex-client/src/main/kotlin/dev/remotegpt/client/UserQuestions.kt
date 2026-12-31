package dev.remotegpt.client

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

@Serializable
data class UserQuestionOption(val label: String, val description: String = "")

@Serializable
data class AsyncUserQuestion(val title: String, val options: List<String> = emptyList())

@Serializable
data class UserQuestion(
    val id: String, val question: String, val header: String = "",
    val options: List<UserQuestionOption> = emptyList(),
    val isOther: Boolean = false, val isSecret: Boolean = false,
)

private const val USER_NOTE_PREFIX = "user_note: "

/** Null means incomplete. Only an explicit skip produces an empty answer array. */
fun UserQuestion.answerValues(selected: String?, text: String, skipped: Boolean = false): List<String>? {
    if (skipped) return emptyList()
    if (selected == null) {
        if (text.isBlank() || (options.isNotEmpty() && !isOther)) return null
        return listOf(text)
    }
    if (selected.isBlank() || options.none { it.label == selected }) return null
    if (text.isBlank()) return listOf(selected)
    if (isSecret) return null
    return listOf(selected, USER_NOTE_PREFIX + text.trim())
}

internal fun UserQuestion.acceptsAnswerValues(values: List<String>): Boolean = when (values.size) {
    0 -> true
    1 -> values[0].isNotBlank() && (options.isEmpty() || isOther || options.any { it.label == values[0] })
    // Reconstruct the canonical pair so a second choice cannot be submitted as a note.
    2 -> values[1].startsWith(USER_NOTE_PREFIX) &&
        answerValues(values[0], values[1].removePrefix(USER_NOTE_PREFIX)) == values
    else -> false
}

/** A reply ID is opaque: keep it intact, including the JSON encoded tuple. */
@Serializable
data class QuestionReply(val questionItemId: String, val question: String, val answer: String)

data class QuestionReplyMessage(val replies: List<QuestionReply>, val remainingText: String)

object UserQuestions {
    private const val OPEN = "<send_user_message_question_reply>"
    private const val CLOSE = "</send_user_message_question_reply>"

    /** Only recognize an envelope at the start; quoted examples stay ordinary text.
     * Keep the original TimelineItem.text for lossless caching and fallback. */
    fun parseReply(text: String): QuestionReplyMessage? {
        val input = text.trimStart()
        if (!input.startsWith(OPEN)) return null
        val end = closingTag(input) ?: return null
        val payload = runCatching { wireJson.parseToJsonElement(input.substring(OPEN.length, end)) }.getOrNull()
        val remaining = input.substring(end + CLOSE.length)
        val entries: List<JsonElement> = when (payload) {
            is JsonArray -> payload
            // The legacy single-object form must occupy the whole message.
            is JsonObject -> if (remaining.isBlank()) listOf(payload) else return null
            else -> return null
        }
        if (entries.isEmpty()) return null
        val replies = entries.map { entry ->
            val obj = entry as? JsonObject ?: return null
            QuestionReply(obj.strictString("questionItemId")?.takeIf { it.isNotBlank() } ?: return null,
                obj.strictString("question") ?: return null,
                obj.strictString("answer") ?: return null)
        }
        return QuestionReplyMessage(replies, remaining)
    }

    // Skip delimiters inside JSON strings in one pass, then parse the payload only once.
    private fun closingTag(input: String): Int? {
        var quoted = false
        var i = OPEN.length
        while (i < input.length) {
            when (input[i]) {
                '\\' -> if (quoted) i++
                '"' -> quoted = !quoted
                '<' -> if (!quoted && input.startsWith(CLOSE, i)) return i
            }
            i++
        }
        return null
    }

    fun encodeReply(replies: List<QuestionReply>): String {
        require(replies.isNotEmpty())
        // Only the user's answer should be able to mention a tool in the raw message.
        fun modelField(value: String) = wireJson.encodeToString(value)
            .replace("$", "\\u0024").replace("@", "\\u0040")
        val body = replies.joinToString(",", "[", "]") { reply ->
            val id = modelField(reply.questionItemId)
            val question = modelField(reply.question)
            val answer = wireJson.encodeToString(reply.answer)
            """{"questionItemId":$id,"question":$question,"answer":$answer}"""
        }.replace("<", "\\u003c")
        return "$OPEN\n$body\n$CLOSE"
    }

    fun parseRequest(params: JsonObject): List<UserQuestion>? = runCatching {
        if (listOf("threadId", "turnId", "itemId").any { params.strictString(it).isNullOrBlank() }) return null
        val entries = params["questions"] as? JsonArray ?: return null
        if (entries.isEmpty()) return null
        val questions = entries.map { entry ->
            val obj = entry as? JsonObject ?: return null
            val options = when (val raw = obj["options"]) {
                null, JsonNull -> emptyList()
                is JsonArray -> raw.map {
                    val option = it as? JsonObject ?: return null
                    UserQuestionOption(option.strictString("label") ?: return null,
                        option.strictString("description") ?: return null)
                }
                else -> return null
            }
            UserQuestion(obj.strictString("id")?.takeIf { it.isNotBlank() } ?: return null,
                obj.strictString("question") ?: return null, obj.strictString("header") ?: return null, options,
                obj["isOther"]?.jsonPrimitive?.boolean ?: false,
                obj["isSecret"]?.jsonPrimitive?.boolean ?: false)
        }
        questions.takeIf { it.map(UserQuestion::id).distinct().size == it.size }
    }.getOrNull()

    private fun JsonObject.strictString(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
}
