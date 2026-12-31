package dev.remotegpt.client

import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import kotlin.test.*

class CodexStatusTest {
    private fun json(value: String) = wireJson.parseToJsonElement(value).jsonObject
    private fun sample(previous: CodexContextUsage? = null, turn: String = "t", at: Long = 7,
                       values: String = """"last":{"totalTokens":44000},"total":{"totalTokens":400000},"modelContextWindow":112000""") =
        reduceCodexContext(previous, "thread/tokenUsage/updated",
            json("""{"threadId":"thread","turnId":"$turn","tokenUsage":{$values}}"""), at)
    private fun turn(previous: CodexContextUsage?, id: String, method: String = "turn/started") =
        reduceCodexContext(previous, method, json("""{"threadId":"thread","turn":{"id":"$id"}}"""), 6)
    private fun compact(previous: CodexContextUsage?, method: String, id: String = "c") =
        reduceCodexContext(previous, "item/$method",
            json("""{"threadId":"thread","turnId":"t","item":{"type":"contextCompaction","id":"$id"}}"""), 8)

    @Test fun rawOccupancyIsSeparateFromCliBaselineAndCumulativeTotals() {
        val out = assertNotNull(sample())
        assertEquals(44_000L, out.usedTokens)
        assertEquals(400_000L, out.totalTokens)
        assertEquals(39, out.usedPercent)
        assertEquals(68, out.remainingPercent)
        assertEquals(7L, out.updatedAt)
        assertEquals(100, out.copy(usedTokens = 1).remainingPercent)
        assertEquals(0, out.copy(usedTokens = Long.MAX_VALUE).remainingPercent)
        assertEquals(0, out.copy(windowTokens = CODEX_CONTEXT_BASELINE).remainingPercent)
        assertNull(out.copy(stale = true).remainingPercent)
        assertNull(out.copy(stale = true).usedPercent)
    }

    @Test fun missingAndMalformedDataNeverCreateFakeCapacity() {
        val valid = sample()
        for (bad in listOf("null", "-1", "0", "true", "{}", "0.5", "\"12000\"", "9223372036854775808")) {
            val data = sample(valid, values = """"last":{"totalTokens":$bad},"modelContextWindow":112000""")
            assertNull(data?.usedPercent)
            assertNull(data?.remainingPercent)
            assertNull(sample(valid, values = """"last":{"totalTokens":20000},"modelContextWindow":$bad""")?.remainingPercent)
        }
        val totalOnly = sample(values = """"total":{"totalTokens":50000}""")
        assertEquals(50_000L, totalOnly?.totalTokens)
        assertNull(totalOnly?.remainingPercent)
        assertSame(valid, sample(valid, values = ""))
        assertSame(valid, reduceCodexContext(valid, "thread/tokenUsage/updated", json("{}"), 9))
        assertSame(valid, reduceCodexContext(valid, "item/agentMessage/delta", json("""{"threadId":"thread"}"""), 9))
        assertNull(reduceCodexContext(valid, "thread/rollback", json("{}"), 9))
    }

    @Test fun turnBoundaryDropsOldWindowAndRejectsLateEvents() {
        val running = turn(sample(), "new")
        assertNull(running?.windowTokens)
        assertSame(running, turn(running, "new"))
        assertSame(running, sample(running, "t"))
        assertSame(running, turn(running, "t", "turn/completed"))
        val loaded = sample(running, "new")
        val complete = turn(loaded, "new", "turn/completed")
        assertEquals(68, complete?.remainingPercent)
        assertEquals(7L, complete?.updatedAt)
        assertSame(complete, sample(complete, "new"))
    }

    @Test fun staleActiveTurnAcceptsAReportAfterMissingTheNextStart() {
        val before = assertNotNull(sample(turn(null, "t")))
        val offline = before.copy(stale = true, compacting = false)
        assertSame(before, sample(before, "next"))
        val recovered = assertNotNull(sample(offline, "next", 100))
        assertEquals("next", recovered.turnId)
        assertFalse(recovered.stale)
        assertEquals(68, recovered.remainingPercent)
        assertSame(recovered, sample(recovered, "t", 101))
    }

