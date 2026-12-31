package dev.remotegpt.app.ui

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import dev.remotegpt.app.R
import dev.remotegpt.app.WorkbenchViewModel
import dev.remotegpt.app.data.ServerBackup
import dev.remotegpt.app.tr
import dev.remotegpt.client.readLimited
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class BackupActions(val plain: () -> Unit, val full: () -> Unit, val restore: () -> Unit)

private sealed interface BackupStep {
    object ChoosingSource : BackupStep
    object Reading : BackupStep
    class Confirm(val file: ByteArray?) : BackupStep // A new prompt per document. Null means full export.
    class Saving(val password: CharArray?) : BackupStep
}

internal fun readBackupDocument(resolver: ContentResolver, uri: Uri): ByteArray {
    require(uri.scheme == ContentResolver.SCHEME_CONTENT)
    return resolver.openInputStream(uri)?.use { readLimited(it, ServerBackup.MAX_BYTES) }
        ?: error("Source unavailable")
}

@Composable internal fun rememberBackupActions(vm: WorkbenchViewModel): BackupActions {
    val resolver = LocalContext.current.contentResolver
    return rememberBackupActions(
        readDocument = { readBackupDocument(resolver, it) },
        export = { uri, password -> vm.exportServerBackup(uri, password) },
        restore = { file, password, overwrite -> vm.importServerBackup(file, password, overwrite) },
        message = { vm.message(tr(it)) },
    )
}

@Composable internal fun rememberBackupActions(
    readDocument: (Uri) -> ByteArray,
    export: (Uri, CharArray?) -> Unit,
    restore: (ByteArray, CharArray?, Boolean) -> Unit,
    message: (Int) -> Unit,
): BackupActions {
    val scope = rememberCoroutineScope()
    // In memory only. The picker, file read and confirmation must belong to one operation.
    var step by remember { mutableStateOf<BackupStep?>(null) }
    DisposableEffect(Unit) {
        onDispose {
            (step as? BackupStep.Saving)?.password?.fill('\u0000')
            (step as? BackupStep.Confirm)?.file?.fill(0)
        }
    }
    fun busy(): Boolean {
        if (step == null) return false
        message(R.string.backup_busy)
        return true
    }
    fun destination(uri: Uri?, encrypted: Boolean) {
        val saving = step as? BackupStep.Saving
        // A lost password after activity recreation must never downgrade an export.
        if (saving == null || (saving.password != null) != encrypted) {
            if (uri != null) message(R.string.ui_server_backup_export_failed)
            return
        }
        step = null
        if (uri == null) saving.password?.fill('\u0000') else export(uri, saving.password)
    }
    val plain = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) {
        destination(it, encrypted = false)
    }
    val full = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {
        destination(it, encrypted = true)
    }
    fun save(password: CharArray?) {
        step = BackupStep.Saving(password)
        try {
            if (password == null) plain.launch("codetern-ssh.json") else full.launch("codetern-ssh.ghub")
        } catch (_: ActivityNotFoundException) {
            step = null
            password?.fill('\u0000')
            message(R.string.ui_server_backup_export_failed)
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (step !== BackupStep.ChoosingSource) {
            if (uri != null) message(R.string.ui_server_backup_import_failed)
        } else if (uri == null) step = null
        else {
            step = BackupStep.Reading
            scope.launch {
                var file: ByteArray? = null
                try {
                    // Keep ownership even if cancellation occurs on the dispatch back from IO.
                    withContext(Dispatchers.IO) { file = readDocument(uri) }
                    step = BackupStep.Confirm(checkNotNull(file))
                    file = null
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { message(R.string.ui_server_backup_import_failed) }
                finally {
                    file?.fill(0)
                    if (step === BackupStep.Reading) step = null
                }
            }
        }
    }
    val prompt = step as? BackupStep.Confirm
    if (prompt != null) key(prompt) {
        val file = prompt.file
        BackupDialog(exporting = file == null, encrypted = file == null || ServerBackup.encrypted(file),
            close = {
                if (step === prompt) {
                    file?.fill(0)
                    step = null
                }
            },
            confirm = { password, overwrite ->
                if (step !== prompt) password?.fill('\u0000')
                else if (file == null) save(requireNotNull(password))
                else {
                    step = null // The transfer now owns the file and password.
                    restore(file, password, overwrite)
                }
            })
    }
    return BackupActions(
        plain = { if (!busy()) save(null) },
        full = { if (!busy()) step = BackupStep.Confirm(null) },
        restore = {
            if (!busy()) {
                step = BackupStep.ChoosingSource
                try { open.launch(arrayOf("*/*")) }
                catch (_: ActivityNotFoundException) {
                    step = null
                    message(R.string.ui_server_backup_import_failed)
                }
            }
        },
    )
}

@Composable private fun BackupDialog(
    exporting: Boolean, encrypted: Boolean, close: () -> Unit, confirm: (CharArray?, Boolean) -> Unit,
) {
    var first by remember { mutableStateOf("") }
    var second by remember { mutableStateOf("") }
    var overwrite by remember { mutableStateOf(false) }
    val valid = !encrypted || first.length in 10..512 && first.isNotBlank() && (!exporting || first == second)
    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = close,
        title = { Text(tr(if (exporting) R.string.backup_full else R.string.ui_import_server_backup)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(tr(when {
                    exporting -> R.string.backup_secret_hint
                    encrypted -> R.string.backup_encrypted_hint
                    else -> R.string.backup_plain_hint
                }))
                if (encrypted) {
                    PasswordBox(first, R.string.backup_password) { first = it }
                    if (exporting) PasswordBox(second, R.string.backup_repeat) { second = it }
                }
                if (!exporting) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = overwrite, onCheckedChange = { overwrite = it })
                        Text(tr(R.string.backup_overwrite))
                    }
                    Text(tr(if (overwrite) R.string.backup_overwrite_hint else R.string.backup_merge_hint),
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = { TextButton(enabled = valid, onClick = {
            confirm(if (encrypted) first.toCharArray() else null, overwrite)
        }) { Text(tr(if (exporting) R.string.ui_continue else R.string.ui_confirm)) } },
        dismissButton = { TextButton(onClick = close) { Text(tr(R.string.ui_cancel)) } },
    )
}

@Composable private fun PasswordBox(value: String, label: Int, change: (String) -> Unit) {
    OutlinedTextField(value = value, onValueChange = { if (it.length <= 512) change(it) },
        modifier = Modifier.fillMaxWidth(), label = { Text(tr(label)) }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
}
