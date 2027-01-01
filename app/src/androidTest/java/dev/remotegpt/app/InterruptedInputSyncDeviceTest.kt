package dev.remotegpt.app

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.remotegpt.client.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.File

/** Real SSH/RPC against an isolated delayed local model fixture. */
@RunWith(AndroidJUnit4::class)
class InterruptedInputSyncDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun stopEditAndResendPreservesDraftAndHistoryAndChecksAttachments() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        Assume.assumeTrue(args.containsKey("statusFixturePort"))
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as RemoteApplication
        val endpoint = SshEndpoint(args.getString("sshHost") ?: "10.0.2.2", args.getString("sshPort")!!.toInt(), args.getString("sshUser")!!)
        val profile = HostProfile(name = "Interrupted input fixture", endpoint = endpoint, codexPath = args.getString("codexPath")!!)
        val credential = Credential(privateKey = File(app.filesDir, "device-test-key").readText(), passphrase = "fixture-only-passphrase")
        val prompts = object : SshPrompts {
            override suspend fun credential(id: String) = credential
            override suspend fun verifyHostKey(host: String, port: Int, algorithm: String, fingerprint: String) = fingerprint == args.getString("fingerprint")
            override suspend fun keyboard(prompt: KeyboardPrompt): List<String> = error("Unexpected keyboard prompt")
        }
        val vm = withContext(Dispatchers.Main) { app.workbench() }
        app.settings.trust(endpoint.host, endpoint.port, args.getString("fingerprint")!!)
        withContext(Dispatchers.Main) { vm.saveProfile(profile, mapOf(endpoint.credentialId to credential)) }.join()
        try {
            compose.waitUntil(10_000) { profile.id in vm.state.value.workspaces }
            withContext(Dispatchers.Main) { vm.selectHost(profile.id); vm.connect(profile.id) }
            compose.waitUntil(60_000) { vm.state.value.workspace.connection in setOf(ConnectionStatus.ONLINE, ConnectionStatus.ERROR) }
            assertEquals(vm.state.value.workspace.error, ConnectionStatus.ONLINE, vm.state.value.workspace.connection)
            SshConnection.connect(profile, prompts).use { ssh ->
                RpcClient(ProxyTransport(ssh)).use { rpc ->
                    rpc.connect()
                    val provider = buildJsonObject {
                        put("name", "Edit input fixture"); put("base_url", "http://127.0.0.1:${args.getString("statusFixturePort")}/v1")
                        put("wire_api", "responses"); put("requires_openai_auth", false); put("supports_websockets", false)
                    }
                    val thread = rpc.request("thread/start", buildJsonObject {
                        put("cwd", args.getString("fixtureRoot")!!); put("modelProvider", "remote_gpt_status_fixture"); put("model", "gpt-5.4")
                        put("approvalPolicy", "never"); put("sandbox", "read-only")
                        putJsonObject("config") { put("model_providers.remote_gpt_status_fixture", provider) }
                    }).obj("thread").string("id")!!
                    try {
                        val path = args.getString("fixtureRoot") + "/revision-note.txt"
                        ssh.command("printf fixture > " + shellQuote(path))
                        withContext(Dispatchers.Main) { vm.openThread(thread) }
                        compose.waitUntil(20_000) { vm.state.value.workspace.selectedThread == thread && !vm.state.value.workspace.loadingHistory }
                        withContext(Dispatchers.Main) {
                            vm.draftText("Original input")
                            vm.attachRemote(RemoteFile("revision-note.txt", path, false, 7, 0))
                            vm.send()
                        }
                        compose.waitUntil(15_000) { vm.state.value.draft.lastSubmission?.turnId?.isNotBlank() == true && vm.state.value.conversation?.activeTurn != null }
                        val original = vm.state.value.draft.lastSubmission!!
                        assertEquals("Original input", original.input.text)
                        assertEquals(listOf(path), original.input.attachments.map { it.remotePath })
                        var revisionAttempt = 0
                        suspend fun beginRevision(turn: String, text: String? = null) = withContext(Dispatchers.Main) {
                            revisionAttempt++
                            // Select the live row and click in one main-thread turn. A background wait
                            // followed by a second dispatch could cross the history refresh after stop.
                            // Collect only non-sensitive state flags for diagnosing a failed stop.
                            val transitions = mutableListOf<String>()
                            val ready = withTimeoutOrNull(20_000) {
                                vm.state.first { state ->
                                    val ws = state.workspace
                                    val history = ws.conversations[thread]
                                    val receipt = ws.results[thread]
                                    val flags = listOf(ws.selectedThread == thread, receipt?.status, receipt?.turnId == turn,
                                        history?.activeTurn != null, history?.baselineLoaded,
                                        history?.items?.lastOrNull()?.turnId == turn,
                                        history?.items?.any { it.turnId == turn && it.kind == "userMessage" },
                                        thread in ws.stoppingTurns, thread in ws.threadProblems,
                                        thread in ws.historySyncingThreads, ws.loadingHistory).joinToString("/")
                                    if (flags != transitions.lastOrNull()) {
                                        if (transitions.size == 6) transitions.removeAt(0)
                                        transitions.add(flags)
                                    }
                                    ws.selectedThread == thread && editableInterruptedMessage(ws, thread)?.turnId == turn
                                }
                            } ?: run {
                                val saved = runCatching {
                                    withTimeout(5_000) { Timeline.history(thread, CodexApi(rpc).history(thread)) }
                                }.getOrNull()
                                throw AssertionError("Edit #$revisionAttempt unavailable. Selected/status/receipt/active/" +
                                    "baseline/last/prompt/stopping/problem/sync/loading: $transitions. " +
                                    "Saved status=${saved?.historyTurns?.lastOrNull()?.status}, " +
                                    "prompt=${saved?.items?.any { it.turnId == turn && it.kind == "userMessage" }}")
                            }
                            val prompt = requireNotNull(editableInterruptedMessage(ready.workspace, thread))
                            val target = requireNotNull(ready.composerTarget())
                            val stale = prompt.copy(turnId = "previous-turn")
                            assertFalse(vm.editInterruptedInput(target, stale.identityKey))
                            assertNull(vm.state.value.draft.edit)
                            assertTrue("Live prompt did not open", vm.editInterruptedInput(target, prompt.identityKey))
                            val edit = requireNotNull(vm.state.value.draft.edit)
                            assertEquals(turn, edit.turnId)
                            assertEquals(prompt.id, edit.itemId)
                            assertNotEquals(target, vm.state.value.composerTarget())
                            if (text != null) vm.draftText(text)
                            assertEquals("Unsent next task", vm.state.value.draft.text)
                        }
                        // A start acknowledgement can precede both turn/started and the user row.
                        // This scenario verifies the two *saved* messages, so stop only once visible.
                        suspend fun visibleStop(turn: String): StopTarget = withTimeout(15_000) {
                            val shown = vm.state.first { state ->
                                state.stopTarget()?.turn == turn && state.conversation?.items?.any {
                                    it.turnId == turn && it.kind == "userMessage"
                                } == true
                            }
                            requireNotNull(shown.stopTarget())
                        }
                        val first = visibleStop(original.turnId)
                        val stops = withContext(Dispatchers.Main) {
                            vm.draftText("Unsent next task")
                            listOf(vm.interrupt(first), vm.interrupt(first))
                        }
                        stops.joinAll()
                        beginRevision(original.turnId, "Edited input")
                        assertEquals("interrupted", vm.state.value.workspace.results[thread]?.status)
                        assertEquals(1L, vm.syncTimings.count("rpc.turn/interrupt.ok"))
                        val model = vm.state.value.workspace.modelOptions.first()
                        withContext(Dispatchers.Main) { vm.selectModel(model.id); vm.selectEffort(model.efforts.firstOrNull()) }
                        assertEquals(model.id, vm.state.value.draft.edit!!.input.model)
                        assertEquals(model.efforts.firstOrNull(), vm.state.value.draft.edit!!.input.effort)
                        assertEquals("Unsent next task", vm.state.value.draft.text)
                        assertNull(vm.state.value.draft.model)
                        assertNull(vm.state.value.draft.effort)
                        withContext(Dispatchers.Main) { vm.flush() }.join()
                        val dao = app.database.workbench()
                        val login = checkNotNull(dao.historySource(profile.id)?.owner)
                        val persisted = wireJson.decodeFromString<Draft>(dao.draft(profile.id, thread, login)!!.json)
                        assertEquals("Unsent next task", persisted.text)
                        assertEquals("Edited input", persisted.edit!!.input.text)
                        assertEquals(original, persisted.lastSubmission)
                        withContext(Dispatchers.Main) { vm.cancelInterruptedEdit() }
                        beginRevision(original.turnId)
                        assertEquals("Original input", vm.state.value.draft.edit!!.input.text)
                        assertEquals("Unsent next task", vm.state.value.draft.text)
                        withContext(Dispatchers.Main) { vm.draftText("Revised input") }
                        val sends = vm.syncTimings.count("rpc.turn/start.ok")
                        ssh.command("rm -- " + shellQuote(path))
                        withContext(Dispatchers.Main) { vm.resendInterruptedInput() }.join()
                        assertEquals(sends, vm.syncTimings.count("rpc.turn/start.ok"))
                        assertEquals(app.getString(R.string.ui_edit_attachment_unavailable, "revision-note.txt"),
                            vm.state.value.draft.edit!!.error)
                        assertEquals("draft", vm.state.value.draft.edit!!.delivery)
                        ssh.command("printf fixture > " + shellQuote(path))
                        withContext(Dispatchers.Main) { vm.resendInterruptedInput(); vm.resendInterruptedInput() }
                        compose.waitUntil(20_000) { vm.state.value.draft.edit == null && vm.state.value.draft.lastSubmission?.turnId != original.turnId }
                        assertEquals(sends + 1, vm.syncTimings.count("rpc.turn/start.ok"))
                        assertEquals("Unsent next task", vm.state.value.draft.text)
                        assertEquals("Revised input", vm.state.value.draft.lastSubmission!!.input.text)
                        val second = visibleStop(vm.state.value.draft.lastSubmission!!.turnId)
                        withContext(Dispatchers.Main) { vm.interrupt(first) }.join()
                        assertEquals(second, vm.state.value.stopTarget())
                        assertEquals(1L, vm.syncTimings.count("rpc.turn/interrupt.ok"))
                        withContext(Dispatchers.Main) { vm.interrupt(second) }.join()
                        assertEquals(2L, vm.syncTimings.count("rpc.turn/interrupt.ok"))
                        compose.waitUntil(20_000) { vm.state.value.workspace.results[thread]?.turnId == second.turn &&
                            vm.state.value.workspace.results[thread]?.status == "interrupted" &&
                            vm.state.value.conversation?.activeTurn == null && !vm.state.value.workspace.loadingHistory }
                        val history = Timeline.history(thread, CodexApi(rpc).history(thread))
                        val messages = history.items.filter { it.kind == "userMessage" }
                        assertEquals(2, messages.size)
                        assertTrue(messages[0].text.startsWith("Original input"))
                        assertTrue(messages[1].text.startsWith("Revised input"))
                        assertEquals(2, messages[1].text.split(path).size)
                        beginRevision(messages[1].turnId, "Keep this revision")
                        val concurrent = rpc.request("turn/start", buildJsonObject {
                            put("threadId", thread)
                            putJsonArray("input") { add(buildJsonObject { put("type", "text"); put("text", "Other client task") }) }
                        }).obj("turn").string("id")!!
                        compose.waitUntil(10_000) { vm.state.value.conversation?.activeTurn == concurrent }
                        withContext(Dispatchers.Main) { vm.resendInterruptedInput() }.join()
                        assertEquals(sends + 1, vm.syncTimings.count("rpc.turn/start.ok"))
                        assertEquals("Keep this revision", vm.state.value.draft.edit!!.input.text)
                        CodexApi(rpc).interrupt(thread, concurrent)
                        compose.waitUntil(20_000) { vm.state.value.workspace.results[thread]?.turnId == concurrent &&
                            vm.state.value.workspace.results[thread]?.status == "interrupted" && vm.state.value.conversation?.activeTurn == null }
                        withContext(Dispatchers.Main) { vm.resendInterruptedInput() }.join()
                        assertEquals(sends + 1, vm.syncTimings.count("rpc.turn/start.ok"))
                        withContext(Dispatchers.Main) { vm.cancelInterruptedEdit() }
                        assertEquals("Unsent next task", vm.state.value.draft.text)
                    } finally {
                        runCatching { CodexApi(rpc).latestTurnStatus(thread)?.takeIf { it.string("status") == "inProgress" }?.string("id")?.let { CodexApi(rpc).interrupt(thread, it) } }
                        runCatching { CodexApi(rpc).archive(thread, true) }
                    }
                }
            }
        } finally {
            withContext(Dispatchers.Main) { vm.deleteProfile(profile) }.join()
        }
        Unit
    }
}