    @Test fun compactionAcceptsRecomputedUsageOnEitherSideOfTheCompletionMarker() {
        val prior = sample()
        val start = compact(prior, "started")
        assertTrue(assertNotNull(start).compacting)
        assertNull(start?.usedTokens)
        val before = sample(start, at = 9)
        assertNull(before?.remainingPercent)
        assertSame(before, compact(before, "completed", "other"))
        val completed = compact(before, "completed")
        assertEquals(68, completed?.remainingPercent)
        assertEquals(9L, completed?.updatedAt)
        assertSame(completed, compact(completed, "completed"))
        val without = compact(start, "completed")
        assertNull(without?.remainingPercent)
        assertEquals(68, sample(without, at = 10)?.remainingPercent)
        assertNull(compact(prior, "completed")?.remainingPercent)
    }

    @Test fun accountAndPlanNeverEchoArbitraryMetadata() {
        assertEquals(CodexAccount(null, null), parseCodexAccount(json("""{"account":null}""")))
        assertEquals(CodexAccount("chatgpt", "pro"), parseCodexAccount(json("""
            {"account":{"type":"chatgpt","planType":"pro","email":"ignored@example.com","workspaceName":"private"}}
        """)))
        for (type in listOf("apiKey", "amazonBedrock", "gcp")) {
            assertEquals(CodexAccount(type, null), parseCodexAccount(json("""
                {"account":{"type":"$type","planType":"pro","apiKey":"not-for-display"}}
            """)))
        }
        assertEquals(CodexAccount(null, null), parseCodexAccount(json("""{"account":{"type":"private","planType":"plus"}}""")))
        assertNull(parseAccountRateLimits(json("""{"rateLimits":{"planType":"private@example.com"}}""")))
        val future = parseAccountRateLimits(json("""{"rateLimits":{"planType":"future_plan"}}"""))
        assertEquals("future_plan", future?.planType)
        assertNull(knownCodexPlan(future?.planType))
        assertNull(parseCodexAccount(json("""{"account":{"type":"chatgpt","planType":"private"}}""")).planType)
    }

    @Test fun fullReadPrefersValidPublicMetadataAndRejectsInvalidIndependentIds() {
        val limits = assertNotNull(parseAccountRateLimits(json("""
            {"rateLimitsByLimitId":{
                "codex":{"primary":{"usedPercent":20},"planType":"unknown"},
                "model":{"limitName":"private@example.com","primary":{"usedPercent":10}},
                "bad":{"limitId":"invalid\u202e","primary":{"usedPercent":80}},
                "bad2":{"limitId":42,"primary":{"usedPercent":70}}
            },"rateLimits":{"planType":"plus"}}
        """)))
        assertEquals("plus", limits.planType)
        assertNull(limits.additionalBuckets.single().name)
        assertEquals("model", limits.additionalBuckets.single().id)
        for (id in listOf(" ", "sk-sample", "Bearer example", "private@example.com", "bad\\nname")) {
            assertSame(limits, mergeAccountRateLimits(limits,
                json("""{"rateLimits":{"limitId":"$id","primary":{"usedPercent":99}}}""")))
        }
    }

    @Test fun sparseUpdatesPreserveSiblingsMetadataAndReferenceForIdenticalValues() {
        val limits = AccountRateLimits(RateLimitWindow(13, 300, 900), RateLimitWindow(14, 10080, 1900), "pro",
            listOf(AccountRateLimitBucket("independent", "Example model", RateLimitWindow(47, 30, 100), null)))
        fun merge(fields: String) = mergeAccountRateLimits(limits, json("""{"rateLimits":{$fields}}"""))
        assertSame(limits, merge(""""primary":{"usedPercent":13},"planType":null"""))
        assertSame(limits, merge(""""limitId":"independent","primary":{"usedPercent":47}"""))
        assertSame(limits, merge(""""primary":{"usedPercent":111},"planType":"invalid""""))
        assertEquals(limits.copy(planType = "plus"), merge(""""planType":"plus""""))
        assertEquals(limits.copy(primary = RateLimitWindow(14, 300, 900)),
            merge(""""limitId":"codex","primary":{"usedPercent":14},"secondary":null"""))
        // A changed duration belongs to a new window. Never inherit the previous reset time.
        assertEquals(limits.copy(primary = RateLimitWindow(1, 60, null)),
            merge(""""primary":{"usedPercent":1,"windowDurationMins":60}"""))
        assertEquals(limits.copy(additionalBuckets = listOf(limits.additionalBuckets.first().copy(
            secondary = RateLimitWindow(4, null, null)))), merge(""""limitId":"independent","secondary":{"usedPercent":4}"""))
        assertNull(mergeAccountRateLimits(null, json("""{"rateLimits":null}""")))
    }
}
