package dev.remotegpt.app

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.remotegpt.app.ui.*
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w392dp-h830dp-port-xhdpi")
class CodeTernSnapshotsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private fun save(name: String, withDialog: Boolean = false) {
        compose.mainClock.advanceTimeBy(850)
        compose.waitForIdle()
        compose.runOnIdle {
            val view = compose.activity.window.decorView
            val bmp = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            view.draw(canvas)
            if (withDialog) {
                val dialog = checkNotNull(ShadowDialog.getLatestDialog())
                assertTrue(dialog.isShowing)
                val root = checkNotNull(dialog.window).decorView
                canvas.save()
                canvas.translate((view.width - root.width) / 2f, (view.height - root.height).toFloat())
                root.draw(canvas)
                canvas.restore()
            }
            val dir = File(checkNotNull(System.getProperty("codetern.test.workspace")))
            dir.mkdirs()
            File(dir, "$name.png").outputStream().use { assertTrue(bmp.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }
    }
    @androidx.compose.runtime.Composable
    private fun Gallery(theme: String, body: @androidx.compose.runtime.Composable () -> Unit) {
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalInspectionMode provides true) {
            WorkbenchTheme(theme) { body() }
        }
    }
    @Test fun questions() {
        compose.setContent { Gallery("dark") { QuestionGallery(false) } }
        compose.onNodeWithText("新成员（推荐）").performClick()
        save("questions")
    }
    @Test fun multi() {
        compose.setContent { Gallery("light") { QuestionGallery(true) } }
        compose.onNodeWithText("两类读者").performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.ui_question_next)).performClick()
        compose.onNodeWithText("独立文档").performClick()
        save("questions-multi")
    }
    @Test fun chat() {
        compose.setContent { Gallery("light") { ConversationGallery() } }
        compose.onNodeWithText("Components.kt").assertExists()
        save("chat")
    }
    @Test fun models() {
        compose.setContent { Gallery("dark") { PickerGallery("picker-model") } }
        compose.onNodeWithText("persistent").assertIsDisplayed()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.ui_reasoning_level))
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(3f) }
        compose.onNodeWithText("xhigh").assertIsDisplayed()
        save("models", true)
    }
}
