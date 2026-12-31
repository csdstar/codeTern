package dev.remotegpt.app

import android.graphics.drawable.AdaptiveIconDrawable
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.remotegpt.app.ui.LEGAL_NOTICE_ASSETS
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CodeTernIdentityDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun localizedLauncherAndIconMatchTheApp() {
        assertEquals(BuildConfig.APPLICATION_ID, context.packageName)
        assertEquals("CodeTern", context.applicationInfo.loadLabel(context.packageManager).toString())
        val icon = context.getDrawable(R.mipmap.ic_launcher) as AdaptiveIconDrawable
        assertNotNull(icon.background)
        assertNotNull(icon.foreground)
        if (Build.VERSION.SDK_INT >= 33) assertNotNull(icon.monochrome)
    }

    @Test fun providersUseTheInstalledIdentityAndKeepGrantsPrivate() {
        val pm = context.packageManager
        val id = context.packageName
        val files = requireNotNull(pm.resolveContentProvider("$id.files", 0))
        assertEquals(id, files.packageName)
        assertFalse(files.exported)
        assertTrue(files.grantUriPermissions)
        val math = requireNotNull(pm.resolveContentProvider("$id.jlatexmathinitprovider", 0))
        assertEquals(id, math.packageName)
        assertFalse(math.exported)
    }

    @Test fun attributionAndAllDisplayedLicensesArePackaged() {
        LEGAL_NOTICE_ASSETS.forEach { name ->
            assertTrue(name, context.assets.open(name).use { it.read() != -1 })
        }
        val notice = context.assets.open("THIRD_PARTY_NOTICES.md").bufferedReader().use { it.readText() }
        for (credit in listOf("CodeTern", "iawnix/GHub", "GPL-3.0-only", "Termux")) {
            assertTrue(credit, credit in notice)
        }
    }
}
