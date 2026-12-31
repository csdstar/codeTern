package dev.remotegpt.app

import dev.remotegpt.client.HostProfile
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AccountGateTest {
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
        assertEquals(AccountGate.Change.CHECK_AGAIN, gate.updated(routing = false))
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
