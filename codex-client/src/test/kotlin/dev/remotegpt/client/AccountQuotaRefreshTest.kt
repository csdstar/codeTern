package dev.remotegpt.client

import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import kotlin.test.*

class AccountQuotaRefreshTest {
    private val refresh = AccountQuotaRefresh()
    private val baseline = AccountRateLimits(RateLimitWindow(20, 300, 1_000), RateLimitWindow(48, 10_080, 2_000),
        planType = "plus", additionalBuckets = listOf(
            AccountRateLimitBucket("model", "Example model", RateLimitWindow(9, 60, 700), null),
        ))

    private fun observe(fields: String) {
        refresh.observe(wireJson.parseToJsonElement("""{"rateLimits":{$fields}}""").jsonObject)
    }

    @Test fun firstReadKeepsAllWindowsAndNewerEventsWin() {
        val ticket = refresh.begin()
        assertTrue(refresh.reading)
        observe(""""secondary":{"usedPercent":53}""")
        observe(""""secondary":{"usedPercent":53}""")
        observe(""""limitId":"model","primary":{"usedPercent":12},"limitName":null""")
        val merged = assertNotNull(refresh.finish(ticket, baseline))
        assertFalse(refresh.reading)
        assertEquals(baseline.copy(secondary = RateLimitWindow(53, 10_080, 2_000),
            additionalBuckets = listOf(baseline.additionalBuckets.first().copy(
                primary = RateLimitWindow(12, 60, 700)))), merged.limits)
    }

    @Test fun orderedReplayNeverResurrectsOldResetsOrDropsNewIndependentBuckets() {
        val ticket = refresh.begin()
        observe(""""primary":{"usedPercent":40,"windowDurationMins":60}""")
        observe(""""primary":{"usedPercent":5,"windowDurationMins":300}""")
        observe(""""limitId":"new","limitName":"New model","secondary":{"usedPercent":1,"resetsAt":4000}""")
        observe(""""planType":"pro"""")
        val result = assertNotNull(refresh.finish(ticket, baseline))
        assertEquals(baseline.copy(primary = RateLimitWindow(5, 300, null), planType = "pro",
            additionalBuckets = baseline.additionalBuckets + AccountRateLimitBucket(
                "new", "New model", null, RateLimitWindow(1, null, 4_000))), result.limits)
    }

    @Test fun failedInitialReadClearsLoadingAndTheNextReadDoesNotInheritEvents() {
        val first = refresh.begin()
        assertEquals(AccountQuotaRefresh.Outcome(null), refresh.finish(first, null))
        assertFalse(refresh.reading)
        val retry = refresh.begin()
        observe(""""primary":{"usedPercent":80}""")
        assertEquals(AccountQuotaRefresh.Outcome(null), refresh.finish(retry, null))
        assertFalse(refresh.reading)
        observe(""""primary":{"usedPercent":95}""")
        val next = refresh.begin()
        assertSame(baseline, refresh.finish(next, baseline)?.limits)
        assertNull(refresh.finish(next, baseline))
    }

    @Test fun resetAndOverlappingReadsFenceOldResultsWithoutClearingTheNewOne() {
        val old = refresh.begin()
        observe(""""primary":{"usedPercent":99}""")
        refresh.reset()
        assertFalse(refresh.reading)
        val superseded = refresh.begin()
        val current = refresh.begin()
        assertNull(refresh.finish(old, baseline))
        assertNull(refresh.finish(superseded, null))
        assertTrue(refresh.reading)
        observe(""""limitId":"bad@example.com","primary":{"usedPercent":99}""")
        observe(""""primary":{"usedPercent":-1}""")
        assertSame(baseline, refresh.finish(current, baseline)?.limits)
        assertFalse(refresh.reading)
    }

    @Test fun excessiveChangesKeepTheLiveDisplayInsteadOfApplyingAnIncompleteRead() {
        val ticket = refresh.begin()
        repeat(200) { observe(""""primary":{"usedPercent":${it % 100}}""") }
        assertEquals(AccountQuotaRefresh.Outcome(null), refresh.finish(ticket, baseline))
        assertFalse(refresh.reading)
        assertSame(baseline, refresh.finish(refresh.begin(), baseline)?.limits)
    }
}
