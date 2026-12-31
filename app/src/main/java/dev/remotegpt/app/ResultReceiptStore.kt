package dev.remotegpt.app

import dev.remotegpt.app.data.Settings
import dev.remotegpt.app.data.ThreadResultRow
import dev.remotegpt.app.data.WorkbenchDao
import dev.remotegpt.client.wireJson
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString

/** Persists per-thread result receipts in Room with one-time migration from legacy DataStore JSON maps. */
internal class ResultReceiptStore(
    private val dao: WorkbenchDao,
    private val readLegacy: suspend (String) -> Map<String, ResultReceipt>,
    private val clearLegacy: suspend (String) -> Unit,
) {
    constructor(dao: WorkbenchDao, settings: Settings) : this(dao, settings::results, settings::clearLegacyResults)

    private val writes = Mutex()

    suspend fun loadHost(host: String): Map<String, ResultReceipt> = writes.withLock {
        loadAndMigrate(host, readLegacy(host))
    }

    private suspend fun loadAndMigrate(host: String, legacy: Map<String, ResultReceipt>): Map<String, ResultReceipt> {
        val current = dao.results(host).mapNotNull { row ->
            runCatching { row.threadId to wireJson.decodeFromString<ResultReceipt>(row.json) }.getOrNull()
        }.toMap()
        if (legacy.isEmpty()) return current

        // A restart can interrupt migration between the Room commit and DataStore cleanup.
        // Keep newer Room observations, and only retire the old map after all rows are durable.
        val missing = legacy - current.keys
        if (missing.isNotEmpty()) {
            dao.putResults(missing.map { (thread, receipt) ->
                ThreadResultRow(host, thread, wireJson.encodeToString(receipt))
            })
        }
        clearLegacy(host)
        return current + missing
    }

    suspend fun save(host: String, thread: String, receipt: ResultReceipt) = writes.withLock {
        dao.putResult(ThreadResultRow(host, thread, wireJson.encodeToString(receipt)))
    }

    suspend fun delete(host: String, thread: String) = writes.withLock {
        // An interrupted cleanup must never resurrect the last deleted receipt.
        val legacy = readLegacy(host)
        if (legacy.isNotEmpty()) loadAndMigrate(host, legacy)
        dao.deleteResult(host, thread)
    }

    /** The caller revokes pending producers first. Serialize with in-flight observations and
     * migration, removing its source first so reopening cannot reimport a deleted receipt. */
    suspend fun clearHost(host: String) = writes.withLock {
        withContext(NonCancellable) {
            clearLegacy(host)
            dao.deleteResults(host)
        }
    }
}
