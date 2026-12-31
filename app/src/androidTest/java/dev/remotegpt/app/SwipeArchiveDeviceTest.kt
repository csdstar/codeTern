package dev.remotegpt.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.remotegpt.app.ui.ProjectsScreen
import dev.remotegpt.app.ui.WorkbenchTheme
import dev.remotegpt.client.ThreadSummary
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SwipeArchiveDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val archive get() = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.ui_archive)
    private val projects = List(8) { ProjectProfile("/project/$it", "Project $it") }
    private val workspace = mutableStateOf(HostWorkspace(
        connection = ConnectionStatus.ONLINE, projects = projects, selectedProject = projects.first().path,
        threads = listOf(ThreadSummary("a", "First", projects.first().path), ThreadSummary("b", "Second", projects.first().path)),
    ))
    private val archived = mutableListOf<String>()
    private val opened = mutableListOf<String>()

    private fun show(direction: LayoutDirection = LayoutDirection.Ltr) {
        compose.setContent {
            WorkbenchTheme {
                CompositionLocalProvider(LocalLayoutDirection provides direction) {
                    Box(Modifier.height(340.dp)) {
                        ProjectsScreen(workspace.value, {}, {}, {}, onContinue = { opened.add(it) }, onArchive = { archived.add(it) })
                    }
                }
            }
        }
    }

    @Test fun onlyTheExposedButtonArchivesAndOnlyOneSessionCanBeExposed() {
        show()
        compose.onNodeWithText("First").performTouchInput { swipeRight() }
        compose.onNodeWithText(archive).assertDoesNotExist()
        compose.onNodeWithText("First").performTouchInput { swipeLeft() }
        compose.onNodeWithText(archive).assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithText("Second").performTouchInput { swipeLeft() }
        compose.onNodeWithText(archive).assertIsDisplayed()
        compose.runOnIdle { assertTrue(archived.isEmpty()); assertTrue(opened.isEmpty()) }
        compose.onNodeWithText(archive).performTouchInput { click() }
        compose.onNodeWithText(archive).assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("b"), archived); assertTrue(opened.isEmpty()) }
    }

    @Test fun reverseSwipeOutsideTapAndListScrollCloseWithoutOpeningOrArchiving() {
        show()
        compose.onNodeWithText("First").performTouchInput { swipeLeft() }
        compose.onNodeWithText("First").performTouchInput { swipeRight() }
        compose.onNodeWithText(archive).assertDoesNotExist()
        compose.onNodeWithText("First").performTouchInput { swipeLeft() }
        compose.onNodeWithText("Second").performTouchInput { click() }
        compose.onNodeWithText(archive).assertDoesNotExist()
        compose.onNodeWithText("First").performTouchInput { swipeLeft() }
        compose.onNode(hasScrollToIndexAction()).performTouchInput { swipeUp() }
        compose.onNodeWithText(archive).assertDoesNotExist()
        compose.runOnIdle { assertTrue(opened.isEmpty()); assertTrue(archived.isEmpty()) }
    }

    @Test fun accessibilityRevealsAnExplicitActionAndAReadOnlyTransitionRevokesIt() {
        show()
        val row = compose.onNodeWithText("First")
        val action = row.fetchSemanticsNode().config[SemanticsActions.CustomActions].single()
        compose.runOnIdle { assertTrue(action.action()) }
        compose.onNodeWithText(archive).assertIsDisplayed()
        compose.runOnIdle {
            assertTrue(archived.isEmpty())
            workspace.value = workspace.value.copy(threadProblems = mapOf("a" to ThreadProblem("busy", writerConflict = true)))
        }
        compose.onNodeWithText(archive).assertDoesNotExist()
        assertFalse(row.fetchSemanticsNode().config.contains(SemanticsActions.CustomActions))
        compose.runOnIdle { assertFalse(action.action()) }
        row.performTouchInput { swipeLeft() }
        compose.onNodeWithText(archive).assertDoesNotExist()
        row.performClick()
        compose.runOnIdle { assertEquals(listOf("a"), opened); assertTrue(archived.isEmpty()) }
    }

    @Test fun expandedLazyHistoryUsesTheSameExplicitAction() {
        val path = projects.first().path
        workspace.value = workspace.value.copy(threads = workspace.value.threads + listOf(
            ThreadSummary("c", "Third", path), ThreadSummary("d", "Fourth", path), ThreadSummary("e", "Fifth", path),
        ))
        show()
        val viewAll = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.ui_view_all)
        compose.onNodeWithText(viewAll).performScrollTo().performClick()
        compose.onNode(hasScrollToIndexAction()).performScrollToKey("thread:e")
        compose.onNodeWithText("Fifth").performTouchInput { swipeLeft() }
        compose.onNodeWithText(archive).assertIsDisplayed()
        compose.runOnIdle { assertTrue(archived.isEmpty()) }
        compose.onNodeWithText(archive).performClick()
        compose.runOnIdle { assertEquals(listOf("e"), archived) }
    }

    @Test fun rtlMirrorsTheRevealDirection() {
        show(LayoutDirection.Rtl)
        compose.onNodeWithText("First").performTouchInput { swipeLeft() }
        compose.onNodeWithText(archive).assertDoesNotExist()
        compose.onNodeWithText("First").performTouchInput { swipeRight() }
        compose.onNodeWithText(archive).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf("a"), archived) }
    }
}
