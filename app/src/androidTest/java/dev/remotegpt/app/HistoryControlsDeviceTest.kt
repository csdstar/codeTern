package dev.remotegpt.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.remotegpt.app.ui.*
import dev.remotegpt.client.CommandExecutionDetails
import dev.remotegpt.client.HistoryTurn
import dev.remotegpt.client.TimelineItem
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the actual disclosure, command cards and pager. The only remote boundary is a read callback. */
@RunWith(AndroidJUnit4::class)
class HistoryControlsDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val turn = HistoryTurn("turn", "completed", summary = true)
    private val command = TimelineItem("cmd", turn.id, "commandExecution", "", complete = true,
        executionStatus = "completed", commandExecution = CommandExecutionDetails("echo result", exitCode = 0),
        outputDeferred = true)
    private var headers by mutableStateOf(listOf(turn))
    private var items by mutableStateOf(emptyList<TimelineItem>())
    private var connected by mutableStateOf(true)
    private var available by mutableStateOf(true)
    private var loading by mutableStateOf<String?>(null)
    private val requests = mutableListOf<Pair<String, String?>>()

    private fun showHistory() {
        compose.setContent {
            WorkbenchTheme("dark") {
                val rows = buildConversationRows(items.groupBy { it.turnId }.entries.toList(), emptyMap(), null, null, null)
                    .withHistoryControls(headers, streaming = null)
                val actions = HistoryActions(connected && available, loading) { id, output ->
                    requests.add(id to output)
                    loading = id
                }
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    rows.forEach { row ->
                        key(row.key) {
                            ConversationRowContent(row, {}, null, false, connected, emptyMap(), emptySet(), {}, null,
                                history = actions)
                        }
                    }
                }
            }
        }
    }

    private fun button(label: Int) = compose.onNodeWithText(tr(label))

    @Test fun oneTapLoadsToolOnlyTurnAndPreservesTheDisclosureAcrossItemPages() {
        showHistory()
        button(R.string.history_details).assertIsDisplayed().performClick()
        button(R.string.history_fetching).assertIsNotEnabled().performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(listOf(turn.id to null), requests)
            items = listOf(command)
            headers = listOf(turn.copy(nextCursor = "more", detailCount = 1))
            loading = null
        }
        // The same execution row should now be open without an extra disclosure tap.
        button(R.string.ui_command_execution).assertIsDisplayed()
        button(R.string.history_more).performClick()
        compose.runOnIdle {
            assertEquals(listOf(turn.id to null, turn.id to null), requests)
            items = items + command.copy(id = "cmd-2")
            headers = listOf(turn.copy(summary = false))
            loading = null
        }
        button(R.string.history_more).assertDoesNotExist()
        compose.onAllNodesWithText(tr(R.string.ui_command_execution)).assertCountEquals(2)
        compose.onNodeWithText(trq(R.plurals.ui_commands_run_count, 2)).performClick()
        button(R.string.ui_command_execution).assertDoesNotExist()
        compose.runOnIdle { connected = false }
        button(R.string.ui_command_execution).assertDoesNotExist()
        compose.onNodeWithText(trq(R.plurals.ui_commands_run_count, 2)).performClick()
        compose.onAllNodesWithText(tr(R.string.ui_command_execution)).assertCountEquals(2)
        compose.runOnIdle { assertEquals(2, requests.size) }
    }

    @Test fun deferredOutputStaysLocalUntilRequestedAndReplacesOnlyThePlaceholder() {
        headers = listOf(turn.copy(summary = false))
        items = listOf(command)
        available = false
        showHistory()
        compose.onNodeWithText(trq(R.plurals.ui_commands_run_count, 1)).performClick()
        button(R.string.ui_command_execution).performClick()
        button(R.string.ui_no_command_output).assertDoesNotExist()
        button(R.string.history_output_offline).performScrollTo().assertIsNotEnabled().performTouchInput { click() }
        compose.runOnIdle {
            assertTrue(requests.isEmpty())
            available = true
        }
        button(R.string.history_output).performScrollTo().performClick()
        button(R.string.history_fetching).performScrollTo().assertIsNotEnabled().performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(listOf(turn.id to command.id), requests)
            items = listOf(command.copy(text = "result=42", outputDeferred = false))
            loading = null
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("result=42").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("result=42").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription(tr(R.string.ui_copy_output)).assertExists()
        button(R.string.history_output).assertDoesNotExist()
        button(R.string.history_fetching).assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, requests.size) }
    }

    @Test fun offlineHeadersKeepErrorsAndEmptyTurnsVisibleWithoutFetching() {
        connected = false
        headers = listOf(
            HistoryTurn("failure", "failed", summary = true, error = "Example failure"),
            HistoryTurn("interrupted", "interrupted", summary = false),
            HistoryTurn("empty", "completed", summary = false),
        )
        showHistory()
        compose.onNodeWithText("Example failure").assertIsDisplayed()
        button(R.string.history_details_offline).assertIsNotEnabled().performTouchInput { click() }
        button(R.string.ui_this_turn_was_interrupted).performScrollTo().assertIsDisplayed()
        button(R.string.history_empty_turn).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertTrue(requests.isEmpty()) }
    }

    @Test fun narrowLargeTextPagerKeepsBothChoicesAndAnAccessibleCancelAction() {
        val loads = mutableListOf<Boolean>()
        var full by mutableStateOf(false)
        var enabled by mutableStateOf(true)
        var cancelled = 0
        compose.setContent {
            WorkbenchTheme("light") {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.8f)) {
                    Column(Modifier.width(280.dp).verticalScroll(rememberScrollState())) {
                        HistoryPager(earlier = true, enabled = enabled, reading = full, full = full,
                            load = { all -> loads.add(all); full = all },
                            cancel = { cancelled++; full = false; enabled = false })
                    }
                }
            }
        }
        button(R.string.ui_load_earlier_messages).assertIsDisplayed().performTouchInput { click() }
        button(R.string.history_all).performScrollTo().assertIsDisplayed().performTouchInput { click() }
        button(R.string.history_loading_all).assertIsDisplayed()
        button(R.string.history_cancel).assertIsDisplayed().assertIsEnabled().performTouchInput { click() }
        button(R.string.history_loading_all).assertDoesNotExist()
        button(R.string.history_all).performScrollTo().assertIsNotEnabled().performTouchInput { click() }
        button(R.string.ui_load_earlier_messages).performScrollTo().assertIsNotEnabled().performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(listOf(false, true), loads)
            assertEquals(1, cancelled)
        }
    }
}
