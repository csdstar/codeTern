package dev.remotegpt.app

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.remotegpt.app.data.*
import dev.remotegpt.client.*
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CodeTernMigrationDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    // Fixed 0.2.0 wire data. Generating it with today's serializers would mask format regressions.
    private val hostJson = """{
        "id":"demo","name":"Lab","codexPath":"/opt/codex","socketPath":"/run/user/app.sock","defaultCwd":"/lab",
        "endpoint":{"host":"server.example","port":2222,"username":"dev","credentialId":"endpoint-ref","auth":"PRIVATE_KEY"},
        "jumps":[{"host":"gateway.example","port":22,"username":"demo","credentialId":"hop-ref","auth":"PASSWORD"}]
    }"""
    private val threadJson = """{
        "id":"thread","title":"Saved fork","cwd":"/lab","status":"idle","updatedAt":100,"archived":false,
        "awaitingFirstMessage":false,"model":"example-model","reasoningEffort":"xhigh","forkedFromId":"source"
    }"""
    private val draftJson = """{
        "text":"未发送的草稿","delivery":"sending","pendingId":"pending","model":"example-model","effort":"xhigh",
        "attachments":[{"id":"a","name":"data.csv","remotePath":"/lab/data.csv","state":"ready"}],
        "queued":[{"id":"q","input":{"text":"queued"},"remoteId":"remote-q"}]
    }"""

    private fun seedLegacy(name: String, source: HistorySourceRow? = null) {
        val version = if (source == null) 3 else 5
        val file = context.getDatabasePath(name)
        file.parentFile!!.mkdirs()
        val schema = JSONObject(HistoryTestPlatform.schema("dev.remotegpt.app.data.AppDatabase/$version.json")
            .bufferedReader().use { it.readText() }).getJSONObject("database")
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            val entities = schema.getJSONArray("entities")
            repeat(entities.length()) { index ->
                val table = entities.getJSONObject(index)
                db.execSQL(table.getString("createSql").replace("\${TABLE_NAME}", table.getString("tableName")))
            }
            val setup = schema.getJSONArray("setupQueries")
            repeat(setup.length()) { db.execSQL(setup.getString(it)) }
            db.version = version
            db.execSQL("INSERT INTO hosts VALUES (?, ?)", arrayOf("demo", hostJson))
            db.execSQL("INSERT INTO threads VALUES (?, ?, ?)", arrayOf("demo", "thread", threadJson))
            db.execSQL("INSERT INTO drafts VALUES (?, ?, ?)", arrayOf("demo", "thread", draftJson))

            if (source != null) {
                db.execSQL("INSERT INTO history_sources (hostId, target, owner, legacyOwner) VALUES (?, ?, ?, ?)",
                    arrayOf(source.hostId, source.target, source.owner, source.legacyOwner))
                return
            }

            // The item cache format was already v4 in the v3 database. Sort by manifest, not by item key.
            val manifest = "remote-gpt-cache-v4\n" + """{
                "conversation":{"threadId":"thread","nextCursor":"previous-page","historyTruncated":false},
                "items":["2:t1z","2:t1a"]
            }"""
            db.execSQL("INSERT INTO conversation_chunks VALUES (?, ?, ?, ?)", arrayOf<Any>("demo", "thread", 0, manifest))
            fun item(key: String, part: Int, text: String) {
                db.execSQL("INSERT INTO conversation_items VALUES (?, ?, ?, ?, ?)", arrayOf<Any>("demo", "thread", key, part, text))
            }
            item("2:t1z", 0, """{"id":"z","turnId":"t1","kind":"userMessage","text":"question","complete":true}""")
            item("2:t1a", 1, """回复 😀","complete":true}""")
            item("2:t1a", 0, "{\"id\":\"a\",\"turnId\":\"t1\",\"kind\":\"agentMessage\",\"text\":\"旧版")
        }
    }

    private suspend fun verifyWorkspace(dao: WorkbenchDao) {
        val saved = dao.savedHosts().single()
        assertEquals(HostRow("demo", hostJson), saved)
        val profile = wireJson.decodeFromString<HostProfile>(saved.json)
        assertEquals(SshEndpoint("server.example", 2222, "dev", "endpoint-ref", AuthKind.PRIVATE_KEY), profile.endpoint)
        assertEquals(SshEndpoint("gateway.example", 22, "demo", "hop-ref", AuthKind.PASSWORD), profile.jumps.single())
        assertEquals("/opt/codex", profile.codexPath)
        assertEquals("/run/user/app.sock", profile.socketPath)
        assertEquals("/lab", profile.defaultCwd)

        val row = dao.threads("demo").single()
        assertEquals(ThreadRow("demo", "thread", threadJson), row)
        val summary = wireJson.decodeFromString<ThreadSummary>(row.json)
        assertEquals("source", summary.forkedFromId)
        assertEquals("xhigh", summary.reasoningEffort)
        assertNull(summary.approvalPolicy)
        assertNull(summary.sandboxPolicy)

        val draft = dao.draft("demo", "thread")
        assertEquals(DraftRow("demo", "thread", draftJson), draft)
        val restored = checkNotNull(restoreStoredDraft(draft?.json))
        assertEquals("未发送的草稿", restored.text)
        assertEquals("uncertain", restored.delivery)
        assertEquals("pending", restored.pendingId)
        assertEquals("xhigh", restored.effort)
        assertEquals("/lab/data.csv", restored.attachments.single().remotePath)
        assertEquals(QueuedInput("q", MessageInput("queued"), remoteId = "remote-q"), restored.queued.single())

        val cache = checkNotNull(decodeStoredConversation(dao.conversationSnapshot("demo", "thread")))
        assertEquals("thread", cache.threadId)
        assertEquals("previous-page", cache.nextCursor)
        assertEquals(listOf(
            TimelineItem("z", "t1", "userMessage", "question", true),
            TimelineItem("a", "t1", "agentMessage", "旧版回复 😀", true),
        ), cache.items)
        assertNull(dao.draft("other", "thread"))
        assertTrue(dao.conversationSnapshot("other", "thread").items.isEmpty())
    }

    // Robolectric includes the test method and a unique suffix in the parent path.
    // Keep room for SQLite's journal name on Windows hosts without long paths.
    private fun migrationDatabaseName() = "ct-" + UUID.randomUUID().toString().take(18) + ".db"

    @Test fun upgradePreservesWorkspaceAndSurvivesReopen() = runBlocking {
        val name = migrationDatabaseName()
        val receipts = wireJson.decodeFromString<Map<String, ResultReceipt>>("""{
            "thread":{"turnId":"t1","status":"completed","updatedAt":100,"completedTurnId":"t1","seenTurnId":"t0"},
            "source":{"turnId":"t0","status":"completed","updatedAt":95,"completedTurnId":"t0","seenTurnId":"t0"}
        }""")
        val legacy = mutableMapOf("demo" to receipts)
        try {
            seedLegacy(name)
            repeat(2) { pass ->
                val database = Room.databaseBuilder(context, AppDatabase::class.java, name)
                    .addMigrations(MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6).build()
                try {
                    val dao = database.workbench()
                    verifyWorkspace(dao)
                    assertEquals(6, database.openHelper.readableDatabase.version)
                    if (pass == 0) assertTrue(dao.results("demo").isEmpty())
                    val store = ResultReceiptStore(dao, readLegacy = { legacy[it].orEmpty() }, clearLegacy = { legacy.remove(it) })
                    assertEquals(receipts, store.loadHost("demo"))
                    assertTrue(legacy.isEmpty())
                    val persisted = dao.results("demo").associate { it.threadId to wireJson.decodeFromString<ResultReceipt>(it.json) }
                    assertEquals(receipts, persisted)
                    assertTrue(persisted.getValue("thread").unread)
                    assertFalse(persisted.getValue("source").unread)
                    assertTrue(dao.results("other").isEmpty())
                } finally {
                    database.close()
                }
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun legacyHistoryBindsOnceOnItsOriginalRouteAndRewritesAtomically() = runBlocking {
        val name = migrationDatabaseName()
        val profile = wireJson.decodeFromString<HostProfile>(hostJson)
        val offline = ConversationScope.forProfile(profile, null)
        val owner = ConversationScope.forProfile(profile, "first")
        val other = ConversationScope.forProfile(profile, "second")
        val edited = profile.copy(socketPath = "/run/user/other.sock")
        try {
            seedLegacy(name)
            val database = Room.databaseBuilder(context, AppDatabase::class.java, name)
                .addMigrations(MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6).build()
            try {
                val dao = database.workbench()
                val store = ConversationStore(database, keyProvider = HistoryTestPlatform::masterKey)
                assertNull(store.load(ConversationScope.forProfile(edited, null), "thread"))
                val old = checkNotNull(store.load(offline, "thread"))
                assertNull(old.activeScope)
                assertTrue(old.legacy)
                assertEquals(listOf("question", "旧版回复 😀"), old.conversation.items.map { it.text })
                assertNull(old.conversation.nextCursor)
                assertTrue(old.conversation.historyTruncated)
                assertTrue(checkNotNull(dao.historyEntry("demo", "thread")).bytes > 0)
                store.activate(owner)
                assertEquals(old, store.load(owner, "thread"))
                assertTrue(store.activate(other).switched)
                assertNull(store.load(offline, "thread"))
                assertNull(store.load(other, "thread"))
                assertTrue(store.activate(owner).switched)
                assertEquals(old, store.load(offline, "thread"))
                val verified = old.conversation.copy(historyTruncated = false, nextCursor = "new-page")
                val sql = database.openHelper.writableDatabase
                sql.execSQL("""CREATE TRIGGER reject_import BEFORE INSERT ON history_entries
                    BEGIN SELECT RAISE(ABORT, 'fixture'); END""")
                try {
                    store.save(owner, "thread", null, verified)
                    fail("Failed checkpoint must retain legacy rows")
                } catch (_: android.database.SQLException) { }
                assertEquals(old, store.load(offline, "thread"))
                sql.execSQL("DROP TRIGGER reject_import")
                assertTrue(checkNotNull(store.save(owner, "thread", null, verified)).reset)
                assertNull(dao.historyEntry("demo", "thread"))
                assertFalse(dao.hasConversationRows("demo", "thread"))
                val saved = checkNotNull(store.load(offline, "thread"))
                assertFalse(saved.legacy)
                assertEquals(verified, saved.conversation)
                assertEquals(owner, saved.activeScope)
                val login = requireNotNull(owner.owner)
                assertEquals(DraftRow("demo", "thread", draftJson, login), dao.draft("demo", "thread", login))
                assertNull(dao.draft("demo", "thread"))
                assertNull(dao.draft("demo", "thread", requireNotNull(other.owner)))
            } finally { database.close() }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun draftsStayWithTheLogin() = runBlocking {
        val name = migrationDatabaseName()
        val profile = wireJson.decodeFromString<HostProfile>(hostJson)
        val first = ConversationScope.forProfile(profile, "first")
        val second = ConversationScope.forProfile(profile, "second")
        val offline = ConversationScope.forProfile(profile, null)
        val a = requireNotNull(first.owner)
        val b = requireNotNull(second.owner)
        val separate = wireJson.encodeToString(Draft("Separate draft"))
        try {
            seedLegacy(name, HistorySourceRow("demo", first.target, a, null))
            repeat(2) { pass ->
                val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
                    .addMigrations(MIGRATION_5_6).build()
                try {
                    val dao = db.workbench()
                    val store = ConversationStore(db, keyProvider = HistoryTestPlatform::masterKey)
                    fun expected(login: String) = if (login == b) separate else draftJson
                    suspend fun checkActive(login: String) {
                        val verified = requireNotNull(offline.offlineDraftOwner(dao.historySource("demo")))
                        assertEquals(login, verified)
                        assertEquals(expected(login), dao.draft("demo", "thread", verified)?.json)
                    }
                    if (pass == 0) {
                        checkActive(a)
                        store.deactivate("demo")
                        assertNull(offline.offlineDraftOwner(dao.historySource("demo")))
                        store.activate(second)
                        assertNull(dao.draft("demo", "thread", b))
                        dao.putDraft(DraftRow("demo", "thread", separate, b))
                    }
                    checkActive(b)
                    if (pass == 1) {
                        store.activate(first)
                        checkActive(a)
                        val restored = checkNotNull(restoreStoredDraft(dao.draft("demo", "thread", a)?.json))
                        assertEquals("uncertain", restored.delivery)
                        assertEquals("data.csv", restored.attachments.single().name)
                        assertEquals("queued", restored.queued.single().input.text)
                        dao.deleteDraft("demo", "thread", b)
                        checkActive(a)
                        val routed = ConversationScope.forProfile(profile, "first+route")
                        val target = requireNotNull(routed.owner)
                        dao.putDraft(DraftRow("demo", "shared", separate, a))
                        dao.putDraft(DraftRow("demo", "shared", draftJson, target))
                        val binding = store.activate(routed, routedFrom = first)
                        assertEquals(a, binding.previousDraftOwner)
                        assertEquals(setOf("shared"), binding.existingDrafts)
                        assertEquals(separate, dao.draft("demo", "shared", a)?.json)
                        assertEquals(draftJson, dao.draft("demo", "shared", target)?.json)
                        checkActive(target)
                        assertNull(dao.draft("demo", "thread", a))
                    }
                } finally { db.close() }
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun logoutNeverAssignsLegacyDataToAnUnverifiedReplacement() = runBlocking {
        val profile = wireJson.decodeFromString<HostProfile>(hostJson)
        val offline = ConversationScope.forProfile(profile, null)
        val first = ConversationScope.forProfile(profile, "first")
        val replacement = ConversationScope.forProfile(profile, "second")
        for (previouslyBound in listOf(false, true)) {
            val name = migrationDatabaseName()
            try {
                seedLegacy(name)
                repeat(2) { pass ->
                    val database = Room.databaseBuilder(context, AppDatabase::class.java, name)
                        .addMigrations(MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6).build()
                    try {
                        val dao = database.workbench()
                        val store = ConversationStore(database, keyProvider = HistoryTestPlatform::masterKey)
                        if (pass == 0) {
                            assertTrue(checkNotNull(store.load(offline, "thread")).legacy)
                            if (previouslyBound) store.activate(first)
                            store.deactivate(profile.id)
                        }
                        assertNull(store.load(offline, "thread"))
                        val login = if (previouslyBound) requireNotNull(first.owner) else ""
                        assertEquals(DraftRow("demo", "thread", draftJson, login), dao.draft("demo", "thread", login))
                        assertTrue(dao.hasConversationRows("demo", "thread"))
                        if (pass == 1) {
                            store.activate(replacement)
                            assertNull(dao.draft("demo", "thread", requireNotNull(replacement.owner)))
                            assertNull(store.load(offline, "thread"))
                            assertNull(store.load(replacement, "thread"))
                            store.activate(first)
                            if (previouslyBound) assertTrue(checkNotNull(store.load(first, "thread")).legacy)
                            else assertNull(store.load(first, "thread"))
                        }
                    } finally { database.close() }
                }
            } finally { context.deleteDatabase(name) }
        }
    }

    @Test fun interruptedResultMigrationRetriesWithoutLosingNewerRowsOrResurrectingDeletedOnes() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val dao = database.workbench()
            val older = ResultReceipt("t1", "completed", 100, "t1", "t0")
            val active = ResultReceipt("t2", "inProgress", 200)
            var legacy = mapOf("a" to older, "b" to active)
            var interruptCleanup = true
            val store = ResultReceiptStore(dao, readLegacy = { legacy }, clearLegacy = {
                if (interruptCleanup) throw IOException("Interrupted cleanup")
                legacy = emptyMap()
            })
            // A failed Room batch must leave the entire old map available.
            val db = database.openHelper.writableDatabase
            db.execSQL("""CREATE TRIGGER fail_import BEFORE INSERT ON thread_results
                WHEN NEW.threadId = 'b' BEGIN SELECT RAISE(ABORT, 'fixture'); END""")
            try { store.loadHost("demo"); fail("Expected failed Room import") }
            catch (_: android.database.SQLException) { }
            assertTrue(dao.results("demo").isEmpty())
            assertEquals(2, legacy.size)
            db.execSQL("DROP TRIGGER fail_import")

            // A newer Room observation written before migration must win over the old map.
            val seen = older.copy(seenTurnId = "t1")
            store.save("demo", "a", seen)
            try { store.loadHost("demo"); fail("Expected interrupted DataStore cleanup") }
            catch (_: IOException) { }
            assertEquals(2, dao.results("demo").size)
            assertEquals(2, legacy.size)
            interruptCleanup = false
            assertEquals(mapOf("a" to seen, "b" to active), store.loadHost("demo"))
            assertTrue(legacy.isEmpty())

            // Recreate a stale map left behind immediately before deleting the last result.
            store.delete("demo", "b")
            legacy = mapOf("a" to older)
            store.delete("demo", "a")
            assertTrue(legacy.isEmpty())
            assertTrue(store.loadHost("demo").isEmpty())
        } finally {
            database.close()
        }
    }

    @Test fun permissionChecksSurviveReopenAndClearOnlyForTheAffectedLogin() = runBlocking {
        val host = UUID.randomUUID().toString()
        val other = UUID.randomUUID().toString()
        val settings = Settings(context)
        try {
            val old = settings.anonymousEpoch(host, fresh = true)
            settings.permissionCheck(host, "a", true)
            settings.permissionCheck(host, "b", true)
            settings.permissionCheck(other, "a", true)
            val reopened = Settings(context)
            assertEquals(old, reopened.anonymousEpoch(host, fresh = false))
            assertEquals(setOf("a", "b"), reopened.permissionChecks(host))
            reopened.permissionCheck(host, "a", false)
            assertEquals(setOf("b"), settings.permissionChecks(host))
            reopened.resetAccount(host)
            assertTrue(settings.permissionChecks(host).isEmpty())
            val replaced = settings.anonymousEpoch(host, fresh = false)
            assertNotEquals(old, replaced)
            assertNotEquals(replaced, settings.anonymousEpoch(host, fresh = true))
            assertEquals(setOf("a"), settings.permissionChecks(other))
            settings.removeHost(other)
            assertTrue(reopened.permissionChecks(other).isEmpty())
        } finally {
            settings.removeHost(host)
            settings.removeHost(other)
        }
    }

    @Test fun accountChangeClearsOnlyTheHostsReceiptsAndCanRetryInterruptedLegacyCleanup() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val dao = database.workbench()
            val draft = DraftRow("demo", "thread", draftJson)
            dao.putDraft(draft)
            val active = ResultReceipt("old", "inProgress", 100)
            val done = ResultReceipt("other", "completed", 200)
            val legacy = mutableMapOf("demo" to mapOf("old" to active), "other" to mapOf("old" to done))
            var interrupted = true
            fun store() = ResultReceiptStore(dao, readLegacy = { legacy[it].orEmpty() }, clearLegacy = {
                if (interrupted) throw IOException("Interrupted cleanup")
                legacy.remove(it)
            })
            val current = store()
            current.save("demo", "thread", active)
            current.save("other", "thread", done)
            try { current.clearHost("demo"); fail("Expected interrupted cleanup") }
            catch (_: IOException) { }
            assertEquals(1, dao.results("demo").size)
            interrupted = false
            current.clearHost("demo")
            current.clearHost("demo")
            assertEquals(setOf("other"), legacy.keys)
            assertTrue(dao.results("demo").isEmpty())
            assertEquals(draft, dao.draft("demo", "thread"))
            val reopened = store()
            assertTrue(reopened.loadHost("demo").isEmpty())
            assertEquals(mapOf("old" to done, "thread" to done), reopened.loadHost("other"))
        } finally { database.close() }
    }

    @Test fun accountChangeSerializesWithMigrationAndAlreadyQueuedReceiptWrites() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val dao = database.workbench()
            val active = ResultReceipt("active", "inProgress", 100)
            val replacement = ResultReceipt("new", "completed", 200)
            val resume = CompletableDeferred<Unit>()
            var legacy = mapOf("old" to active)
            val store = ResultReceiptStore(dao, readLegacy = {
                val snapshot = legacy
                resume.await()
                snapshot
            }, clearLegacy = { legacy = emptyMap() })
            // Pause migration while holding the lock. The queued save belongs to the old account.
            val migration = async(start = CoroutineStart.UNDISPATCHED) { store.loadHost("demo") }
            val save = async(start = CoroutineStart.UNDISPATCHED) { store.save("demo", "thread", active) }
            val clear = async(start = CoroutineStart.UNDISPATCHED) { store.clearHost("demo") }
            resume.complete(Unit)
            assertEquals(mapOf("old" to active), migration.await())
            save.await()
            clear.await()
            assertTrue(store.loadHost("demo").isEmpty())
            store.save("demo", "thread", replacement)
            assertEquals(mapOf("thread" to replacement), store.loadHost("demo"))
        } finally { database.close() }
    }
}
