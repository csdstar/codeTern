package dev.remotegpt.app.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.room.migration.Migration
import dev.remotegpt.client.HostProfile
import dev.remotegpt.client.wireJson

@Entity(tableName = "hosts") data class HostRow(@PrimaryKey val id: String, val json: String)
@Entity(tableName = "threads", primaryKeys = ["hostId", "threadId"])
data class ThreadRow(val hostId: String, val threadId: String, val json: String)
@Entity(tableName = "conversations", primaryKeys = ["hostId", "threadId"])
data class ConversationRow(val hostId: String, val threadId: String, val json: String)
@Entity(tableName = "conversation_chunks", primaryKeys = ["hostId", "threadId", "chunkIndex"])
data class ConversationChunkRow(val hostId: String, val threadId: String, val chunkIndex: Int, val json: String)
@Entity(tableName = "conversation_items", primaryKeys = ["hostId", "threadId", "itemKey", "chunkIndex"])
data class ConversationItemRow(val hostId: String, val threadId: String, val itemKey: String, val chunkIndex: Int, val json: String)
data class ConversationCacheRows(val header: List<ConversationChunkRow>, val items: List<ConversationItemRow>)
// Empty owner is reserved for local drafts from versions without account binding.
@Entity(tableName = "drafts", primaryKeys = ["hostId", "threadId", "owner"])
data class DraftRow(val hostId: String, val threadId: String, val json: String, val owner: String = "")
@Entity(tableName = "thread_results", primaryKeys = ["hostId", "threadId"])
data class ThreadResultRow(val hostId: String, val threadId: String, val json: String)

/** Only anonymous SHA-256 route/account handles are persisted here. */
@Entity(tableName = "history_sources")
data class HistorySourceRow(@PrimaryKey val hostId: String, val target: String, val owner: String?, val legacyOwner: String?)

// Route digests are URL-safe Base64, so a colon cannot occur in a live target.
// Keep the revocation marker and disabled offline pointer in the same Room row.
private const val CLEANUP_PREFIX = "revoking:"
internal val HistorySourceRow.cleanupPending get() = target.startsWith(CLEANUP_PREFIX)

internal fun HistorySourceRow?.beginCleanup(host: String): HistorySourceRow {
    require(this == null || hostId == host)
    if (this != null && cleanupPending) return this
    return HistorySourceRow(host, CLEANUP_PREFIX + this?.target.orEmpty(), null, this?.legacyOwner)
}

internal fun HistorySourceRow.deactivated(): HistorySourceRow? =
    if (legacyOwner == null) null else copy(target = target.removePrefix(CLEANUP_PREFIX), owner = null)

/** The existing chunk/item tables use space as a partition key. Only legacy entries use the original host ID. */
@Entity(tableName = "history_entries", primaryKeys = ["space", "threadId"])
data class HistoryEntryRow(
    val space: String, val threadId: String, val hostId: String,
    val savedAt: Long, val accessedAt: Long, val bytes: Long,
    val wrappedKey: String?, val position: String?,
)
data class HistoryBudgetRow(val space: String, val threadId: String, val savedAt: Long, val bytes: Long)

