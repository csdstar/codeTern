@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
package dev.remotegpt.app.ui

import dev.remotegpt.app.tr
import dev.remotegpt.app.R

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import dev.remotegpt.app.*
import dev.remotegpt.client.*

@Composable fun ChatScreen(state: WorkbenchState, vm: WorkbenchViewModel, onImage: () -> Unit, onFile: () -> Unit, onCamera: () -> Unit, optionsOpen: Boolean = false, onOptionsChange: (Boolean) -> Unit = {}, onBottomControls: (Int) -> Unit = {}) {
    val ws = state.workspace
    val thread = ws.selectedThread ?: return
    val observing = ws.observing(thread)
    var showStatus by rememberSaveable(state.activeHost, thread) { mutableStateOf(false) }
    SideEffect { state.activeHost?.let { vm.conversationComposed(it, state.conversation) } }
    val timeline = remember(state.conversation?.items) {
        state.conversation?.let { Timeline.normalized(it).items }.orEmpty()
    }
    val approvals = ws.approvals.filter { it.request.threadId == thread }
    val questions = ws.pendingQuestions.filter { it.request.threadId == thread }
    val turns = remember(timeline) { timeline.groupBy { it.turnId }.entries.toList() }
    val turnStatus = ws.displayTurnStatus(thread)
    val unconfirmed = ws.unconfirmedHistoryTurn(thread)
    val completedTurn = ws.results[thread]?.completedTurnId
    val assistantItems = remember(timeline) {
        timeline.filter { it.kind in setOf("agentMessage", "plan") && it.questions.isEmpty() }
    }
    val markdownParsers = remember { mutableMapOf<String, ChatMarkdownParser>() }
    val parsedCache = remember { mutableMapOf<String, Pair<String, List<PreparsedMarkdownBlock>>>() }
    var markdownBlocks by remember { mutableStateOf<Map<String, List<PreparsedMarkdownBlock>>>(emptyMap()) }
    LaunchedEffect(assistantItems) {
        val activeKeys = assistantItems.mapTo(HashSet()) { it.identityKey }
        markdownParsers.keys.retainAll(activeKeys)
        parsedCache.keys.retainAll(activeKeys)
        val toParse = assistantItems.mapNotNull { item ->
            if (parsedCache[item.identityKey]?.first == item.text) null
            else Triple(item.identityKey, item.text, markdownParsers.getOrPut(item.identityKey) { ChatMarkdownParser() })
        }
        if (toParse.isNotEmpty()) {
            val freshlyParsed = withContext(Dispatchers.Default) {
                toParse.map { (key, text, parser) ->
                    val blocks = try {
                        val result = parser.parse(text)
                        (result.node as ChatMarkdownRoot).blocks.map { block ->
                            PreparsedMarkdownBlock(block, result.referenceLinkHandler)
                        }
                    } catch (_: Exception) {
                        emptyList()
                    }
                    Triple(key, text, blocks)
                }
            }
            for ((key, text, blocks) in freshlyParsed) {
                parsedCache[key] = text to blocks
            }
        }
        markdownBlocks = buildMap(assistantItems.size) {
            for (item in assistantItems) {
                put(item.identityKey, parsedCache[item.identityKey]?.second.orEmpty())
            }
        }
    }
    // A snapshot can report a running task without a stream delivering any output to this client.
    val headers = state.conversation?.historyTurns.orEmpty()
    val cached = thread in ws.staleHistory
    val stopTarget = state.stopTarget()
    val streamingTurn = stopTarget?.turn
    val rows = remember(timeline, markdownBlocks, streamingTurn, completedTurn, turnStatus, headers, unconfirmed) {
        buildConversationRowsWithAst(turns, markdownBlocks, streamingTurn,
            completedTurn, turnStatus).withHistoryControls(headers, streamingTurn, unconfirmed)
    }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    // A live event is immediately useful, but a completed turn is only shown
    // as authoritative after its history has been reconciled with the daemon.
    val outputSyncing = thread in ws.historySyncingThreads || ws.loadingHistory || ws.connection in setOf(
        ConnectionStatus.CHECKING, ConnectionStatus.RECONNECTING, ConnectionStatus.SYNCING,
    )
    val outputConnected = ws.connection == ConnectionStatus.ONLINE
    val draft = state.draft
    val editor = state.composerTarget()
    fun currentEditor() = editor != null && editor == vm.state.value.composerTarget()
    val composerDraft = draft.composerDraft()
    val settings = composerDraft.input().resolveSettings(ws.modelOptions, state.thread)
    val archived = state.thread?.archived == true
    val editableSession = ws.canEditSession(thread, archived || state.thread == null)
    val updatingPolicy = thread in ws.updatingPermissions
    val permissions = state.thread.takeUnless { updatingPolicy || ws.requiresPermissionCheck(thread) }.editorPermissions()
    val problem = ws.threadProblems[thread]
    val async = remember(state.conversation, draft.asyncQuestions, questions, observing, archived) {
        if (archived || observing) emptyMap() else ws.asyncBatches(thread).associateBy { it.itemId }
    }
    var explain by remember(state.activeHost, thread, problem?.diagnostic) { mutableStateOf(false) }
    val diagnosticButton: @Composable () -> Unit = {
        if (!problem?.diagnostic.isNullOrBlank()) IconButton(onClick = { explain = true }) {
            Icon(WorkbenchIcons.Info, tr(R.string.session_error_details), Modifier.size(20.dp))
        }
    }
    if (explain && problem != null) AlertDialog(
        onDismissRequest = { explain = false }, title = { Text(tr(R.string.session_error_details)) },
        text = { androidx.compose.foundation.text.selection.SelectionContainer {
            Text(problem.diagnostic, Modifier.verticalScroll(rememberScrollState()))
        } },
        confirmButton = { TextButton(onClick = { explain = false }) { Text(tr(R.string.ui_close)) } },
    )
    val listState = rememberLazyListState()
    val selection = remember(state.activeHost, thread) { ChatSelection() }
    var rename by remember(thread, observing) { mutableStateOf(false) }
    // Never persist potentially sensitive search terms in a Bundle or the conversation cache.
    var searching by remember(state.activeHost, thread) { mutableStateOf(false) }
    var query by remember(state.activeHost, thread) { mutableStateOf("") }
    var searchTarget by remember(state.activeHost, thread) { mutableStateOf<ConversationHit?>(null) }
    var highlightedRow by remember(state.activeHost, thread) { mutableStateOf<String?>(null) }
    val unlock = state.pendingDraftUnlock()
    var confirmRetry by remember(unlock) { mutableStateOf(false) }
    var chooseQueueOrder by remember(editor) { mutableStateOf(false) }
    // These values live in Workbench's per-host/per-thread SaveableStateProvider,
    // together with rememberLazyListState's saved index and pixel offset.
    val savedAnchor = ws.readingAnchors[thread]
    var restoringAnchor by remember(state.activeHost, thread) { mutableStateOf(true) }
    var followingLatest by rememberSaveable(thread) { mutableStateOf(savedAnchor == null) }
    var userScrolling by remember(thread) { mutableStateOf(false) }
    var requestEarlier by remember(thread) { mutableStateOf(false) }
    var confirmHistory by remember(thread) { mutableStateOf(false) }
    val earlier = state.conversation?.nextCursor != null
    val busyTurn = ws.loadingDetails[thread]
    val full = thread in ws.loadingFullHistory
    val historyReady = outputConnected && !cached && !outputSyncing && (problem == null || observing)
    val missingPosition = !cached && earlier && savedAnchor?.turnId != null &&
        headers.none { it.id == savedAnchor.turnId }
    val historyActions = HistoryActions(historyReady, busyTurn) { turn, item ->
        followingLatest = false
        vm.loadTurnDetails(turn, item)
    }
    var newContent by rememberSaveable(thread) { mutableStateOf(false) }
    val completedContentLoaded = !cached && timeline.any { it.turnId == completedTurn && it.complete }
    val scope = rememberCoroutineScope()
    var seenCompletion by rememberSaveable(thread) { mutableStateOf(completedTurn) }
    val latestVersion = timeline.lastOrNull()?.let { "${it.identityKey}:${it.text.hashCode()}:${it.complete}" }
    var seenVersion by rememberSaveable(thread) { mutableStateOf(latestVersion) }
    val bottomTolerance = with(LocalDensity.current) { 32.dp.roundToPx() }
    val nearBottom by remember(listState, bottomTolerance) {
        derivedStateOf {
            val layout = listState.layoutInfo
            val last = layout.visibleItemsInfo.lastOrNull()
            last != null && (!listState.canScrollForward ||
                last.offset + last.size + layout.afterContentPadding - layout.viewportEndOffset <= bottomTolerance)
        }
    }
    var editingQuestion by remember(state.activeHost, thread) { mutableStateOf<String?>(null) }
    fun questionFocus(key: String, focused: Boolean) {
        if (focused) {
            editingQuestion = key
            followingLatest = false
        } else if (key == editingQuestion) {
            editingQuestion = null
            if (nearBottom && !userScrolling) followingLatest = true
        }
    }
    // Scroll only when the keyboard, footer or card itself resizes. Never chase streaming tokens or user drags.
    LaunchedEffect(editingQuestion, listState) {
        val key = editingQuestion ?: return@LaunchedEffect
        snapshotFlow {
            val layout = listState.layoutInfo
            Triple(layout.viewportEndOffset, layout.afterContentPadding, layout.visibleItemsInfo.find { it.key == key }?.size)
        }.collectLatest {
            kotlinx.coroutines.delay(90)
            if (userScrolling || listState.isScrollInProgress) return@collectLatest
            val layout = listState.layoutInfo
            val item = layout.visibleItemsInfo.find { it.key == key } ?: return@collectLatest
            val hidden = item.offset + item.size - (layout.viewportEndOffset - layout.afterContentPadding)
            if (hidden > 0) listState.scrollBy(hidden.toFloat())
        }
    }
    val scrollIntent = remember(listState) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y != 0f) {
                    // Stop before the user's scroll, never in response to content
                    // growth or an IME resize. Do not consume the gesture.
                    restoringAnchor = false
                    if (available.y > 0) requestEarlier = true
                    followingLatest = false
                    userScrolling = true
                }
                return Offset.Zero
            }
        }
    }
    LaunchedEffect(listState) {
        snapshotFlow { Triple(userScrolling, listState.isScrollInProgress, nearBottom) }
            .collect { (user, scrolling, bottom) ->
                if (user && !scrolling) {
                    followingLatest = bottom
                    userScrolling = false
                }
            }
    }
    LaunchedEffect(listState) {
        // Observe measured geometry instead of tokens. A conflated collector
        // keeps up with continuous output without debounce starvation. Rows are
        // already flattened, so the last real row is a reliable scroll target.
        snapshotFlow {
            val layout = listState.layoutInfo
            if (followingLatest && !userScrolling && !listState.isScrollInProgress && listState.canScrollForward) {
                Triple(layout.totalItemsCount, layout.viewportEndOffset to layout.afterContentPadding,
                    layout.visibleItemsInfo.lastOrNull()?.let { Triple(it.key, it.offset, it.size) })
            } else null
        }.conflate().collect {
            // Dock/IME resizing can publish geometry during layout. Defer the scroll
            // until the next frame so scrollToItem cannot recursively remeasure it.
            withFrameNanos { }
            val layout = listState.layoutInfo
            if (followingLatest && !userScrolling && !listState.isScrollInProgress &&
                layout.totalItemsCount > 0 && listState.canScrollForward) {
                try {
                    // Scroll to the true bottom of tall streaming items rather than their top edge.
                    coroutineScope { listState.scrollToItem(layout.totalItemsCount - 1, Int.MAX_VALUE) }
                } catch (cancelled: CancellationException) {
                    // A user gesture may cancel this scroll mutation. Keep the
                    // observer alive, but propagate disposal of the screen.
                    currentCoroutineContext().ensureActive()
                }
            }
        }
    }
    LaunchedEffect(latestVersion, completedTurn, followingLatest, nearBottom) {
        if (followingLatest && nearBottom) {
            newContent = false
            seenVersion = latestVersion
            seenCompletion = completedTurn
        } else if (!followingLatest && latestVersion != seenVersion) {
            newContent = true
        }
    }
    LaunchedEffect(thread, completedTurn, completedContentLoaded, followingLatest, nearBottom, lifecycle) {
        if (followingLatest && nearBottom && completedContentLoaded) {
            lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
                vm.markResultRead(thread)
                awaitCancellation()
            }
        }
    }
    // Approvals and blocking questions follow the turns in the list (see items below).
    val source = if (observing) null else interruptedSource(ws, thread)
    val editableMessage = source?.item
    val revision = MessageRevisionActions(
        editableItemKey = editableMessage?.identityKey?.takeIf { editor != null }, edit = draft.edit.takeUnless { observing },
        canResend = ws.connection == ConnectionStatus.ONLINE && source?.matches(draft.edit) == true,
        onRecoverLocal = source?.local?.takeIf { editor != null && draft.edit == null }?.let { saved ->
            { if (vm.recoverInterruptedInput(editor, saved)) followingLatest = false }
        },
        onBegin = { key -> if (vm.editInterruptedInput(editor, key)) followingLatest = false },
        onCancel = { if (currentEditor()) vm.cancelInterruptedEdit() },
        onRefresh = { vm.refreshConversation() }, onResolveUncertain = { confirmRetry = true },
    )
    if (showStatus) CodexStatusSheet(state,
        onDismiss = { showStatus = false },
        onRefresh = { state.activeHost?.let(vm::refreshAccountRateLimits) },
        onPermissions = if (editableSession)
            ({ vm.showPermissionEditor() }) else null,
    )
    if (!observing && ws.goalEditorThread == thread) GoalEditorSheet(
        goal = ws.goals[thread], initialObjective = dev.remotegpt.client.sessionCommand(draft.text)
            ?.takeIf { it.name == "/goal" }?.argument.orEmpty(),
        supported = ws.goalSupported == true, busy = thread in ws.goalBusy,
        enabled = editableSession,
        onDismiss = { vm.showGoalEditor(false) },
        onSave = { objective, budget -> vm.changeGoal(thread, objective = objective, budget = budget) },
        onStatus = { vm.changeGoal(thread, status = it) }, onClear = { vm.changeGoal(thread, clear = true) },
    )
    val hasHistory = earlier || headers.any { it.summary } || timeline.any { it.outputDeferred } || full
    val showEmpty = (problem == null || observing) && rows.isEmpty() && !ws.loadingHistory && ws.connection == ConnectionStatus.ONLINE
    val leadingRows = (if (hasHistory) 1 else 0) +
        (if (showEmpty || ws.loadingHistory && rows.isEmpty()) 1 else 0)
    val firstPendingIndex = leadingRows + rows.size
    val currentRows by rememberUpdatedState(rows)
    val rowsOffset by rememberUpdatedState(leadingRows)
    val host = state.activeHost.orEmpty()
    val firstRow = rows.firstOrNull()?.key
    val parsing = assistantItems.any { it.identityKey !in markdownBlocks }
    LaunchedEffect(thread, firstRow, savedAnchor, parsing, cached, ws.loadingHistory, missingPosition) {
        if (!restoringAnchor || rows.isEmpty() || userScrolling) return@LaunchedEffect
        if (savedAnchor != null) {
            followingLatest = false
            val index = rows.resolveAnchor(savedAnchor, parsing)
            if (index < 0 && (parsing || ws.loadingHistory || cached || missingPosition)) return@LaunchedEffect
            if (index >= 0) {
                withFrameNanos { }
                if (!userScrolling && restoringAnchor) listState.scrollToItem(rowsOffset + index,
                    if (rows[index].key == savedAnchor.itemKey) savedAnchor.offset else 0)
            } else followingLatest = true
        }
        restoringAnchor = false
    }
    // Record settled user positions only. Automatic layout, incoming tokens and the IME
    // never rewrite the last intentional anchor while history is being reconciled.
    LaunchedEffect(thread, followingLatest, userScrolling, restoringAnchor) {
        if (userScrolling || restoringAnchor || listState.isScrollInProgress || selection.active) return@LaunchedEffect
        if (followingLatest) vm.rememberReading(host, thread, null)
        else {
            val info = listState.layoutInfo.visibleItemsInfo.firstOrNull {
                it.index >= rowsOffset && it.index < rowsOffset + currentRows.size && it.offset + it.size > 0
            } ?: return@LaunchedEffect
            val row = currentRows.getOrNull(info.index - rowsOffset) ?: return@LaunchedEffect
            if (info.key == row.key) vm.rememberReading(host, thread, ReadingAnchor(row.key, (-info.offset).coerceAtLeast(0), row.turnId))
        }
    }
    LaunchedEffect(thread, requestEarlier, userScrolling, earlier, historyReady, busyTurn) {
        if (!requestEarlier || userScrolling || selection.active) return@LaunchedEffect
        requestEarlier = false
        if (earlier && historyReady && busyTurn == null && listState.firstVisibleItemIndex <= 1) {
            followingLatest = false
            vm.loadOlder()
        }
    }
    if (confirmHistory) AlertDialog(onDismissRequest = { confirmHistory = false },
        title = { Text(tr(R.string.history_all)) }, text = { Text(tr(R.string.history_confirm)) },
        confirmButton = { TextButton(onClick = {
            confirmHistory = false
            followingLatest = false
            vm.loadOlder(full = true)
        }, enabled = historyReady && busyTurn == null) { Text(tr(R.string.history_all)) } },
        dismissButton = { TextButton(onClick = { confirmHistory = false }) { Text(tr(R.string.history_cancel)) } },
    )
    LaunchedEffect(searchTarget) {
        val hit = searchTarget ?: return@LaunchedEffect
        try {
            withFrameNanos { }
            val index = hit.resolve(currentRows)
            if (index == -1) {
                vm.message(tr(R.string.search_changed))
                return@LaunchedEffect
            }
            val key = currentRows[index].key
            listState.scrollToItem(rowsOffset + index)
            highlightedRow = key
            kotlinx.coroutines.delay(1_800)
        } finally {
            if (searchTarget === hit) {
                highlightedRow = null
                searchTarget = null
            }
        }
    }
    // Match the exact target. A historical question row must never hide a live approval or question.
    val approvalIndex = approvals.indexOfFirst { !it.submitted }
    val questionIndex = questions.indexOfFirst { !it.submitted && it.request.isBlocking }
        .takeIf { it >= 0 } ?: questions.indexOfFirst { !it.submitted }
    val asyncIndex = if (async.isEmpty()) -1 else rows.indexOfFirst { row ->
        row is ConversationRow.Question && async[row.item.id]?.turnId == row.turnId
    }
    val target = when {
        approvalIndex >= 0 -> firstPendingIndex + approvalIndex to ("approval:" + approvals[approvalIndex].request.key)
        questionIndex >= 0 -> firstPendingIndex + approvals.size + questionIndex to ("request:" + questions[questionIndex].request.key)
        asyncIndex >= 0 -> leadingRows + asyncIndex to rows[asyncIndex].key
        else -> null
    }
    val targetKey by rememberUpdatedState(target?.second)
    val pendingInView by remember(listState) {
        derivedStateOf {
            val layout = listState.layoutInfo
            val readableEnd = layout.viewportEndOffset - layout.afterContentPadding
            layout.visibleItemsInfo.any { item ->
                item.key == targetKey && item.offset < readableEnd &&
                    item.offset + item.size > layout.viewportStartOffset + layout.beforeContentPadding
            }
        }
    }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            if (problem != null) Spacer(Modifier.height(LocalWorkbenchTopInset.current))
            if (problem?.readOnly == true) {
                Row(Modifier.widthIn(max = 760.dp).fillMaxWidth()) {
                    Box(Modifier.weight(1f)) {
                        ObserverBar(problem.detail, ws.connection, busy = ws.loadingHistory || thread in ws.historySyncingThreads,
                            archived = archived, onRefresh = { vm.refreshConversation() },
                            onRetry = vm::retryThreadWrite, onConnect = { vm.connect() })
                    }
                    diagnosticButton()
                }
            } else if (problem != null) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val title = if (problem.unavailable) R.string.ui_session_not_found_on_server else R.string.ui_could_not_restore_session
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(tr(title), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        diagnosticButton()
                    }
                    Text(problem.detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { vm.refreshConversation() }, enabled = ws.connection == ConnectionStatus.ONLINE && !ws.loadingHistory) {
                            Icon(WorkbenchIcons.Refresh, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(tr(R.string.ui_check_again))
                        }
                        TextButton(onClick = { vm.backToProjects() }) { Text(tr(R.string.ui_back_to_project)) }
                        if (canRemoveEmptyRecord(ws, thread)) TextButton(onClick = { vm.removeEmptyRecord(thread) }) { Text(tr(R.string.ui_remove_empty_local_record)) }
                    }
                }
            }
            // The list must not control the IME. Dragging the conversation should
            // only scroll messages; the keyboard is opened by input focus and
            // dismissed by the system back gesture/key.
            ConversationViewport(modifier = Modifier.weight(1f), onBottomControls = onBottomControls,
                topInset = if (problem != null) 0.dp else LocalWorkbenchTopInset.current,
                dock = {
                    if (editingQuestion == null) {
                        val backdrop = MaterialTheme.colorScheme.surface
                        if (full || cached || missingPosition || updatingPolicy) Row(Modifier.fillMaxWidth().background(backdrop).padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(tr(when {
                                updatingPolicy -> R.string.history_permissions_pending
                                full -> R.string.history_loading_all
                                missingPosition && busyTurn == "" -> R.string.history_fetching
                                missingPosition -> R.string.history_anchor_earlier
                                state.conversation?.historyTruncated == true -> R.string.history_truncated
                                else -> R.string.history_local
                            }), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (full || missingPosition && busyTurn == "") {
                                TextButton(onClick = vm::cancelHistoryLoad) { Text(tr(R.string.history_cancel)) }
                            } else if (missingPosition) TextButton(enabled = historyReady && busyTurn == null, onClick = {
                                followingLatest = false
                                restoringAnchor = true
                                vm.locateReadingPosition()
                            }) { Text(tr(R.string.history_return_to_anchor)) }
                        }
                        CodexStatusChip(state, onClick = { showStatus = true },
                            modifier = Modifier.background(backdrop, MaterialTheme.shapes.large))
                    }
                    if (observing) return@ConversationViewport
                    if (archived) InfoCard(tr(R.string.ui_this_session_is_archived_restore_it_to), tr(R.string.ui_restore_session)) { vm.archive(thread, false) }
                    val bannerText = when {
                        approvalIndex >= 0 -> trq(R.plurals.ui_approval_pending_banner, approvals.count { !it.submitted })
                        target != null -> trq(R.plurals.ui_question_pending_banner,
                            questions.filterNot { it.submitted }.sumOf { it.request.userQuestions.orEmpty().size } +
                                async.values.sumOf { it.questions.size })
                        else -> null
                    }
                    val shownBanner = rememberLastNonNull(bannerText)
                    RiseIn(bannerText != null && !pendingInView) {
                        PendingActionBanner(shownBanner.orEmpty(), question = approvalIndex < 0) {
                            if (target != null) {
                                userScrolling = false
                                followingLatest = false
                                scope.launch { listState.animateScrollToItem(target.first) }
                            }
                        }
                    }
                    if (editingQuestion != null) {
                        QuestionInputDock(stopTarget != null, thread in ws.stoppingTurns,
                            outputConnected && problem == null, { vm.interrupt(stopTarget) })
                        return@ConversationViewport
                    }
                    if (thread in ws.draftReadFailures) {
                        InfoCard(tr(R.string.ui_local_draft_unreadable), tr(R.string.ui_retry_now), vm::retryLocalDraft)
                    }
                    if (draft.delivery == "uncertain") {
                        InfoCard(tr(R.string.ui_your_last_message_has_an_unconfirmed_delivery), tr(R.string.ui_history_checked_unlock_draft)) { confirmRetry = true }
                    }
                    if (draft.queued.isNotEmpty()) QueuedMessages(
                        items = draft.queued,
                        canEdit = draft.canReceiveQueuedInput(),
                        busy = editor == null || draft.delivery != "draft" || archived || problem != null || thread in ws.stoppingTurns,
                        onEdit = { if (currentEditor()) vm.editQueuedInput(it) },
                        onRemove = { if (currentEditor()) vm.removeQueuedInput(it) },
                    )
                    MessageComposer(
                        draft = draft, draftReady = thread in ws.drafts, models = ws.models, model = settings.model,
                        modelOptions = ws.modelOptions, effort = settings.effort,
                        canExecutePlan = composerDraft.mode == "plan" && composerDraft.text.isBlank() && composerDraft.attachments.isEmpty() &&
                            draft.edit == null && turnStatus == "completed" && timeline.any {
                                it.kind == "plan" && it.complete && it.turnId == timeline.lastOrNull()?.turnId
                            },
                        onExecutePlan = { if (currentEditor()) vm.executePlan() },
                        onStatus = { showStatus = true },
                        modes = ws.collaborationModes, onMode = { if (currentEditor()) vm.selectMode(it) },
                        modeMenu = ws.modePickerThread == thread,
                        onOpenModeMenu = { vm.showModePicker() }, onDismissModeMenu = { vm.showModePicker(false) },
                        goal = ws.goals[thread], onGoal = { vm.showGoalEditor() },
                        permissions = permissions, onPermissions = { vm.showPermissionEditor() },
                        onEffort = { if (currentEditor()) vm.selectEffort(it) }, onReloadModels = { vm.reloadModels() },
                        online = outputConnected && problem == null && !ws.loadingHistory && !cached && !updatingPolicy, archived = archived,
                        onText = { if (currentEditor()) vm.draftText(it) },
                        onRemoveAttachment = { if (currentEditor()) vm.removeAttachment(it) },
                        onRetryAttachment = { if (currentEditor()) vm.retryAttachment(it) },
                        onModel = { if (currentEditor()) vm.selectModel(it) },
                        onImage = { if (currentEditor()) onImage() },
                        onFile = { if (currentEditor()) onFile() },
                        onCamera = { if (currentEditor()) onCamera() },
                        onSend = send@{
                            if (!currentEditor()) return@send
                            if (draft.edit == null && draft.queued.any { it.remoteId == null } &&
                                state.conversation?.activeTurn == null && sessionCommand(draft.text) == null) {
                                chooseQueueOrder = true
                            } else {
                                userScrolling = false; followingLatest = true
                                if (draft.edit != null) vm.resendInterruptedInput() else vm.send()
                            }
                        },
                        onQueue = { if (currentEditor()) vm.send(appendWhenIdle = true) },
                        onSteer = { if (currentEditor()) vm.steer() },
                        revision = revision,
                        running = streamingTurn != null, stopping = thread in ws.stoppingTurns, onStop = { vm.interrupt(stopTarget) }, modifier = Modifier,
                    )
                    if (editableSession && ws.permissionEditorThread == thread) PermissionPickerSheet(permissions,
                        onApply = { approval, sandbox -> vm.applyPermissions(approval, sandbox) }, onDismiss = { vm.showPermissionEditor(false) })
                }) { listPadding, dockHeight ->
                LazyColumn(
                    Modifier.align(Alignment.TopCenter).widthIn(max = 760.dp).fillMaxSize().workbenchBackdropSource()
                        .searchHighlight(listState, highlightedRow).nestedScroll(scrollIntent).chatSelectionInput(selection) { userScrolling = false; followingLatest = false },
                    state = listState, contentPadding = listPadding, verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (hasHistory) item(key = "control:older") {
                        HistoryPager(earlier, historyReady && busyTurn == null, busyTurn != null && (full || busyTurn.isEmpty()), full,
                            load = { all ->
                                followingLatest = false
                                if (all) confirmHistory = true else vm.loadOlder()
                            }, cancel = vm::cancelHistoryLoad)
                    }
                    if (ws.loadingHistory && rows.isEmpty()) item(key = "control:syncing") {
                        SyncStatusRow(tr(R.string.ui_syncing_session_messages), Modifier.padding(vertical = 18.dp))
                    }
                    if (showEmpty && observing) item(key = "control:empty") {
                        Text(tr(R.string.observer_empty), style = MaterialTheme.typography.bodyMedium)
                    } else if (showEmpty) item(key = "control:empty") { Column(Modifier.padding(vertical = 38.dp)) {
                        Icon(WorkbenchIcons.AutoAwesome, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.height(12.dp)); Text(tr(R.string.ui_ready_to_start), style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.height(8.dp)); Text(tr(R.string.ui_describe_your_task_or_attach_relevant_files), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } }
                    items(rows, key = { it.key }, contentType = { it.contentType }) { row ->
                        if (row is ConversationRow.Question) {
                            val host = state.activeHost.orEmpty()
                            val active = async[row.item.id]?.takeIf { it.turnId == row.turnId }
                            TimelineCard(row.item, vm::previewImage, imagePreviews = ws.imagePreviews,
                                imageLoading = ws.imageLoading, onLoadImage = vm::loadImagePreview, questionContent = {
                                    AsyncQuestionContent(row, active, draft.asyncQuestions,
                                        enabled = outputConnected && !cached && !outputSyncing && problem == null && thread in ws.drafts &&
                                            thread !in ws.stoppingTurns && thread !in ws.archivingThreads,
                                        onEditing = { questionFocus(row.key, it) },
                                        onUnlock = { batch, id -> vm.unlockAsyncAnswer(host, thread, batch, id) },
                                        onAnswer = { batch, answers -> vm.answerAsyncQuestions(host, thread, batch, answers) })
                                })
                        } else ConversationRowContent(
                            row = row, selection = selection, history = historyActions,
                            executionFocus = if (row.key == highlightedRow) searchTarget?.executionItem else null,
                            preview = vm::previewImage,
                            turnStatus = turnStatus.takeIf { ws.results[thread]?.turnId == row.turnId },
                            syncing = outputSyncing,
                            connected = outputConnected && !cached && (!observing || state.conversation?.activeTurn != row.turnId),
                            imagePreviews = ws.imagePreviews,
                            imageLoading = ws.imageLoading,
                            onLoadImage = vm::loadImagePreview,
                            onExpand = { followingLatest = false },
                            revision = revision.takeIf { row.turnId == editableMessage?.turnId || row.turnId == draft.edit?.turnId },
                        )
                    }
                    // Blocking cards can change height while their command/reason text is being
                    // measured. Keep them as plain LazyColumn items so a remeasure moves the
                    // following rows atomically instead of leaving an animated placement layer
                    // at the old height.
                    items(approvals, key = { "approval:${it.request.key}" }) { pending ->
                        ApprovalCard(pending, enabled = !observing && ws.connection == ConnectionStatus.ONLINE) { vm.approve(pending.request, it) }
                    }
                    items(questions, key = { "request:" + it.request.key }) { pending ->
                        UserQuestionsCard(pending,
                            enabled = outputConnected && problem == null && !archived && thread !in ws.stoppingTurns,
                            onEditing = { questionFocus("request:" + pending.request.key, it) },
                        ) { vm.answerQuestions(pending.request, it) }
                    }
                    val task = taskStatus(turnStatus, active = streamingTurn != null, approval = approvals.isNotEmpty(),
                        question = questions.any { it.request.isBlocking }) ?: TaskStatus.UNKNOWN.takeIf { observing && turnStatus == "unknown" }
                    if ((problem == null || observing) && task != null && (task != TaskStatus.COMPLETED || timeline.none { it.kind == "agentMessage" && it.complete && it.turnId == ws.results[thread]?.turnId })) item(key = "control:task-status") {
                        TaskStatusLabel(task, text = when (task) {
                            TaskStatus.FAILED -> tr(R.string.ui_this_turn_failed_check_the_execution_details)
                            TaskStatus.INTERRUPTED -> tr(R.string.ui_this_turn_was_interrupted)
                            else -> taskStatusLabel(task)
                        })
                    }
                }
                SelectionOverlay(selection, listState, listPadding)
                RiseIn(!selection.active && !followingLatest && !nearBottom && timeline.isNotEmpty(),
                    Modifier.align(Alignment.BottomEnd).padding(bottom = dockHeight).padding(12.dp)) {
                    FilledTonalButton(
                        onClick = { userScrolling = false; restoringAnchor = false; followingLatest = true },
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    ) {
                        Icon(WorkbenchIcons.ExpandMore, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(when {
                            completedTurn != null && completedTurn != seenCompletion -> tr(R.string.ui_task_completed_view_latest)
                            newContent -> tr(R.string.ui_new_messages_view_latest)
                            else -> tr(R.string.ui_latest)
                        }, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }

        }
        // Overlaid under the app bar so loading history never shifts the conversation.
        if (ws.loadingHistory) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = LocalWorkbenchTopInset.current))
    }
    if (optionsOpen) WorkbenchBottomSheet(onDismissRequest = { onOptionsChange(false) }) {
        ConversationActions(
            cwd = state.thread?.cwd.orEmpty(), archived = archived,
            onFiles = if (ws.selectedProject?.startsWith('/') == true) ({ onOptionsChange(false); vm.selectTab(WorkspaceTab.FILES) }) else null,
            onTerminal = if (ws.selectedProject?.startsWith('/') == true) ({ onOptionsChange(false); vm.selectTab(WorkspaceTab.TERMINAL) }) else null,
            onMode = if (!observing && !archived && thread in ws.drafts && composerDraft.delivery == "draft")
                ({ onOptionsChange(false); vm.showModePicker() }) else null,
            modeLabel = tr(if (composerDraft.mode == "plan") R.string.ui_mode_plan else R.string.ui_mode_execute),
            onGoal = if (editableSession) ({ onOptionsChange(false); vm.showGoalEditor() }) else null,
            onPermissions = if (editableSession) ({ onOptionsChange(false); vm.showPermissionEditor() }) else null,
            permissionLabel = permissionSummaryText(permissions),
            onFind = if (timeline.isEmpty()) null else ({ onOptionsChange(false); searching = true }),
            onRefresh = { onOptionsChange(false); vm.refreshConversation() },
            onRename = if (observing) null else ({ onOptionsChange(false); rename = true }),
            onArchive = if (observing) null else ({ onOptionsChange(false); vm.archive(thread, !archived, allowUndo = !archived) }),
        )
    }

    if (searching) ConversationSearchSheet(
        rows = rows, query = query, onQuery = { query = it }, loading = outputSyncing,
        onEarlier = if (earlier && historyReady && busyTurn == null)
            ({ followingLatest = false; vm.loadOlder(); Unit }) else null,
        onDismiss = { searching = false },
        onJump = { hit ->
            selection.clear()
            userScrolling = false
            followingLatest = false
            searching = false
            searchTarget = hit
        },
    )
    if (!observing && rename) TextPrompt(tr(R.string.ui_rename_session), tr(R.string.ui_name), state.thread?.title?.ifBlank { tr(R.string.ui_new_session) }.orEmpty(), onDismiss = { rename = false }, onConfirm = { vm.rename(thread, it); rename = false })
    if (!observing && !archived && chooseQueueOrder) AlertDialog(
        onDismissRequest = { chooseQueueOrder = false },
        title = { Text(tr(R.string.ui_queue_order)) },
        text = { Text(tr(R.string.ui_queue_order_message)) },
        confirmButton = {
            TextButton(onClick = { chooseQueueOrder = false; if (currentEditor()) vm.send(appendWhenIdle = true) }) {
                Text(tr(R.string.ui_queue_append))
            }
        },
        dismissButton = {
            TextButton(onClick = { chooseQueueOrder = false; if (currentEditor()) vm.send() }) { Text(tr(R.string.ui_queue_send_first)) }
        },
    )
    if (!observing && unlock != null && confirmRetry) AlertDialog(
        onDismissRequest = { confirmRetry = false },
        title = { Text(tr(R.string.ui_have_you_checked_the_remote_history)) },
        text = { Text(tr(R.string.ui_unlocking_only_restores_draft_editing_it_does)) },
        confirmButton = {
            TextButton(onClick = { vm.resolveUncertain(unlock); confirmRetry = false }) { Text(tr(R.string.ui_unlock_draft)) }
        },
        dismissButton = { TextButton(onClick = { confirmRetry = false }) { Text(tr(R.string.ui_cancel)) } },
    )
}

@Composable private fun QueuedMessages(items: List<QueuedInput>, canEdit: Boolean, busy: Boolean, onEdit: (String) -> Unit, onRemove: (String) -> Unit) {
    // A queue is secondary to the running turn: one quiet line until the user opens it.
    var expanded by rememberSaveable { mutableStateOf(false) }
    val failed = items.any { it.error != null }
    val local = items.any { it.remoteId == null }
    fun preview(item: QueuedInput) = item.input.text.ifBlank {
        item.input.attachments.joinToString { it.name }.ifBlank { tr(R.string.ui_queued_message) }
    }
    Surface(
        modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column {
            Row(Modifier.fillMaxWidth().clickable(role = Role.Button,
                onClickLabel = tr(if (expanded) R.string.ui_collapse else R.string.ui_expand)) { expanded = !expanded }
                .heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(if (failed) WorkbenchIcons.TaskError else WorkbenchIcons.OutputPending, null, Modifier.size(16.dp),
                    tint = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                Text(tr(R.string.ui_queue_count, items.size), style = MaterialTheme.typography.labelMedium)
                Text(when {
                    failed -> tr(R.string.ui_queue_paused)
                    local -> tr(R.string.ui_queue_local) + " · " + preview(items.first())
                    expanded -> tr(R.string.ui_queue_waiting)
                    else -> preview(items.first())
                }, Modifier.weight(1f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                DisclosureChevron(expanded, WorkbenchIcons.ChevronRight, null, MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Disclosure(expanded) {
                Column(Modifier.heightIn(max = 184.dp).verticalScroll(rememberScrollState()).padding(start = 14.dp, end = 4.dp, bottom = 4.dp)) {
                    if (local) Text(tr(R.string.ui_queue_local_hint), Modifier.padding(end = 12.dp, bottom = 4.dp),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    items.forEachIndexed { index, item ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("${index + 1}", Modifier.width(16.dp), style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                                Text(preview(item), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                                if (item.remoteId == null) {
                                    Text(listOfNotNull(tr(R.string.ui_queue_local), item.input.model, item.input.effort, item.input.mode)
                                        .joinToString(" · "), maxLines = 2, overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                }
                                if (item.input.attachments.isNotEmpty()) Text(trq(R.plurals.ui_queue_attachments_count, item.input.attachments.size),
                                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                item.error?.let { error ->
                                    Text(error, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                                }
                            }
                            IconButton(onClick = { onEdit(item.id) }, enabled = canEdit && !busy, modifier = Modifier.size(48.dp)) {
                                Icon(WorkbenchIcons.Edit, tr(R.string.ui_edit_queued_message), Modifier.size(18.dp))
                            }
                            IconButton(onClick = { onRemove(item.id) }, enabled = !busy, modifier = Modifier.size(48.dp)) {
                                Icon(WorkbenchIcons.Close, tr(R.string.ui_remove_queued_message), Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Shared by the actual conversation and the offline design gallery. */
@Composable fun ConversationActions(
    cwd: String, archived: Boolean,
    onRefresh: () -> Unit, onRename: (() -> Unit)?, onArchive: (() -> Unit)?,
    onFiles: (() -> Unit)? = null, onTerminal: (() -> Unit)? = null,
    onMode: (() -> Unit)? = null, modeLabel: String? = null,
    onGoal: (() -> Unit)? = null, onPermissions: (() -> Unit)? = null, permissionLabel: String? = null,
    onFind: (() -> Unit)? = null,
) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text(tr(R.string.ui_session_options), Modifier.padding(16.dp), style = MaterialTheme.typography.titleLarge)
        if (cwd.isNotBlank()) Text(cwd, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        onFind?.let { SheetAction(tr(R.string.search_session), WorkbenchIcons.Search, onClick = it) }
        // Project tools live here rather than in the app bar, so the conversation header stays quiet.
        onFiles?.let { SheetAction(tr(R.string.ui_files), WorkbenchIcons.FolderOpen, onClick = it) }
        onTerminal?.let { SheetAction(tr(R.string.ui_terminal_290), WorkbenchIcons.Terminal, onClick = it) }
        onMode?.let { SheetAction(tr(R.string.ui_mode_title), WorkbenchIcons.Checklist, supporting = modeLabel, onClick = it) }
        onGoal?.let { SheetAction(tr(R.string.ui_goal_title), WorkbenchIcons.Goal, onClick = it) }
        onPermissions?.let { SheetAction(tr(R.string.ui_permissions), WorkbenchIcons.Key, supporting = permissionLabel, onClick = it) }
        SheetAction(tr(R.string.ui_sync_session), WorkbenchIcons.Refresh, onClick = onRefresh)
        onRename?.let { SheetAction(tr(R.string.ui_rename), WorkbenchIcons.Edit, onClick = it) }
        onArchive?.let { SheetAction(if (archived) tr(R.string.ui_restore_session) else tr(R.string.ui_archive_session), WorkbenchIcons.Archive, onClick = it) }
    }
}
