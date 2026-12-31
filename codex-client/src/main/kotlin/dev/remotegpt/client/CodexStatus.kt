package dev.remotegpt.client

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlin.math.roundToInt

// Codex 0.165 / 0.180, protocol/src/protocol.rs, percent_of_context_window_remaining.
// This is a display estimate, never a limit on what the client can send or retain.
const val CODEX_CONTEXT_BASELINE = 12_000L

/** The last server report for a single thread. Counts are never inferred from rendered history. */
data class CodexContextUsage(
    val turnId: String,
    val usedTokens: Long? = null,
    val windowTokens: Long? = null,
    val totalTokens: Long? = null,
    val updatedAt: Long? = null,
    val compacting: Boolean = false,
    val stale: Boolean = false,
    internal val active: Boolean = false,
    internal val compactionId: String? = null,
) {
    /** Raw occupancy and the CLI estimate have different denominators. Never use cumulative usage here. */
    val usedPercent: Int? get() {
        if (compacting || stale) return null
        val used = usedTokens?.takeIf { it > 0 } ?: return null
        val window = windowTokens?.takeIf { it > 0 } ?: return null
        return (used.toDouble() / window * 100).roundToInt().coerceIn(0, 100)
    }

    val remainingPercent: Int? get() {
        if (compacting || stale) return null
        val used = usedTokens?.takeIf { it > 0 } ?: return null
        val window = windowTokens?.takeIf { it > 0 } ?: return null
        if (window <= CODEX_CONTEXT_BASELINE) return 0
        val effective = window - CODEX_CONTEXT_BASELINE
        val remaining = (window - used).coerceIn(0L, effective)
        return (remaining.toDouble() / effective * 100).roundToInt()
    }
}

private fun JsonObject.identifier(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

private fun JsonObject.tokens(key: String): Long? =
    (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0 }

/** Route by host and threadId before calling. Unknown events leave the same instance untouched. */
fun reduceCodexContext(
    previous: CodexContextUsage?, method: String, params: JsonObject, now: Long,
): CodexContextUsage? {
    if (method == "thread/rollback") return null
    if (params.identifier("threadId") == null) return previous
    val turn = when (method) {
        "turn/started", "turn/completed" -> params.obj("turn").identifier("id")
        "thread/tokenUsage/updated", "thread/compacted" -> params.identifier("turnId")
        "item/started", "item/completed" -> {
            if (params.obj("item").identifier("type") != "contextCompaction") return previous
            params.identifier("turnId")
        }
        else -> return previous
    } ?: return previous
    val current = previous?.takeIf { it.turnId == turn }
    if (method == "turn/started") {
        // An explicit new turn may use a different model. Do not reuse its predecessor's window.
        return when {
            current == null -> CodexContextUsage(turn, active = true)
            current.active -> current
            else -> current.copy(active = true)
        }
    }
    // After a disconnect the new turn's start can be missing from the notification stream.
    // Its first usage report supersedes the stale active turn, not a live one.
    if (previous?.active == true && current == null &&
        !(previous.stale && method == "thread/tokenUsage/updated")) return previous
    val next = when (method) {
        "turn/completed" -> current?.copy(active = false, compacting = false) ?: return previous
        "item/started" -> {
            val id = params.obj("item").identifier("id")
            if (current?.compacting == true && current.compactionId == id) return previous
            CodexContextUsage(turn, compacting = true, active = true, compactionId = id)
        }
        "item/completed", "thread/compacted" -> {
            // Core may issue the recomputed usage before the completed marker. Keep that sample,
            // but never revive one from before compaction. Ignore a replay of the same item.
            val id = params.obj("item").identifier("id")
            when {
                current == null -> return previous
                current.compacting && id != null && current.compactionId != null && id != current.compactionId -> return previous
                current.compacting -> current.copy(compacting = false)
                current.compactionId != null && (id == current.compactionId || method == "thread/compacted") -> return previous
                else -> current.copy(stale = true)
            }
        }
        else -> {
            val usage = params.obj("tokenUsage")
            val used = usage.obj("last").tokens("totalTokens")?.takeIf { it > 0 }
            val window = usage.tokens("modelContextWindow")?.takeIf { it > 0 }
            val total = usage.obj("total").tokens("totalTokens")
            if (used == null && total == null && window == null) return previous
            CodexContextUsage(turn, used, window, total, now, compacting = current?.compacting == true,
                active = previous?.active == true, compactionId = current?.compactionId)
        }
    }
    return if (next == previous) previous else next
}

/** Keep only public enum values. Account IDs, email, workspace and all auth material stay out of state. */
data class CodexAccount(val type: String?, val planType: String?)

fun parseCodexAccount(response: JsonObject): CodexAccount {
    val account = response.obj("account")
    val type = when (val type = account.identifier("type")) {
        "apiKey", "chatgpt", "amazonBedrock", "gcp" -> type
        else -> null
    }
    return CodexAccount(type, if (type == "chatgpt") knownCodexPlan(account.identifier("planType")) else null)
}

/** Use the same whitelist for both account/read and the optional plan metadata on a quota. */
fun knownCodexPlan(value: String?): String? = when (value) {
    "free", "go", "plus", "pro", "prolite", "promax", "team", "self_serve_business_prolite",
    "self_serve_business_usage_based", "business", "ent26", "hc_consumption", "law", "finserv",
    "enterprise_cbp_automation", "enterprise_cbp_usage_based", "enterprise", "edu", "edu_plus",
    "edu_pro", "sci", "sci_plus" -> value
    else -> null
}
