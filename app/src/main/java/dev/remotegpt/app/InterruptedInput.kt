package dev.remotegpt.app

import dev.remotegpt.client.TimelineItem
import dev.remotegpt.client.wireJson
import kotlinx.serialization.Serializable

@Serializable data class MessageInput(
    val text: String = "", val attachments: List<Attachment> = emptyList(),
    val model: String? = null, val effort: String? = null, val mode: String? = null,
)
@Serializable data class SubmittedInput(val turnId: String, val clientMessageId: String, val input: MessageInput)
@Serializable data class InterruptedInputEdit(
    val id: String, val turnId: String, val itemId: String?, val input: MessageInput,
    val delivery: String = "draft", val pendingId: String? = null, val error: String? = null,
    // Only when the server returned an interrupted turn without its user row.
    val localSubmissionId: String? = null,
)

internal fun Draft.input() = MessageInput(text, attachments, model, effort, mode)
internal fun Draft.withInput(input: MessageInput) = copy(text = input.text, attachments = input.attachments,
    model = input.model, effort = input.effort, mode = input.mode)

/** Display the active editor without changing the separately persisted ordinary draft. */
internal fun Draft.composerDraft(): Draft = edit?.let {
    Draft(text = it.input.text, attachments = it.input.attachments, model = it.input.model,
        effort = it.input.effort, mode = it.input.mode, delivery = it.delivery, pendingId = it.pendingId)
} ?: this

/** The stop button must never interrupt a different turn that appeared before the click arrived. */
internal data class StopTarget(val host: String, val nonce: String, val thread: String, val turn: String)

internal fun WorkbenchState.stopTarget(): StopTarget? {
    val host = activeHost ?: return null
    val ws = workspaces[host] ?: return null
    val thread = ws.selectedThread ?: return null
    val turn = ws.conversations[thread]?.activeTurn?.takeIf { it.isNotBlank() } ?: return null
    if (ws.connection != ConnectionStatus.ONLINE || ws.notificationNonce.isEmpty() ||
        ws.observing(thread) || thread in ws.staleHistory) return null
    return StopTarget(host, ws.notificationNonce, thread, turn)
}

internal data class InterruptedSource(val turnId: String, val item: TimelineItem?, val local: SubmittedInput?) {
    fun matches(edit: InterruptedInputEdit?): Boolean {
        if (edit == null || edit.turnId != turnId) return false
        return if (edit.itemId != null) edit.localSubmissionId == null && item?.id == edit.itemId
        else edit.localSubmissionId != null && local?.clientMessageId == edit.localSubmissionId
    }
}

/** Only the original prompt of the latest confirmed interrupted turn can be revised. */
internal fun interruptedSource(ws: HostWorkspace, thread: String): InterruptedSource? {
    val receipt = ws.results[thread] ?: return null
    val conversation = ws.conversations[thread] ?: return null
    val summary = ws.threads.firstOrNull { it.id == thread } ?: ws.selectedSummary?.takeIf { it.id == thread }
    val id = receipt.turnId
    val latest = conversation.historyTurns.lastOrNull()
    if (receipt.status != "interrupted" || id.isBlank() || conversation.activeTurn != null || !conversation.baselineLoaded ||
        latest != null && latest.id != id || summary?.archived == true ||
        thread in ws.stoppingTurns || thread in ws.threadProblems || thread in ws.historySyncingThreads ||
        (ws.selectedThread == thread && ws.loadingHistory)) return null
    val tail = conversation.items.lastOrNull()?.turnId
    val item = conversation.items.firstOrNull { it.turnId == id && it.kind == "userMessage" }
    if (item != null) return if (tail == id) InterruptedSource(id, item, null) else null

    // An immediate stop can leave a real, empty turn on disk. The local copy is
    // offered separately, never injected into history or inferred from another turn.
    if (latest?.status != "interrupted" || thread in ws.staleHistory || ws.connection != ConnectionStatus.ONLINE ||
        tail != null && conversation.historyTurns.none { it.id == tail }) return null
    val saved = ws.drafts[thread]?.lastSubmission?.takeIf {
        it.turnId == id && it.clientMessageId.isNotBlank() && (it.input.text.isNotBlank() || it.input.attachments.isNotEmpty())
    } ?: return null
    return InterruptedSource(id, null, saved)
}

