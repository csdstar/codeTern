package dev.remotegpt.app

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.remotegpt.app.data.*
import dev.remotegpt.client.*
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HistoryStoreDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val profile = HostProfile(id = "lab", endpoint = SshEndpoint("server.example", username = "someone"))
    private val account = ConversationScope.forProfile(profile, "account-a")
    private val offline = ConversationScope.forProfile(profile, null)
    private val question = TimelineItem("private-question", "turn", "userMessage", "Private question", true)
    private val answer = TimelineItem("private-answer", "turn", "agentMessage", "Private answer 😀", true)
    private val body = Conversation("thread", listOf(question, answer), nextCursor = "older",
        historyTurns = listOf(HistoryTurn("turn", "completed", true)), itemsRevision = "rev")

    private fun isolated(test: suspend (AppDatabase) -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try { test(db) } finally { db.close() }
    }

    private suspend fun assertBytes(dao: WorkbenchDao, owner: String) {
        val raw = dao.conversationSnapshot(owner, "thread")
        val entry = checkNotNull(dao.historyEntry(owner, "thread"))
        val expected = raw.items.sumOf { it.json.length.toLong() } + raw.header.sumOf { it.json.length.toLong() } +
            checkNotNull(entry.wrappedKey).length + entry.position.orEmpty().length
        assertEquals(expected, entry.bytes)
    }

    @Test fun reopenDecryptsBodyAndAnchorAndOnlyTheChangedItemIsReplaced() = runBlocking {
        val name = "history-" + UUID.randomUUID() + ".db"
        val prefix = ReadingPosition(question.identityKey, 19, "turn")
        val original = body.copy(items = listOf(question, answer.copy(text = "Private answer 中文😀".repeat(9000))))
        val space = checkNotNull(account.owner)
        try {
            repeat(2) { pass ->
                val db = Room.databaseBuilder(context, AppDatabase::class.java, name).build()
                try {
                    val dao = db.workbench()
                    val store = ConversationStore(db, keyProvider = HistoryTestPlatform::masterKey)
                    if (pass == 0) {
                        assertNull(store.save(account, "thread", null, original))
                        store.activate(account)
                        assertTrue(store.isEmpty(account, "thread"))
                        assertTrue(checkNotNull(store.save(account, "thread", null, original)).reset)
                        store.savePosition(account, "thread", prefix)
                    }
                    val encrypted = dao.conversationSnapshot(space, "thread")
                    assertTrue(encrypted.items.size > 2)
                    assertTrue(encrypted.header.isNotEmpty())
                    assertTrue(encrypted.header.none { "private-question" in it.json || "nextCursor" in it.json })
                    assertTrue(encrypted.items.none { "Private" in it.json || "private" in it.itemKey })
                    assertFalse(checkNotNull(dao.historyEntry(space, "thread")?.position).contains("private-question"))
                    assertFalse(dao.hasConversationRows(profile.id, "thread"))
                    assertBytes(dao, space)
                    val restored = checkNotNull(store.load(offline, "thread"))
                    assertEquals(original, restored.conversation)
                    assertEquals(prefix, restored.position)
                    assertEquals(account, restored.activeScope)
                    assertFalse(restored.legacy)
                    if (pass == 1) {
                        assertTrue(checkNotNull(store.save(account, "thread", restored.conversation, original)).empty)
                        val patch = checkNotNull(store.save(account, "thread", original, body))
                        assertFalse(patch.reset)
                        assertEquals(setOf(answer.identityKey), patch.changed.keys)
                        val latest = dao.conversationSnapshot(space, "thread")
                        assertEquals(2, latest.items.size)
                        assertEquals(encrypted.header, latest.header)
                        val questionRow = encrypted.items.single { it.itemKey == cacheTag(question.identityKey) }
                        assertTrue(questionRow in latest.items)
                        assertBytes(dao, space)
                        val latestBody = checkNotNull(store.load(offline, "thread"))
                        assertEquals(body, latestBody.conversation)
                        assertEquals(prefix, latestBody.position)
                        store.savePosition(checkNotNull(latestBody.activeScope), "thread", null)
                        assertNull(checkNotNull(store.load(offline, "thread")).position)
                        assertBytes(dao, space)
                        assertFalse(store.isEmpty(account, "thread"))
                    }
                } finally { db.close() }
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun activeIdentityGuardsOfflineReadsWritesAndAnchorsAcrossLoginAndRouteChanges() = isolated { db ->
        val dao = db.workbench()
        val store = ConversationStore(db, keyProvider = HistoryTestPlatform::masterKey)
        val other = ConversationScope.forProfile(profile, "account-b")
        val changedProfile = profile.copy(jumps = listOf(SshEndpoint("jump.example", username = "dev")))
        val changed = ConversationScope.forProfile(changedProfile, "account-a")
        val otherBody = body.copy(items = listOf(answer.copy(text = "Other account")))
        assertFalse(store.activate(account).switched)
        assertNotNull(store.save(account, "thread", null, body))
        val oldBinding = checkNotNull(store.load(offline, "thread")?.activeScope)
        assertTrue(store.activate(other).switched)
        assertNull(store.load(account, "thread"))
        assertNull(store.load(offline, "thread"))
        assertFalse(store.isEmpty(other, "thread"))
        assertNull(store.save(offline, "thread", null, body))
        assertNull(store.save(oldBinding, "thread", null, otherBody))
        assertNotNull(store.save(other, "thread", null, otherBody))
        val position = ReadingPosition(answer.identityKey, 31)
        store.savePosition(oldBinding, "thread", position)
        store.savePosition(offline, "thread", position)
        assertNull(checkNotNull(store.load(offline, "thread")).position)
        store.savePosition(checkNotNull(store.load(offline, "thread")?.activeScope), "thread", position)
        assertEquals(position, store.load(other, "thread")?.position)
        assertEquals(otherBody, store.load(offline, "thread")?.conversation)
        assertNull(store.load(ConversationScope.forProfile(changedProfile, null), "thread"))
        assertTrue(store.activate(changed).switched)
        assertNull(store.load(offline, "thread"))
        assertNull(store.load(changed, "thread"))
        assertNotNull(store.save(changed, "thread", null, body))
        assertTrue(store.activate(account).switched)
        assertEquals(body, store.load(offline, "thread")?.conversation)
        assertNull(checkNotNull(store.load(offline, "thread")).position)
        assertFalse(store.activate(account).switched)

        val draft = DraftRow(profile.id, "thread", "must remain")
        dao.putDraft(draft)
        val second = ConversationScope.forProfile(profile.copy(id = "second"), "account-a")
        store.activate(second)
        assertNotNull(store.save(second, "thread", null, body))
        store.clearHost(profile.id)
        assertEquals(draft, dao.draft(profile.id, "thread"))
        assertNull(dao.historySource(profile.id))
        for (scope in listOf(account, other, changed)) {
            val owner = checkNotNull(scope.owner)
            assertNull(dao.historyEntry(owner, "thread"))
            assertFalse(dao.hasConversationRows(owner, "thread"))
        }
        assertEquals(body, store.load(second, "thread")?.conversation)
        dao.deleteWorkspace(second.hostId)
        assertNull(dao.historySource(second.hostId))
        assertFalse(dao.hasConversationRows(checkNotNull(second.owner), "thread"))
        assertTrue(dao.historyBudget().isEmpty())
    }

    @Test fun logoutRevokesOnlyTheOfflinePointerAcrossRestart() = runBlocking {
        val name = "history-logout-" + UUID.randomUUID() + ".db"
        val otherHost = ConversationScope.forProfile(profile.copy(id = "unrelated"), "account-a")
        val otherAccount = ConversationScope.forProfile(profile, "account-b")
        val draft = DraftRow(profile.id, "thread", "retained")
        val position = ReadingPosition(question.identityKey, 21)
        try {
            repeat(2) { pass ->
                val db = Room.databaseBuilder(context, AppDatabase::class.java, name).build()
                try {
                    val dao = db.workbench()
                    val store = ConversationStore(db, keyProvider = HistoryTestPlatform::masterKey)
                    if (pass == 0) {
                        dao.putDraft(draft)
                        for (identity in listOf(account, otherHost)) {
                            store.activate(identity)
                            assertNotNull(store.save(identity, "thread", null, body))
                        }
                        store.savePosition(account, "thread", position)
                        store.deactivate(profile.id)
                        store.deactivate(profile.id)
                    }
                    assertNull(store.load(offline, "thread"))
                    assertNull(store.load(account, "thread"))
                    assertFalse(store.isEmpty(offline, "thread"))
                    assertNull(store.save(account, "thread", null, body))
                    store.savePosition(account, "thread", null)
                    assertNotNull(dao.historyEntry(checkNotNull(account.owner), "thread"))
                    assertEquals(body, store.load(otherHost, "thread")?.conversation)
                    assertEquals(draft, dao.draft(profile.id, "thread"))
                    if (pass == 1) {
                        store.activate(otherAccount)
                        assertNull(store.load(offline, "thread"))
                        assertNull(store.load(otherAccount, "thread"))
                        store.activate(account)
                        val recovered = checkNotNull(store.load(offline, "thread"))
                        assertEquals(body, recovered.conversation)
                        assertEquals(position, recovered.position)
                    }
                } finally { db.close() }
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun evictionRebuildsLostBaselinesAndReadingDoesNotExtendAge() = isolated { db ->
        var clock = 100L
        val dao = db.workbench()
        val store = ConversationStore(db, HistoryLimits(maxAgeMs = 100, maxEntries = 2, maxBytes = 32_000), { clock }, keyProvider = HistoryTestPlatform::masterKey)
        store.activate(account)
        suspend fun write(thread: String, previous: Conversation? = null) =
            checkNotNull(store.save(account, thread, previous, body.copy(threadId = thread)))
        write("first")
        clock++
        val second = write("second")
        clock++
        assertEquals(100L, checkNotNull(store.load(offline, "first")).savedAt)
        clock++
        write("third")
        assertNull(store.load(offline, "second"))
        assertFalse(dao.hasConversationRows(checkNotNull(account.owner), "second"))
        assertEquals(2, dao.historyBudget().size)
        clock++
        assertNull(store.save(account, "second", second.snapshot, second.snapshot))
        val updated = second.snapshot.copy(items = listOf(question, answer.copy(text = "new answer")))
        val rebuilt = checkNotNull(store.save(account, "second", second.snapshot, updated))
        assertTrue(rebuilt.reset)
        assertEquals(updated, store.load(offline, "second")?.conversation)
        clock = 199
        store.savePosition(account, "second", ReadingPosition(question.identityKey, 1))
        assertEquals(104L, checkNotNull(store.load(offline, "second")).savedAt)
        clock = 204
        assertNull(store.save(account, "second", rebuilt.snapshot, updated))
        assertNull(store.load(offline, "second"))
        assertTrue(dao.historyBudget().isEmpty())
        assertFalse(dao.hasConversationRows(checkNotNull(account.owner), "second"))

        val saved = write("thread")
        val excessive = body.copy(items = listOf(answer.copy(text = "long".repeat(20_000))))
        assertNull(store.save(account, "thread", saved.snapshot, excessive))
        assertEquals(body, store.load(offline, "thread")?.conversation)
        store.clear()
        assertTrue(dao.historyBudget().isEmpty())
        assertEquals(account.owner, dao.historySource(profile.id)?.owner)
        assertNull(store.save(account, "thread", saved.snapshot, body))
        assertTrue(write("thread").reset)
        assertTrue(checkNotNull(store.load(offline, "thread")).conversation.items.isNotEmpty())
    }

    @Test fun failedCommitAndCorruptCiphertextCannotCreateAnEmptyOrWritableBaseline() = isolated { db ->
        var clock = 1_000L
        val store = ConversationStore(db, now = { clock }, keyProvider = HistoryTestPlatform::masterKey)
        val dao = db.workbench()
        val space = checkNotNull(account.owner)
        store.activate(account)
        val first = checkNotNull(store.save(account, "thread", null, body))
        val original = dao.conversationSnapshot(space, "thread")
        val sql = db.openHelper.writableDatabase
        sql.execSQL("""CREATE TRIGGER reject_checkpoint BEFORE UPDATE ON history_entries
            WHEN NEW.savedAt <> OLD.savedAt BEGIN SELECT RAISE(ABORT, 'fixture'); END""")
        clock++
        val shorter = body.copy(items = listOf(answer.copy(text = "changed")))
        try {
            store.save(account, "thread", first.snapshot, shorter)
            fail("Expected metadata failure")
        } catch (_: android.database.SQLException) { }
        sql.execSQL("DROP TRIGGER reject_checkpoint")
        assertEquals(original, dao.conversationSnapshot(space, "thread"))
        assertEquals(body, store.load(offline, "thread")?.conversation)
        assertBytes(dao, space)

        val entry = checkNotNull(dao.historyEntry(space, "thread"))
        dao.putHistoryEntry(entry.copy(position = "not an encrypted position"))
        val intact = checkNotNull(store.load(offline, "thread"))
        assertEquals(body, intact.conversation)
        assertNull(intact.position)
        dao.putHistoryEntry(entry)
        // Swapping authenticated chunks between item IDs must invalidate the whole body.
        dao.putConversationItems(listOf(original.items.first().copy(json = original.items.last().json)))
        assertNull(store.load(offline, "thread"))
        assertFalse(store.isEmpty(offline, "thread"))
        assertTrue(checkNotNull(store.save(account, "thread", first.snapshot, shorter)).reset)
        assertEquals(shorter, store.load(offline, "thread")?.conversation)
        val fresh = checkNotNull(dao.historyEntry(space, "thread"))
        dao.putHistoryEntry(fresh.copy(wrappedKey = "damaged!"))
        assertNull(store.load(offline, "thread"))
        assertFalse(store.isEmpty(offline, "thread"))
        assertTrue(checkNotNull(store.save(account, "thread", null, body)).reset)
        assertEquals(body, store.load(offline, "thread")?.conversation)
        dao.deleteHistoryEntry(space, "thread")
        assertFalse(store.isEmpty(offline, "thread"))
        store.clear()
        assertTrue(store.isEmpty(offline, "thread"))
        assertTrue(checkNotNull(store.save(account, "thread", null, Conversation("thread"))).reset)
        assertTrue(store.isEmpty(offline, "thread"))
        assertNull(store.save(account, "thread", null, body.copy(baselineLoaded = false)))
        assertNull(store.save(account, "wrong-id", null, body))
    }

    @Test fun aScopeChangeDuringKeyAccessCannotPublishTheOldBodyOrRecreateADeletedHost() = isolated { db ->
        val master = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val writer = ConversationStore(db, keyProvider = { master })
        writer.activate(account)
        assertNotNull(writer.save(account, "thread", null, body))

        // Pause at the Keystore boundary, after reading metadata and outside any Room transaction.
        suspend fun <T> race(action: suspend (ConversationStore) -> T, change: suspend () -> Unit): T = coroutineScope {
            val entered = CountDownLatch(1)
            val ready = CountDownLatch(1)
            val delayed = ConversationStore(db, keyProvider = {
                entered.countDown()
                check(ready.await(15, TimeUnit.SECONDS))
                master
            })
            val result = async(Dispatchers.IO) { action(delayed) }
            try {
                assertTrue(entered.await(15, TimeUnit.SECONDS))
                change()
            } finally { ready.countDown() }
            result.await()
        }

        val complete = body.copy(items = listOf(question, answer.copy(text = "Complete checkpoint")))
        val latest = race({ it.load(offline, "thread") }) { assertNotNull(writer.save(account, "thread", body, complete)) }
        assertEquals(complete, latest?.conversation)
        assertEquals(account, latest?.activeScope)
        assertNotNull(writer.save(account, "thread", complete, body))
        val other = ConversationScope.forProfile(profile, "other")
        assertNull(race({ it.load(offline, "thread") }) { assertTrue(writer.activate(other).switched) })
        assertTrue(writer.activate(account).switched)
        assertNull(race({ it.load(offline, "thread") }) { writer.deactivate(profile.id) })
        writer.activate(account)
        assertNull(race({ it.save(account, "thread", null, body) }) { writer.deactivate(profile.id) })
        writer.activate(account)
        assertEquals(body, writer.load(offline, "thread")?.conversation)
        val dao = db.workbench()
        assertNull(race({ it.save(account, "thread", null, body) }) { dao.deleteWorkspace(profile.id) })
        assertNull(dao.historySource(profile.id))
        assertTrue(dao.historyBudget().isEmpty())
        assertFalse(dao.hasConversationRows(checkNotNull(account.owner), "thread"))
    }

    @Test fun aFullWindowReplacementBindsOnlyDistinctKeysAndRetainsNoOldRows() = isolated { db ->
        val store = ConversationStore(db, keyProvider = HistoryTestPlatform::masterKey)
        store.activate(account)
        fun window(prefix: String) = Conversation("thread", (1..MAX_CACHE_ITEMS).map {
            TimelineItem("$prefix-$it", "turn", "agentMessage", "message-$it", true)
        })
        val first = checkNotNull(store.save(account, "thread", null, window("old")))
        val replacement = window("new")
        val patch = checkNotNull(store.save(account, "thread", first.snapshot, replacement))
        assertFalse(patch.reset)
        assertEquals(MAX_CACHE_ITEMS, patch.removed.size)
        assertEquals(MAX_CACHE_ITEMS, patch.changed.size)
        assertEquals(replacement, store.load(offline, "thread")?.conversation)
        assertBytes(db.workbench(), checkNotNull(account.owner))
    }

    @Test fun longManifestAndItemsCrossMultipleAuthenticatedChunks() = isolated { db ->
        val store = ConversationStore(db, keyProvider = HistoryTestPlatform::masterKey)
        store.activate(account)
        val long = body.copy(historyTurns = listOf(HistoryTurn("turn", "failed", true,
            error = "服务端错误 😶".repeat(9_000))), items = listOf(answer.copy(text = "长消息 😀".repeat(12_000))))
        assertNotNull(store.save(account, "thread", null, long))
        val owner = checkNotNull(account.owner)
        val raw = db.workbench().conversationSnapshot(owner, "thread")
        assertTrue(raw.header.size > 1)
        assertTrue(raw.items.size > 1)
        assertEquals(long, store.load(offline, "thread")?.conversation)
        db.workbench().putConversationChunks(listOf(raw.header.first().copy(json = raw.header.last().json)))
        assertNull(store.load(offline, "thread"))
        assertFalse(store.isEmpty(account, "thread"))
    }
}
