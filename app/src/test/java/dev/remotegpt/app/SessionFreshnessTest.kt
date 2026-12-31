package dev.remotegpt.app

import dev.remotegpt.app.data.ConversationScope
import dev.remotegpt.client.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SessionFreshnessTest {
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

    @Test fun disconnectKeepsLastGoodValuesButCannotRefreshAnUnreportedWindow() {
        val first = HostWorkspace(connection = ConnectionStatus.ONLINE, selectedThread = "a",
            conversations = mapOf("a" to Conversation("a")), drafts = mapOf("a" to Draft("untouched")),
            contextUsage = mapOf("a" to CodexContextUsage("turn", 24_000, 120_000)))
            .quotaRead(AccountRateLimits(RateLimitWindow(1, 300, 10), RateLimitWindow(2, 10080, 15)), 20)
        val offline = first.withStaleConnection()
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
