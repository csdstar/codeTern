package dev.remotegpt.app

import com.termux.terminal.TerminalBackend
import com.termux.terminal.TerminalSession
import dev.remotegpt.client.RemoteTerminal
import dev.remotegpt.terminal.SessionCallbacks
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/**
 * Owns live PTY I/O scopes and terminal tab numbering outside immutable UI state.
 * Cancels every terminal's I/O scope deterministically when closed or when its host disconnects.
 */
internal class TerminalManager(
    private val parentScope: CoroutineScope,
    private val isTabVisible: (host: String, tabId: String) -> Boolean,
    private val onClipboardCopy: (text: String, fromRemote: Boolean) -> Unit,
    private val onClipboardPaste: (session: TerminalSession?) -> Unit,
    private val onInputOverflow: () -> Unit,
) {
    private val counters = mutableMapOf<String, Int>()
    private val scopes = mutableMapOf<String, CoroutineScope>()
    private val hostTabs = mutableMapOf<String, MutableSet<String>>()

    fun createTab(host: String, project: String, remote: RemoteTerminal): TerminalTab {
        val tabId = UUID.randomUUID().toString()
        val writes = Channel<ByteArray>(128)
        val sizes = Channel<Pair<Int, Int>>(Channel.CONFLATED)
        val io = CoroutineScope(SupervisorJob(parentScope.coroutineContext[Job]) + Dispatchers.IO)
        scopes[tabId] = io
        hostTabs.getOrPut(host) { mutableSetOf() } += tabId

        val backend = object : TerminalBackend {
            override fun write(bytes: ByteArray) {
                if (!writes.trySend(bytes).isSuccess) onInputOverflow()
            }
            override fun resize(columns: Int, rows: Int) { sizes.trySend(columns to rows) }
            override fun close() {
                writes.close()
                sizes.close()
                io.launch {
                    runCatching { remote.close() }
                    io.cancel()
                }
            }
        }
        val session = TerminalSession(backend, object : SessionCallbacks() {
            override fun onCopyTextToClipboard(session: TerminalSession, text: String?) {
                // Only honor remote OSC 52 / terminal copy requests when this terminal is actively visible.
                if (isTabVisible(host, tabId)) {
                    onClipboardCopy(text.orEmpty(), true)
                }
            }
            override fun onPasteTextFromClipboard(session: TerminalSession?) {
                onClipboardPaste(session)
            }
        })

        val nextNumber = (counters[host] ?: 0) + 1
        counters[host] = nextNumber
        val tab = TerminalTab(tabId, tr(R.string.ui_terminal, nextNumber), session, project)

        io.launch { try { for (bytes in writes) remote.write(bytes) } catch (_: Exception) { session.markFinished() } }
        io.launch { try { for ((cols, rows) in sizes) remote.resize(cols, rows) } catch (_: Exception) { session.markFinished() } }
        io.launch {
            try {
                val buffer = ByteArray(16384)
                while (isActive) {
                    val n = remote.input.read(buffer)
                    if (n < 0) break
                    session.append(buffer.copyOf(n))
                }
            } catch (_: Exception) {
                /* EOF and SSH disconnect both end this terminal only. */
            } finally {
                session.markFinished()
                runCatching { remote.close() }
                scopes.remove(tabId)
                hostTabs[host]?.remove(tabId)
                io.cancel()
            }
        }
        return tab
    }

    fun closeTab(host: String, tab: TerminalTab?) {
        if (tab == null) return
        tab.session.finishIfRunning()
        scopes.remove(tab.id)?.cancel()
        hostTabs[host]?.remove(tab.id)
    }

    fun releaseHost(host: String, tabs: List<TerminalTab>) {
        tabs.forEach { it.session.finishIfRunning() }
        hostTabs.remove(host)?.forEach { id -> scopes.remove(id)?.cancel() }
        counters.remove(host)
    }

    fun clearAll(tabs: List<TerminalTab>) {
        tabs.forEach { it.session.finishIfRunning() }
        scopes.values.forEach { it.cancel() }
        scopes.clear()
        hostTabs.clear()
        counters.clear()
    }
}
