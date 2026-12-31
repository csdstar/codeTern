@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.remotegpt.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.remotegpt.app.ConnectionStatus
import dev.remotegpt.app.HostWorkspace
import dev.remotegpt.app.R
import dev.remotegpt.app.WorkbenchState
import dev.remotegpt.app.observing
import dev.remotegpt.app.requiresPermissionCheck
import dev.remotegpt.app.tr
import dev.remotegpt.client.*
import java.text.NumberFormat
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.delay

/** Invalidate a window at its next known reset without periodic polling or a network request. */
@Composable private fun quotaClock(limits: AccountRateLimits?): Long {
    // A sleep can elapse without advancing Android's uptime-based coroutine delay.
    var resumed by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumed++ }
    val now by produceState(System.currentTimeMillis() / 1000, limits, resumed) {
        while (true) {
            val current = System.currentTimeMillis()
            value = current / 1000
            val next = limits?.nextQuotaReset(value) ?: break
            delay((next * 1000 - current).coerceAtLeast(1))
        }
    }
    return now
}

private fun NumberFormat.percent(value: Int) = format(value / 100.0)

private fun compactStatus(
    usage: CodexContextUsage?, limits: AccountRateLimits?, staleQuota: Boolean,
    now: Long, locale: Locale,
): String {
    val percent = NumberFormat.getPercentInstance(locale)
    val parts = buildList {
        val remaining = usage?.remainingPercent
        val context = when {
            usage?.stale == true -> tr(R.string.codex_status_previous)
            usage?.compacting == true -> tr(R.string.codex_status_compacting)
            remaining != null -> "≈" + percent.percent(remaining)
            else -> tr(R.string.ui_unknown)
        }
        add(tr(R.string.codex_status_context) + " " + context)
        if (!staleQuota) {
            for (window in listOfNotNull(limits?.primary, limits?.secondary)) {
                if (window.expiredAt(now)) continue
                val duration = window.durationMinutes?.let { quotaDuration(it, locale, compact = true) }
                    ?: tr(R.string.codex_status_quota_short)
                add(duration + " " + percent.percent(100 - window.usedPercent))
            }
        }
    }
    val text = parts.joinToString(" · ")
    return if (parts.size > 1 || usage?.remainingPercent != null) tr(R.string.codex_status_remaining, text) else text
}

@Composable internal fun CodexStatusChip(state: WorkbenchState, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val ws = state.workspace
    val usage = ws.statusContext()
    val limits = ws.accountRateLimits
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    val stale = ws.staleQuota()
    val now = quotaClock(limits)
    // Streaming text deltas never need new ICU formatters or a scan of the timeline.
    val label = remember(usage, limits, stale, locale, now) { compactStatus(usage, limits, stale, now, locale) }
    val colors = MaterialTheme.colorScheme
    val remaining = usage?.remainingPercent
    val tint = if (remaining != null && remaining <= 10) colors.error else colors.onSurfaceVariant
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp)
        .clickable(role = Role.Button, onClickLabel = tr(R.string.codex_status_title), onClick = onClick)
        .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (remaining != null) {
            CircularProgressIndicator(progress = { remaining / 100f }, modifier = Modifier.size(16.dp).clearAndSetSemantics {},
                strokeWidth = 2.dp, color = tint, trackColor = colors.outlineVariant)
        } else Icon(WorkbenchIcons.Info, null, Modifier.size(16.dp), tint = tint)
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = tint,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        Icon(WorkbenchIcons.ChevronRight, null, Modifier.size(16.dp), tint = colors.onSurfaceVariant)
    }
}

@Composable internal fun CodexStatusSheet(
    state: WorkbenchState, onDismiss: () -> Unit, onRefresh: () -> Unit, onPermissions: (() -> Unit)? = null,
) {
    val ws = state.workspace
    WorkbenchBottomSheet(onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(tr(R.string.codex_status_title), Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleLarge)
            val refresh = tr(R.string.codex_status_refresh)
            IconButton(onClick = onRefresh, modifier = Modifier.semantics { contentDescription = refresh },
                enabled = ws.connection == ConnectionStatus.ONLINE && !ws.loadingAccountRateLimits) {
                if (ws.loadingAccountRateLimits) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                else Icon(WorkbenchIcons.Refresh, null)
            }
            IconButton(onClick = onDismiss) { Icon(WorkbenchIcons.Close, tr(R.string.ui_close)) }
        }
        key(state.activeHost, ws.selectedThread) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                ContextDetails(ws.statusContext())
                HorizontalDivider()
                AccountDetails(ws)
                HorizontalDivider()
                SessionDetails(state)
                if (onPermissions != null) {
                    OutlinedButton({ onDismiss(); onPermissions() }, Modifier.fillMaxWidth()) { Text(tr(R.string.ui_permissions)) }
                }
            }
        }
    }
}

