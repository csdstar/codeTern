package dev.remotegpt.client

import kotlinx.serialization.json.*

/** A recognized client command must never fall through to a prompt or queued turn. */
data class SessionCommand(val name: String, val argument: String) {
    val supported get() = name in supportedSessionCommands
    val opensPanel get() = name in panelCommands
}

private val panelCommands = listOf("/status", "/permissions", "/model")
val supportedSessionCommands = listOf("/plan", "/goal") + panelCommands

// Exact built-in names and aliases from codex-rs/tui/src/slash_command.rs (0.165–0.180).
// These actions belong to the CLI. Recognize them for a helpful refusal, never for completion.
private val cliOnlyCommands = setOf(
    "/presets", "/daybreak", "/ide", "/keymap", "/vim", "/setup-default-sandbox", "/experimental",
    "/approve", "/memories", "/skills", "/import", "/hooks", "/review", "/rename", "/new", "/archive",
    "/delete", "/resume", "/fork", "/worktree", "/app", "/init", "/compact", "/config", "/recap",
    "/voice", "/persistent", "/agents", "/dot", "/side", "/btw", "/copy", "/export", "/raw", "/tui",
    "/diff", "/mention", "/daemon", "/rc", "/remote", "/warnings", "/cd", "/pwd", "/cwd", "/usage",
    "/debug-config", "/title", "/statusline", "/theme", "/pets", "/pet", "/mcp", "/apps", "/plugins",
    "/logout", "/quit", "/exit", "/feedback", "/rollout", "/ps", "/stop", "/clean", "/clear",
    "/test-approval", "/subagents", "/debug-m-drop", "/debug-m-update",
)

fun sessionCommand(text: String): SessionCommand? {
    // Clipboard sources often include a BOM or invisible direction marks.
    // Normalize only the command token. The argument can contain emoji joiners.
    val input = text.trimStart { it.isWhitespace() || it.category == CharCategory.FORMAT }
    if (!input.startsWith('/')) return null
    val end = input.indexOfFirst(Char::isWhitespace).takeIf { it >= 0 } ?: input.length
    val token = input.substring(0, end).filterNot { it.category == CharCategory.FORMAT }.lowercase()
    val name = if (token == "/approvals") "/permissions" else token
    if (name !in supportedSessionCommands && name !in cliOnlyCommands) return null
    return SessionCommand(name, input.substring(end).trim())
}

/** Never overwrite trailing arguments, paths or ordinary prose with a completion. */
fun sessionCommandSuggestions(text: String): List<String> {
    val input = text.trimStart()
    if (!input.startsWith('/') || input.any(Char::isWhitespace)) return emptyList()
    return supportedSessionCommands.filter { it.startsWith(input, ignoreCase = true) }
}

data class ThreadGoal(val objective: String, val status: String, val tokenBudget: Long?, val tokensUsed: Long)
fun parseThreadGoal(value: JsonElement?): ThreadGoal? {
    val obj = value as? JsonObject ?: return null
    return ThreadGoal(obj.string("objective") ?: return null, obj.string("status") ?: "active",
        obj["tokenBudget"]?.jsonPrimitive?.longOrNull, obj["tokensUsed"]?.jsonPrimitive?.longOrNull ?: 0)
}
fun collaborationSettings(mode: String, model: String, effort: String?): JsonObject {
    require(mode in setOf("plan", "default") && model.isNotBlank())
    return buildJsonObject {
        put("mode", mode)
        putJsonObject("settings") {
            put("model", model); put("reasoning_effort", effort?.let(::JsonPrimitive) ?: JsonNull)
            put("developer_instructions", JsonNull)
        }
    }
}
