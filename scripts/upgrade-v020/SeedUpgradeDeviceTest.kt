package dev.remotegpt.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.remotegpt.app.data.*
import dev.remotegpt.client.*
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.junit.Test
import org.junit.runner.RunWith

/** Compile with the 0.2.0 application, using its own serializers, database and Android Keystore. */
@RunWith(AndroidJUnit4::class)
class SeedUpgradeDeviceTest {
    @Test fun seed() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as RemoteApplication
        check(app.packageName == "dev.codetern.qa" && BuildConfig.VERSION_CODE == 66)
        val dao = app.database.workbench()
        check(dao.savedHosts().isEmpty()) { "Use a fresh QA emulator" }
        val host = UUID.fromString(InstrumentationRegistry.getArguments().getString("fixtureId")).toString()
        val thread = "upgrade-thread"
        val profile = HostProfile(id = host, name = "Offline upgrade", defaultCwd = "/fixture",
            endpoint = SshEndpoint("upgrade.invalid", 2201, "fixture", auth = AuthKind.INTERACTIVE),
            jumps = listOf(SshEndpoint("jump.invalid", 2202, "hop", auth = AuthKind.INTERACTIVE)),
            socketPath = "/fixture/control.sock", codexPath = "/fixture/codex")
        // An inert canary, unrelated to either endpoint. It cannot authenticate a connection.
        app.secrets.save(host, Credential(passphrase = host))
        app.settings.theme("dark")
        app.settings.location(host, profile.defaultCwd, thread)
        app.settings.activeHost(host)
        app.settings.results(host, mapOf(thread to ResultReceipt("turn", "completed", completedTurnId = "turn")))
        val messages = listOf(TimelineItem("q", "turn", "userMessage", "Offline question", true),
            TimelineItem("a", "turn", "agentMessage", "Offline answer", true))
        val patch = planConversationCache(null, Conversation(thread, messages, nextCursor = "obsolete"))
        val parts = patch.changed.flatMap { (key, chunks) ->
            chunks.mapIndexed { index, json -> ConversationItemRow(host, thread, key, index, json) }
        }
        dao.patchConversation(host, thread, patch.header, patch.reset, patch.removed, parts)
        dao.putThreads(listOf(ThreadRow(host, thread, wireJson.encodeToString(
            ThreadSummary(thread, "Saved in 0.2", profile.defaultCwd, reasoningEffort = "xhigh")))))
        val draft = Draft("Unsent offline", queued = listOf(QueuedInput("q", MessageInput("Queued offline"))))
        dao.putDraft(DraftRow(host, thread, wireJson.encodeToString(draft)))
        dao.putHost(HostRow(host, wireJson.encodeToString(profile)))
        check(app.secrets.read(host).passphrase == host)
        check(dao.savedHosts().single().id == host)
    }
}
