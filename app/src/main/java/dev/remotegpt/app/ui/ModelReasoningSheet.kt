@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package dev.remotegpt.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.remotegpt.app.R
import dev.remotegpt.app.tr
import dev.remotegpt.client.ModelOption
import kotlin.math.roundToInt

// These are server-defined protocol values, including custom levels. Never translate or sort them.
internal fun effortLabel(value: String?): String = value?.takeIf { it.isNotBlank() } ?: "default"

/** Material treats a two-value slider as continuous. A small accessibility step must change the level. */
internal fun effortIndex(value: Float, count: Int, current: Int, incremental: Boolean = false): Int {
    require(count >= 2)
    val position = value.coerceIn(0f, (count - 1).toFloat())
    return when {
        incremental && count == 2 && current == 0 && position > 0f -> 1
        incremental && count == 2 && current == 1 && position < 1f -> 0
        else -> position.roundToInt()
    }
}

@Composable internal fun ModelReasoningSheet(
    models: List<Pair<String, String>>, selected: String?, current: ModelOption?,
    effort: String, overrideEffort: String?, running: Boolean, online: Boolean,
    onReload: () -> Unit, onModel: (String?) -> Unit, onEffort: (String?) -> Unit, onDismiss: () -> Unit,
) {
    val values = remember(current) { current?.efforts.orEmpty().distinct() }
    val choices = remember(models) {
        val unique = models.distinctBy { it.first }
        val counts = unique.groupingBy { it.second }.eachCount()
        unique.map { (id, name) -> SelectionOption(id, name, id.takeIf { counts.getValue(name) > 1 }) }
    }
    WorkbenchBottomSheet(onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        val height = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() * .85f }
        // Keep the slider in reach as the model list scrolls. On a very short display scroll both together.
        val scrollControls = height < 440.dp * LocalDensity.current.fontScale
        val initial = if (scrollControls) 0 else (choices.indexOfFirst { it.id == selected } - 1).coerceAtLeast(0)
        val list = rememberLazyListState(initialFirstVisibleItemIndex = initial)
        val controls: @Composable () -> Unit = {
            if (running) Text(tr(R.string.ui_next_message_only), Modifier.padding(horizontal = 24.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (selected != null && choices.none { it.id == selected }) {
                Text(tr(R.string.ui_model_unavailable), Modifier.padding(horizontal = 24.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            key(current?.id, values) { EffortControl(values, effort, overrideEffort, onEffort) }
            HorizontalDivider(Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
        }
        Column(Modifier.fillMaxWidth().heightIn(max = height)) {
            Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(tr(R.string.ui_message_options), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                IconButton(onClick = onReload, enabled = online) {
                    Icon(WorkbenchIcons.Refresh, tr(R.string.ui_reload_models), Modifier.size(20.dp))
                }
                TextButton(onClick = onDismiss) { Text(tr(R.string.ui_done)) }
            }
            if (!scrollControls) controls()
            LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth().testTag("model-reasoning-list").selectableGroup(), state = list,
                contentPadding = PaddingValues(bottom = 12.dp)) {
                if (scrollControls) item("controls") { controls() }
                item("inherit") {
                    val detail = if (selected == null && current != null) tr(R.string.ui_session_model, current.name) else null
                    SelectionRow(SelectionOption("inherit", tr(R.string.ui_use_session_settings), detail),
                        selected == null) { onModel(null) }
                }
                items(choices, key = { "model:" + it.id }) { option ->
                    SelectionRow(option, selected == option.id) { onModel(option.id) }
                }
                if (choices.isEmpty()) item {
                    Text(tr(R.string.ui_no_models_loaded_connect_to_the_server), Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable private fun EffortControl(values: List<String>, effort: String, explicit: String?, onEffort: (String?) -> Unit) {
    val label = tr(R.string.ui_reasoning_level)
    val invalid = explicit != null && explicit !in values
    val stacked = LocalDensity.current.fontScale > 1.3f ||
        with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() } < 360.dp
    val reset: @Composable () -> Unit = {
        TextButton(onClick = { onEffort(null) }, enabled = explicit != null,
            contentPadding = PaddingValues(horizontal = 8.dp)) {
            Text(tr(R.string.ui_reset_effort))
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            if (values.size > 1 || invalid) {
                Surface(shape = MaterialTheme.shapes.small, color = if (invalid) MaterialTheme.colorScheme.errorContainer
                    else MaterialTheme.colorScheme.secondaryContainer) {
                    Text(effort, Modifier.widthIn(max = 144.dp).padding(horizontal = 10.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        when (values.size) {
            0 -> Text(tr(R.string.ui_this_model_does_not_offer_adjustable_reasoning), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            1 -> Text(tr(R.string.ui_effort_only, values.single()), style = MaterialTheme.typography.bodyMedium)
            else -> {
                // The thumb is snapped to the nearest advertised value even with exactly two levels.
                val index = values.indexOf(effort)
                val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
                fun choose(next: Int): Boolean {
                    if (next == index) return false
                    onEffort(values[next])
                    return true
                }
                Slider(value = index.coerceAtLeast(0).toFloat(), valueRange = 0f..values.lastIndex.toFloat(),
                    steps = values.size - 2,
                    onValueChange = { choose(effortIndex(it, values.size, index)) },
                    modifier = Modifier.fillMaxWidth().onPreviewKeyEvent { event ->
                        if (values.size != 2 || event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (event.key) {
                            Key.DirectionLeft -> choose(if (rtl) 1 else 0)
                            Key.DirectionRight -> choose(if (rtl) 0 else 1)
                            Key.DirectionUp -> choose(1)
                            Key.DirectionDown -> choose(0)
                            else -> false
                        }
                    }.semantics {
                        contentDescription = label
                        stateDescription = effort
                        setProgress { value -> choose(effortIndex(value, values.size, index, incremental = true)) }
                    })
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    // Endpoints also allow selecting the first value when the server specifies no default.
                    TextButton(onClick = { onEffort(values.first()) }, modifier = Modifier.weight(1f, fill = false),
                        contentPadding = PaddingValues(horizontal = 4.dp)) {
                        Text(values.first(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (!stacked) reset()
                    TextButton(onClick = { onEffort(values.last()) }, modifier = Modifier.weight(1f, fill = false),
                        contentPadding = PaddingValues(horizontal = 4.dp)) {
                        Text(values.last(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        if (invalid) Text(tr(R.string.ui_effort_not_available), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error)
        val separateReset = if (values.size < 2) explicit != null else stacked
        if (separateReset) Box(Modifier.align(Alignment.End)) { reset() }
    }
}
