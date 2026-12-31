package dev.remotegpt.app

import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.remotegpt.app.ui.RemoteImageViewer
import dev.remotegpt.app.ui.WorkbenchTheme
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ImageAccessibilityDeviceTest {
    @get:Rule val compose = createComposeRule()
    @Test fun imageCanZoomAndResetUsingAccessibleButtons() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val image = File.createTempFile("zoom-test-", ".png", cache)
        try {
            val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
            try {
                image.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { bitmap.recycle() }
            compose.setContent { WorkbenchTheme { RemoteImageViewer(image.path) {} } }
            val zoomOut = tr(R.string.ui_zoom_out)
            compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription(zoomOut).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription(zoomOut).assertIsNotEnabled()
            compose.onNodeWithContentDescription(tr(R.string.ui_zoom_in)).performClick()
            compose.onNodeWithText(tr(R.string.ui_image_zoom_percent, 150)).assertIsDisplayed()
            compose.onNodeWithContentDescription(zoomOut).assertIsEnabled()
            compose.onNodeWithContentDescription(tr(R.string.ui_reset_image_zoom)).performClick()
            compose.onNodeWithText(tr(R.string.ui_image_zoom_percent, 100)).assertIsDisplayed()
        } finally { image.delete() }
    }
}