@Composable private fun StatusHeading(label: Int) {
    Text(tr(label), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@Composable private fun StatusLine(label: Int, value: String?) {
    FlowRow(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(tr(label), Modifier.padding(end = 12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium)
        Text(value ?: tr(R.string.ui_unknown), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
    }
}

@Composable private fun StatusNote(value: String, warning: Boolean = false) {
    Text(value, color = if (warning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall)
}

@Composable private fun statusTime(milliseconds: Long?): String? {
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    val zone = ZoneId.systemDefault()
    return remember(milliseconds, locale, zone) {
        milliseconds?.takeIf { it > 0 }?.let { localResetTime(it / 1000, locale, zone) }
    }
}

@Composable private fun ContextDetails(usage: CodexContextUsage?) {
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    val number = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val percent = remember(locale) { NumberFormat.getPercentInstance(locale) }
    val unknown = tr(R.string.ui_unknown)
    fun tokens(count: Long?) = count?.let { number.format(it) } ?: unknown
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        StatusHeading(R.string.codex_status_context)
        if (usage?.stale == true) StatusNote(tr(R.string.codex_status_stale_context), warning = true)
        if (usage?.compacting == true && !usage.stale) {
            StatusNote(tr(R.string.codex_status_compacting))
        } else {
            val ratio = usage?.usedPercent?.let { " · " + percent.percent(it) }.orEmpty()
            val counts = tokens(usage?.usedTokens) + " / " + tokens(usage?.windowTokens)
            StatusLine(R.string.codex_status_usage, counts + ratio)
            StatusLine(R.string.codex_status_effective, usage?.remainingPercent?.let { percent.percent(it) })
            StatusLine(R.string.codex_status_cumulative, tokens(usage?.totalTokens))
            if (usage?.remainingPercent != null) {
                StatusNote(tr(R.string.codex_status_cli, tokens(CODEX_CONTEXT_BASELINE)))
            } else if (usage?.stale != true) StatusNote(tr(R.string.codex_status_waiting))
        }
        statusTime(usage?.updatedAt)?.let { StatusNote(tr(R.string.codex_status_last_report, it)) }
    }
}

@Composable private fun AccountDetails(ws: HostWorkspace) {
    val limits = ws.accountRateLimits
    val auth = when (ws.accountType) {
        "apiKey" -> tr(R.string.ui_account_api_key)
        "chatgpt" -> "ChatGPT"
        "amazonBedrock" -> "Amazon Bedrock"
        "gcp" -> "Google Cloud"
        else -> null
    }
    val plan = knownCodexPlan(ws.accountPlanType) ?: knownCodexPlan(limits?.planType)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        StatusHeading(R.string.codex_status_account)
        StatusLine(R.string.codex_status_auth, auth)
        StatusLine(R.string.codex_status_plan, plan?.replace('_', ' ')?.replaceFirstChar { it.uppercase() })
        statusTime(ws.accountRateLimitsUpdatedAt)?.let { StatusNote(tr(R.string.codex_status_last_report, it)) }
        if (ws.accountRateLimitError) StatusNote(tr(R.string.codex_status_quota_failed), warning = true)
        else if (ws.staleQuota() && limits != null) StatusNote(tr(R.string.codex_status_stale_quota), warning = true)
        if (auth != null && ws.accountType != "chatgpt" && limits == null) StatusNote(tr(R.string.codex_status_no_quota))
        AccountRateLimitCards(limits, ws.loadingAccountRateLimits && limits == null, quotaClock(limits))
        StatusNote(tr(R.string.codex_status_source))
    }
}

@Composable private fun SessionDetails(state: WorkbenchState) {
    val ws = state.workspace
    val id = ws.selectedThread ?: return
    val thread = state.thread
    val observing = ws.observing(id)
    val stale = ws.staleSessionStatus(id)
    val status = ws.results[id]?.status?.takeIf { it.isNotBlank() } ?: state.conversation?.status ?: thread?.status
    val task = if (stale) TaskStatus.UNKNOWN else taskStatus(status, state.conversation?.activeTurn != null,
        approval = ws.approvals.any { it.request.threadId == id && !it.submitted },
        question = ws.pendingQuestions.any { it.request.threadId == id && !it.submitted })
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        StatusHeading(R.string.codex_status_session)
        StatusLine(R.string.codex_status_server, state.profile?.name.statusText())
        StatusLine(R.string.codex_status_connection, connectionLabel(ws.connection))
        if (observing) StatusNote(tr(R.string.observer_detail))
        if (stale) StatusNote(tr(R.string.codex_status_session_snapshot))
        StatusLine(R.string.codex_status_history, statusTime(ws.lastHistorySync[id]))
        StatusLine(R.string.codex_status_state, task?.let(::taskStatusLabel)
            ?: tr(R.string.codex_status_idle).takeIf { status == "idle" })
        StatusLine(R.string.codex_status_model, thread?.model.statusText())
        StatusLine(R.string.codex_status_reasoning, thread?.reasoningEffort.statusText())
        val policy = thread.takeUnless { id in ws.updatingPermissions || ws.requiresPermissionCheck(id) }
        if (id in ws.updatingPermissions) StatusNote(tr(R.string.history_permissions_pending))
        else if (ws.requiresPermissionCheck(id)) StatusNote(tr(R.string.history_permissions_unconfirmed), warning = true)
        StatusLine(R.string.codex_status_approval, policy?.approvalPolicy.statusText())
        StatusLine(R.string.codex_status_sandbox, policy?.sandboxPolicy.statusText())
        StatusLine(R.string.codex_status_directory, thread?.cwd.statusText())
        StatusLine(R.string.codex_status_id, id.statusText())
        StatusLine(R.string.ui_app_server, ws.serverVersion.statusText())
    }
}
