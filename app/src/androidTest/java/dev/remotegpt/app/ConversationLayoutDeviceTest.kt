package dev.remotegpt.app

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.remotegpt.app.ui.*
import dev.remotegpt.client.ModelOption
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ConversationLayoutDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun longReplySharesACompleteFileWithoutOversizedIntentExtras() = runBlocking {
        val text = "中文 Markdown **bold** 😀\n".repeat(5_000)
        val intent = replyShareIntent(context, text)
        assertNull(intent.getStringExtra(android.content.Intent.EXTRA_TEXT))
        val uri = intent.clipData!!.getItemAt(0).uri
        try {
            assertEquals(text, context.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() })
            assertTrue(intent.flags and android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        } finally { context.contentResolver.delete(uri, null, null) }
        Unit
    }

    @Test fun fileSummaryExpandsAndCopiesOnlyTheAnswer() {
        val items = referenceConversation()
        compose.setContent { WorkbenchTheme { Column(Modifier.width(360.dp).verticalScroll(rememberScrollState()).padding(20.dp)) { TurnContent(items, false, {}) } } }
        compose.onNodeWithText("Components.kt").assertExists()
        compose.onNodeWithText("docs/ui-design.md").assertDoesNotExist()
        val fullPath = "app/src/main/java/dev/remotegpt/app/ui/Components.kt"
        compose.onNodeWithText(fullPath).assertDoesNotExist()
        compose.onNodeWithText("Components.kt").performScrollTo().performClick()
        compose.onNodeWithText(fullPath).assertExists()
        compose.onNodeWithText(context.resources.getQuantityString(R.plurals.chat_more_files, 2, 2)).performScrollTo().performClick()
        compose.onNodeWithText("ui-design.md").assertExists()
        compose.onNodeWithContentDescription(context.getString(R.string.chat_copy_reply)).performScrollTo().performClick()
        compose.runOnIdle {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            assertEquals(items.first { it.id == "answer" }.text, clipboard.primaryClip?.getItemAt(0)?.text.toString())
        }
    }

    private fun optionsButton(model: String, effort: String) = compose.onNodeWithContentDescription(
        context.getString(R.string.ui_message_options_current, model, effort))

    private fun sliderAt(effort: String) = compose.onNodeWithContentDescription(context.getString(R.string.ui_reasoning_level))
        .assertIsDisplayed().assertIsEnabled()
        .assert(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
        .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, effort))

    // Material expands the slider's semantics bounds beyond its draggable track.
    // Start on the track, not at the outer edge of the accessibility bounds.
    private fun SemanticsNodeInteraction.dragToEnd(high: Boolean) = performTouchInput {
        val inset = width * .07f
        if (high) swipeRight(startX = inset, endX = width - inset)
        else swipeLeft(startX = width - inset, endX = inset)
    }

    private fun pickModel(name: String) {
        val list = compose.onNodeWithTag("model-reasoning-list")
        list.performScrollToNode(hasText(name))
        compose.onNodeWithText(name).performClick()
        list.performScrollToIndex(0)
    }

    private fun closeOptions() {
        compose.onNodeWithText(context.getString(R.string.ui_done)).performClick()
        compose.onNodeWithText(context.getString(R.string.ui_message_options)).assertDoesNotExist()
    }

    @Test fun aStoppingTurnDisablesBothSteeringAndQueueing() {
        var stopping by mutableStateOf(false)
        compose.setContent { WorkbenchTheme {
            MessageComposer(Draft(text = "follow-up"), emptyList(), null, true, false,
                onText = {}, onRemoveAttachment = {}, onModel = {}, onImage = {}, onFile = {}, onCamera = {},
                onSend = {}, running = true, stopping = stopping, modifier = Modifier.width(320.dp))
        } }
        val steer = compose.onNodeWithContentDescription(context.getString(R.string.ui_steer_task))
        val queue = compose.onNodeWithContentDescription(context.getString(R.string.ui_queue_message))
        steer.assertIsEnabled()
        queue.assertIsEnabled()
        compose.runOnIdle { stopping = true }
        steer.assertIsNotEnabled()
        queue.assertIsNotEnabled()
    }

    @Test fun compactComposerKeepsModelEffortUploadAndStopControls() {
        var draft by mutableStateOf(Draft())
        var running by mutableStateOf(false)
        var sends = 0
        var stops = 0
        val options = listOf(ModelOption("main", "Main model", listOf("medium", "high"), "high", true),
            ModelOption("fast", "Fast model", listOf("low", "high"), "low", false))
        compose.setContent { WorkbenchTheme {
            MessageComposer(draft, options.map { it.id to it.name }, draft.model, true, false,
                onText = { draft = draft.copy(text = it) }, onRemoveAttachment = {},
                onModel = { draft = draft.copy(model = it, effort = null) },
                onImage = {}, onFile = {}, onCamera = {}, onSend = { sends++ },
                running = running, onStop = { stops++ }, modifier = Modifier.width(320.dp),
                modelOptions = options, effort = draft.effort, onEffort = { draft = draft.copy(effort = it) })
        } }
        optionsButton("Main model", "high").assertIsDisplayed().performClick()
        compose.onNodeWithText(context.getString(R.string.ui_message_options)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.ui_reasoning_level)).assertIsDisplayed()
        sliderAt("high")
        pickModel("Fast model")
        compose.runOnIdle { assertEquals("fast", draft.model) }
        compose.onNodeWithText(context.getString(R.string.ui_message_options)).assertIsDisplayed()
        sliderAt("low").dragToEnd(high = true)
        compose.runOnIdle { assertEquals("high", draft.effort) }
        sliderAt("high").dragToEnd(high = false)
        compose.runOnIdle { assertEquals("low", draft.effort) }
        sliderAt("low").dragToEnd(high = true)
        sliderAt("high").performSemanticsAction(SemanticsActions.SetProgress) { set -> set(.95f) }
        sliderAt("low").performSemanticsAction(SemanticsActions.SetProgress) { set -> set(.05f) }
        sliderAt("high")
        closeOptions()
        optionsButton("Fast model", "high").assertIsDisplayed()
        compose.onNodeWithContentDescription(context.getString(R.string.ui_message_input)).performTextInput("Follow up")
        compose.onNodeWithContentDescription(context.getString(R.string.ui_send_message)).assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, sends); draft = draft.copy(attachments = listOf(Attachment("a", "pending.png", state = "uploading"))) }
        compose.onNodeWithContentDescription(context.getString(R.string.ui_send_message)).assertIsNotEnabled()
        compose.runOnIdle { running = true }
        compose.onNodeWithContentDescription(context.getString(R.string.ui_stop_task)).assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, stops) }
    }

    @Test fun regularWidthComposerExposesCustomEffortNamesAndAppliesChangesImmediately() {
        val option = ModelOption("research-id", "Research model", listOf("quick", "balanced", "thorough"), "quick", true)
        var draft by mutableStateOf(Draft(model = option.id))
        compose.setContent { WorkbenchTheme {
            // Exercise a 480 dp composer even when the test host is a narrow phone.
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                CompositionLocalProvider(LocalDensity provides Density(constraints.maxWidth / 480f, 1f)) {
                    MessageComposer(draft, listOf(option.id to option.name), draft.model, true, false,
                        onText = {}, onRemoveAttachment = {}, onModel = {}, onImage = {}, onFile = {}, onCamera = {}, onSend = {},
                        modelOptions = listOf(option), effort = draft.effort, onEffort = { draft = draft.copy(effort = it) })
                }
            }
        } }
        optionsButton("Research model", "quick").assertIsDisplayed().performClick()
        compose.onNodeWithText(context.getString(R.string.ui_message_options)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.ui_reasoning_level)).assertIsDisplayed()
        val slider = sliderAt("quick")
        val range = slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].range
        slider.performSemanticsAction(SemanticsActions.SetProgress) { set -> set((range.start + range.endInclusive) / 2f) }
        compose.runOnIdle { assertEquals("balanced", draft.effort) }
        sliderAt("balanced")
        closeOptions()
        optionsButton("Research model", "balanced").assertIsDisplayed().performClick()
        sliderAt("balanced")
        closeOptions()
    }

    @Test fun englishLevelsResetToTheChosenModelThenReturnToTheSession() {
        val options = listOf(
            ModelOption("lab-a", "Lab", listOf("low", "xhigh", "max", "persistent"), "xhigh", true),
            ModelOption("lab-b", "Lab", listOf("low", "max"), "max", false),
        )
        var draft by mutableStateOf(Draft(model = "lab-a", effort = "persistent"))
        compose.setContent { WorkbenchTheme {
            MessageComposer(draft, options.map { it.id to it.name }, draft.model, true, false,
                onText = {}, onRemoveAttachment = {}, onModel = { draft = draft.copy(model = it, effort = null) },
                onImage = {}, onFile = {}, onCamera = {}, onSend = {}, modelOptions = options,
                effort = draft.effort, onEffort = { draft = draft.copy(effort = it) })
        } }
        optionsButton("Lab", "persistent").performClick()
        sliderAt("persistent").dragToEnd(high = false)
        sliderAt("low").dragToEnd(high = true)
        sliderAt("persistent")
        compose.onNodeWithText(context.getString(R.string.ui_reset_effort)).performClick()
        sliderAt("xhigh")
        pickModel("lab-b")
        sliderAt("max")
        pickModel(context.getString(R.string.ui_use_session_settings))
        sliderAt("xhigh")
        closeOptions()
        compose.runOnIdle { assertNull(draft.model); assertNull(draft.effort) }
    }

    @Test fun fixedAndUnavailableEffortsDoNotExposeAnAdjustableControl() {
        val options = listOf(
            ModelOption("fixed", "Fixed model", listOf("standard"), "standard", true),
            ModelOption("basic", "Basic model", emptyList(), null, false),
        )
        var draft by mutableStateOf(Draft(model = "fixed"))
        compose.setContent { WorkbenchTheme {
            MessageComposer(draft, options.map { it.id to it.name }, draft.model, true, false,
                onText = {}, onRemoveAttachment = {}, onModel = { draft = draft.copy(model = it, effort = null) },
                onImage = {}, onFile = {}, onCamera = {}, onSend = {}, modelOptions = options)
        } }
        optionsButton("Fixed model", "standard").performClick()
        compose.onNodeWithText(context.getString(R.string.ui_reasoning_level)).assertExists()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress)).assertDoesNotExist()
        pickModel("Basic model")
        compose.runOnIdle { assertEquals("basic", draft.model) }
        compose.onNodeWithText(context.getString(R.string.ui_message_options)).assertIsDisplayed()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress)).assertDoesNotExist()
        closeOptions()
        optionsButton("Basic model", "default").assertIsDisplayed()
    }
}
