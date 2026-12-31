package dev.remotegpt.client

import kotlinx.coroutines.delay

/** Probe the configured listener before requesting any service changes. */
suspend fun <T> connectSharedSocket(
    customSocket: Boolean,
    allowBootstrap: Boolean,
    probe: suspend () -> T,
    bootstrap: suspend () -> Unit,
): T {
    try {
        return probe()
    } catch (missing: SharedSocketUnavailable) {
        if (customSocket) throw missing
        if (!allowBootstrap) throw DaemonNotRunning()
    }
    val occupied = try {
        bootstrap()
        null
    } catch (e: SharedSocketInUse) {
        e
    }
    // Bootstrap or a competing App Server may still be bringing the listener up.
    // Only repeat the probe. More service changes always require a new confirmation.
    for (wait in listOf(0L, 250L, 750L)) {
        delay(wait)
        try {
            return probe()
        } catch (_: SharedSocketUnavailable) {
            // The listener has not arrived yet.
        }
    }
    throw occupied ?: SharedSocketNotReady()
}
