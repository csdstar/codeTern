package dev.remotegpt.client

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * v2 ThreadSettingsUpdatedNotification (0.165 and 0.180). The outer threadId routes
 * the notification. Only the four public settings used by this client enter the summary.
 * A missing field leaves a partial report usable. An explicit unrepresentable policy
 * invalidates the old one, so the UI cannot present a stale restriction as confirmed.
 */
fun ThreadSummary.withSettingsUpdate(params: JsonObject): ThreadSummary {
    val thread = params["threadId"] as? JsonPrimitive ?: return this
    if (!thread.isString || thread.content != id || id.length !in 1..256 || id.isBlank()) return this
    val settings = params["threadSettings"] as? JsonObject ?: return this
    val nextModel = if ("model" in settings) settings.settingLabel("model", 256) else model
    val nextEffort = when {
        "effort" in settings -> settings.settingLabel("effort", 64)
        nextModel != model -> null
        else -> reasoningEffort
    }
    val approval = when {
        "approvalPolicy" !in settings -> approvalPolicy
        "granular" in settings.obj("approvalPolicy") -> null
        else -> parseApprovalPolicy(settings)
    }
    val rawSandbox = settings["sandboxPolicy"] as? JsonObject
    val sandbox = when {
        "sandboxPolicy" !in settings -> sandboxPolicy
        // A malformed v2 type must not fall back to a secondary legacy mode.
        rawSandbox != null && "type" in rawSandbox && rawSandbox.string("type") == null -> null
        else -> parseSandboxPolicy(settings)
    }
    if (nextModel == model && nextEffort == reasoningEffort && approval == approvalPolicy && sandbox == sandboxPolicy)
        return this
    return copy(model = nextModel, reasoningEffort = nextEffort, approvalPolicy = approval, sandboxPolicy = sandbox)
}

// ReasoningEffort is a nonempty string advertised by the model, not a fixed enum.
private val privateSetting = Regex("""(?i)@|://|\b(?:sk-|gh[pousr]_|github_pat_|bearer\b|eyJ[\w-]+\.)""")
private fun JsonObject.settingLabel(name: String, limit: Int): String? {
    val field = this[name] as? JsonPrimitive ?: return null
    if (!field.isString || field.content.length !in 1..limit) return null
    return field.content.takeIf { label ->
        label == label.trim() && !privateSetting.containsMatchIn(label) && label.none {
            it.isISOControl() || it.category == CharCategory.FORMAT || it == '\u2028' || it == '\u2029'
        }
    }
}
