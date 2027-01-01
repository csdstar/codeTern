package dev.remotegpt.app.data

import android.database.sqlite.SQLiteBlobTooBigException
import androidx.room.withTransaction
import dev.remotegpt.client.Conversation
import dev.remotegpt.client.wireJson
import java.lang.ref.WeakReference
import java.nio.charset.CharacterCodingException
import javax.crypto.BadPaddingException
import javax.crypto.SecretKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
internal data class ReadingPosition(val itemKey: String, val offset: Int, val turnId: String? = null) {
    init {
        require(itemKey.length in 1..4096 && offset >= 0 && (turnId?.length ?: 0) <= 1024)
    }
}

internal data class CachedHistory(
    val conversation: Conversation,
    val savedAt: Long,
    val legacy: Boolean,
    val position: ReadingPosition?,
    // Pass this exact binding back when scrolling offline. Do not resolve owner again
    // from a nullable profile: the active account may have changed in the meantime.
    val activeScope: ConversationScope? = null,
)

internal data class HistoryLimits(
    val maxAgeMs: Long = 30L * 24 * 60 * 60 * 1000,
    val maxEntries: Int = 128,
    val maxBytes: Long = 64L * 1024 * 1024,
) {
    init { require(maxAgeMs > 0 && maxEntries > 0 && maxBytes > 0) }

    // Limit peak memory for one encrypted body, including all patched rows and its position.
    val maxEntryBytes get() = minOf(maxBytes, 16L * 1024 * 1024)

    /** Input is newest access first. Reopening or scrolling never refreshes the body TTL. */
    fun evictions(entries: List<HistoryBudgetRow>, now: Long): List<HistoryBudgetRow> {
        var remaining = maxBytes
        var slots = maxEntries
        return entries.filter { row ->
            if (row.savedAt <= now - maxAgeMs || row.bytes !in 1..remaining || slots == 0) true
            else { slots--; remaining -= row.bytes; false }
        }
    }
}

/** In-memory draft rebinding must make the same decision as the Room transaction. */
internal data class HistoryActivation(
    val switched: Boolean,
    val previousDraftOwner: String? = null,
    val existingDrafts: Set<String> = emptySet(),
)

/** The only writer of conversation bodies. Route + account select a namespace, while
 * a null account is a read-only lookup of the last activated identity on that route.
 * Neither thread lists, results, drafts nor credentials are cache eviction targets. */
