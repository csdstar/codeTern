package dev.remotegpt.app

import dev.remotegpt.app.data.ConversationScope
import dev.remotegpt.app.data.HistorySourceRow
import dev.remotegpt.app.data.cleanupPending

/** Only the original, never-revoked route may expose a legacy draft before first login. */
internal fun ConversationScope.offlineDraftOwner(source: HistorySourceRow?): String? {
    if (source == null || source.cleanupPending || source.hostId != hostId || source.target != target) return null
    if (owner != null && owner != source.owner) return null
    return source.owner ?: "".takeIf { source.legacyOwner == null }
}

internal data class DraftAddress(val host: String, val thread: String, val owner: String)

/**
 * Confined to the UI dispatcher. Capture the namespace when editing, not after a
 * debounce or Room suspension. A different login may have the same thread ID.
 */
internal class DraftWrites {
    private val owners = mutableMapOf<String, String>()
    private val pending = mutableMapOf<DraftAddress, Draft>()

    fun attach(host: String, owner: String) {
        check(owners[host]?.let { it == owner } != false)
        owners[host] = owner
    }

    fun address(host: String, thread: String) = owners[host]?.let { DraftAddress(host, thread, it) }

    fun detach(host: String) {
        owners.remove(host)
    }

    fun forget(host: String) {
        detach(host)
        pending.keys.removeAll { it.host == host }
    }

    fun dirty(host: String? = null) = pending.keys.filter { host == null || it.host == host }

    fun stage(host: String, thread: String, draft: Draft): DraftAddress {
        val key = checkNotNull(address(host, thread))
        pending[key] = draft
        return key
    }

    fun staged(key: DraftAddress) = pending[key]
    fun discard(key: DraftAddress) { pending.remove(key) }

    /** The caller serializes this with the matching Room transaction and all disk writes. */
    fun bind(host: String, owner: String, previous: String?, existing: Set<String> = emptySet()) {
        require(owner.isNotEmpty())
        val current = owners[host]
        check(current == null || current == owner || current == previous)
        if (previous != null && previous != owner) {
            for (key in dirty(host).filter { it.owner == previous }) {
                val destination = key.copy(owner = owner)
                // Mirror UPDATE OR IGNORE. A debounced edit cannot overwrite a routed
                // account's saved draft or replace a delivery fence still in memory.
                if (key.thread !in existing && destination !in pending) {
                    pending[destination] = requireNotNull(pending.remove(key))
                }
            }
        }
        owners[host] = owner
    }

    suspend fun flush(key: DraftAddress, write: suspend (Draft) -> Unit) {
        val snapshot = pending[key] ?: return
        write(snapshot)
        if (pending[key] === snapshot) pending.remove(key)
    }
}
