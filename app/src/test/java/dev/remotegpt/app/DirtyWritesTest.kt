package dev.remotegpt.app

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DirtyWritesTest {
    @Test fun failedSaveAndNewerChangesStayMarkedUntilDurable() = runBlocking {
        val pending = mutableSetOf<String>()
        var value = "old"
        val saved = mutableListOf<String>()
        try {
            pending.flushLatest("d", { value }) { throw IOException("file unavailable") }
            fail()
        } catch (_: IOException) { }
        assertTrue("d" in pending)
        pending.flushLatest("d", { value }) { saved.add(it); value = "current" }
        assertTrue("d" in pending)
        pending.flushLatest("d", { value }) { saved.add(it) }
        assertFalse("d" in pending)
        assertEquals(listOf("old", "current"), saved)
    }
}