internal fun editableInterruptedMessage(ws: HostWorkspace, thread: String) = interruptedSource(ws, thread)?.item

/** A row ID alone can recur in another turn, workspace or conversation. */
internal fun WorkbenchState.interruptedPrompt(target: ComposerTarget?, itemKey: String): TimelineItem? {
    if (target == null || target.editId != null || target != composerTarget()) return null
    return editableInterruptedMessage(workspace, target.thread)?.takeIf { it.identityKey == itemKey }
}

internal fun WorkbenchState.recoverableSubmission(target: ComposerTarget?, expected: SubmittedInput): SubmittedInput? {
    if (target == null || target.editId != null || target != composerTarget()) return null
    return interruptedSource(workspace, target.thread)?.local?.takeIf { it == expected }
}

internal fun inputForInterruptedMessage(ws: HostWorkspace, thread: String, item: TimelineItem): MessageInput {
    ws.drafts[thread]?.lastSubmission?.takeIf { it.turnId == item.turnId }?.let { return it.input }
    val summary = ws.threads.firstOrNull { it.id == thread } ?: ws.selectedSummary?.takeIf { it.id == thread }
    // Older/other-client messages have no original attachment metadata. Preserve their exact
    // text (including file references), and restore only image paths explicitly supplied by history.
    return MessageInput(item.text, item.imagePaths.distinct().mapIndexed { index, path ->
        Attachment("restored:${item.identityKey}:$index", path.substringAfterLast('/'), image = true,
            remotePath = path, state = "ready")
    }, summary?.model, summary?.reasoningEffort)
}

internal fun Draft.sending(id: String, edited: Boolean = false): Boolean =
    if (edited) edit?.delivery == "sending" && edit.pendingId == id
    else delivery == "sending" && pendingId == id

internal fun Draft.acceptedSubmission(input: MessageInput, turnId: String, clientMessageId: String, edited: Boolean): Draft {
    if (!sending(clientMessageId, edited)) return this
    val submission = SubmittedInput(turnId, clientMessageId, input)
    return if (edited) copy(edit = null, lastSubmission = submission)
    else copy(text = "", attachments = emptyList(), delivery = "draft", pendingId = null, lastSubmission = submission)
}

/** Steering adds input to the running turn. Keep its original editable prompt and next-turn preferences. */
internal fun Draft.acceptedSteer(messageId: String): Draft =
    if (!sending(messageId)) this
    else copy(text = "", attachments = emptyList(), delivery = "draft", pendingId = null)

/** Absence means a new draft. A malformed row must never become a writable empty draft. */
internal fun restoreStoredDraft(json: String?): Draft? {
    if (json == null) return Draft()
    val draft = try { wireJson.decodeFromString<Draft>(json) }
    catch (_: IllegalArgumentException) { return null }
    return draft.restored()
}

internal fun Draft.restored(): Draft {
    fun MessageInput.restoredAttachments() = copy(attachments = attachments.distinctBy { it.id }.map {
        if (it.state == "uploading") it.copy(state = "failed", error = tr(R.string.ui_upload_interrupted_select_the_file_again)) else it
    })
    return withInput(input().restoredAttachments()).copy(
        delivery = if (delivery == "sending") "uncertain" else delivery,
        edit = edit?.let { it.copy(input = it.input.restoredAttachments(), delivery = if (it.delivery == "sending") "uncertain" else it.delivery) },
        queued = queued.map { it.copy(input = it.input.restoredAttachments()) },
        asyncQuestions = asyncQuestions?.let { progress ->
            progress.copy(pending = progress.pending.mapValues { it.value.copy(uncertain = true) })
        },
    )
}
