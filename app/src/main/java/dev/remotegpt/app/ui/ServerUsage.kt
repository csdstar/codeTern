package dev.remotegpt.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import dev.remotegpt.app.R
import dev.remotegpt.app.tr
import dev.remotegpt.client.UsageWindow
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** Keep usage in the visible dialog only. Dismissing it cancels a pending request. */
@Composable internal fun ServerUsage(readUsage: suspend () -> List<UsageWindow>) {
    var refresh by remember { mutableIntStateOf(0) }
    var windows by remember(refresh) { mutableStateOf<List<UsageWindow>?>(null) }
    LaunchedEffect(refresh) { windows = readUsage() }
    val locale = LocalConfiguration.current.locales[0]
    val zone = ZoneId.systemDefault()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr(R.string.usage_title), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            IconButton(enabled = windows != null, onClick = { refresh++ }) {
                Icon(WorkbenchIcons.Refresh, tr(R.string.usage_refresh))
            }
        }
        val usage = windows
        when {
            usage == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            usage.isEmpty() -> Text(tr(R.string.ui_unavailable), color = MaterialTheme.colorScheme.onSurfaceVariant)
            else -> usage.forEachIndexed { i, window ->
                if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                val duration = window.minutes?.let { minutes ->
                    when {
                        minutes % 1440 == 0 -> tr(R.string.usage_days, minutes / 1440)
                        minutes % 60 == 0 -> tr(R.string.usage_hours, minutes / 60)
                        else -> tr(R.string.usage_minutes, minutes)
                    }
                } ?: tr(if (window.secondary) R.string.usage_secondary else R.string.usage_primary)
                Text(window.bucket + " · " + duration, style = MaterialTheme.typography.labelLarge)
                Text(tr(R.string.usage_percent, window.usedPercent, 100 - window.usedPercent),
                    style = MaterialTheme.typography.bodyMedium)
                LinearProgressIndicator(progress = { window.usedPercent / 100f }, modifier = Modifier.fillMaxWidth())
                window.resetsAt?.let { seconds ->
                    val local = remember(seconds, locale, zone) { localResetTime(seconds, locale, zone) }
                    Text(tr(R.string.usage_reset, local), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

internal fun localResetTime(seconds: Long, locale: Locale, zone: ZoneId): String =
    DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(locale)
        .withZone(zone).format(Instant.ofEpochSecond(seconds))
