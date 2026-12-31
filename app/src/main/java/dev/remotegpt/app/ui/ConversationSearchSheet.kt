@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package dev.remotegpt.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.remotegpt.app.R
import dev.remotegpt.app.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

@Composable internal fun ConversationSearchSheet(
    rows: List<ConversationRow>, query: String, onQuery: (String) -> Unit,
    loading: Boolean, onEarlier: (() -> Unit)?, onDismiss: () -> Unit, onJump: (ConversationHit) -> Unit,
) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val needle = query.trim()
    val tooLong = needle.length > MAX_SEARCH_LENGTH
    val currentRows by rememberUpdatedState(rows)
    var results by remember(needle) { mutableStateOf<ConversationHits?>(null) }
    val list = rememberLazyListState()
    // A continuous stream of deltas must not keep canceling a pending search.
    LaunchedEffect(needle) {
        if (needle.isBlank() || tooLong) return@LaunchedEffect
        delay(180)
        list.scrollToItem(0)
        snapshotFlow { currentRows }.conflate().collect { snapshot ->
            results = withContext(Dispatchers.Default) { searchConversation(snapshot, needle) }
            delay(900)
        }
    }
    WorkbenchBottomSheet(onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LaunchedEffect(Unit) { focus.requestFocus() }
        Column(Modifier.fillMaxWidth().imePadding().padding(horizontal = 20.dp).padding(bottom = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr(R.string.search_session), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = onDismiss) { Icon(WorkbenchIcons.Close, tr(R.string.ui_close)) }
            }
            OutlinedTextField(query, onValueChange = onQuery,
                modifier = Modifier.fillMaxWidth().focusRequester(focus), singleLine = true, isError = tooLong,
                leadingIcon = { Icon(WorkbenchIcons.Search, null) },
                placeholder = { Text(tr(R.string.search_hint)) },
                trailingIcon = if (query.isEmpty()) null else ({
                    IconButton(onClick = { onQuery("") }) { Icon(WorkbenchIcons.Close, tr(R.string.search_clear)) }
                }),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
            )
            val batch = results
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                val status = when {
                    tooLong -> tr(R.string.search_too_long, MAX_SEARCH_LENGTH)
                    needle.isEmpty() -> tr(R.string.search_scope)
                    batch == null -> tr(R.string.search_running)
                    batch.matches.isEmpty() -> tr(R.string.search_empty)
                    batch.more -> tr(R.string.search_recent, SEARCH_LIMIT)
                    else -> tr(R.string.search_count, batch.matches.size)
                }
                Text(status, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                    color = if (tooLong) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                if (onEarlier != null) TextButton(enabled = !loading, onClick = onEarlier) {
                    Text(tr(R.string.ui_load_earlier))
                }
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), state = list) {
                items(batch?.matches.orEmpty(), key = { it.key }) { hit ->
                    val highlight = SpanStyle(color = MaterialTheme.colorScheme.onPrimaryContainer,
                        background = MaterialTheme.colorScheme.primaryContainer, fontWeight = FontWeight.SemiBold)
                    Row(Modifier.fillMaxWidth().clickable { onJump(hit) }.padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(tr(hit.label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                            Text(buildAnnotatedString {
                                append(hit.before)
                                withStyle(highlight) { append(hit.matched) }
                                append(hit.after)
                            }, maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                        }
                        Icon(WorkbenchIcons.ChevronRight, null, Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        }
    }
}

// Highlight at the viewport level. Wrapping just one row would reset its expanded/selection state.
@Composable internal fun Modifier.searchHighlight(list: LazyListState, key: String?): Modifier {
    if (key == null) return this
    val color = MaterialTheme.colorScheme.primary
    return drawWithContent {
        drawContent()
        val layout = list.layoutInfo
        val row = layout.visibleItemsInfo.firstOrNull { it.key == key } ?: return@drawWithContent
        val y = (row.offset - layout.viewportStartOffset).toFloat().coerceAtLeast(0f)
        val end = (row.offset + row.size - layout.viewportStartOffset).toFloat().coerceAtMost(size.height)
        if (end > y) {
            drawRect(color.copy(alpha = .12f), Offset(0f, y), Size(size.width, end - y))
            drawRect(color, Offset(0f, y), Size(3.dp.toPx(), end - y))
        }
    }
}