@Dao interface WorkbenchDao {
    @Query("SELECT * FROM hosts") fun hosts(): Flow<List<HostRow>>
    @Query("SELECT * FROM hosts") suspend fun savedHosts(): List<HostRow>
    @Upsert suspend fun putHost(row: HostRow)
    @Insert suspend fun insertHosts(rows: List<HostRow>)
    @Query("DELETE FROM hosts WHERE id = :id") suspend fun deleteHost(id: String)
    @Query("SELECT * FROM threads WHERE hostId = :host") suspend fun threads(host: String): List<ThreadRow>
    @Upsert suspend fun putThreads(rows: List<ThreadRow>)
    @Query("DELETE FROM threads WHERE hostId = :host AND threadId = :thread") suspend fun deleteThread(host: String, thread: String)
    @Query("SELECT * FROM conversations WHERE hostId = :host AND threadId = :thread") suspend fun conversation(host: String, thread: String): ConversationRow?
    @Upsert suspend fun putConversation(row: ConversationRow)
    @Query("DELETE FROM conversations WHERE hostId = :host AND threadId = :thread") suspend fun deleteConversation(host: String, thread: String)
    @Query("SELECT * FROM conversation_chunks WHERE hostId = :host AND threadId = :thread ORDER BY chunkIndex") suspend fun conversationChunks(host: String, thread: String): List<ConversationChunkRow>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putConversationChunks(rows: List<ConversationChunkRow>)
    @Query("DELETE FROM conversation_chunks WHERE hostId = :host AND threadId = :thread") suspend fun deleteConversationChunks(host: String, thread: String)
    @Transaction suspend fun replaceConversationChunks(host: String, thread: String, rows: List<ConversationChunkRow>) {
        deleteConversationChunks(host, thread)
        putConversationChunks(rows)
        // Remove the pre-0.1.8 single-row cache after the chunked copy is durable.
        deleteConversation(host, thread)
    }
    @Query("SELECT * FROM conversation_items WHERE hostId = :host AND threadId = :thread ORDER BY itemKey, chunkIndex")
    suspend fun conversationItems(host: String, thread: String): List<ConversationItemRow>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putConversationItems(rows: List<ConversationItemRow>)
    @Query("DELETE FROM conversation_items WHERE hostId = :host AND threadId = :thread AND itemKey IN (:keys)")
    suspend fun deleteConversationItems(host: String, thread: String, keys: List<String>)
    @Query("DELETE FROM conversation_items WHERE hostId = :host AND threadId = :thread")
    suspend fun deleteConversationItems(host: String, thread: String)
    @Query("DELETE FROM conversation_items WHERE hostId = :host OR hostId IN (SELECT space FROM history_entries WHERE hostId = :host)") suspend fun deleteConversationItems(host: String)
    @Query("DELETE FROM conversation_items") suspend fun clearConversationItems()
    @Transaction suspend fun conversationSnapshot(host: String, thread: String): ConversationCacheRows =
        ConversationCacheRows(conversationChunks(host, thread), conversationItems(host, thread))
    @Transaction suspend fun patchConversation(host: String, thread: String, header: String?,
        reset: Boolean, removed: List<String>, changed: List<ConversationItemRow>) {
        if (reset) deleteConversationItems(host, thread)
        else {
            val keys = (removed + changed.map { it.itemKey }).distinct()
            if (keys.isNotEmpty()) deleteConversationItems(host, thread, keys)
        }
        if (changed.isNotEmpty()) putConversationItems(changed)
        if (header != null) replaceConversationChunks(host, thread, listOf(ConversationChunkRow(host, thread, 0, header)))
    }
    @Query("SELECT * FROM history_sources WHERE hostId = :host")
    suspend fun historySource(host: String): HistorySourceRow?
    @Upsert suspend fun putHistorySource(row: HistorySourceRow)
    @Query("DELETE FROM history_sources WHERE hostId = :host")
    suspend fun forgetHistorySource(host: String)
    @Transaction suspend fun beginAccountCleanup(host: String) {
        val old = historySource(host)
        if (old?.cleanupPending != true) putHistorySource(old.beginCleanup(host))
    }
    /** Revoking an offline pointer must not look like a fresh migration. An unbound
     * migration row disappears, but a known legacy owner keeps its exclusive claim. */
    @Transaction suspend fun deactivateHistory(host: String) {
        val old = historySource(host) ?: return
        val cleared = old.deactivated()
        if (cleared == null) forgetHistorySource(host) else putHistorySource(cleared)
    }
    @Query("SELECT * FROM history_entries WHERE space = :space AND threadId = :thread")
    suspend fun historyEntry(space: String, thread: String): HistoryEntryRow?
    @Upsert suspend fun putHistoryEntry(row: HistoryEntryRow)
    @Query("SELECT space FROM history_entries WHERE hostId = :host AND threadId = :thread")
    suspend fun historySpaces(host: String, thread: String): List<String>
    @Query("""SELECT EXISTS(SELECT 1 FROM conversations WHERE hostId = :space AND threadId = :thread)
        OR EXISTS(SELECT 1 FROM conversation_chunks WHERE hostId = :space AND threadId = :thread)
        OR EXISTS(SELECT 1 FROM conversation_items WHERE hostId = :space AND threadId = :thread)""")
    suspend fun hasConversationRows(space: String, thread: String): Boolean
    @Query("DELETE FROM history_entries WHERE space = :space AND threadId = :thread")
    suspend fun deleteHistoryEntry(space: String, thread: String)
    @Query("UPDATE history_entries SET accessedAt = :time WHERE space = :space AND threadId = :thread")
    suspend fun touchHistory(space: String, thread: String, time: Long)
    @Query("SELECT space, threadId, savedAt, bytes FROM history_entries ORDER BY accessedAt DESC, savedAt DESC, rowid DESC")
    suspend fun historyBudget(): List<HistoryBudgetRow>
    @Query("DELETE FROM history_entries WHERE hostId = :host")
    suspend fun deleteHistoryEntries(host: String)
    @Query("DELETE FROM history_entries")
    suspend fun clearHistoryEntries()
    @Query("SELECT COALESCE(SUM(length(CAST(json AS BLOB))), 0) FROM conversation_items WHERE hostId = :space AND threadId = :thread AND itemKey IN (:keys)")
    suspend fun itemStorageBytes(space: String, thread: String, keys: List<String>): Long
    @Query("SELECT COALESCE(SUM(length(CAST(json AS BLOB))), 0) FROM conversation_chunks WHERE hostId = :space AND threadId = :thread")
    suspend fun headerStorageBytes(space: String, thread: String): Long
    @Transaction suspend fun dropHistory(space: String, thread: String) {
        deleteConversation(space, thread)
        deleteConversationChunks(space, thread)
        deleteConversationItems(space, thread)
        deleteHistoryEntry(space, thread)
    }

