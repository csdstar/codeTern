package dev.remotegpt.client

import org.junit.jupiter.api.Test
import kotlin.test.*
import kotlinx.serialization.json.*

class SessionControlsTest {
    @Test fun pastedControlMarksCannotTurnBuiltinsIntoOrdinaryPrompts() {
        assertEquals(SessionCommand("/status", ""), sessionCommand("\uFEFF/status"))
        assertEquals(SessionCommand("/permissions", ""), sessionCommand(" \u200F/per\u200Bmissions\u200B"))
        assertEquals(SessionCommand("/goal", "one\u200Dtwo"), sessionCommand("\u200B/GOAL one\u200Dtwo"))
        assertNull(sessionCommand("\uFEFF/plan/file"))
        assertNull(sessionCommand("show /status"))
    }

    @Test fun `commands match exact names and retain multiline prompt`() {
        assertEquals(SessionCommand("/plan", "inspect\nthen propose"), sessionCommand("  /plan inspect\nthen propose  "))
        assertEquals(SessionCommand("/goal", ""), sessionCommand("/goal"))
        assertEquals(SessionCommand("/plan", ""), sessionCommand(" /plan  "))
        assertEquals(SessionCommand("/goal", "目标"), sessionCommand(" /GOAL 目标 "))
        listOf("/default", "/default do work", "/planning", "/plan/file", "/home/me", "explain /plan", "```\n/plan\n```", "/goalkeeper").forEach {
            assertNull(sessionCommand(it))
        }
    }
    @Test fun `command suggestions only appear for the first token`() {
        assertEquals(listOf("/plan", "/goal", "/status", "/permissions", "/model"), sessionCommandSuggestions("/"))
        assertEquals(listOf("/status"), sessionCommandSuggestions(" /ST"))
        assertEquals(listOf("/plan", "/permissions"), sessionCommandSuggestions("/p"))
        assertEquals(emptyList(), sessionCommandSuggestions("/status "))
        assertEquals(emptyList(), sessionCommandSuggestions("/model　argument"))
        assertEquals(emptyList(), sessionCommandSuggestions("/mcp"))
        assertEquals(emptyList(), sessionCommandSuggestions("/approvals"))
        assertEquals(listOf("/plan"), sessionCommandSuggestions(" /pl"))
        assertEquals(emptyList(), sessionCommandSuggestions("/plan inspect"))
        assertEquals(emptyList(), sessionCommandSuggestions("explain /pl"))
    }
    @Test fun panelCommandsDoNotDiscardArgumentsOrConfusePathsAndCode() {
        for (name in listOf("/status", "/permissions", "/model")) {
            val panel = assertNotNull(sessionCommand("  $name　first\nsecond  "))
            assertEquals(name, panel.name)
            assertEquals("first\nsecond", panel.argument)
            assertTrue(panel.opensPanel && panel.supported)
            assertNull(sessionCommand("$name/file"))
            assertNull(sessionCommand("explain $name"))
        }
        assertEquals(SessionCommand("/permissions", ""), sessionCommand(" /APPROVALS "))
        assertFalse(assertNotNull(sessionCommand("/plan")).opensPanel)
        assertFalse(assertNotNull(sessionCommand("/goal")).opensPanel)
        listOf("/home", "/tmp", "/status.txt", "/model-name", "/reviewed", "//status", " /", "/plan/file").forEach {
            assertNull(sessionCommand(it))
        }
    }

    @Test fun cliOnlyCommandsAreRecognizedButNeverSuggested() {
        for (name in listOf("/review", "/diff", "/mcp", "/compact", "/resume", "/logout", "/clear", "/approve",
            "/subagents", "/skills", "/ps", "/clean", "/remote", "/statusline", "/usage", "/setup-default-sandbox")) {
            val command = assertNotNull(sessionCommand("$name argument"))
            assertFalse(command.supported)
            assertFalse(command.opensPanel)
            assertEquals("argument", command.argument)
            assertTrue(sessionCommandSuggestions(name).isEmpty())
        }
    }

    @Test fun `cleared goals and large counters decode without narrowing`() {
        assertNull(parseThreadGoal(JsonNull))
        val goal = parseThreadGoal(buildJsonObject {
            put("objective", "目标"); put("status", "budgetLimited"); put("tokensUsed", 3000000000L); put("tokenBudget", JsonNull)
        })!!
        assertEquals(3000000000L, goal.tokensUsed)
        assertNull(goal.tokenBudget)
        assertEquals("budgetLimited", goal.status)
    }
}
