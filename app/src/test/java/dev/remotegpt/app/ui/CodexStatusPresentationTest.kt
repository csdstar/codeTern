package dev.remotegpt.app.ui

import dev.remotegpt.app.ConnectionStatus
import dev.remotegpt.app.HostWorkspace
import dev.remotegpt.app.ThreadProblem
import dev.remotegpt.client.*
import org.junit.Assert.*
import org.junit.Test

class CodexStatusPresentationTest {
    private val usage = CodexContextUsage("turn", usedTokens = 44_000L, windowTokens = 112_000L)
    private val online = HostWorkspace(connection = ConnectionStatus.ONLINE, selectedThread = "a",
        contextUsage = mapOf("a" to usage))

    @Test fun onlyCurrentAndSubscribedSamplesAppearAsLive() {
        assertSame(usage, online.statusContext())
        assertNull(online.copy(selectedThread = "b").statusContext())
        for (ws in listOf(
            online.copy(connection = ConnectionStatus.RECONNECTING),
            online.copy(loadingHistory = true),
            online.copy(staleHistory = setOf("a")),
            online.copy(threadProblems = mapOf("a" to ThreadProblem("busy", writerConflict = true))),
            online.copy(conversations = mapOf("a" to Conversation("a", activeTurn = "different"))),
        )) {
            val sample = requireNotNull(ws.statusContext())
            assertTrue(sample.stale)
            assertNull(sample.remainingPercent)
            assertEquals(usage.usedTokens, sample.usedTokens)
        }
        assertFalse(usage.stale)
        assertTrue(online.copy(loadingHistory = true).staleSessionStatus("a"))
        assertFalse(online.staleSessionStatus("a"))
    }

    @Test fun resetBoundariesAndRefreshFailureAreNeverInferredAsFullQuota() {
        val window = RateLimitWindow(80, 300, 20)
        val limits = AccountRateLimits(window, RateLimitWindow(60, 10080, 50), additionalBuckets =
            listOf(AccountRateLimitBucket("model", null, null, RateLimitWindow(15, null, 30))))
        assertEquals(20L, limits.nextQuotaReset(19))
        assertFalse(window.expiredAt(19))
        assertTrue(window.expiredAt(20))
        assertEquals(30L, limits.nextQuotaReset(20))
        assertEquals(50L, limits.nextQuotaReset(30))
        assertNull(limits.nextQuotaReset(50))
        assertFalse(online.staleQuota())
        assertTrue(online.copy(accountRateLimitError = true).staleQuota())
        assertTrue(online.copy(rateLimitsStale = true).staleQuota())
        assertTrue(online.copy(connection = ConnectionStatus.OFFLINE).staleQuota())
    }

    @Test fun opaqueMetadataDoesNotEchoCredentialsOrDirectionalText() {
        for (value in listOf("user@example.com", "sk-sample", "Bearer sample", "http://host", "a\u202eb", "api\nkey")) {
            assertNull(value.statusText())
        }
        assertEquals("example-model", "example-model".statusText())
        assertEquals("/tmp/test", "/tmp/test".statusText())
    }
}