internal class ConversationStore(
    private val database: AppDatabase,
    private val limits: HistoryLimits = HistoryLimits(),
    private val now: () -> Long = System::currentTimeMillis,
    keyProvider: () -> SecretKey = ::historyMasterKey,
) {
    private val dao = database.workbench()
    private val master by lazy(keyProvider)
    private val writes = Mutex()

    // A caller can still hold a previous body after eviction or a failed transaction.
    // Patch only a known, durable baseline. Never pin evicted conversations in memory.
    private class Baseline(row: HistoryEntryRow, snapshot: Conversation) {
        val host = row.hostId
        private val key = row.wrappedKey
        private val savedAt = row.savedAt
        private val body = WeakReference(snapshot)
        fun matches(row: HistoryEntryRow, previous: Conversation) =
            key == row.wrappedKey && savedAt == row.savedAt && previous == body.get()
    }
    private val baselines = mutableMapOf<Pair<String, String>, Baseline>()

    /** No authenticated identity means no mutation, including when account/read failed. */
    suspend fun activate(scope: ConversationScope, routedFrom: ConversationScope? = null): HistoryActivation = writes.withLock {
        val owner = scope.owner ?: return@withLock HistoryActivation(switched = false)
        database.withTransaction {
            val old = dao.historySource(scope.hostId)
            check(old?.cleanupPending != true) { "Account cleanup must finish before activation" }
            // An old plaintext cache knows its original SSH route, but no account. Bind
            // it once, never to a replacement endpoint or a second login.
            val firstLogin = old != null && old.target == scope.target && old.owner == null && old.legacyOwner == null
            val previous = when {
                // workspaceRoutingReady is the only same-login identity upgrade.
                routedFrom != null && owner != routedFrom.owner -> {
                    require(old != null && routedFrom.active(old) == routedFrom && routedFrom.target == scope.target)
                    requireNotNull(routedFrom.owner)
                }
                firstLogin -> ""
                else -> null
            }
            val existing = if (previous == null) emptySet() else dao.draftThreads(scope.hostId, owner).toSet()
            if (previous != null) dao.bindDrafts(scope.hostId, previous, owner)
            val legacy = if (firstLogin) owner else old?.legacyOwner
            val source = HistorySourceRow(scope.hostId, scope.target, owner, legacy)
            if (source != old) dao.putHistorySource(source)
            prune(now())
            val switched = old != null && (old.target != scope.target || old.owner != null && old.owner != owner)
            HistoryActivation(switched, previous, existing)
        }
    }

    /** Use on logout or an explicit identity change, not a transient loss of transport.
     * Encrypted entries stay recoverable to the same account after a verified login. */
    suspend fun deactivate(host: String): Unit = writes.withLock {
        dao.deactivateHistory(host)
        baselines.entries.removeAll { it.value.host == host }
    }

    private suspend fun source(scope: ConversationScope) = dao.historySource(scope.hostId)?.takeIf {
        it.target == scope.target && (scope.owner == null || scope.owner == it.owner)
    }

    private suspend fun unchanged(space: String, thread: String, expected: HistoryEntryRow?): Boolean {
        val current = dao.historyEntry(space, thread) ?: return expected == null
        // Other readers only touch the LRU timestamp, never the payload or anchor.
        return expected?.copy(accessedAt = current.accessedAt) == current
    }

    private suspend fun prune(time: Long) {
        for (victim in limits.evictions(dao.historyBudget(), time)) {
            dao.dropHistory(victim.space, victim.threadId)
            baselines.remove(victim.space to victim.threadId)
        }
    }

    private data class Stored(
        val source: HistorySourceRow,
        val entry: HistoryEntryRow,
        val rows: ConversationCacheRows,
    )

    private suspend fun read(source: HistorySourceRow, thread: String): Stored? {
        val encrypted = source.owner?.let { dao.historyEntry(it, thread) }
        val row = encrypted ?: if (source.owner == source.legacyOwner)
            dao.historyEntry(source.hostId, thread) else null
        if (row == null || row.hostId != source.hostId || (encrypted == null) != (row.wrappedKey == null)) return null
        // Never materialize an oversized pre-upgrade body on a memory-constrained device.
        // It is left intact until a fresh encrypted checkpoint or normal expiry.
        if (row.bytes !in 1..limits.maxEntryBytes) return null
        val rows = dao.conversationSnapshot(row.space, thread)
        if (encrypted == null && rows.header.isEmpty() && rows.items.isEmpty()) {
            val single = dao.conversation(row.space, thread) ?: return null
            return Stored(source, row, rows.copy(header = listOf(ConversationChunkRow(row.space, thread, 0, single.json))))
        }
        return Stored(source, row, rows)
    }

    suspend fun load(scope: ConversationScope, thread: String): CachedHistory? = withContext(Dispatchers.IO) {
        writes.withLock { loadLocked(scope, thread) }
    }

    private suspend fun loadLocked(scope: ConversationScope, thread: String, retry: Boolean = true): CachedHistory? {
        val time = now()
        val saved = try {
            database.withTransaction {
                prune(time)
                source(scope)?.let { read(it, thread) }
            }
        } catch (_: SQLiteBlobTooBigException) {
            // A pre-chunking legacy row may not fit a CursorWindow. Keep it until an
            // authoritative page is saved. Transient database/Keystore errors propagate.
            return null
        } ?: return null
        val entry = saved.entry
        val id = entry.space to thread
        val result = if (entry.wrappedKey == null) {
            val body = decodeStoredConversation(saved.rows) ?: return null
            // No identity/revision check existed on this format, so its old pagination
            // token must never be used. Render the body until a fresh first page arrives.
            CachedHistory(body.copy(historyTruncated = true, nextCursor = null, itemsRevision = null),
                entry.savedAt, legacy = true, position = null)
        } else {
            baselines.remove(id)
            val key = master
            validPayload {
                val cipher = HistoryCipher.forEntry(key, scope.target, entry.space, thread, entry.wrappedKey)
                val body = cipher.restore(saved.rows) ?: return@validPayload null
                val position = entry.position?.let { value ->
                    validPayload { wireJson.decodeFromString<ReadingPosition>(cipher.decrypt("position", value)) }
                }
                CachedHistory(body, entry.savedAt, legacy = false, position, scope.active(saved.source))
            } ?: return null
        }
        if (result.conversation.threadId != thread) return null
        val current = database.withTransaction {
            if (saved.source != source(scope)) return@withTransaction null
            if (!unchanged(entry.space, thread, entry)) false
            else { dao.touchHistory(entry.space, thread, time); true }
        } ?: return null
        if (!current) {
            // A final stream checkpoint can replace a partial one during decryption.
            // Retry once with the original owner pinned even for offline lookups.
            // Revocation, account changes and unreadable payloads never enter this path.
            if (!retry) return null
            val pinned = scope.active(saved.source) ?: return null
            return loadLocked(pinned, thread, retry = false)
        }
        if (!result.legacy) baselines[id] = Baseline(entry, result.conversation)
        return result
    }

    /** A missing row is empty. An undecodable, hidden, incomplete or orphaned row is not. */
    suspend fun isEmpty(scope: ConversationScope, thread: String): Boolean = withContext(Dispatchers.IO) {
        try {
            writes.withLock {
                val active = source(scope)
                if (active == null && dao.historySource(scope.hostId) != null) return@withLock false
                val spaces = dao.historySpaces(scope.hostId, thread)
                if (spaces.isEmpty()) {
                    val owner = active?.owner ?: scope.owner
                    return@withLock !dao.hasConversationRows(scope.hostId, thread) &&
                        (owner == null || !dao.hasConversationRows(owner, thread))
                }
                if (spaces.size != 1 || spaces.single() != scope.hostId &&
                    dao.hasConversationRows(scope.hostId, thread)) return@withLock false
                val body = loadLocked(scope, thread)?.conversation ?: return@withLock false
                body.items.isEmpty() && body.activeTurn == null && body.nextCursor == null &&
                    body.historyTurns.isEmpty() && !body.historyTruncated
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { false }
    }

    suspend fun save(
        scope: ConversationScope, thread: String, previous: Conversation?, current: Conversation,
    ): ConversationCachePatch? = withContext(Dispatchers.IO) {
        writes.withLock {
            val space = scope.owner ?: return@withLock null
            if (current.threadId != thread || !current.baselineLoaded) return@withLock null
            val origin = source(scope) ?: return@withLock null
            val entry = dao.historyEntry(space, thread)
            if (entry != null && entry.hostId != scope.hostId) return@withLock null
            val id = space to thread
            val time = now()
            val fresh = entry?.takeIf { it.savedAt > time - limits.maxAgeMs }
            // Lifecycle flushes may still see an unchanged, expired or LRU-evicted
            // in-memory body. Such flushes cannot silently reset its retention clock.
            if (fresh == null && previous != null && planConversationCache(previous, current).empty) {
                if (entry != null) database.withTransaction { prune(time) }
                return@withLock null
            }
            val base = previous?.takeIf { fresh != null && baselines[id]?.matches(fresh, it) == true }
            val patch = planConversationCache(base, current)
            if (patch.empty) return@withLock patch
            val key = master
            val existing = fresh?.wrappedKey?.let {
                validPayload { HistoryCipher.forEntry(key, scope.target, space, thread, it) }
            }
            // Lost Keystore keys are handled by loading a new server baseline. Never
            // mix ciphertext from different data keys in a single incremental write.
            if (existing == null && !patch.reset) return@withLock null
            val cipher = existing ?: HistoryCipher.forEntry(key, scope.target, space, thread, null)
            val rows = cipher.sealPatch(space, thread, patch, limits.maxEntryBytes) ?: return@withLock null
            val removed = patch.removed.map(::cacheTag)
            val saved = database.withTransaction {
                // Scope/host deletion can race slow encryption. Check the same identity
                // and checkpoint again at the point of commit, without blocking Room
                // during Keystore operations or encoding.
                if (source(scope) != origin || !unchanged(space, thread, entry)) return@withTransaction null
                val replaced = if (patch.reset) 0L else {
                    val keys = (removed + rows.items.map { it.itemKey }).distinct()
                    val itemBytes = if (keys.isEmpty()) 0L else dao.itemStorageBytes(space, thread, keys)
                    val headerBytes = if (rows.header.isEmpty()) 0L else dao.headerStorageBytes(space, thread)
                    itemBytes + headerBytes
                }
                val position = if (existing == null) null else entry?.position
                val kept = if (patch.reset) cipher.wrappedKey.length.toLong() + position.orEmpty().length
                    else checkNotNull(entry).bytes - replaced
                val bytes = kept + rows.header.sumOf { it.json.length.toLong() } + rows.items.sumOf { it.json.length.toLong() }
                if (bytes !in 1..limits.maxEntryBytes) return@withTransaction null
                val updated = HistoryEntryRow(space, thread, scope.hostId, time, time, bytes, cipher.wrappedKey, position)
                dao.patchConversation(space, thread, null, patch.reset, removed, rows.items)
                if (rows.header.isNotEmpty()) dao.replaceConversationChunks(space, thread, rows.header)
                dao.putHistoryEntry(updated)
                if (origin.legacyOwner == space && dao.historyEntry(scope.hostId, thread) != null)
                    dao.dropHistory(scope.hostId, thread)
                prune(time)
                updated
            } ?: return@withLock null
            baselines[id] = Baseline(saved, patch.snapshot)
            patch
        }
    }

    suspend fun savePosition(scope: ConversationScope, thread: String, position: ReadingPosition?) =
        withContext(Dispatchers.IO) {
            writes.withLock {
                val space = scope.owner ?: return@withLock
                val origin = source(scope) ?: return@withLock
                val entry = dao.historyEntry(space, thread) ?: return@withLock
                val wrapped = entry.wrappedKey ?: return@withLock
                val time = now()
                if (entry.hostId != scope.hostId || entry.savedAt <= time - limits.maxAgeMs) return@withLock
                val encoded = position?.let {
                    val key = master
                    val cipher = validPayload {
                        HistoryCipher.forEntry(key, scope.target, space, thread, wrapped)
                    } ?: return@withLock
                    cipher.encrypt("position", wireJson.encodeToString(it))
                }
                if (entry.position == encoded) return@withLock
                val bytes = entry.bytes - entry.position.orEmpty().length + encoded.orEmpty().length
                if (bytes !in 1..limits.maxEntryBytes) return@withLock
                database.withTransaction {
                    if (source(scope) == origin && unchanged(space, thread, entry)) {
                        dao.putHistoryEntry(entry.copy(position = encoded, bytes = bytes, accessedAt = time))
                        prune(time)
                    }
                }
            }
        }

    suspend fun clear() = writes.withLock {
        database.withTransaction {
            dao.clearConversations()
            dao.clearConversationChunks()
            dao.clearConversationItems()
            dao.clearHistoryEntries()
        }
        baselines.clear()
    }

    suspend fun clearHost(host: String): Unit = writes.withLock {
        dao.deleteHistory(host)
        baselines.entries.removeAll { it.value.host == host }
    }
}

// Integrity or serialization failure is local to one row. Do not convert IO failures,
// cancellations or provider unavailability into a successful empty cache hydration.
private inline fun <T> validPayload(block: () -> T): T? = try { block() }
catch (_: BadPaddingException) { null }
catch (_: IllegalArgumentException) { null }
catch (_: CharacterCodingException) { null }

private fun HistoryCipher.sealPatch(
    space: String, thread: String, patch: ConversationCachePatch, maxBytes: Long,
): ConversationCacheRows? {
    if (patch.characters > maxBytes) return null
    var remaining = maxBytes
    val header = patch.header?.let { text ->
        splitCacheText(text).mapIndexed { index, chunk ->
            val encrypted = encrypt("header", chunk, index)
            remaining -= encrypted.length
            if (remaining < 0L) return null
            ConversationChunkRow(space, thread, index, encrypted)
        }
    }.orEmpty()
    val items = patch.changed.flatMap { (raw, chunks) ->
        val id = cacheTag(raw)
        chunks.mapIndexed { index, chunk ->
            val encrypted = encrypt("item:$id", chunk, index)
            remaining -= encrypted.length
            if (remaining < 0L) return null
            ConversationItemRow(space, thread, id, index, encrypted)
        }
    }
    return ConversationCacheRows(header, items)
}

private fun HistoryCipher.restore(rows: ConversationCacheRows): Conversation? {
    val first = rows.header.firstOrNull() ?: return null
    val header = buildString {
        rows.header.forEachIndexed { index, row ->
            require(index == row.chunkIndex)
            append(decrypt("header", row.json, index))
        }
    }
    val opened = rows.copy(header = listOf(first.copy(json = header)))
    if (!opened.isIncremental()) return null
    return decodeStoredConversation(opened, ::cacheTag) { row ->
        decrypt("item:${row.itemKey}", row.json, row.chunkIndex)
    }
}
