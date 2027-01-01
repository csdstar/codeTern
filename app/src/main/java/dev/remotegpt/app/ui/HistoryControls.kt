package dev.remotegpt.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.remotegpt.app.R
import dev.remotegpt.app.ReadingAnchor
import dev.remotegpt.app.tr
import dev.remotegpt.client.HistoryTurn
import dev.remotegpt.client.TimelineItem

internal data class HistoryActions(
    val available: Boolean, val busyTurn: String?, val read: (String, String?) -> Unit,
) {
    val enabled get() = available && busyTurn == null
}

@Composable internal fun HistoryDisclosure(
    header: HistoryTurn, actions: HistoryActions?, hasSteps: Boolean, onOpen: () -> Unit,
) {
    val failed = header.status == "failed"
    val error = header.error
    if (failed || error != null || header.status == "interrupted") {
        SelectionContainer {
            Text(error ?: tr(if (failed) R.string.ui_this_turn_failed_check_the_execution_details
                else R.string.ui_this_turn_was_interrupted),
                style = MaterialTheme.typography.bodyMedium,
                color = if (failed || error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (header.summary) {
        val label = when {
            actions?.busyTurn == header.id -> R.string.history_fetching
            actions?.available != true -> R.string.history_details_offline
            header.nextCursor != null -> R.string.history_more
            else -> R.string.history_details
        }
        TextButton(onClick = { onOpen(); actions?.read?.invoke(header.id, null) },
            enabled = actions?.enabled == true, contentPadding = PaddingValues(horizontal = 4.dp)) {
            Icon(WorkbenchIcons.Terminal, null, Modifier.size(17.dp))
            Spacer(Modifier.width(8.dp))
            Text(tr(label), style = MaterialTheme.typography.labelMedium)
            Icon(WorkbenchIcons.ChevronRight, null, Modifier.size(16.dp))
        }
    } else if (!hasSteps && error == null && !failed && header.status != "interrupted") {
        Text(tr(when (header.status) {
            "inProgress" -> R.string.ui_output_receiving
            "unknown" -> R.string.task_unknown
            else -> R.string.history_empty_turn
        }),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable internal fun HistoryOutputButton(item: TimelineItem, actions: HistoryActions?) {
    TextButton(onClick = { actions?.read?.invoke(item.turnId, item.id) }, enabled = actions?.enabled == true) {
        Icon(WorkbenchIcons.Download, null, Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(tr(when {
            actions?.busyTurn == item.turnId -> R.string.history_fetching
            actions?.available != true -> R.string.history_output_offline
            else -> R.string.history_output
        }))
    }
}

@Composable internal fun HistoryPager(
    earlier: Boolean, enabled: Boolean, reading: Boolean, full: Boolean, load: (Boolean) -> Unit, cancel: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        if (reading) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(8.dp))
            Text(tr(if (full) R.string.history_loading_all else R.string.history_fetching),
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            TextButton(onClick = cancel) { Text(tr(R.string.history_cancel)) }
        } else {
            if (earlier) TextButton(enabled = enabled, onClick = { load(false) }) {
                Text(tr(R.string.ui_load_earlier_messages))
            }
            TextButton(enabled = enabled, onClick = { load(true) }) {
                Icon(WorkbenchIcons.Download, null, Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(tr(R.string.history_all))
            }
        }
    }
}

/** Prefer a stable block key. If Markdown is still being parsed, wait for the real block. */
internal fun List<ConversationRow>.resolveAnchor(anchor: ReadingAnchor, parsing: Boolean): Int {
    val exact = indexOfFirst { it.key == anchor.itemKey }
    if (exact >= 0) return exact
    if (parsing && anchor.itemKey.startsWith("assistant:")) return -1
    val turn = anchor.turnId ?: return -1
    return indexOfFirst { it.turnId == turn }
}
