package dev.remotegpt.app.data

import dev.remotegpt.client.wireJson
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString

@Serializable internal data class EditorDraft(val path: String, val original: String, val sha256: String, val text: String)

/** Private, backup-excluded storage; never put potentially large file contents in a Bundle. */
internal class EditorDraftStore(private val directory: File) {
    private val mutex = Mutex()
    private fun baseFile(host: String) = File(directory, host.replace(Regex("[^a-zA-Z0-9-]"), "_") + ".json")

    suspend fun read(host: String): EditorDraft? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val target = baseFile(host)
            if (!target.exists()) return@withLock null
            try {
                wireJson.decodeFromString<EditorDraft>(target.readBytes().decodeToString())
            } catch (_: SerializationException) {
                runCatching { target.delete() }
                null
            } catch (_: IllegalArgumentException) {
                runCatching { target.delete() }
                null
            }
        }
    }

    suspend fun write(host: String, draft: EditorDraft?) = withContext(Dispatchers.IO) {
        mutex.withLock {
            directory.mkdirs()
            val target = baseFile(host)
            if (draft == null) {
                if (target.exists() && !target.delete()) throw java.io.IOException("Cannot remove editor draft")
                return@withLock
            }
            val temp = File(directory, "${target.name}.${UUID.randomUUID()}.tmp")
            try {
                FileOutputStream(temp).use { out ->
                    out.write(wireJson.encodeToString(draft).toByteArray())
                    out.fd.sync()
                }
                // Same-directory replacement preserves the old draft if the rename fails.
                if (!temp.renameTo(target)) throw java.io.IOException("Cannot commit editor draft")
            } finally {
                temp.delete()
            }
        }
    }
}
