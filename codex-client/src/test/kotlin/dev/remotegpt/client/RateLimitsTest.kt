package dev.remotegpt.client

import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import kotlin.test.*

class RateLimitsTest {
    private fun parse(json: String) = parseAccountRateLimits(wireJson.parseToJsonElement(json).jsonObject)

    @Test fun keyedBucketsOverrideLegacyAndListCodexFirst() {
        val result = parse("""
            {
              "rateLimitsByLimitId": {
                "reviews": {"limitId":"other", "primary":{"usedPercent":41}},
                "codex": {
                  "secondary":{"usedPercent":100,"windowDurationMins":10080,"resetsAt":3000000000},
                  "primary":{"usedPercent":0,"windowDurationMins":300,"resetsAt":1770000000},
                  "credits":{"usedPercent":90}
                }
              },
              "rateLimits": {"primary":{"usedPercent":79}}
            }
        """)
        assertEquals(AccountRateLimits(
            RateLimitWindow(0, 300, 1770000000L),
            RateLimitWindow(100, 10080, 3000000000L),
            additionalBuckets = listOf(AccountRateLimitBucket("other", null, RateLimitWindow(41, null, null), null)),
        ), result)
    }

    @Test fun legacySnapshotWorksOnItsOwnOrAfterAnUnusableMap() {
        val legacy = parse("""{"rateLimits":{"secondary":{"usedPercent":8}}}""")
        assertEquals(AccountRateLimits(null, RateLimitWindow(8, null, null)), legacy)
        for (map in listOf("null", "[]", "{}", """{"broken":{"primary":{}}}""")) {
            val result = parse("""
                {
                  "rateLimitsByLimitId": $map,
                  "rateLimits": {"limitId":"reviews", "primary":{"usedPercent":34}}
                }
            """)
            assertEquals(AccountRateLimits(null, null, additionalBuckets = listOf(
                AccountRateLimitBucket("reviews", null, RateLimitWindow(34, null, null), null),
            )), result)
        }
    }

    @Test fun badWindowsDoNotHideValidSiblingsOrFabricateZeroUsage() {
        for (invalid in listOf("null", "true", "[]", "{}", "\"0\"", "3.5", "-1", "101", "4294967296")) {
            val result = parse("""
                {"rateLimitsByLimitId":{
                  "broken":[],
                  "codex":{
                    "primary":{"usedPercent":$invalid},
                    "secondary":{"usedPercent":19, "windowDurationMins":{}, "resetsAt":null}
                  }
                }}
            """)
            assertEquals(AccountRateLimits(null, RateLimitWindow(19, null, null)), result)
        }
    }

    @Test fun invalidOptionalMeasurementsStayUnknownWithoutLosingUsage() {
        val result = parse("""
            {"rateLimits":{
              "primary":{"usedPercent":12,"windowDurationMins":0,"resetsAt":-1},
              "secondary":{"usedPercent":12,"windowDurationMins":3000000000,"resetsAt":9223372036854775807}
            }}
        """)
        assertEquals(AccountRateLimits(RateLimitWindow(12, null, null), RateLimitWindow(12, null, null)), result)
    }

    @Test fun missingSnapshotsAndUnrelatedAccountFieldsYieldNoWindows() {
        assertNull(parse("{}"))
        assertNull(parse("""{"rateLimits":null,"rateLimitsByLimitId":false}"""))
        assertNull(parse("""
            {
              "account":{"primary":{"usedPercent":29}},
              "rateLimits":{"primary":{},"secondary":null,"credits":{"usedPercent":27}},
              "rateLimitsByLimitId":{" ":{"primary":{"usedPercent":40}}}
            }
        """))
    }
}
