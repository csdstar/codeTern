package dev.remotegpt.app

import dev.remotegpt.client.HostProfile
import dev.remotegpt.client.ModelOption
import dev.remotegpt.client.ThreadSummary
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AccountGateTest {
    @Test fun accountChangeClosesOnlyItsOwnPreviewAndKeepsOfflineImagesOnOtherHosts() {
        val a = HostWorkspace(imagePreviews = mapOf("/result.png" to "local-a"), imageLoading = setOf("/next.png"))
        val b = HostWorkspace(imagePreviews = mapOf("/result.png" to "local-b"), imageLoading = setOf("/next.png"))
        val state = WorkbenchState(activeHost = "h1", workspaces = mapOf("h1" to a, "h10" to b),
            previewImage = "local-a")
        val cleared = state.withoutHostImages("h1")
        assertNull(cleared.previewImage)
        assertTrue(cleared.workspace.imagePreviews.isEmpty())
        assertTrue(cleared.workspace.imageLoading.isEmpty())
        assertSame(b, cleared.workspaces.getValue("h10"))
        assertEquals("local-b", state.copy(previewImage = "local-b").withoutHostImages("h1").previewImage)
        assertEquals(a.imagePreviews, a.withStaleConnection("offline").imagePreviews)
        assertSame(state, state.withoutHostImages("missing"))
    }

    @Test fun startupWaitsForAStableIdentityBeforeAnyRestoreOrWrite() = runTest {
        val gate = AccountGate()
        val sent = mutableListOf<String>()
        val first = CompletableDeferred<String>()
        val owner = CompletableDeferred<String>()
        val binds = mutableListOf<String>()
        val reconnect = launch(start = CoroutineStart.UNDISPATCHED) {
            val ready = gate.verify(read = {
                sent += "account/read"
                if (sent.size == 1) first.await() else owner.await()
            }, bind = { binds += it })
            if (ready && binds.single() == "previous") sent += "thread/resume"
        }
        assertFalse(gate.ready)
        assertEquals(AccountGate.Change.REVOKE_AND_CHECK_AGAIN, gate.updated(routing = false))
        first.complete("previous")
        owner.complete("replacement")
        reconnect.join()
        assertTrue(gate.ready)
        assertEquals(listOf("account/read", "account/read"), sent)
        assertEquals(listOf("replacement"), binds)
        assertEquals(AccountGate.Change.ROUTING, gate.updated(routing = true))
        assertTrue(gate.ready)
        assertEquals(AccountGate.Change.REPLACE, gate.updated(routing = false))
        assertFalse(gate.ready)
        assertEquals(AccountGate.Change.REPLACE, gate.updated(routing = true))
        assertTrue(runCatching { gate.verify({ Unit }, { fail("retired") }) }.isFailure)
        assertFalse(gate.ready)
    }

    @Test fun disconnectDuringBindingOrRepeatedChangesNeverGrantAccess() = runTest {
        val waiting = AccountGate()
        assertFalse(waiting.verify({ 1 }) { waiting.retire() })
        assertFalse(waiting.ready)
        val changing = AccountGate()
        var attempts = 0
        assertFalse(changing.verify({ ++attempts }) { changing.updated(false) })
        assertEquals(3, attempts)
        assertFalse(changing.ready)
        val offline = AccountGate()
        assertNull(withTimeoutOrNull(150) { offline.verify({ awaitCancellation() }, { fail("late read") }) })
        assertFalse(offline.ready)
    }

    @Test fun missingOrMalformedAccountCannotRevokeOfflineHistoryOrGrantAccess() {
        val host = HostProfile(id = "test")
        fun read(json: String) = host.accountRead(Json.parseToJsonElement(json).jsonObject)
        listOf(
            """{}""", """{"account":null}""", """{"requiresOpenaiAuth":true}""",
            """{"account":null,"requiresOpenaiAuth":"true"}""",
            """{"account":null,"requiresOpenaiAuth":"false"}""",
            """{"account":{"type":"unknown"},"requiresOpenaiAuth":false}""",
            """{"account":{"type":"chatgpt","email":" "},"requiresOpenaiAuth":true}""",
            """{"account":{"type":"chatgpt"},"userId":123}""",
        ).forEach { assertSame(it, AccountRead.Unverified, read(it)) }
        assertSame(AccountRead.SignedOut, read("""{"account":null,"requiresOpenaiAuth":true}"""))
        val custom = read("""{"account":null,"requiresOpenaiAuth":false}""") as AccountRead.Verified
        assertNull(custom.account.type)
        assertEquals(custom, read("""{"requiresOpenaiAuth":false}"""))
        val chat = read("""{"account":{"type":"chatgpt"},"userId":"a"}""") as AccountRead.Verified
        assertNotEquals(custom.scope, chat.scope)
    }

    @Test fun changesDuringBindInvalidateTheTicketButOnlyLoginChangesRevoke() = runTest {
        val gate = AccountGate()
        var attempts = 0
        val accepted = mutableListOf<Int>()
        assertTrue(gate.verify(read = { ++attempts }) { attempt ->
            val ticket = gate.generation
            if (attempt == 1) assertEquals(AccountGate.Change.CHECK_AGAIN, gate.updated(true))
            if (attempt == 2) assertEquals(AccountGate.Change.REVOKE_AND_CHECK_AGAIN, gate.updated(false))
            if (ticket == gate.generation) accepted += attempt
        })
        assertEquals(listOf(3), accepted)
    }

    @Test fun switchingAccountsClearsOldCapabilitiesWithoutRewritingDraftsOrOtherHosts() {
        val option = ModelOption("old", "Old", listOf("high"), "high", true)
        val before = HostWorkspace(
            model = option.id, models = listOf(option.id to option.name), modelOptions = listOf(option),
            collaborationModes = setOf("plan"), goalSupported = true, goalBusy = setOf("t"),
            modePickerThread = "t", archivingThreads = setOf("t"),
            drafts = mapOf("t" to Draft("local", delivery = "uncertain", pendingId = "fence")),
        )
        assertEquals(HostWorkspace(drafts = before.drafts), before.resetUsage())
        val undo = ArchiveUndo("host", ThreadSummary("t", "archived", "/test"))
        val original = WorkbenchState(archiveUndo = undo)
        assertSame(original, original.withoutArchiveUndo("other"))
        assertNull(original.withoutArchiveUndo("host").archiveUndo)
    }

    @Test fun failedLogoutMustFinishBeforeAnAnonymousIdentityCanBindAgain() = runTest {
        val calls = mutableListOf<String>()
        var available = false
        val cleanup = AccountCleanup { host ->
            calls += host
            if (!available) throw java.io.IOException("fixture storage unavailable")
        }
        assertTrue(runCatching { cleanup.revoke("lab") }.isFailure)
        cleanup.finish("other")
        val gate = AccountGate()
        suspend fun reconnect() = gate.verify({ "lab" }) { cleanup.finish(it) }
        assertTrue(runCatching { reconnect() }.isFailure)
        assertFalse(gate.ready)
        available = true
        assertTrue(reconnect())
        cleanup.finish("lab")
        assertEquals(listOf("lab", "lab", "lab"), calls)
    }

    @Test fun interruptedLogoutSurvivesAProcessRestartAndRunsBeforeRestoringAnOfflineIndex() = runTest {
        val journal = mutableSetOf<String>()
        val summaries = mutableMapOf("lab" to "old", "other" to "unchanged")
        val receipts = summaries.toMutableMap()
        val selected = summaries.toMutableMap()
        var failAt = 1
        fun process() = AccountCleanup(persisted = { it in journal }) { host ->
            journal += host
            receipts.remove(host)
            if (failAt == 1) throw java.io.IOException("interrupted after deleting results")
            summaries.remove(host)
            if (failAt == 2) throw java.io.IOException("interrupted before preferences")
            selected.remove(host)
            journal.remove(host)
        }
        assertTrue(runCatching { process().revoke("lab") }.isFailure)
        assertEquals("old", selected["lab"])
        failAt = 2
        assertTrue(runCatching { process().finish("lab") }.isFailure)
        assertEquals(setOf("lab"), journal)
        failAt = 0
        val startup = process()
        startup.finish("other")
        startup.finish("lab")
        assertTrue(journal.isEmpty())
        for (index in listOf(receipts, summaries, selected)) assertEquals(mapOf("other" to "unchanged"), index)
        selected["lab"] = "replacement"
        process().finish("lab")
        assertEquals("replacement", selected["lab"])
    }

    @Test fun anonymousLoginChangeSeparatesKeysWithoutReadingTheKey() {
        val host = HostProfile(id = "local")
        val api = buildJsonObject { putJsonObject("account") { put("type", "apiKey") } }
        assertNotNull(host.historyScope(api))
        assertNotEquals(host.historyScope(api), host.historyScope(api, "next"))
        assertNotEquals(host.historyScope(api, "first"), host.historyScope(api, "next"))
    }

    @Test fun routingOnlyRefinesASameConnectionWithBothOriginalFields() {
        val host = HostProfile(id = "local")
        fun identity(email: String, team: String, routed: Boolean) = buildJsonObject {
            putJsonObject("account") {
                put("type", "chatgpt"); put("email", email); put("workspaceName", team)
            }
            if (routed) {
                put("userId", "user")
                putJsonObject("workspaceRouting") { put("chatgptAccountId", "confirmed") }
            }
        }
        val basic = identity("user@example.invalid", "team", false)
        val old = host.historyScope(basic)
        assertFalse(host.routesSameAccount(old, basic))
        val full = identity("user@example.invalid", "team", true)
        assertTrue(host.routesSameAccount(old, full))
        assertNotEquals(old, host.historyScope(full))
        assertEquals(host.historyScope(full), host.historyScope(full, "new"))
        assertFalse(host.routesSameAccount(old, identity("user@example.invalid", "other", true)))
        assertFalse(host.routesSameAccount(old, identity("other@example.invalid", "team", true)))
        assertFalse(host.routesSameAccount(host.historyScope(full), identity("user@example.invalid", "team", true)))
    }
}
