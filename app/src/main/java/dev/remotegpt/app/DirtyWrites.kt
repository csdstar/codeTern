package dev.remotegpt.app

/**
 * Call from the owner dispatcher under the store's write lock. Explicit pre-send
 * flushes must write even if a debounced write already consumed the dirty mark.
 */
internal suspend fun <K, V> MutableSet<K>.flushLatest(key: K, current: () -> V, write: suspend (V) -> Unit) {
    val snapshot = current()
    add(key)
    write(snapshot)
    if (current() == snapshot) remove(key)
}
