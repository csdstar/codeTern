package dev.remotegpt.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.remotegpt.app.data.*
import dev.remotegpt.app.ui.*
import dev.remotegpt.client.*
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class PreviewFeaturesDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as RemoteApplication

    @Test fun encryptedBackupSurvivesLossOfOriginalLocalCredential() {
        val host = HostProfile(name = "fixture", endpoint = SshEndpoint("host.example", 22, "test", auth = AuthKind.PASSWORD))
        val value = Credential(password = UUID.randomUUID().toString())
        val password = UUID.randomUUID().toString().toCharArray()
        val store = app.secrets
        val original = host.endpoint.credentialId
        val newIds = mutableSetOf<String>()
        try {
            store.save(original, value)
            val file = ServerBackup.encrypt(listOf(host), password, store::read)
            store.remove(original)
            val plan = ServerBackup.decode(file, password).plan(emptyList(), false)
            for ((id, credential) in plan.secrets) {
                newIds += id
                store.save(id, credential)
            }
            val restored = plan.hosts.single().endpoint.credentialId
            assertNotEquals(original, restored)
            assertTrue(store.read(restored) == value)
        } finally {
            password.fill(0.toChar())
            (newIds + original).forEach(store::remove)
        }
    }

    @Test fun executionStaysFoldedAcrossMoreImagesAndCanPageThroughEveryPath() {
        var count by mutableIntStateOf(23)
        compose.setContent { WorkbenchTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                TurnContent(List(count) { TimelineItem("i$it", "t", "imageView", "", true, listOf("/shot$it.png")) }, false, {})
            }
        } }
        val title = app.resources.getQuantityString(R.plurals.chat_viewed_images, 23, 23)
        compose.onNodeWithText(title).performClick()
        compose.onNodeWithText(app.getString(R.string.chat_next)).performClick()
        compose.onNodeWithText("shot22.png").assertExists()
        compose.onNodeWithText(title).performClick()
        compose.runOnIdle { count++ }
        compose.onNodeWithText(app.resources.getQuantityString(R.plurals.chat_viewed_images, 24, 24)).assertIsDisplayed()
        compose.onNodeWithText("shot22.png").assertDoesNotExist()
    }

    @Test fun conflictShowsCachedHistoryWithRetryAndNoComposer() {
        val id = "fixture"
        val message = TimelineItem("u", "t", "userMessage", "Visible history", true)
        val problem = ThreadProblem(app.getString(R.string.observer_detail), writerConflict = true, diagnostic = "writer diagnostic")
        val ws = HostWorkspace(connection = ConnectionStatus.ONLINE, selectedThread = id,
            threadProblems = mapOf(id to problem), conversations = mapOf(id to Conversation(id, listOf(message))))
        val state = WorkbenchState(activeHost = "mock", workspaces = mapOf("mock" to ws))
        compose.setContent { WorkbenchTheme { ChatScreen(state, app.workbench(), {}, {}, {}) } }
        compose.onNodeWithText("Visible history").assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.observer_retry_write)).assertIsEnabled()
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        compose.onNodeWithContentDescription(app.getString(R.string.session_error_details)).performClick()
        compose.onNodeWithText("writer diagnostic").assertIsDisplayed()
    }
}
