package dev.remotegpt.app

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.remotegpt.app.ui.*
import dev.remotegpt.client.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UserQuestionsDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun label(id: Int) = context.getString(id)
    private val scope = UserQuestion("scope", "How far should we go?", "Scope", listOf(
        UserQuestionOption("Structures", "Prepare structure files"),
        UserQuestionOption("Descriptors", "Run calculations"),
    ), isOther = true)
    private val details = UserQuestion("details", "What else should be included?", "Details")
    private val submissions = mutableListOf<Map<String, List<String>>>()
    private val enabled = mutableStateOf(true)

    private fun request(questions: List<UserQuestion> = listOf(scope), epoch: String = "fixture") =
        ServerRequest(epoch, JsonPrimitive(0), "item/tool/requestUserInput", buildJsonObject {
            put("threadId", "t")
            put("turnId", "turn")
            put("itemId", "call")
            put("isBlocking", false)
            put("questions", wireJson.encodeToJsonElement(questions))
        })

    private fun show(questions: List<UserQuestion> = listOf(scope)) {
        val pending = mutableStateOf(PendingQuestions(request(questions)))
        compose.setContent { WorkbenchTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            UserQuestionsCard(pending.value, enabled.value) {
                submissions.add(it)
                pending.value = pending.value.copy(submitted = true)
            }
        } } }
    }

    private fun action(id: Int) = compose.onNodeWithText(label(id)).performScrollTo()
    private fun option(name: String) = compose.onNodeWithText(name).performScrollTo()
    private fun input() = compose.onNode(hasSetTextAction()).performScrollTo()
    private fun assertAnswer(expected: Map<String, List<String>>) {
        compose.runOnIdle { assertEquals(listOf(expected), submissions) }
    }

    @Test fun compactActionsShareARowUntilTheScreenIsTooNarrowOrTextIsLarge() {
        val width = mutableStateOf(352f) // 392 dp handset minus the two timeline margins
        val scale = mutableStateOf(1f)
        val pending = PendingQuestions(request(listOf(details)))
        compose.setContent { WorkbenchTheme("dark") { BoxWithConstraints(Modifier.fillMaxWidth()) {
            CompositionLocalProvider(LocalDensity provides Density(constraints.maxWidth / width.value, scale.value)) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    UserQuestionsCard(pending) { submissions.add(it) }
                }
            }
        } } }
        fun checkLayout(inline: Boolean) {
            val send = action(R.string.ui_question_submit).fetchSemanticsNode().boundsInRoot
            val field = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
            assertTrue(field.width > 0f && send.width > 0f)
            if (inline) {
                assertTrue(field.center.y in send.top..send.bottom)
                assertTrue(field.right <= send.left || field.left >= send.right)
            } else assertTrue(field.bottom <= send.top)
        }
        checkLayout(inline = true)
        compose.runOnIdle { scale.value = 1.5f }
        checkLayout(inline = false)
        compose.runOnIdle { scale.value = 1f; width.value = 280f }
        checkLayout(inline = false)
        compose.runOnIdle { assertTrue(submissions.isEmpty()) }
    }

    @Test fun answerRequiresExplicitSelectionAndDisablesAfterSubmission() {
        show()
        action(R.string.ui_question_nonblocking).assertIsDisplayed()
        action(R.string.ui_question_submit).assertIsNotEnabled()
        option("Structures").performClick()
        action(R.string.ui_question_submit).assertIsEnabled().performClick()
        assertAnswer(mapOf("scope" to listOf("Structures")))
        action(R.string.ui_submitted_waiting_for_server_confirmation).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.ui_question_submit)).assertDoesNotExist()
        option("Descriptors").assertIsNotEnabled()
        compose.onAllNodes(hasText(label(R.string.ui_question_skip)) and isEnabled()).assertCountEquals(0)
    }

    @Test fun secretPageProtectsTheWholeRequestAndReleasesProtectionWhenItLeaves() {
        val pending = mutableStateOf(PendingQuestions(request(listOf(scope, details.copy(isSecret = true)))))
        var screenProtected = false
        compose.setContent {
            CompositionLocalProvider(LocalSecureScreen provides { screenProtected = it }) {
                WorkbenchTheme { UserQuestionsCard(pending.value) {} }
            }
        }
        compose.runOnIdle {
            assertTrue(screenProtected)
            pending.value = PendingQuestions(request(listOf(scope), epoch = "next"))
        }
        compose.runOnIdle { assertFalse(screenProtected) }
    }

    @Test fun customAnswerSurvivesRecreationButSecretAnswerDoesNot() {
        val pending = mutableStateOf(PendingQuestions(request()))
        val restore = StateRestorationTester(compose)
        restore.setContent { WorkbenchTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            UserQuestionsCard(pending.value) { submissions.add(it) }
        } } }
        input().performTextInput("   ")
        action(R.string.ui_question_submit).assertIsNotEnabled()
        val answer = "  Prepare POM structures  "
        input().performTextReplacement(answer)
        restore.emulateSavedInstanceStateRestore()
        action(R.string.ui_question_submit).assertIsEnabled().performClick()
        assertAnswer(mapOf("scope" to listOf(answer)))
        compose.runOnIdle {
            pending.value = PendingQuestions(request(listOf(scope.copy(isSecret = true)), epoch = "temporary"))
        }
        action(R.string.ui_question_submit).assertIsNotEnabled()
        input().performTextInput("Temporary sample text")
        action(R.string.ui_question_submit).assertIsEnabled()
        action(R.string.ui_show_secret).performClick()
        action(R.string.ui_hide_secret).assertIsDisplayed()
        restore.emulateSavedInstanceStateRestore()
        action(R.string.ui_show_secret).assertIsDisplayed()
        action(R.string.ui_question_submit).assertIsNotEnabled()
    }

    @Test fun collapseKeepsChoiceAndTrimmedNoteWithoutSubmitting() {
        show()
        option("Descriptors").performClick()
        input().performTextInput("  Include the summary  ")
        compose.onNodeWithContentDescription(label(R.string.ui_question_collapse)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.ui_question_submit)).assertDoesNotExist()
        compose.runOnIdle { assertTrue(submissions.isEmpty()) }
        compose.onNodeWithContentDescription(label(R.string.ui_question_expand)).performScrollTo().performClick()
        action(R.string.ui_question_submit).assertIsEnabled().performClick()
        assertAnswer(mapOf("scope" to listOf("Descriptors", "user_note: Include the summary")))
    }

    @Test fun skippingTheOnlyQuestionRequiresExplicitConfirmation() {
        show()
        action(R.string.ui_question_skip).performClick()
        val confirm = compose.onNode(hasText(label(R.string.ui_question_confirm_send)) and hasAnyAncestor(isDialog()))
        confirm.assertIsDisplayed()
        compose.runOnIdle { assertTrue(submissions.isEmpty()) }
        confirm.performClick()
        assertAnswer(mapOf("scope" to emptyList()))
    }

    @Test fun disabledCardKeepsDraftButCannotSendOrSkip() {
        show()
        option("Structures").performClick()
        action(R.string.ui_question_submit).assertIsEnabled()
        compose.runOnIdle { enabled.value = false }
        option("Descriptors").assertIsNotEnabled()
        action(R.string.ui_question_submit).assertIsNotEnabled()
        compose.onAllNodes(hasText(label(R.string.ui_question_skip)) and isEnabled()).assertCountEquals(0)
        compose.onAllNodes(hasSetTextAction() and isEnabled()).assertCountEquals(0)
        compose.runOnIdle { assertTrue(submissions.isEmpty()); enabled.value = true }
        action(R.string.ui_question_submit).performClick()
        assertAnswer(mapOf("scope" to listOf("Structures")))
    }

    @Test fun movingBackAndForwardPreservesEachAnswerUntilTheLastQuestion() {
        show(listOf(scope, details))
        action(R.string.ui_question_next).assertIsNotEnabled()
        option("Structures").performClick()
        action(R.string.ui_question_next).performClick()
        compose.onNodeWithText(details.question).performScrollTo().assertIsDisplayed()
        action(R.string.ui_question_submit).assertIsNotEnabled()
        input().performTextInput("Include a short example")
        action(R.string.ui_question_previous).performClick()
        compose.onNodeWithText(scope.question).performScrollTo().assertIsDisplayed()
        action(R.string.ui_question_next).assertIsEnabled().performClick()
        compose.runOnIdle { assertTrue(submissions.isEmpty()) }
        action(R.string.ui_question_submit).assertIsEnabled().performClick()
        assertAnswer(mapOf("scope" to listOf("Structures"), "details" to listOf("Include a short example")))
    }

    @Test fun skippingAnEarlierQuestionDoesNotSubmitOtherQuestions() {
        show(listOf(scope, details))
        action(R.string.ui_question_skip).performClick()
        compose.onNodeWithText(details.question).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertTrue(submissions.isEmpty()) }
        input().performTextInput("Keep the examples")
        action(R.string.ui_question_submit).performClick()
        assertAnswer(mapOf("scope" to emptyList(), "details" to listOf("Keep the examples")))
    }

    @Test fun asyncEntryUsesAnExclusiveFreeformAnswerWithoutSendingAnExtraLabel() {
        var response: Map<String, List<String>>? = null
        compose.setContent { WorkbenchTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            QuestionPanel("async", listOf(scope), blocking = false, enabled = true, submitted = false,
                allowNotes = false, onAnswer = { response = it })
        } } }
        option("Structures").performClick()
        input().performTextInput("My own answer")
        action(R.string.ui_question_submit).performClick()
        compose.runOnIdle { assertEquals(mapOf("scope" to listOf("My own answer")), response) }
    }

    @Test fun endingTheTurnKeepsLocalTextForCopyButDoesNotSendIt() {
        val item = TimelineItem("call", "turn", "agentMessage", "", questions = listOf(AsyncUserQuestion("Pick one")))
        val row = ConversationRow.Question(item)
        val batch = AsyncQuestionBatch(item.id, item.turnId, item.asyncUserQuestions())
        val active = mutableStateOf<AsyncQuestionBatch?>(batch)
        val receipt = mutableStateOf<AsyncQuestionReceipt?>(null)
        val restore = StateRestorationTester(compose)
        restore.setContent { WorkbenchTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            TimelineCard(item, {}, questionContent = {
                AsyncQuestionContent(row, active.value, receipt.value, enabled = true,
                    onEditing = {}, onUnlock = { _, _ -> }, onAnswer = { _, answers -> submissions.add(answers) })
            })
        } } }
        input().performTextInput("still editing")
        compose.runOnIdle { active.value = null }
        compose.onNodeWithText("still editing").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.ui_question_copy_answer)).assertHasClickAction()
        compose.onNodeWithText(label(R.string.ui_question_submit)).assertDoesNotExist()
        restore.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("still editing").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { receipt.value = AsyncQuestionReceipt("turn", setOf(batch.questions.single().id)) }
        compose.onNodeWithText("still editing").assertDoesNotExist()
        compose.runOnIdle { assertTrue(submissions.isEmpty()) }
    }

    @Test fun previousQuestionsHaveNumberedOptionsButNoEditableWidgets() {
        val question = AsyncUserQuestion("Pick one", listOf("First", "Second"))
        compose.setContent { WorkbenchTheme {
            TimelineCard(TimelineItem("q", "previous", "agentMessage", "Pick one", true, questions = listOf(question)), {})
        } }
        compose.onNodeWithText("Pick one").assertIsDisplayed()
        compose.onNodeWithText("1").assertIsDisplayed()
        compose.onNodeWithText("Second").assertIsDisplayed()
        compose.onNodeWithText(label(R.string.ui_question_submit)).assertDoesNotExist()
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
    }

    @Test fun historyShowsQuestionAnswerAndAccompanyingTextWithoutProtocolMarkup() {
        val reply = QuestionReply("[\"request_user_input_async\",\"call_fixture\",0]", "处理到哪一步？", "准备结构数据")
        val raw = UserQuestions.encodeReply(listOf(reply)) + "\n\n还有这段补充说明。"
        compose.setContent { WorkbenchTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            TimelineCard(TimelineItem("reply", "turn", "userMessage", raw, true), {})
        } } }
        compose.onNodeWithText(reply.question).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(reply.answer).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("还有这段补充说明。").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("send_user_message_question_reply", substring = true).assertDoesNotExist()
    }
}
