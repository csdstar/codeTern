package dev.remotegpt.app

import dev.remotegpt.app.data.ConversationScope
import dev.remotegpt.client.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SessionFreshnessTest {
    @Test fun replayedStartsAndOldUsageCannotReplaceTheNewTurn() {
        val turns = listOf(HistoryTurn("old", "completed", true), HistoryTurn("now", "inProgress", true))
        val state = HostWorkspace(conversations = mapOf("t" to Conversation("t", activeTurn = "now", historyTurns = turns)))
        fun start(id: String) = buildJsonObject { putJsonObject("turn") { put("id", id) } }
        fun usage(id: String) = buildJsonObject { put("turnId", id) }
        assertTrue(state.obsoleteTurnEvent("t", "turn/started", start("old")))
        assertFalse(state.obsoleteTurnEvent("t", "turn/started", start("now")))
        assertFalse(state.obsoleteTurnEvent("t", "turn/started", start("next")))
        assertTrue(state.obsoleteTurnEvent("t", "thread/tokenUsage/updated", usage("old")))
        assertFalse(state.obsoleteTurnEvent("t", "thread/tokenUsage/updated", usage("now")))
        assertFalse(state.obsoleteTurnEvent("t", "turn/completed", start("old")))
        val ended = HostWorkspace(results = mapOf("t" to ResultReceipt("now", "completed")))
        assertTrue(ended.obsoleteTurnEvent("t", "turn/started", start("now")))
        assertFalse(ended.obsoleteTurnEvent("t", "thread/tokenUsage/updated", usage("now")))
    }

    private val host = HostProfile(name = "fixture", endpoint = SshEndpoint("host.invalid", username = "alice"))
    private fun login(handle: String) = buildJsonObject {
        putJsonObject("account") { put("type", "chatgpt"); put("email", handle); put("planType", "free") }
    }

    @Test fun historyUsesProfileRouteAndAnOpaqueAccountBinding() {
        val user = login("person@example.invalid")
        val key = requireNotNull(host.historyScope(user))
        assertFalse(key.toString().contains("person@"))
        assertEquals(key, host.copy(name = "new label").historyScope(login("Person@example.invalid")))
        assertNotEquals(key, host.historyScope(login("other@example.invalid")))
        assertNotEquals(key, host.copy(endpoint = host.endpoint.copy(username = "bob")).historyScope(user))
        assertNotEquals(key, host.copy(socketPath = "/other.sock").historyScope(user))
        assertNotEquals(key, ConversationScope.forProfile(host, null))
        assertNull(host.historyScope(login(" ")))
        assertNull(host.historyScope(buildJsonObject { put("requiresOpenaiAuth", true) }))
        assertNull(host.historyScope(buildJsonObject {
            putJsonObject("account") { put("type", "unrecognized") }
            put("requiresOpenaiAuth", false)
        }))
    }

    @Test fun accountChangesAreLocalAndSeparateChatGptWorkspaces() {
        fun workspace(name: String) = buildJsonObject {
            putJsonObject("account") {
                put("type", "chatgpt"); put("email", "dev@example.invalid"); put("workspaceName", name)
            }
        }
        assertNotEquals(host.historyScope(workspace("one")), host.historyScope(workspace("two")))
        fun routed(user: String, team: String) = buildJsonObject {
            putJsonObject("account") { put("type", "chatgpt"); put("email", JsonNull) }
            put("userId", user)
            putJsonObject("workspaceRouting") { put("chatgptAccountId", team) }
        }
        val scope = host.historyScope(routed("user-a", "space-a"))
        assertNotNull(scope)
        assertNotEquals(scope, host.historyScope(routed("user-b", "space-a")))
        assertNotEquals(scope, host.historyScope(routed("user-a", "space-b")))
        val epochs = HistoryEpochs()
        val old = epochs["alice"]
        val other = epochs["bob"]
        epochs.invalidate("alice")
        assertSame(other, epochs["bob"])
        assertNotSame(old, epochs["alice"])
        epochs.clear()
        assertNotSame(other, epochs["bob"])
    }

    @Test fun disconnectKeepsLastGoodValuesButCannotRefreshAnUnreportedWindow() {
        val first = HostWorkspace(connection = ConnectionStatus.ONLINE, selectedThread = "a",
            conversations = mapOf("a" to Conversation("a")), drafts = mapOf("a" to Draft("untouched")),
            contextUsage = mapOf("a" to CodexContextUsage("turn", 24_000, 120_000)))
            .quotaRead(AccountRateLimits(RateLimitWindow(1, 300, 10), RateLimitWindow(2, 10080, 15)), 20)
        val offline = first.withStaleConnection("check permissions")
        assertTrue(offline.rateLimitsStale)
        assertEquals(20L, offline.accountRateLimitsUpdatedAt)
        assertEquals(first.accountRateLimits, offline.accountRateLimits)
        assertTrue("a" in offline.staleHistory)
        assertNull(offline.contextUsage.getValue("a").remainingPercent)
        assertSame(offline, offline.quotaEvent(buildJsonObject {}, 21))
        val changed = offline.quotaEvent(buildJsonObject {
            putJsonObject("rateLimits") { putJsonObject("primary") { put("usedPercent", 10) } }
        }, 30)
        assertEquals(10, changed.accountRateLimits?.primary?.usedPercent)
        assertNull(changed.accountRateLimits?.secondary)
        val failed = changed.quotaRead(null, 40)
        assertTrue(failed.accountRateLimitError)
        assertEquals(30L, failed.accountRateLimitsUpdatedAt)
        assertTrue(failed.rateLimitsStale)
        assertEquals(first.drafts, failed.resetUsage().resetHistory().drafts)
        assertNull(failed.resetUsage().accountRateLimits)
    }

    @Test fun observersCannotInheritAnActiveWritersContextReports() {
        val report = buildJsonObject {
            put("threadId", "a"); put("turnId", "t")
            putJsonObject("tokenUsage") {
                put("modelContextWindow", 100000)
                putJsonObject("last") { put("totalTokens", 21000) }
            }
        }
        val fresh = HostWorkspace().withContextEvent("a", "thread/tokenUsage/updated", report, 3)
        assertEquals(21, fresh.contextUsage.getValue("a").usedPercent)
        val busy = fresh.copy(threadProblems = mapOf("a" to ThreadProblem("", writerConflict = true))).withStaleThread("a")
        assertSame(busy, busy.withContextEvent("a", "thread/tokenUsage/updated", report, 9))
        assertNull(busy.contextUsage.getValue("a").usedPercent)
    }
}
