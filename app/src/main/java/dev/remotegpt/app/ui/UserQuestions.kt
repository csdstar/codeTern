@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package dev.remotegpt.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.remotegpt.app.AsyncQuestionBatch
import dev.remotegpt.app.AsyncQuestionReceipt
import dev.remotegpt.app.PendingQuestions
import dev.remotegpt.app.asyncUserQuestions
import dev.remotegpt.app.R
import dev.remotegpt.app.tr
import dev.remotegpt.app.trq
import dev.remotegpt.client.*

@Composable internal fun QuestionReplyContent(reply: QuestionReplyMessage) {
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            reply.replies.forEach { answer ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(answer.question, style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(tr(R.string.ui_question_answer), style = MaterialTheme.typography.labelSmall)
                    Text(answer.answer.ifEmpty { tr(R.string.ui_question_empty_answer) }, style = MaterialTheme.typography.bodyLarge)
                }
            }
            if (reply.remainingText.isNotBlank()) Text(reply.remainingText.trim(), style = MaterialTheme.typography.bodyLarge)
        }
    }
}

@Composable fun UserQuestionsCard(pending: PendingQuestions, enabled: Boolean = true,
    onEditing: (Boolean) -> Unit = {},
    onAnswer: (Map<String, List<String>>) -> Unit,
) {
    val questions = remember(pending.request) { pending.request.userQuestions }.orEmpty()
    QuestionPanel(pending.request.key, questions, pending.request.isBlocking, enabled, pending.submitted,
        allowNotes = true, onEditing = onEditing, onAnswer = onAnswer)
}

@Composable private fun rememberQuestionForm(requestKey: String, questions: List<UserQuestion>): MutableState<QuestionForm> {
    val saver = remember(questions) {
        listSaver<QuestionForm, Any>(save = { it.saved(questions) }, restore = { QuestionForm.restore(it, questions) })
    }
    return rememberSaveable(requestKey, stateSaver = saver) { mutableStateOf(QuestionForm()) }
}

/** Keep the same form owner when a live question turns into a history row. */
@Composable internal fun AsyncQuestionContent(
    row: ConversationRow.Question, active: AsyncQuestionBatch?, progress: AsyncQuestionReceipt?, enabled: Boolean,
    onEditing: (Boolean) -> Unit,
    onUnlock: (AsyncQuestionBatch, String) -> Unit,
    onAnswer: (AsyncQuestionBatch, Map<String, List<String>>) -> Unit,
) {
    val item = row.item
    val questions = remember(item.id, item.questions) { item.asyncUserQuestions() }
    val state = rememberQuestionForm(row.key, questions)
    val receipt = progress?.takeIf { it.turnId == row.turnId }
    val dismissed = receipt?.dismissed.orEmpty()
    val delivery = receipt?.pending?.get(item.id)
    LaunchedEffect(dismissed) {
        val form = state.value
        if (form.drafts.keys.any { it in dismissed }) state.value = form.copy(drafts = form.drafts - dismissed)
    }
    if (active != null) {
        QuestionPanel(row.key, active.questions, blocking = false, enabled = enabled && delivery == null,
            submitted = delivery?.uncertain == false, allowNotes = false, onEditing = onEditing, formState = state,
            onAnswer = { onAnswer(active, it) })
        if (delivery?.uncertain == true) {
            InfoCard(tr(R.string.ui_question_async_unknown), tr(R.string.ui_question_async_retry)) {
                onUnlock(active, delivery.clientId)
            }
        }
    } else QuestionHistory(item.questions)

    // A response can appear in history before turn/steer returns. Wait for the transport result.
    if (delivery?.uncertain == false) return
    val saved = state.value.recoverable(questions, active?.questions.orEmpty(), dismissed + delivery?.skippedIds.orEmpty())
    if (saved.isNotEmpty()) {
        Column(Modifier.fillMaxWidth().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(tr(R.string.ui_question_local_draft), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            saved.forEach { (question, value) ->
                if (questions.size > 1) Text(question.question, style = MaterialTheme.typography.labelMedium)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    SelectionContainer(Modifier.weight(1f)) { Text(value, style = MaterialTheme.typography.bodyMedium) }
                    ConversationCopyButton(text = value, label = tr(R.string.ui_question_copy_answer))
                }
            }
        }
    }
}

