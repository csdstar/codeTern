package dev.remotegpt.client

import kotlinx.serialization.json.*
import org.junit.jupiter.api.Test
import kotlin.test.*

class ThreadSettingsTest {
    private val before = ThreadSummary("session", "Original", "/project", "active", updatedAt = 11,
        model = "example-model", reasoningEffort = "high", approvalPolicy = "on-request",
        sandboxPolicy = "workspace-write", forkedFromId = "parent")

    private fun params(settings: String) = wireJson.parseToJsonElement(
        """{"threadId":"session","threadSettings":$settings}""").jsonObject

    @Test fun updatesOnlySessionMetadataFromTheOfficialNotificationShape() {
        val event = params("""
            {
              "model":"provider/model:revision",
              "effort":"persistent",
              "approvalPolicy":"never",
              "sandboxPolicy":{"type":"dangerFullAccess"},
              "cwd":"/other",
              "collaborationMode":{"settings":{"model":"other","reasoning_effort":"low","developer_instructions":"ignored"}}
            }
        """)
        val next = before.withSettingsUpdate(event)
        assertEquals(before.copy(model = "provider/model:revision", reasoningEffort = "persistent",
            approvalPolicy = "never", sandboxPolicy = "danger-full-access"), next)
        assertSame(next, next.withSettingsUpdate(event))
    }

    @Test fun incompleteOrMisroutedEnvelopesCannotMutateTheSummary() {
        for (raw in listOf(
            """{"threadId":"other","threadSettings":{"approvalPolicy":"never"}}""",
            """{"threadSettings":{"model":"other"}}""",
            """{"threadId":"session","effort":"low"}""",
            """{"threadId":"session","threadSettings":null}""",
            """{"threadId":"session","threadSettings":[]}""",
            """{"threadId":"session","threadSettings":{"reasoningEffort":"other","sandbox":"read-only"}}""",
        )) {
            assertSame(before, before.withSettingsUpdate(wireJson.parseToJsonElement(raw).jsonObject))
        }
        val numeric = before.copy(id = "7")
        assertSame(numeric, numeric.withSettingsUpdate(wireJson.parseToJsonElement(
            """{"threadId":7,"threadSettings":{"approvalPolicy":"never"}}""").jsonObject))
    }

    @Test fun missingSettingsAndExplicitNullHaveDifferentMeanings() {
        assertSame(before, before.withSettingsUpdate(params("{}")))
        assertEquals(before.copy(reasoningEffort = "max"), before.withSettingsUpdate(params("""{"effort":"max"}""")))
        assertEquals(before.copy(reasoningEffort = null), before.withSettingsUpdate(params("""{"effort":null}""")))
        assertEquals(before.copy(model = "next", reasoningEffort = null),
            before.withSettingsUpdate(params("""{"model":"next"}""")))
        assertEquals(before.copy(approvalPolicy = null),
            before.withSettingsUpdate(params("""{"approvalPolicy":null}""")))
        assertEquals(before.copy(sandboxPolicy = null),
            before.withSettingsUpdate(params("""{"sandboxPolicy":null}""")))
    }

    @Test fun unsupportedOrMalformedPoliciesDoNotLeaveAnOldSafetyClaim() {
        for (record in listOf(
            """{"approvalPolicy":{"granular":{"rules":true,"mcp_elicitations":true,"sandbox_approval":true}},
                "sandboxPolicy":{"type":"externalSandbox"}}""",
            """{"approvalPolicy":"future","sandboxPolicy":{"type":"future"}}""",
            """{"approvalPolicy":{"granular":{},"type":"never"},"sandboxPolicy":{"type":null,"mode":"readOnly"}}""",
            """{"approvalPolicy":false,"sandboxPolicy":42}""",
            """{"approvalPolicy":[],"sandboxPolicy":{}}""",
        )) {
            assertEquals(before.copy(approvalPolicy = null, sandboxPolicy = null), before.withSettingsUpdate(params(record)))
        }
        assertEquals(before.copy(approvalPolicy = "untrusted", sandboxPolicy = "read-only"),
            before.withSettingsUpdate(params("""{"approvalPolicy":"untrusted","sandboxPolicy":{"type":"readOnly"}}""")))
        assertSame(before, before.withSettingsUpdate(params("""{"approvalPolicy":"onRequest","sandboxPolicy":{"type":"workspaceWrite"}}""")))
    }

    @Test fun invalidLabelsNeverLeakIntoStatusOrAnOutgoingModelChoice() {
        for (value in listOf("x".repeat(257), "", " ", "bad\nlabel", "unsafe\u202e", "ignored@example.com", "Bearer example", "sk-example")) {
            val event = buildJsonObject {
                put("threadId", before.id)
                putJsonObject("threadSettings") {
                    put("model", value)
                    put("effort", value)
                    put("sandboxPolicy", "read-only")
                }
            }
            assertEquals(before.copy(model = null, reasoningEffort = null, sandboxPolicy = "read-only"),
                before.withSettingsUpdate(event))
        }
        assertEquals(before.copy(model = null, reasoningEffort = null),
            before.withSettingsUpdate(params("""{"model":42,"effort":true}""")))
        assertNull(before.withSettingsUpdate(params("""{"effort":"${"e".repeat(65)}"}""")).reasoningEffort)
    }
}
