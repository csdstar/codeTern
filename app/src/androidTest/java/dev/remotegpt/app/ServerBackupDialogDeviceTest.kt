package dev.remotegpt.app

import android.app.Activity
import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.remotegpt.app.ui.BackupActions
import dev.remotegpt.app.ui.WorkbenchTheme
import dev.remotegpt.app.ui.readBackupDocument
import dev.remotegpt.app.ui.rememberBackupActions
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ServerBackupDialogDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val launches = mutableListOf<Intent>()
    private val messages = CopyOnWriteArrayList<Int>()
    private val restored = mutableListOf<Boolean>()
    private var selection: Uri? = Uri.parse("content://fixture/settings")
    private val lastRead = AtomicReference<ByteArray>()
    private lateinit var actions: BackupActions

    // All picker results and reads are local to this test. No app database or shared storage.
    private class SlowSource : ContentProvider() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val resolver = ContentResolver.wrap(this)
        val bytes = """{"format":"ghub-ssh-profiles","version":1,"profiles":[]}""".encodeToByteArray()

        override fun onCreate() = true
        override fun getType(uri: Uri) = "application/json"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Read only")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
            error("Read only")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = error("Read only")
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?,
                           sortOrder: String?): Cursor? = error("Unexpected query")
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            assertEquals("r", mode)
            started.countDown()
            check(release.await(15, TimeUnit.SECONDS))
            val (input, output) = ParcelFileDescriptor.createPipe()
            ParcelFileDescriptor.AutoCloseOutputStream(output).use { it.write(bytes) }
            return input
        }
    }

    private fun show(source: SlowSource) {
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I,
                                             options: ActivityOptionsCompat?) {
                    val intent = contract.createIntent(context, input)
                    launches += intent
                    val uri = selection.takeIf { intent.action == Intent.ACTION_OPEN_DOCUMENT }
                    if (uri == null) dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
                    else dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(uri))
                }
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                WorkbenchTheme {
                    actions = rememberBackupActions(
                        readDocument = { readBackupDocument(source.resolver, it).also(lastRead::set) },
                        export = { _, _ -> fail("No export should be confirmed") },
                        restore = { file, password, overwrite ->
                            assertArrayEquals(source.bytes, file)
                            assertNull(password)
                            restored += overwrite
                        },
                        message = { messages.add(it) },
                    )
                }
            }
        }
    }

    private fun awaitImport() {
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText(tr(R.string.ui_import_server_backup)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(tr(R.string.backup_full)).assertDoesNotExist()
    }

    @Test fun slowReadCannotBecomeAnExportOrReuseAnEarlierOverwriteChoice() {
        val source = SlowSource()
        show(source)
        try {
            compose.runOnIdle { actions.restore() }
            assertTrue(source.started.await(10, TimeUnit.SECONDS))
            compose.runOnIdle {
                actions.full()
                actions.plain()
                actions.restore()
                assertEquals(listOf(Intent.ACTION_OPEN_DOCUMENT), launches.map { it.action })
                assertEquals(List(3) { R.string.backup_busy }, messages)
            }
        } finally {
            source.release.countDown()
        }
        awaitImport()
        compose.onNode(isToggleable()).assertIsOff().performClick().assertIsOn()
        compose.onNodeWithText(tr(R.string.ui_cancel)).performClick()
        compose.runOnIdle {
            assertTrue(lastRead.get().all { it == 0.toByte() })
            assertTrue(restored.isEmpty())
            actions.restore()
        }
        awaitImport()
        compose.onNode(isToggleable()).assertIsOff()
        compose.onNodeWithText(tr(R.string.ui_confirm)).performClick()
        compose.runOnIdle {
            assertEquals(listOf(false), restored)
            assertArrayEquals(source.bytes, lastRead.get())
        }
    }

    @Test fun canceledAndRejectedSourcesReleaseThePickerWithoutShowingAnImportPrompt() {
        val source = SlowSource()
        show(source)
        compose.runOnIdle {
            selection = null
            actions.restore()
            selection = Uri.parse("file:///invalid-backup")
            actions.restore()
        }
        compose.waitUntil(10_000) { R.string.ui_server_backup_import_failed in messages }
        compose.runOnIdle {
            assertEquals(1L, source.started.count)
            assertTrue(restored.isEmpty())
            actions.plain() // Simulated cancel in the destination picker.
            actions.full()
        }
        compose.onNodeWithText(tr(R.string.backup_full)).assertIsDisplayed()
        compose.onNodeWithText(tr(R.string.ui_import_server_backup)).assertDoesNotExist()
        compose.onNodeWithText(tr(R.string.ui_cancel)).performClick()
    }
}
