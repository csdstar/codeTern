package dev.remotegpt.app

import dev.remotegpt.app.data.Settings
import dev.remotegpt.app.data.ThreadResultRow
import dev.remotegpt.app.data.WorkbenchDao
import dev.remotegpt.client.wireJson
import kotlinx.serialization.encodeToString

/** Persists per-thread result receipts in Room with one-time migration from legacy DataStore JSON maps. */
internal class ResultReceiptStore(
    private val dao: WorkbenchDao,
    private val settings: Settings,
) {
    suspend fun loadHost(host: String): Map<String, ResultReceipt> {
        val rows = dao.results(host)
        if (rows.isNotEmpty()) {
            return rows.mapNotNull { row ->
                runCatching { row.threadId to wireJson.decodeFromString<ResultReceipt>(row.json) }.getOrNull()
            }.toMap()
        }
        val legacy = settings.results(host)
        if (legacy.isNotEmpty()) {
            dao.putResults(legacy.map { (thread, receipt) ->
                ThreadResultRow(host, thread, wireJson.encodeToString(receipt))
            })
            settings.clearLegacyResults(host)
        }
        return legacy
    }

    suspend fun save(host: String, thread: String, receipt: ResultReceipt) {
        dao.putResult(ThreadResultRow(host, thread, wireJson.encodeToString(receipt)))
    }

    suspend fun delete(host: String, thread: String) {
        dao.deleteResult(host, thread)
    }
}
