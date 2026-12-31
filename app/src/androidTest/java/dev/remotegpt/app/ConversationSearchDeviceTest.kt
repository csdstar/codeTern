package dev.remotegpt.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.remotegpt.app.ui.*
import dev.remotegpt.client.TimelineItem
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ConversationSearchDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun searchOpensTheMatchedExecutionPageAndKeepsItAfterTheHighlightExpires() {
        val events = List(23) { TimelineItem("i$it", "turn", "imageView", "", true, listOf("/frame-$it.png")) }
        val row = ConversationRow.Execution("turn", events, false)
        var searching by mutableStateOf(true)
        var target by mutableStateOf<String?>(null)
        compose.setContent { WorkbenchTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ConversationRowContent(row, {}, "completed", false, true, emptyMap(), emptySet(), {}, null,
                    executionFocus = target)
            }
            if (searching) ConversationSearchSheet(listOf(row), "frame-22", {}, loading = false, onEarlier = null,
                onDismiss = {}, onJump = { target = it.executionItem; searching = false })
        } }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("frame-22.png", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("frame-22.png", substring = true).performClick()
        compose.onNodeWithText("frame-22.png").assertIsDisplayed()
        compose.runOnIdle { target = null }
        compose.onNodeWithText("2 / 2").assertExists()
        compose.onNodeWithText("frame-22.png").assertExists()
        compose.onNodeWithText("frame-0.png").assertDoesNotExist()
    }

    @Test fun searchStaysLocalAndSelectsTheMatchingBlockAfterPrependingHistory() {
        var query by mutableStateOf("")
        val message = TimelineItem("reply", "turn", "agentMessage", "intro\n\naccuracy 95%", complete = true)
        val result = ConversationRow.AssistantBlock(message, "accuracy 95%", 1, false)
        var rows by mutableStateOf<List<ConversationRow>>(listOf(
            ConversationRow.AssistantBlock(message, "intro", 0, false), result,
        ))
        var selected = -1
        compose.setContent { WorkbenchTheme {
            ConversationSearchSheet(rows, query, { query = it }, loading = false, onEarlier = {
                rows = listOf(ConversationRow.User(TimelineItem("q", "previous", "userMessage", "earlier"))) + rows
            }, onDismiss = {}, onJump = { selected = it.resolve(rows) })
        } }
        compose.onNode(hasSetTextAction()).performTextInput("Accuracy")
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("accuracy 95%", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(tr(R.string.ui_load_earlier)).performClick()
        compose.onNodeWithText("accuracy 95%", substring = true).performClick()
        compose.runOnIdle { assertEquals(2, selected) }
    }
}