@Composable internal fun QuestionPanel(
    requestKey: String, questions: List<UserQuestion>, blocking: Boolean,
    enabled: Boolean, submitted: Boolean, allowNotes: Boolean, onEditing: (Boolean) -> Unit = {},
    formState: MutableState<QuestionForm>? = null,
    onAnswer: (Map<String, List<String>>) -> Unit,
) {
    if (questions.isEmpty()) return
    if (questions.any { it.isSecret }) SecureScreenEffect()
    var form by (formState ?: rememberQuestionForm(requestKey, questions))
    var confirmSkip by remember(requestKey, questions, enabled, submitted) { mutableStateOf(false) }
    LaunchedEffect(submitted) {
        if (submitted && questions.any { it.isSecret }) {
            form = form.copy(drafts = form.drafts - questions.filter { it.isSecret }.map { it.id }.toSet())
        }
    }
    val focus = LocalFocusManager.current
    val page = form.current(questions)
    val question = questions[page]
    val draft = form.draft(question.id)
    val editable = enabled && !submitted
    val last = page == questions.lastIndex
    val notes = allowNotes && !question.isSecret
    val currentValid = !draft.skipped && draft.answer(question) != null
    val canContinue = currentValid && (!last || form.response(questions) != null)
    val skipped = questions.count { form.draft(it.id).skipped }
    fun navigate(index: Int) {
        focus.clearFocus()
        form = form.copy(page = questions[index].id)
    }
    fun advance(skip: Boolean) {
        if (!editable) return
        focus.clearFocus()
        val next = if (skip) form.withAnswer(question.id, draft.copy(skipped = true)) else form
        if (!last) form = next.copy(page = questions[page + 1].id)
        else next.response(questions)?.let(onAnswer)
    }
    QuestionSurface {
        QuestionHeading(
            title = question.header,
            status = tr(if (blocking) R.string.ui_question_blocking else R.string.ui_question_nonblocking),
            progress = if (questions.size == 1) null else (page + 1).toString() + " / " + questions.size,
            collapsed = form.collapsed,
            onToggle = { focus.clearFocus(); form = form.copy(collapsed = !form.collapsed) },
        )
        if (form.collapsed) {
            Text(question.question, Modifier.padding(bottom = 12.dp), style = MaterialTheme.typography.bodyMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        } else key(requestKey, question.id) {
            QuestionPrompt(question.question)
            Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                question.options.forEachIndexed { index, option ->
                    QuestionOption(index + 1, option.label, option.description,
                        selected = !draft.skipped && draft.selected == option.label,
                        enabled = editable, onClick = {
                            form = form.withAnswer(question.id, draft.select(option.label, notes))
                        })
                }
            }
            if (submitted) {
                Text(tr(R.string.ui_submitted_waiting_for_server_confirmation), Modifier.padding(vertical = 14.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                if (last && skipped > 0) Text(trq(R.plurals.ui_question_skip_detail, skipped),
                    Modifier.padding(vertical = 6.dp), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                val showInput = if (draft.selected == null) question.options.isEmpty() || question.isOther
                    else notes || !allowNotes
                val entry: @Composable (Modifier) -> Unit = { modifier ->
                    QuestionAnswerField(
                        value = draft.text, enabled = editable, secret = question.isSecret,
                        hint = tr(when {
                            draft.selected != null && notes -> R.string.ui_question_notes
                            question.options.isNotEmpty() -> R.string.ui_question_other
                            else -> R.string.ui_question_input
                        }),
                        modifier = modifier, onEditing = onEditing,
                        onChange = { form = form.withAnswer(question.id, draft.type(it, notes)) },
                    )
                }
                val actions: @Composable () -> Unit = {
                    QuestionActions(showPrevious = page > 0, last = last, enabled = editable,
                        canContinue = canContinue, onPrevious = { navigate(page - 1) },
                        onSkip = { if (last) confirmSkip = true else advance(skip = true) },
                        onSubmit = { advance(skip = false) })
                }
                BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 8.dp)) {
                    // After the timeline and card insets, a 392 dp handset has 320 dp left.
                    // Reserve space for both 48 dp touch targets, the mic, and the text cursor.
                    val fontScale = LocalDensity.current.fontScale
                    val inline = questions.size == 1 && fontScale <= 1.2f &&
                        maxWidth >= 312.dp * fontScale.coerceAtLeast(1f)
                    if (showInput && inline) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            entry(Modifier.weight(1f))
                            actions()
                        }
                    } else {
                        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
                            if (showInput) entry(Modifier.fillMaxWidth())
                            actions()
                        }
                    }
                }
            }
        }
    }
    if (confirmSkip && editable) {
        val count = questions.count { it.id == question.id || form.draft(it.id).skipped }
        AlertDialog(onDismissRequest = { confirmSkip = false },
            title = { Text(tr(R.string.ui_question_skip_title)) },
            text = { Text(if (count == questions.size) tr(R.string.ui_question_skip_all)
                else trq(R.plurals.ui_question_skip_detail, count)) },
            confirmButton = {
                TextButton(onClick = { confirmSkip = false; advance(skip = true) }) {
                    Text(tr(R.string.ui_question_confirm_send))
                }
            },
            dismissButton = { TextButton(onClick = { confirmSkip = false }) { Text(tr(R.string.ui_cancel)) } })
    }
}

