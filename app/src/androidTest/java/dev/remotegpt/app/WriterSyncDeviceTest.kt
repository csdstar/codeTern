package dev.remotegpt.app

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.remotegpt.client.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.File

/** Only the private writer script can advance the synthetic turn. Signals use its temporary SSH directory. */
@RunWith(AndroidJUnit4::class)
class WriterSyncDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun independentWriterCanFinishWhileForegroundReaderFollowsSavedTools() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        Assume.assumeTrue(args.containsKey("statusFixturePort"))
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as RemoteApplication
        val endpoint = SshEndpoint(args.getString("sshHost") ?: "10.0.2.2", args.getString("sshPort")!!.toInt(), args.getString("sshUser")!!)
        val profile = HostProfile(name = "Saved turns fixture", endpoint = endpoint, codexPath = args.getString("codexPath")!!)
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
                val root = checkNotNull(args.getString("fixtureRoot"))
                require(File(root).name.startsWith("remote-gpt-ssh-"))
                suspend fun signal(stage: String) { ssh.command("touch -- " + shellQuote("$root/observer-$stage")) }
                suspend fun awaitFile(stage: String): String = withTimeout(30_000) {
                    val path = shellQuote("$root/observer-$stage")
                    var output: String
                    do {
                        output = ssh.command("if [ -f $path ]; then printf 'ready '; cat -- $path; fi")
                        if (output.isBlank()) delay(200)
                    } while (output.isBlank())
                    check(output.startsWith("ready"))
                    output.removePrefix("ready").trim()
                }
                signal("ready")
                val thread = awaitFile("thread")
                check(thread.isNotBlank())
                fun ws() = vm.state.value.workspace
                fun idle() = !ws().loadingHistory && thread !in ws().historySyncingThreads && thread !in ws().loadingDetails
                fun items() = ws().conversations[thread]?.items.orEmpty()
                fun tools() = items().filter { it.kind == "dynamicToolCall" }
                fun count(method: String) = vm.syncTimings.count("rpc.$method.ok") + vm.syncTimings.count("rpc.$method.failed")
                fun assertReadOnly() {
                    assertTrue(ws().observing(thread))
                    assertEquals(ConnectionStatus.ONLINE, ws().connection)
                    assertEquals(0L, count("turn/start") + count("turn/interrupt") + count("thread/settings/update"))
                }
                withContext(Dispatchers.Main) { vm.refreshThreads() }.join()
                val prior = count("thread/resume")
                withContext(Dispatchers.Main) { vm.openThread(thread) }
                compose.waitUntil(30_000) { idle() && ws().observing(thread) && tools().size == 1 }
                assertReadOnly()
                assertNotEquals("interrupted", ws().results[thread]?.status)
                val first = tools().single()
                assertEquals("fixture_check", first.dynamicToolCall?.tool)
                withContext(Dispatchers.Main) { vm.draftText("Do not send"); vm.send() }.join()
                assertEquals("Do not send", vm.state.value.draft.text)
                signal("first")
                // No manual refresh: the writer saves another tool without changing the summary.
                compose.waitUntil(35_000) { idle() && tools().size == 2 }
                assertReadOnly()
                assertEquals(first.id, tools().first().id)
                assertEquals(2, tools().map { it.id }.distinct().size)
                assertTrue(tools().all { it.turnId == first.turnId && it.dynamicToolCall?.success == true })
                assertEquals(prior + 1, count("thread/resume"))
                val beforeLoss = items().map { it.id }
                val lossAt = android.os.SystemClock.elapsedRealtime()
                signal("second")
                // The fixture drops our SSH stream and holds the next connection until
                // we acknowledge the offline state. The writer completes during this gap.
                compose.waitUntil(20_000) { ws().connection != ConnectionStatus.ONLINE }
                val detectedAt = android.os.SystemClock.elapsedRealtime()
                assertTrue(ws().observing(thread))
                assertEquals(thread, ws().selectedThread)
                assertEquals(beforeLoss, items().map { it.id })
                assertEquals("Do not send", vm.state.value.draft.text)
                assertEquals(prior + 1, count("thread/resume"))
                signal("offline")
                compose.waitUntil(50_000) {
                    ws().connection == ConnectionStatus.ONLINE && idle() &&
                        items().lastOrNull()?.text == "Reply 7" && tools().size == 2
                }
                val restoredAt = android.os.SystemClock.elapsedRealtime()
                println("Reader recovery detected_ms=${detectedAt - lossAt} ready_ms=${restoredAt - lossAt}")
                assertEquals(beforeLoss, items().take(beforeLoss.size).map { it.id })
                assertReadOnly()
                assertEquals("completed", ws().results[thread]?.status)
                assertEquals(listOf("userMessage", "dynamicToolCall", "dynamicToolCall", "agentMessage"),
                    items().filter { it.turnId == first.turnId }.map { it.kind })
                withContext(Dispatchers.Main) { vm.loadOlder() }
                compose.waitUntil(20_000) { idle() && ws().conversations[thread]?.historyTurns?.size == 8 }
                assertEquals((0..7).map { "Input $it" }, items().filter { it.kind == "userMessage" }.map { it.text })
                assertEquals((0..7).map { "Reply $it" }, items().filter { it.kind == "agentMessage" }.map { it.text })
                assertEquals(prior + 1, count("thread/resume"))
                signal("final")
                awaitFile("released")
                assertReadOnly()
                withContext(Dispatchers.Main) { vm.retryThreadWrite() }
                compose.waitUntil(25_000) { idle() && !ws().observing(thread) }
                assertFalse(thread in ws().threadProblems)
                assertEquals(prior + 2, count("thread/resume"))
                assertEquals("Do not send", vm.state.value.draft.text)
                assertEquals(0L, count("turn/start"))

                // A saved thread from a removed provider remains browsable, with a distinct reason.
                val archived = awaitFile("provider")
                check(archived.isNotBlank() && archived != thread)
                withContext(Dispatchers.Main) { vm.openThread(archived) }
                compose.waitUntil(30_000) {
                    ws().observing(archived) && !ws().loadingHistory && archived !in ws().historySyncingThreads &&
                        ws().conversations[archived]?.items?.lastOrNull()?.kind == "agentMessage"
                }
                val problem = ws().threadProblems.getValue(archived)
                assertTrue(problem.providerConflict)
                assertFalse(problem.writerConflict)
                assertEquals(listOf("userMessage", "agentMessage"), ws().conversations.getValue(archived).items.map { it.kind })
                withContext(Dispatchers.Main) { vm.draftText("Local only"); vm.send() }.join()
                assertEquals("Local only", vm.state.value.draft.text)
                assertEquals(0L, count("turn/start") + count("turn/interrupt") + count("thread/settings/update"))
                assertEquals(prior + 3, count("thread/resume"))
            }
        } finally {
            withContext(Dispatchers.Main) { vm.deleteProfile(profile) }.join()
        }
    }
}
