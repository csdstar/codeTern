package dev.remotegpt.app

import dev.remotegpt.app.data.ConversationScope
import dev.remotegpt.app.data.HistorySourceRow
import dev.remotegpt.app.data.beginCleanup
import dev.remotegpt.client.HostProfile
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DraftStorageTest {
    private val profile = HostProfile(id = "demo")
    private val offline = ConversationScope.forProfile(profile, null)
    private val owner = requireNotNull(ConversationScope.forProfile(profile, "first").owner)

    @Test fun offlineAccessRequiresTheStoredRouteAndNoCleanup() {
        val source = HistorySourceRow(profile.id, offline.target, owner, null)
        assertEquals(owner, offline.offlineDraftOwner(source))
        assertNull(offline.offlineDraftOwner(null))
        assertNull(offline.offlineDraftOwner(source.beginCleanup(profile.id)))
        assertNull(offline.offlineDraftOwner(source.copy(owner = null, legacyOwner = owner)))
        assertNull(offline.offlineDraftOwner(source.copy(hostId = "other")))
        assertNull(ConversationScope.forProfile(profile.copy(socketPath = "/other"), null).offlineDraftOwner(source))
        assertNull(ConversationScope.forProfile(profile, "next").offlineDraftOwner(source))
        assertEquals("", offline.offlineDraftOwner(source.copy(owner = null)))
    }

    @Test fun lateSaveCannotOverwriteAnotherLoginsTextAttachmentsOrQueue() = runBlocking {
        val writes = DraftWrites()
        val previous = Draft("a", delivery = "sending", pendingId = "pending",
            attachments = listOf(Attachment("file", "a.png", "content://example/a", state = "ready")),
            queued = listOf(QueuedInput("q", MessageInput("future"))))
        writes.attach("h", "a")
        val a = writes.stage("h", "thread", previous)
        writes.attach("other", "c")
        val c = writes.stage("other", "thread", Draft("c"))
        writes.flush(a) { captured ->
            writes.detach("h")
            assertNull(writes.address("h", "thread"))
            writes.bind("h", "b", null)
            val b = requireNotNull(writes.address("h", "thread"))
            assertNull(writes.staged(b))
            writes.stage("h", "thread", Draft("b"))
            assertEquals(previous, captured)
            assertEquals("uncertain", captured.restored().delivery)
        }
        assertEquals(Draft("b"), writes.staged(requireNotNull(writes.address("h", "thread"))))
        writes.forget("h")
        assertEquals(listOf(c), writes.dirty())
        assertEquals(Draft("c"), writes.staged(c))
    }

    @Test fun firstLoginAndRoutingMoveOnlyUnflushedWritesForThatOwner() = runBlocking {
        val writes = DraftWrites()
        writes.attach("h", "")
        val old = writes.stage("h", "thread", Draft("legacy"))
        writes.bind("h", "first", "")
        writes.flush(old) { fail("Retired namespace was written") }
        assertEquals(Draft("legacy"), writes.staged(requireNotNull(writes.address("h", "thread"))))
        writes.detach("h")
        writes.bind("h", "other", null)
        val second = writes.stage("h", "thread", Draft("second"))
        writes.bind("h", "routed", "other")
        assertNull(writes.staged(second))
        assertEquals(2, writes.dirty().size)
        assertEquals(Draft("second"), writes.staged(requireNotNull(writes.address("h", "thread"))))
    }

    @Test fun routingKeepsBothCopiesWhenAWorkspaceAlreadyHasAProtectedDraft() = runBlocking {
        val writes = DraftWrites()
        val uncertain = Draft("Check the server", delivery = "uncertain", pendingId = "sent-once")
        writes.attach("h", "routed")
        val target = writes.stage("h", "pending", uncertain)
        writes.detach("h")
        writes.attach("h", "preliminary")
        val disk = writes.stage("h", "saved", Draft("Keep separate"))
        val delayed = writes.stage("h", "pending", Draft("Newer text"))
        writes.stage("h", "move", Draft("Free"))
        writes.bind("h", "routed", "preliminary", existing = setOf("saved"))
        assertEquals(uncertain, writes.staged(target))
        assertEquals("Keep separate", writes.staged(disk)?.text)
        assertEquals("Newer text", writes.staged(delayed)?.text)
        assertNull(writes.staged(requireNotNull(writes.address("h", "saved"))))
        assertEquals("Free", writes.staged(requireNotNull(writes.address("h", "move")))?.text)
        val saved = mutableMapOf<DraftAddress, Draft>()
        writes.dirty().forEach { key -> writes.flush(key) { saved[key] = it } }
        assertEquals(4, saved.size)
        assertEquals(uncertain, saved[target])
        assertFalse(saved.containsKey(disk.copy(owner = "routed")))
    }

    @Test fun newerDraftSurvivesFailedAndConcurrentWrites() = runBlocking {
        val writes = DraftWrites()
        writes.attach("h", "a")
        val key = writes.stage("h", "thread", Draft("first"))
        try {
            writes.flush(key) { throw IOException("unavailable") }
            fail()
        } catch (_: IOException) {}
        writes.flush(key) {
            assertEquals("first", it.text)
            writes.stage("h", "thread", Draft("newer"))
        }
        assertEquals("newer", writes.staged(key)?.text)
        writes.flush(key) { assertEquals("newer", it.text) }
        assertTrue(writes.dirty().isEmpty())
    }
}