    @Query("SELECT * FROM drafts WHERE hostId = :host AND threadId = :thread AND owner = :owner")
    suspend fun draft(host: String, thread: String, owner: String = ""): DraftRow?

    @Query("SELECT threadId FROM drafts WHERE hostId = :host AND owner = :owner")
    suspend fun draftThreads(host: String, owner: String): List<String>
    // A stronger identity can already have a draft. Never overwrite it with a different one.
    @Query("UPDATE OR IGNORE drafts SET owner = :owner WHERE hostId = :host AND owner = :previous")
    suspend fun bindDrafts(host: String, previous: String, owner: String)
    @Query("SELECT EXISTS(SELECT 1 FROM drafts WHERE hostId = :host) OR EXISTS(SELECT 1 FROM threads WHERE hostId = :host) OR EXISTS(SELECT 1 FROM history_entries WHERE hostId = :host) OR EXISTS(SELECT 1 FROM thread_results WHERE hostId = :host)")
    suspend fun hasWorkspaceData(host: String): Boolean
    @Upsert suspend fun putDraft(row: DraftRow)
    @Query("DELETE FROM drafts WHERE hostId = :host AND threadId = :thread AND owner = :owner")
    suspend fun deleteDraft(host: String, thread: String, owner: String)
    @Query("SELECT * FROM thread_results WHERE hostId = :host") suspend fun results(host: String): List<ThreadResultRow>
    @Upsert suspend fun putResult(row: ThreadResultRow)
    @Upsert suspend fun putResults(rows: List<ThreadResultRow>)
    @Query("DELETE FROM thread_results WHERE hostId = :host AND threadId = :thread") suspend fun deleteResult(host: String, thread: String)
    @Query("DELETE FROM thread_results WHERE hostId = :host") suspend fun deleteResults(host: String)
    @Query("DELETE FROM thread_results") suspend fun clearResults()
    @Query("DELETE FROM threads WHERE hostId = :host") suspend fun deleteThreads(host: String)
    @Query("DELETE FROM conversations WHERE hostId = :host") suspend fun deleteConversations(host: String)
    @Query("DELETE FROM conversation_chunks WHERE hostId = :host OR hostId IN (SELECT space FROM history_entries WHERE hostId = :host)") suspend fun deleteConversationChunks(host: String)
    @Query("DELETE FROM drafts WHERE hostId = :host") suspend fun deleteDrafts(host: String)
    @Transaction suspend fun deleteHistory(host: String) {
        deleteConversations(host)
        deleteConversationChunks(host)
        deleteConversationItems(host)
        deleteHistoryEntries(host)
        forgetHistorySource(host)
    }
    @Transaction suspend fun deleteWorkspace(host: String) {
        deleteHost(host); deleteThreads(host); deleteHistory(host); deleteDrafts(host); deleteResults(host)
    }
    @Query("DELETE FROM conversations") suspend fun clearConversations()
    @Query("DELETE FROM conversation_chunks") suspend fun clearConversationChunks()
    @Query("DELETE FROM threads") suspend fun clearThreads()
    @Query("DELETE FROM drafts") suspend fun clearDrafts()
}

