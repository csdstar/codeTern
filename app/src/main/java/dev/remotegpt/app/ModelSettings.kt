package dev.remotegpt.app

import dev.remotegpt.client.ModelOption
import dev.remotegpt.client.ThreadSummary

/** A null override means that the server owns the setting. Never carry an old model's effort to a new one. */
internal data class ModelSettings(
    val option: ModelOption?,
    val model: String?,
    val effort: String?,
    val effortOverride: String?,
) {
    val supported get() = effortOverride == null || option?.efforts?.contains(effortOverride) == true
}

internal fun MessageInput.selectingModel(next: String?) =
    if (next != null && next == model) this else copy(model = next, effort = null)

internal fun MessageInput.resolveSettings(options: List<ModelOption>, session: ThreadSummary?): ModelSettings {
    val id = model ?: session?.model ?: options.firstOrNull { it.isDefault }?.id
    val option = options.firstOrNull { it.id == id }
    val default = option?.defaultEffort?.takeIf { it in option.efforts }
    // Mode requests must include resolved settings. Never forward an obsolete inherited level.
    val inherited = session?.reasoningEffort?.takeIf {
        model == null && (mode == null || it in option?.efforts.orEmpty())
    }
    val override = effort ?: default.takeIf { model != null }
    return ModelSettings(option, id, override ?: inherited ?: default ?: option?.efforts?.singleOrNull(), override)
}

/**
 * A receipt snapshots the resolved model even when the original request inherited
 * it. A custom provider can omit that live model from model/list. Only reuse the
 * exact active session settings, without sending an unavailable override.
 */
internal fun InterruptedInputEdit.forResend(options: List<ModelOption>, session: ThreadSummary?): MessageInput {
    if (session == null || input.mode != null || input.model == null || input.model != session.model ||
        input.effort != null && input.effort != session.reasoningEffort) return input
    val advertised = options.firstOrNull { it.id == input.model }
    if (advertised != null && (input.effort == null || input.effort in advertised.efforts)) return input
    return input.copy(model = null, effort = null)
}

/** Check the same inputs for immediate sends, interrupted edits and locally queued turns. */
internal fun MessageInput.settingsProblem(settings: ModelSettings, ws: HostWorkspace): Int? = when {
    mode != null && mode !in ws.collaborationModes -> R.string.ui_mode_unavailable
    mode != null && settings.model.isNullOrBlank() -> R.string.ui_choose_model
    settings.option == null && effort != null && ws.modelOptions.isEmpty() -> R.string.ui_reload_before_effort
    settings.option == null && (effort != null || model != null && ws.modelOptions.isNotEmpty()) -> R.string.ui_model_unavailable
    !settings.supported -> R.string.ui_the_current_model_does_not_support_this
    else -> null
}

internal fun MessageInput.submission(settings: ModelSettings) = copy(model = settings.model, effort = settings.effort)

/** Bind a chosen level/mode to the model visible when queued, not a preceding turn's later selection. */
internal fun MessageInput.forQueue(settings: ModelSettings): MessageInput =
    if (model == null && effort == null && mode == null) this else submission(settings)

/** List results often omit settings supplied by thread/resume. Only inherit across compatible model IDs. */
internal fun ThreadSummary.withSessionSettings(previous: ThreadSummary?): ThreadSummary {
    if (previous == null || previous.id != id) return this
    val sameModel = model == null || model == previous.model
    return copy(model = model ?: previous.model,
        reasoningEffort = reasoningEffort ?: previous.reasoningEffort.takeIf { sameModel },
        approvalPolicy = approvalPolicy ?: previous.approvalPolicy,
        sandboxPolicy = sandboxPolicy ?: previous.sandboxPolicy,
        forkedFromId = forkedFromId ?: previous.forkedFromId)
}

/** The editor and status view share one authoritative source. Empty denotes a
 * policy this client has not received or cannot represent, never a safe default. */
internal fun ThreadSummary?.editorPermissions() = PermissionSettings(
    approval = this?.approvalPolicy.orEmpty(), sandbox = this?.sandboxPolicy.orEmpty())

internal fun HostWorkspace.canEditSession(thread: String, archived: Boolean): Boolean =
    connection == ConnectionStatus.ONLINE && selectedThread == thread && !archived &&
        thread !in threadProblems && thread !in staleHistory && !loadingHistory &&
        thread !in historySyncingThreads && thread !in updatingPermissions && thread !in archivingThreads

internal fun HostWorkspace.afterSettings(summary: ThreadSummary): HostWorkspace = copy(
    threads = if (threads.any { it.id == summary.id }) threads.map { if (it.id == summary.id) summary else it }
        else threads + summary,
    selectedSummary = if (selectedThread == summary.id) summary else selectedSummary,
)

/** No retry of an ambiguous write. Block submission until a new resume has
 * confirmed the server settings. Keep drafts and review prompts available. */
internal fun HostWorkspace.pendingPolicyUnknown(thread: String, detail: String): HostWorkspace {
    val stale = withStaleThread(thread)
    val summary = threads.find { it.id == thread } ?: selectedSummary?.takeIf { it.id == thread }
    val next = if (summary != null) stale.afterSettings(summary.copy(approvalPolicy = null, sandboxPolicy = null)) else stale
    return next.copy(threadProblems = next.threadProblems + (thread to ThreadProblem(detail, syncFailed = true, recheckPermissions = true)),
        updatingPermissions = next.updatingPermissions - thread)
}
