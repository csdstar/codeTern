package dev.remotegpt.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.remotegpt.app.ui.MessageComposer
import dev.remotegpt.app.ui.WorkbenchTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SessionCommandsDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val file = Attachment("test", "fixture.txt", state = "ready")
    private var draft by mutableStateOf(Draft())
    private var online by mutableStateOf(true)
    private var running by mutableStateOf(false)
    private val calls = mutableListOf<String>()

    private fun show() {
        compose.setContent {
            WorkbenchTheme {
                MessageComposer(draft, listOf("model" to "Example model"), "model", online, archived = false,
                    onText = { draft = draft.copy(text = it) }, onRemoveAttachment = {}, onModel = {},
                    onImage = {}, onFile = {}, onCamera = {}, onSend = { calls += "send" },
                    onQueue = { calls += "queue" }, onSteer = { calls += "steer" },
                    running = running, onStop = { calls += "stop" },
                    onStatus = { calls += "status" }, onPermissions = { calls += "permissions" })
            }
        }
    }

    private fun action() = compose.onNodeWithContentDescription(tr(R.string.ui_run_slash_command))

    @Test fun statusWorksOfflineAndPendingAttachmentsStayInTheDraft() {
        val pending = file.copy(state = "uploading")
        draft = Draft(text = "/status", attachments = listOf(pending))
        online = false
        show()
        action().assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(listOf("status"), calls)
            assertEquals(Draft(attachments = listOf(pending)), draft)
            draft = draft.copy(text = "/permissions")
        }
        action().assertIsNotEnabled()
        compose.onNodeWithText(tr(R.string.slash_permissions_offline)).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals("/permissions", draft.text)
            assertEquals(listOf("status"), calls)
        }
    }

    @Test fun completionsOpenNativePanelsAndTheStopControlRemainsAvailable() {
        draft = Draft(text = "/st", attachments = listOf(file))
        running = true
        show()
        compose.onNodeWithText("/status").performClick()
        compose.runOnIdle { draft = draft.copy(text = "/approvals") }
        compose.onNodeWithContentDescription(tr(R.string.ui_stop_task)).assertIsEnabled()
        compose.onNodeWithText(tr(R.string.ui_run_slash_command)).performClick()
        compose.runOnIdle {
            assertEquals(listOf("status", "permissions"), calls)
            assertEquals(Draft(attachments = listOf(file)), draft)
            draft = draft.copy(text = "/mo")
        }
        compose.onNodeWithText("/model").performClick()
        compose.onNodeWithText(tr(R.string.ui_message_options)).assertIsDisplayed()
        compose.onNodeWithText(tr(R.string.ui_done)).performClick()
        compose.runOnIdle {
            assertEquals(listOf("status", "permissions"), calls)
            assertEquals(Draft(attachments = listOf(file)), draft)
        }
    }

    @Test fun unsupportedOrParameterizedCommandsStayEditableAndPathsRemainMessages() {
        draft = Draft(text = "/model example", attachments = listOf(file))
        show()
        action().assertIsNotEnabled()
        compose.onNodeWithText(tr(R.string.slash_no_arguments, "/model")).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals("/model example", draft.text)
            draft = draft.copy(text = "/compact\nextra")
        }
        action().assertIsNotEnabled()
        compose.onNodeWithText(tr(R.string.slash_cli_only, "/compact")).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(Draft(text = "/compact\nextra", attachments = listOf(file)), draft)
            assertEquals(emptyList<String>(), calls)
            draft = draft.copy(text = "/plan/file")
        }
        compose.onNodeWithContentDescription(tr(R.string.ui_send_message)).performClick()
        compose.runOnIdle { assertEquals(listOf("send"), calls) }
    }
}