@Composable private fun QuestionActions(
    showPrevious: Boolean, last: Boolean, enabled: Boolean, canContinue: Boolean,
    onPrevious: () -> Unit, onSkip: () -> Unit, onSubmit: () -> Unit,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
        val padding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
        if (showPrevious) TextButton(onClick = onPrevious, enabled = enabled, contentPadding = padding) {
            Text(tr(R.string.ui_question_previous))
        }
        OutlinedButton(onClick = onSkip, enabled = enabled, contentPadding = padding,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
            Text(tr(R.string.ui_question_skip))
        }
        Button(onClick = onSubmit, enabled = enabled && canContinue, contentPadding = padding,
            colors = ButtonDefaults.buttonColors(
                containerColor = LocalWorkbenchSemanticColors.current.questionAction,
                contentColor = Color.White,
            )) {
            Text(tr(if (last) R.string.ui_question_submit else R.string.ui_question_next))
        }
    }
}

@Composable private fun QuestionSurface(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = .26f))) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 4.dp), content = content)
    }
}

@Composable private fun QuestionHeading(
    title: String = "", status: String? = null, progress: String? = null,
    collapsed: Boolean = false, onToggle: (() -> Unit)? = null,
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(17.dp).border(1.4.dp, muted, CircleShape), contentAlignment = Alignment.Center) {
            Text("?", style = MaterialTheme.typography.labelSmall, color = muted, fontWeight = FontWeight.Bold)
        }
        Column(Modifier.weight(1f)) {
            Text(listOf(tr(R.string.ui_question_required), title, progress.orEmpty()).filter { it.isNotBlank() }.joinToString("  ·  "),
                style = MaterialTheme.typography.labelMedium, color = muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (status != null) Text(status, style = MaterialTheme.typography.labelSmall, color = muted)
        if (onToggle != null) IconButton(onClick = onToggle) {
            Icon(if (collapsed) WorkbenchIcons.ExpandMore else WorkbenchIcons.Close,
                tr(if (collapsed) R.string.ui_question_expand else R.string.ui_question_collapse), Modifier.size(17.dp), tint = muted)
        }
    }
}

@Composable private fun QuestionPrompt(prompt: String) {
    SelectionContainer {
        Text(prompt, Modifier.fillMaxWidth().padding(top = 3.dp, bottom = 12.dp),
            style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
    }
}

@Composable private fun QuestionOption(
    number: Int, label: String, description: String = "", selected: Boolean = false, enabled: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val action = if (onClick == null) Modifier else Modifier.selectable(
        selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
    Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small)
        .background(if (selected) colors.primaryContainer.copy(alpha = .64f) else Color.Transparent)
        .then(action).heightIn(min = if (onClick == null) 38.dp else 48.dp)
        .padding(horizontal = 6.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Surface(shape = RoundedCornerShape(6.dp),
            color = if (selected) colors.primary else colors.surfaceContainerHighest,
            contentColor = if (selected) colors.onPrimary else colors.onSurfaceVariant,
            border = if (selected) null else BorderStroke(1.dp, colors.outlineVariant.copy(alpha = .7f))) {
            Box(Modifier.defaultMinSize(minWidth = 26.dp, minHeight = 26.dp).padding(horizontal = 5.dp),
                contentAlignment = Alignment.Center) {
                Text(number.toString(), style = MaterialTheme.typography.labelMedium)
            }
        }
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            if (description.isNotBlank()) Text(description, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        if (selected) Icon(WorkbenchIcons.Check, null, Modifier.size(18.dp), tint = colors.primary)
    }
}

@Composable internal fun QuestionHistory(questions: List<AsyncUserQuestion>) {
    val shown = questions.filter { it.title.isNotBlank() }
    if (shown.isEmpty()) return
    QuestionSurface {
        QuestionHeading()
        shown.forEachIndexed { index, question ->
            if (index > 0) HorizontalDivider(Modifier.padding(vertical = 12.dp))
            QuestionPrompt(question.title)
            question.options.filter { it.isNotBlank() }.forEachIndexed { number, label ->
                QuestionOption(number + 1, label)
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

/** The live question already owns a text field. Keep Stop accessible without showing two keyboards' targets. */
@Composable internal fun QuestionInputDock(running: Boolean, stopping: Boolean, online: Boolean, onStop: () -> Unit) {
    val focus = LocalFocusManager.current
    Surface(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = { focus.clearFocus() }, modifier = Modifier.weight(1f, fill = false)) {
                Icon(WorkbenchIcons.Keyboard, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(tr(R.string.ui_question_back_to_message))
            }
            if (running) IconButton(onClick = onStop, enabled = online && !stopping,
                colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                Icon(WorkbenchIcons.StopCircle, tr(if (stopping) R.string.ui_stopping_task else R.string.ui_stop_task),
                    Modifier.size(28.dp))
            }
        }
    }
}
