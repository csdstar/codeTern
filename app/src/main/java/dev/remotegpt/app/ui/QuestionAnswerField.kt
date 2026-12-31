package dev.remotegpt.app.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import dev.remotegpt.app.R
import dev.remotegpt.app.tr

@Composable internal fun QuestionAnswerField(
    value: String, enabled: Boolean, secret: Boolean, hint: String,
    modifier: Modifier = Modifier, onEditing: (Boolean) -> Unit, onChange: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val canDictate = remember(context, secret) {
        !secret && Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).resolveActivity(context.packageManager) != null
    }
    var unavailable by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    // The parent keys this field by request and question. Never save a revealed answer.
    var secretVisible by remember(secret, enabled) { mutableStateOf(false) }
    val editingChanged by rememberUpdatedState(onEditing)
    DisposableEffect(Unit) { onDispose { if (focused) editingChanged(false) } }
    Column(modifier) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(if (secret) WorkbenchIcons.Key else WorkbenchIcons.Edit, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
            BasicTextField(
                value = value, onValueChange = { unavailable = false; onChange(it) },
                enabled = enabled, maxLines = 4, modifier = Modifier.weight(1f).onFocusChanged {
                    if (focused != it.isFocused) {
                        focused = it.isFocused
                        editingChanged(focused)
                    }
                }.semantics { contentDescription = hint },
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                keyboardOptions = if (secret) KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false)
                    else KeyboardOptions.Default,
                visualTransformation = if (secret && !secretVisible) PasswordVisualTransformation() else VisualTransformation.None,
                decorationBox = { input ->
                    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 6.dp),
                        contentAlignment = Alignment.CenterStart) {
                        if (value.isEmpty()) Text(hint, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                        input()
                    }
                },
            )
            if (secret) TextButton(onClick = { secretVisible = !secretVisible }, enabled = enabled) {
                Text(tr(if (secretVisible) R.string.ui_hide_secret else R.string.ui_show_secret),
                    style = MaterialTheme.typography.labelSmall)
            } else if (canDictate) QuestionDictation(enabled, onResult = { text ->
                unavailable = false
                onChange(if (value.isBlank()) text else "$value $text")
            }, onUnavailable = { unavailable = true })
        }
        if (unavailable) Text(tr(R.string.ui_question_voice_unavailable), style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant)
    }
}

/** Launch only on a tap. No question, draft, or thread metadata is provided to the speech service. */
@Composable private fun QuestionDictation(enabled: Boolean, onResult: (String) -> Unit, onUnavailable: () -> Unit) {
    var listening by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val active = listening && enabled
        listening = false
        if (active && result.resultCode == Activity.RESULT_OK) {
            val text = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim()
            if (!text.isNullOrBlank()) onResult(text) else onUnavailable()
        }
    }
    IconButton(enabled = enabled && !listening, onClick = {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        listening = true
        try { launcher.launch(intent) }
        catch (_: ActivityNotFoundException) { listening = false; onUnavailable() }
        catch (_: SecurityException) { listening = false; onUnavailable() }
    }) { Icon(WorkbenchIcons.MicNone, tr(R.string.ui_question_voice), Modifier.size(18.dp)) }
}
