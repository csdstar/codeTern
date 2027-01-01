package dev.remotegpt.app

import android.os.Bundle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.remotegpt.app.data.*
import dev.remotegpt.client.*
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** The ordinary suite cancels the pending RPC. scripts/restart_qa.py kills only the
 * QA process in this interval, then uses two fresh processes to review and verify. */
@RunWith(AndroidJUnit4::class)
class RecoveryProcessDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = (instrumentation.targetContext.applicationContext as RemoteApplication).also {
        check(it.packageName == "dev.codetern.qa")
    }
    private val dao = app.database.workbench()
    private val args = InstrumentationRegistry.getArguments()
    private val stage = args.getString("recoveryStage")
    private val host = if (stage == null) UUID.randomUUID().toString()
        else UUID.fromString(args.getString("fixtureId")).toString()
    private val removed = UUID.nameUUIDFromBytes("old:$host".toByteArray()).toString()
    private val thread = if (stage == "upgrade") "upgrade-thread" else "pending-thread"
    private val draft = Draft("Unsent offline", queued = listOf(QueuedInput("q", MessageInput("Queued offline"))))
    private val summary = ThreadSummary(thread, "Recovery", "/fixture",
        approvalPolicy = "on-request", sandboxPolicy = "read-only")
    private val answer = TimelineItem("a", "turn", "agentMessage", "Offline answer", true)
    private val anchor = ReadingAnchor(answer.identityKey, 37, "turn")

    private suspend fun seed(id: String) {
        check(dao.savedHosts().none { it.id == id })
        val profile = HostProfile(id = id, name = "Offline recovery", defaultCwd = "/fixture",
            endpoint = SshEndpoint("recovery.invalid", username = "fixture", auth = AuthKind.INTERACTIVE))
        val disk = ConversationStore(app.database)
        val scope = ConversationScope.forProfile(profile, "synthetic-owner")
        disk.activate(scope)
        val body = Conversation(thread, listOf(answer), historyTurns = listOf(HistoryTurn("turn", "completed", false)))
        checkNotNull(disk.save(scope, thread, null, body))
        disk.savePosition(scope, thread, ReadingPosition(anchor.itemKey, anchor.offset, anchor.turnId))
        dao.putDraft(DraftRow(id, thread, wireJson.encodeToString(draft), requireNotNull(scope.owner)))
        dao.putThreads(listOf(ThreadRow(id, thread, wireJson.encodeToString(summary))))
        dao.putResult(ThreadResultRow(id, thread, wireJson.encodeToString(ResultReceipt("turn", "completed"))))
        app.settings.location(id, profile.defaultCwd, thread)
        dao.putHost(HostRow(id, wireJson.encodeToString(profile)))
    }

    private inner class PendingTransport : MessageTransport {
        val sent = CompletableDeferred<Unit>()
        val methods = mutableListOf<String>()
        private lateinit var receive: (String) -> Unit
        override suspend fun connect(onMessage: (String) -> Unit, onClosed: (Throwable?) -> Unit) { receive = onMessage }
        override fun close() = Unit
        override fun send(text: String) {
            val msg = wireJson.parseToJsonElement(text).jsonObject
            val method = requireNotNull(msg.string("method"))
            if (method == "initialized") return
            if (method != "initialize") {
                check(msg.obj("params").string("threadId") == thread)
                methods += method
            }
            if (method == "thread/settings/update") {
                check(sent.complete(Unit))
                return
            }
            check(method == "initialize" || method == "thread/resume")
            receive(buildJsonObject {
                put("id", msg.getValue("id"))
                putJsonObject("result") {
                    if (method == "thread/resume") {
                        putJsonObject("thread") { put("id", thread); put("cwd", "/fixture") }
                        put("approvalPolicy", "never")
                        putJsonObject("sandboxPolicy") { put("type", "workspaceWrite") }
                    }
                }
            }.toString())
        }
    }

    private suspend fun arm() = coroutineScope {
        val limits = HistoryLimits(maxEntries = 126, maxBytes = 63L * 1024 * 1024)
        check(limits.evictions(dao.historyBudget(), System.currentTimeMillis() + 120_000).isEmpty())
        seed(host)
        seed(removed)
        dao.beginAccountCleanup(removed)
        check(dao.historySource(removed)?.cleanupPending == true)
        val session = SessionSync().apply { created(thread) }
        val changes = PermissionChanges(session, LocalQueue(session))
        var ws = HostWorkspace(connection = ConnectionStatus.ONLINE, selectedThread = thread, selectedSummary = summary)
        val transport = PendingTransport()
        RpcClient(transport, timeoutMs = 90_000).use { rpc ->
            rpc.connect()
            val request = launch {
                changes.submit(thread, { true }, { ws = it(ws) }, "review", {},
                    { app.settings.permissionCheck(host, thread, it) }, { true }) {
                    CodexApi(rpc).updatePermissions(thread, "never", "workspace-write")
                }
            }
            withTimeout(10_000) { transport.sent.await() }
            assertEquals(listOf("thread/settings/update"), transport.methods)
            assertFalse(ws.canEditSession(thread, false))
            assertEquals(setOf(thread), app.settings.permissionChecks(host))
            if (stage == "arm") {
                instrumentation.sendStatus(2, Bundle().apply { putString("awaitingAck", host) })
                request.join()
                fail("The host did not interrupt the pending RPC")
            }
            request.cancelAndJoin()
        }
    }

    private suspend fun restore(pending: Boolean): HostWorkspace {
        val owners = ViewModelStore()
        try {
            val vm = withContext(Dispatchers.Main) {
                ViewModelProvider(owners, ViewModelProvider.AndroidViewModelFactory(app))[WorkbenchViewModel::class.java]
            }
            val state = withTimeout(30_000) {
                vm.state.first { s -> s.workspaces[host]?.conversations?.get(thread)?.baselineLoaded == true &&
                    (stage == "upgrade" || s.workspaces[removed]?.restoringEditor == false) }
            }
            val ws = state.workspaces.getValue(host)
            assertEquals(thread, ws.selectedThread)
            assertEquals(draft, ws.drafts[thread])
            assertEquals("Offline answer", ws.conversations.getValue(thread).items.last().text)
            assertEquals("turn", ws.results[thread]?.turnId)
            assertTrue(thread in ws.staleHistory)
            assertEquals(pending, ws.requiresPermissionCheck(thread))
            assertEquals(0L, vm.syncTimings.total("rpc_tx_messages"))
            if (stage == "upgrade") {
                val profile = state.profiles.single { it.id == host }
                assertEquals("upgrade.invalid", profile.endpoint.host)
                assertEquals("jump.invalid", profile.jumps.single().host)
                assertEquals("/fixture/control.sock", profile.socketPath)
                assertEquals("/fixture/codex", profile.codexPath)
                assertEquals("dark", app.settings.theme.first())
                assertTrue(app.secrets.readAsync(host).passphrase == host)
                assertNull(ws.conversations.getValue(thread).nextCursor)
                assertEquals("xhigh", ws.selectedSummary?.reasoningEffort)
            } else {
                assertEquals(anchor, ws.readingAnchors[thread])
                val old = state.workspaces.getValue(removed)
                assertNull(old.selectedThread)
                assertTrue(old.threads.isEmpty() && old.results.isEmpty() && old.conversations.isEmpty())
                assertFalse(dao.historySource(removed)?.cleanupPending == true)
                assertNull(app.settings.lastThread(removed))
                val prior = state.profiles.single { it.id == removed }
                val previousOwner = requireNotNull(ConversationScope.forProfile(prior, "synthetic-owner").owner)
                assertNotNull(dao.draft(removed, thread, previousOwner))
                assertTrue(old.drafts.isEmpty())
            }
            return ws
        } finally { withContext(Dispatchers.Main) { owners.clear() } }
    }

    private suspend fun review(ws: HostWorkspace) {
        val online = ws.copy(connection = ConnectionStatus.ONLINE, staleHistory = emptySet())
        assertFalse(online.canEditSession(thread, false))
        assertFalse(online.canResumePermissions(thread, manual = false))
        assertFalse(online.canResumePermissions(thread, true, summary.copy(sandboxPolicy = null)))
        val transport = PendingTransport()
        val sync = SessionSync()
        val queue = LocalQueue(sync)
        val changes = PermissionChanges(sync, queue)
        RpcClient(transport).use { rpc ->
            rpc.connect()
            sync.subscribe(thread) {
                val ticket = changes.startReview(thread)
                val report = CodexApi(rpc).resumeOrReadEmpty(thread)
                assertEquals("workspace-write", report.sandboxPolicy)
                assertTrue(online.canResumePermissions(thread, true, report))
                changes.finishReview(thread, ticket) { app.settings.permissionCheck(host, thread, it) }
            }
            sync.history(thread) { true }
            assertTrue(sync.isCurrent(thread))
            assertTrue(app.settings.permissionChecks(host).isEmpty())
            val cleared = online.copy(threadProblems = emptyMap())
            assertTrue(cleared.canEditSession(thread, false))
            // A synchronized subscription and a matching receipt cannot revive yesterday's queue.
            assertNull(queue.waitingAfter(cleared, thread))
            assertEquals(draft, cleared.drafts[thread])
            assertEquals(listOf("thread/resume"), transport.methods)
        }
    }

    @Test fun durableRecovery() = runBlocking {
        when (stage) {
            "arm" -> arm()
            "review" -> review(restore(pending = true))
            "verify", "upgrade" -> restore(pending = false)
            null -> {
                check(dao.savedHosts().none { it.id == host || it.id == removed })
                try {
                    arm()
                    review(restore(pending = true))
                    restore(pending = false)
                } finally {
                    for (id in listOf(host, removed)) {
                        dao.deleteWorkspace(id)
                        app.settings.removeHost(id)
                    }
                }
            }
            else -> error("Unknown restart test stage")
        }
        Unit
    }
}