@Database(entities = [HostRow::class, ThreadRow::class, ConversationRow::class, ConversationChunkRow::class, ConversationItemRow::class, DraftRow::class, ThreadResultRow::class, HistorySourceRow::class, HistoryEntryRow::class], version = 6, exportSchema = true)
abstract class AppDatabase : RoomDatabase() { abstract fun workbench(): WorkbenchDao }

val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS conversation_chunks (`hostId` TEXT NOT NULL, `threadId` TEXT NOT NULL, `chunkIndex` INTEGER NOT NULL, `json` TEXT NOT NULL, PRIMARY KEY(`hostId`, `threadId`, `chunkIndex`))")
    }
}

val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS conversation_items (`hostId` TEXT NOT NULL, `threadId` TEXT NOT NULL, `itemKey` TEXT NOT NULL, `chunkIndex` INTEGER NOT NULL, `json` TEXT NOT NULL, PRIMARY KEY(`hostId`, `threadId`, `itemKey`, `chunkIndex`))")
    }
}

val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS thread_results (`hostId` TEXT NOT NULL, `threadId` TEXT NOT NULL, `json` TEXT NOT NULL, PRIMARY KEY(`hostId`, `threadId`))")
    }
}

val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS history_sources (
            hostId TEXT NOT NULL PRIMARY KEY, target TEXT NOT NULL, owner TEXT, legacyOwner TEXT)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS history_entries (
            space TEXT NOT NULL, threadId TEXT NOT NULL, hostId TEXT NOT NULL,
            savedAt INTEGER NOT NULL, accessedAt INTEGER NOT NULL, bytes INTEGER NOT NULL,
            wrappedKey TEXT, position TEXT, PRIMARY KEY(space, threadId))""")
        // Freeze the old target before a profile can be edited. Never infer it from a later login.
        db.query("SELECT id, json FROM hosts").use { cursor ->
            while (cursor.moveToNext()) {
                val host = cursor.getString(0)
                val profile = try { wireJson.decodeFromString<HostProfile>(cursor.getString(1)) }
                    catch (_: IllegalArgumentException) { continue }
                if (profile.id == host) db.execSQL("INSERT INTO history_sources (hostId, target) VALUES (?, ?)",
                    arrayOf(host, ConversationScope.forProfile(profile, null).target))
            }
        }
        // Leave old payloads intact until a successful encrypted rewrite. Count their actual bytes
        // for retention without materializing all conversation bodies on the JVM during startup.
        val now = System.currentTimeMillis()
        db.execSQL("""INSERT INTO history_entries(space, threadId, hostId, savedAt, accessedAt, bytes)
            SELECT hostId, threadId, hostId, ?, ?, SUM(size) FROM (
                SELECT hostId, threadId, length(CAST(json AS BLOB)) AS size FROM conversations
                UNION ALL SELECT hostId, threadId, SUM(length(CAST(json AS BLOB))) FROM conversation_chunks GROUP BY hostId, threadId
                UNION ALL SELECT hostId, threadId, SUM(length(CAST(json AS BLOB))) FROM conversation_items GROUP BY hostId, threadId
            ) GROUP BY hostId, threadId""", arrayOf(now, now))
    }
}

val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""CREATE TABLE drafts_v6 (hostId TEXT NOT NULL, threadId TEXT NOT NULL, json TEXT NOT NULL,
            owner TEXT NOT NULL, PRIMARY KEY(hostId, threadId, owner))""")
        // An active source identifies the last verified login. Never infer an owner from a new login
        // after revocation. Unbound v4 rows can only be claimed once on the frozen original route.
        db.execSQL("""INSERT INTO drafts_v6(hostId, threadId, json, owner)
            SELECT d.hostId, d.threadId, d.json, COALESCE(s.owner, '')
            FROM drafts d LEFT JOIN history_sources s ON s.hostId = d.hostId""")
        db.execSQL("DROP TABLE drafts")
        db.execSQL("ALTER TABLE drafts_v6 RENAME TO drafts")
    }
}
