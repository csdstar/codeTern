package dev.remotegpt.app

import android.app.Application
import android.os.SystemClock
import android.content.Context
import android.net.*
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import com.termux.terminal.*
import dev.remotegpt.app.data.*
import dev.remotegpt.client.*
import dev.remotegpt.terminal.SessionCallbacks
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.File
import java.util.UUID
import kotlin.random.Random

class WorkbenchViewModel(application: Application) : AndroidViewModel(application), SshPrompts {
    private val app = application as RemoteApplication
    private val dao = app.database.workbench()
    private val mutable = MutableStateFlow(WorkbenchState())
    val state = mutable.asStateFlow()
    private data class FileRuntime(val ssh: SshConnection, val files: RemoteFiles)
    private data class Runtime(
        val ssh: SshConnection,
        val rpc: RpcClient,
        val api: CodexApi,
        val files: RemoteFiles,
        val scope: CoroutineScope,
    ) {
        val observedThreads = mutableMapOf<String, ThreadSummary>()
        val persistedThreads = mutableMapOf<String, ThreadSummary>()
        val polls = SessionPollSchedule()
        val savedDetails = SavedDetailPoll()
        var savedCheck: Job? = null
        val sessions = SessionSync()
        val historyWindow = HistoryWindow(api)
        val detailReads = mutableMapOf<String, Job>()
        val historyReaders = mutableMapOf<String, Int>()
        val localQueue = LocalQueue(sessions)
        val currentReads = Semaphore(1)
        val activeReads = Semaphore(2)
        val idleReads = Semaphore(2)
        val readingResults = mutableSetOf<String>()
        var ancillary: Job? = null
        var rateLimitsRead: Job? = null
        val account = AccountGate()
        val quotaRefresh = AccountQuotaRefresh()
        val switchingAccount get() = !account.ready
        var quotaCheckedAt: Long? = null
        var historyScope: ConversationScope? = null
        var allowOfflineHistory = true
        var loadedThreads: Set<String> = emptySet()
        val statusVersions = mutableMapOf<String, Long>()
        val permissionChanges = PermissionChanges(sessions, localQueue)
        var goalVersion = 0L
        var overviewVersion = 0L
        val syncWake = Channel<Unit>(Channel.CONFLATED)
        var overviewAt = 0L
        var loadedAt = 0L
        var overviewReading = false
        var loadedReading = false
        val forkParentLookups = ForkParentLookups()
        var forkParentLookup: Job? = null
        /** Null until the first queue probe; false means this older server lacks the API. */
        var queueSupported: Boolean? = null
        private val queues = mutableMapOf<String, ThreadQueue>()
        fun queue(thread: String) = queues.getOrPut(thread) { ThreadQueue(thread) }
    }
    private val runtimes = mutableMapOf<String, Runtime>()
    /** SSH/SFTP remains usable while the optional Codex proxy is restarting. */
    private val proxyOnly = mutableSetOf<String>()
    private val fileRuntimes = mutableMapOf<String, FileRuntime>()
    private val connections = mutableMapOf<String, Job>()
    private val resultMonitors = mutableMapOf<String, Job>()
    private val creatingThreads = mutableSetOf<String>()
    private val reconnectJobs = mutableMapOf<String, Job>()
    private val desiredConnections = mutableSetOf<String>()
    private val connectionEpochs = mutableMapOf<String, String>()
    private val retryBlocked = mutableSetOf<String>()
    private val healthChecks = mutableMapOf<String, Job>()
    private val checkAgain = mutableSetOf<String>()
    private var foreground = false
    private var backgroundKeepAlive = false
    private val connectionActive get() = foreground || backgroundKeepAlive
    private val uploads = AttachmentTransfers()
    private val persistence = mutableMapOf<String, Job>()
    private val imageLoads = mutableMapOf<Pair<String, String>, Job>()
    private val clearingHostImages = mutableSetOf<String>()
    private val terminalOpenings = mutableMapOf<Pair<String, String>, Job>()
    private val terminalManager = TerminalManager(
        parentScope = viewModelScope,
        isTabVisible = { host, tabId ->
            foreground && state.value.activeHost == host && state.value.tab == WorkspaceTab.TERMINAL &&
                ui(host).selectedTerminal == tabId
        },
        onClipboardCopy = { text, fromRemote ->
            mutable.update { it.copy(clipboardRequest = ClipboardRequest(text, fromRemote = fromRemote)) }
        },
        onClipboardPaste = { session ->
            mutable.update { it.copy(clipboardRequest = ClipboardRequest(null, session)) }
        },
        onInputOverflow = { message(tr(R.string.ui_terminal_input_is_too_fast_please_try)) },
    )
    private val resultStore = ResultReceiptStore(dao, app.settings)
    private val dirtyResults = mutableSetOf<Pair<String, String>>()
    private val localDrafts = DraftWrites()
    private val dirtyEditors = mutableSetOf<String>()
    private val editorDrafts = EditorDraftStore(File(app.filesDir, "editor-drafts"))
    private val imageCache = RemoteImageCache(File(app.cacheDir, "remote-images"))
    private var imageGeneration = 0
    private var clearingImages = false
    private val memoryBudgets = mutableMapOf<String, ConversationMemoryBudget>()
    private val trims = mutableMapOf<String, Job>()
    private val historyStore = ConversationStore(app.database)
    private val cacheWrites = Mutex()
    private val activeHistory = mutableMapOf<String, ConversationScope>()
    private val revokedHistory = mutableSetOf<String>()
    private val accountCleanup = AccountCleanup({ dao.historySource(it)?.cleanupPending == true }, ::detachAccount)
    private val draftWrites = Mutex()
    private val historyEpochs = HistoryEpochs()
    private val savedConversations = mutableMapOf<Pair<String, String>, Conversation>()
    private val conversationCheckpoints = ConversationCheckpoints<Pair<String, String>>(
        viewModelScope, SystemClock::elapsedRealtime,
        { (host, thread) -> writeConversation(host, thread) }, ::storageFailed,
    )
    private val backgroundRelease = BackgroundRelease(viewModelScope) {
        if (!connectionActive) {
            (fileRuntimes.keys + runtimes.keys + connections.keys).toSet().forEach { releaseConnection(it) }
            trimMemory()
        }
    }
    private val promptMutex = Mutex()
    private val diagnostic = ArrayDeque<String>()
    internal val syncTimings = SyncTimings()
    private val publication = StatePublication(state, viewModelScope,
        { before, after -> publicationFor(before, after, foreground) },
        { syncTimings.increment("ui_publications") })
    val uiState = publication.state
    /** Mirrors [foreground] so tray notifications react to app visibility as well as state. */
    private val visible = MutableStateFlow(false)
    private val taskTracker = TaskNotificationTracker()
    private val taskNotifier = TaskNotifier(app)
    init {
        TaskNotifier.createChannels(app)
        viewModelScope.launch(Dispatchers.Default) {
            // Conflated: streaming text emits often, but only transitions matter here.
            combine(state, visible) { s, v -> s to v }.conflate().collect { (s, v) ->
                taskNotifier.apply(taskTracker.update(s, v))
            }
        }
    }
    private val renderPending = mutableMapOf<String, Pair<Conversation, Long>>()
    private fun timing(operation: String, started: Long) = syncTimings.add(operation, SystemClock.elapsedRealtime() - started)
    fun conversationComposed(host: String, conversation: Conversation?) {
        val pending = renderPending[host] ?: return
        if (pending.first !== conversation) return
        timing("state_to_compose", pending.second)
        renderPending.remove(host)
    }
    private val network = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { viewModelScope.launch { networkChanged("available") } }
        override fun onLost(network: Network) { viewModelScope.launch { networkChanged("lost") } }
    }

    init {
        network.registerDefaultNetworkCallback(networkCallback)
        launchStorage { StorageUsage.clearSharedTemporaryFiles(app, maxAgeMs = 86_400_000L) }
        launchStorage { app.settings.theme.collect { value -> mutable.update { it.copy(theme = value) } } }
        launchStorage { app.settings.terminal.collect { value -> mutable.update { it.copy(terminalPreferences = value) } } }
        viewModelScope.launch { app.keepAliveState.collect { value -> mutable.update { it.copy(keepAliveRequested = value) } } }
        launchStorage {
            desiredConnections += app.settings.reconnectHosts()
            dao.hosts().collect { rows ->
                val profiles = rows.mapNotNull { runCatching { wireJson.decodeFromString<HostProfile>(it.json) }.getOrNull() }
                val storedActive = app.settings.activeHost.first()
                mutable.update { it.copy(profiles = profiles, activeHost = it.activeHost?.takeIf { id -> profiles.any { p -> p.id == id } }
                    ?: storedActive?.takeIf { id -> profiles.any { p -> p.id == id } } ?: profiles.firstOrNull()?.id) }
                for (profile in profiles) if (profile.id !in mutable.value.workspaces) {
                    // A process exit may have interrupted cleanup between Room and DataStore.
                    // Never publish or auto-resume the old index, even before the first login.
                    val epoch = historyEpochs[profile.id]
                    try {
                        cacheWrites.withLock { accountCleanup.finish(profile.id) }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        if (epoch !== historyEpochs[profile.id]) continue
                        revokedHistory += profile.id
                        storageFailed(e)
                        update(profile.id) { it.copy(connection = ConnectionStatus.ERROR,
                            error = tr(R.string.ui_cannot_read_or_write_local_data_check)) }
                        continue
                    }
                    val summaries = dao.threads(profile.id).mapNotNull { runCatching { wireJson.decodeFromString<ThreadSummary>(it.json) }.getOrNull() }.distinctBy { it.id }
                    val receipts = resultStore.loadHost(profile.id)
                    val checks = app.settings.permissionChecks(profile.id)
                    val hidden = app.settings.hiddenProjects(profile.id)
                    val projectThreads = app.settings.forkProjects(profile.id).associateBy { it.id }.withThreadSummaries(summaries)
                    val grouping = ThreadProjects(projectThreads, emptyList())
                    val last = app.settings.lastThread(profile.id)?.takeUnless { id ->
                        projectThreads[id]?.let { grouping.isHidden(it, hidden) } == true
                    }
                    val selected = summaries.firstOrNull { it.id == last }
                    val projects = (app.settings.projects(profile.id) + summaries.filterNot { it.archived }.map { ProjectProfile(projectPath(it.cwd)) }
                        + listOfNotNull(profile.defaultCwd.takeIf { it.startsWith('/') }?.let { ProjectProfile(projectPath(it)) }))
                        .distinctBy { it.path }.filterNot { it.path in hidden }
                    val project = (app.settings.lastProject(profile.id) ?: selected?.cwd?.let(::projectPath))?.takeUnless { it in hidden }
                    if (epoch !== historyEpochs[profile.id]) continue
                    update(profile.id) { it.copy(results = receipts, threads = summaries.filterNot { t -> t.archived }, selectedThread = last, selectedSummary = selected,
                        projectThreads = projectThreads,
                        projects = projects, hiddenProjects = hidden, selectedProject = project, filePath = project.orEmpty(), restoringEditor = true)
                        .restorePermissionChecks(checks, tr(R.string.history_permissions_unconfirmed)) }
                    val draft = editorDrafts.read(profile.id)
                    if (profile.id !in state.value.workspaces) continue
                    update(profile.id) {
                        it.copy(restoringEditor = false, editor = draft?.let { d -> TextFile(d.path, d.original, d.sha256) },
                            editorText = draft?.text.orEmpty())
                    }
                    if (last != null) loadCached(profile.id, last)
                    if (connectionActive && profile.id in desiredConnections) connect(profile.id)
                }
            }
        }
    }

    private fun launchStorage(start: CoroutineStart = CoroutineStart.DEFAULT, block: suspend CoroutineScope.() -> Unit) = viewModelScope.launch(start = start) {
        try { block() }
        catch (e: CancellationException) { throw e }
        catch (e: java.io.IOException) { storageFailed(e) }
        catch (e: android.database.SQLException) { storageFailed(e) }
        catch (e: java.security.GeneralSecurityException) { storageFailed(e) }
    }
    private fun storageFailed(e: Exception) {
        record("storage_failed", e.javaClass.simpleName)
        message(tr(R.string.ui_cannot_read_or_write_local_data_check))
    }

    private fun update(host: String, block: (HostWorkspace) -> HostWorkspace) {
        val previous = ui(host)
        mutable.update { all ->
            val before = all.workspaces[host]
            val candidate = block(before ?: HostWorkspace(notificationNonce = UUID.randomUUID().toString()))
            val stops = candidate.stoppingTurns.filterNot { (thread, turn) ->
                candidate.results[thread]?.let { it.turnId == turn && it.status in setOf("interrupted", "completed", "failed") } == true
            }
            val after = if (stops == candidate.stoppingTurns) candidate else candidate.copy(stoppingTurns = stops)
            if (after === before || after == before) all else all.copy(workspaces = all.workspaces + (host to after))
        }
        val current = ui(host)
        if (current.selectedThread != previous.selectedThread)
            previous.selectedThread?.let { runtimes[host]?.detailReads?.get(it)?.cancel() }
        val budget = memoryBudgets.getOrPut(host) { ConversationMemoryBudget() }
        (current.conversations.keys - previous.conversations.keys).forEach(budget::touch)
        if (current.selectedThread != previous.selectedThread) current.selectedThread?.let(budget::touch)
        val budgetChanged = current.conversations !== previous.conversations &&
            (current.conversations.keys != previous.conversations.keys || current.conversations.any { (thread, conversation) ->
                conversation !== previous.conversations[thread] && conversation.activeTurn == null
            })
        if (budgetChanged || current.selectedThread != previous.selectedThread ||
            current.historySyncingThreads != previous.historySyncingThreads || current.approvals != previous.approvals || current.pendingQuestions != previous.pendingQuestions) scheduleTrim(host)
    }
    private fun pinned(ws: HostWorkspace) = setOfNotNull(ws.selectedThread) +
        ws.approvals.map { it.request.threadId } + ws.pendingQuestions.map { it.request.threadId } + ws.historySyncingThreads + ws.attentionSyncingThreads

    private fun scheduleTrim(host: String, aggressive: Boolean = false) {
        if (trims[host]?.isActive == true) return
        val job = launchStorage(start = CoroutineStart.LAZY) {
            try {
                delay(750)
                val budget = memoryBudgets.getOrPut(host) { ConversationMemoryBudget() }
                for (thread in budget.evictions(ui(host).conversations, pinned(ui(host)), aggressive)) {
                    val snapshot = ui(host).conversations[thread]?.takeIf { it.baselineLoaded } ?: continue
                    cacheWrites.withLock {
                        val ws = ui(host)
                        if (ws.conversations[thread] === snapshot && thread !in pinned(ws) && snapshot.activeTurn == null) {
                            saveConversation(host, thread, snapshot)
                            if (ui(host).conversations[thread] === snapshot && thread !in pinned(ui(host))) {
                                conversationCheckpoints.cancel(host to thread)
                                savedConversations.remove(host to thread)
                                runtimes[host]?.sessions?.dirty(thread)
                                // Retain only the live generation, never the evicted body.
                                update(host) { it.copy(conversations = it.conversations - thread) }
                            }
                        }
                    }
                }
            } finally { if (trims[host] === currentCoroutineContext()[Job]) trims.remove(host) }
        }
        trims[host] = job
        job.start()
    }
    fun trimMemory() { state.value.workspaces.keys.forEach { host -> trims.remove(host)?.cancel(); scheduleTrim(host, aggressive = true) } }

    private fun ui(host: String) = mutable.value.workspaces[host] ?: HostWorkspace()
    fun message(text: String?) { mutable.update { it.copy(message = text) } }
    fun selectTab(tab: WorkspaceTab) {
        if (state.value.workspace.selectedProject == null) return
        if (tab != WorkspaceTab.SESSIONS) state.value.activeHost?.let(::cancelPageReads)
        mutable.update { it.copy(tab = tab) }
        if (tab == WorkspaceTab.SESSIONS) state.value.activeHost?.let(::wakeObserver)
        if (tab == WorkspaceTab.FILES && state.value.workspace.files.isEmpty()) listFiles()
    }

    private fun rememberProjects(host: String, summaries: List<ThreadSummary>, paths: List<String> = summaries.map { it.cwd }) {
        val previous = ui(host)
        val projects = (previous.projects + paths.map { ProjectProfile(projectPath(it)) }).distinctBy { it.path }
            .filterNot { it.path in previous.hiddenProjects }
        val projectThreads = previous.projectThreads.withThreadSummaries(summaries)
        update(host) { it.copy(projects = projects, projectThreads = projectThreads) }
        if (previous.projects != projects) launchStorage { app.settings.projects(host, ui(host).projects) }
        persistForkProjects(host, previous.projectThreads)
        runtimes[host]?.let { resolveForkParents(host, it) }
    }

    private fun persistForkProjects(host: String, previous: Map<String, ThreadSummary>) {
        val current = ui(host).projectThreads
        if (current == previous || current.forkProjectMetadata() == previous.forkProjectMetadata()) return
        launchStorage {
            cacheWrites.withLock {
                // The paged thread cache can evict sources independently of the
                // visible forks that need them after an offline restart.
                state.value.workspaces[host]?.let { app.settings.forkProjects(host, it.projectThreads.forkProjectMetadata()) }
            }
        }
    }

    private fun resolveForkParents(host: String, rt: Runtime) {
        if (rt.forkParentLookup?.isActive == true) return
        // The source thread can be on a different page or archived. Read its
        // metadata without resuming it or adding it to the current session list.
        if (!foreground || ui(host).projectThreads.values.none { it.forkedFromId != null }) return
        val generation = historyEpochs[host]
        rt.forkParentLookup = rt.scope.launch {
            val ws = ui(host)
            val found = rt.forkParentLookups.resolve(ws.threads, ws.projectThreads, SystemClock.elapsedRealtime()) { id ->
                if (runtimes[host] !== rt || !foreground || generation != historyEpochs[host]) return@resolve null
                try {
                    withTimeoutOrNull(3_000) { threadSummary(rt.api.read(id).obj("thread")) }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { null }
            }
            if (runtimes[host] !== rt || generation != historyEpochs[host] || found.isEmpty()) return@launch
            val previous = ui(host).projectThreads
            update(host) { it.copy(projectThreads = found + previous) }
            persistForkProjects(host, previous)
        }
    }

    /** Local labels/visibility only. New projects go through createProject first. */
    internal fun saveProject(name: String, path: String) {
        val host = state.value.activeHost ?: return
        val root = projectPath(path.trim())
        if (!root.startsWith('/') || '\n' in root || '\u0000' in root) { message(tr(R.string.ui_enter_an_absolute_remote_directory)); return }
        update(host) { it.copy(projects = it.projects.filterNot { project -> project.path == root } + ProjectProfile(root, name.trim().ifBlank { projectName(root) }),
            hiddenProjects = it.hiddenProjects - root) }
        launchStorage { app.settings.projectVisibility(host, root, false); app.settings.projects(host, ui(host).projects) }
        openProject(root)
    }

    fun createProject(name: String, path: String, onSaved: (Boolean) -> Unit = {}) = viewModelScope.launch {
        val host = state.value.activeHost ?: return@launch
        if (ui(host).creatingProjectPath != null) return@launch
        val root = projectPath(path.trim())
        if (!root.startsWith('/') || '\n' in root || '\u0000' in root) {
            update(host) { it.copy(projectCreationError = tr(R.string.ui_enter_an_absolute_remote_directory)) }
            onSaved(false)
            return@launch
        }
        val origin = ui(host)
        val originTab = state.value.tab
        var saved = false
        update(host) { it.copy(creatingProjectPath = root, projectCreationError = null) }
        try {
            val rt = waitForFileRuntime(host) ?: error(tr(R.string.ui_remote_files_are_temporarily_unavailable_please_try))
            rt.files.ensureDirectory(root)
            if (host !in state.value.workspaces) return@launch
            // A reconnect/profile change must not attach the old server's result
            // to a new connection. Retrying mkdirs after an uncertain result is safe.
            if (fileRuntimes[host]?.ssh !== rt.ssh && runtimes[host]?.ssh !== rt.ssh)
                error(tr(R.string.ui_remote_files_are_temporarily_unavailable_please_try))
            val projects = ui(host).projects.filterNot { it.path == root } +
                ProjectProfile(root, name.trim().ifBlank { projectName(root) })
            app.settings.projectVisibility(host, root, false)
            app.settings.projects(host, projects)
            if (host !in state.value.workspaces) return@launch
            update(host) { it.copy(projects = projects, hiddenProjects = it.hiddenProjects - root) }
            saved = true
            if (state.value.activeHost == host && ui(host).selectedProject == origin.selectedProject &&
                ui(host).selectedThread == origin.selectedThread && state.value.tab == originTab) openProject(root)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (host in state.value.workspaces) update(host) { it.copy(projectCreationError =
                tr(R.string.ui_project_directory_failed, errorText(e))) }
        } finally {
            if (host in state.value.workspaces) update(host) { it.copy(creatingProjectPath = null) }
            onSaved(saved)
        }
    }

    fun clearProjectCreationError() {
        state.value.activeHost?.let { host ->
            if (ui(host).projectCreationError != null) update(host) { it.copy(projectCreationError = null) }
        }
    }

    /** Local navigation preference only. Remote sessions, files and drafts survive. */
    fun hideProject(path: String) {
        val host = state.value.activeHost ?: return
        val root = projectPath(path)
        val removed = ui(host).projects.firstOrNull { it.path == root } ?: ProjectProfile(root)
        val ws = ui(host)
        val selectedGroup = ws.selectedSummary?.let(ThreadProjects(ws.projectThreads, ws.threads)::path)
        if (ws.selectedProject == root || selectedGroup == root) {
            switchProject(host, null)
            mutable.update { it.copy(tab = WorkspaceTab.SESSIONS) }
        }
        update(host) { it.copy(projects = it.projects.filterNot { project -> project.path == root }, hiddenProjects = it.hiddenProjects + root) }
        launchStorage { app.settings.projectVisibility(host, root, true); app.settings.projects(host, ui(host).projects) }
        mutable.update { it.copy(projectHideUndo = ProjectHideUndo(host, removed)) }
    }

    fun dismissProjectHideUndo(token: String) {
        mutable.update { if (it.projectHideUndo?.token == token) it.copy(projectHideUndo = null) else it }
    }

    fun undoHideProject(token: String) {
        val undo = state.value.projectHideUndo?.takeIf { it.token == token } ?: return
        mutable.update { it.copy(projectHideUndo = null) }
        if (undo.host !in state.value.workspaces) return
        val root = undo.project.path
        update(undo.host) { ws ->
            ws.copy(
                projects = (ws.projects.filterNot { it.path == root } + undo.project),
                hiddenProjects = ws.hiddenProjects - root,
            )
        }
        launchStorage {
            app.settings.projectVisibility(undo.host, root, false)
            app.settings.projects(undo.host, ui(undo.host).projects)
        }
    }

    fun openProject(path: String) {
        val host = state.value.activeHost ?: return
        switchProject(host, projectPath(path))
        mutable.update { it.copy(tab = WorkspaceTab.SESSIONS) }
    }

    private fun switchProject(host: String, root: String?) {
        update(host) { ws ->
            val files = ws.projectFiles + listOfNotNull(ws.selectedProject?.let { it to ProjectFiles(ws.filePath, ws.files) })
            val remembered = files[root]
            ws.copy(selectedProject = root, selectedThread = null, selectedSummary = null,
                filePath = remembered?.path ?: root.orEmpty(), files = remembered?.entries.orEmpty(), projectFiles = files,
                selectedTerminal = ws.projectTerminals[root] ?: ws.terminals.firstOrNull { it.projectPath == root }?.id,
                directoryRequest = null, editorRequest = ws.editorRequest?.takeIf { it.saving }, loadingHistory = false)
        }
        launchStorage { app.settings.location(host, root, null) }
    }

    fun backToProjects() {
        state.value.activeHost?.let { switchProject(it, null) }
        mutable.update { it.copy(tab = WorkspaceTab.SESSIONS) }
        state.value.activeHost?.let { host ->
            val ws = ui(host)
            if (ws.archived) {
                update(host) { it.copy(archived = false) }
                refreshThreads(host)
            }
        }
    }

    fun navigateBack() {
        when {
            state.value.tab != WorkspaceTab.SESSIONS -> selectTab(WorkspaceTab.SESSIONS)
            state.value.workspace.selectedThread != null -> backToProjects()
            state.value.workspace.selectedProject != null -> backToProjects()
        }
    }
    fun theme(value: String) { launchStorage { app.settings.theme(value) } }
    fun terminalFontSize(value: Float) { launchStorage { app.settings.terminalFontSize(value) } }
    fun terminalExtraKeys(value: Boolean) { launchStorage { app.settings.terminalExtraKeys(value) } }
    private fun cancelPageReads(host: String) {
        runtimes[host]?.detailReads?.values?.toList()?.forEach { it.cancel() }
    }

    fun selectHost(id: String) {
        state.value.activeHost?.takeUnless { it == id }?.let(::cancelPageReads)
        mutable.update { it.copy(activeHost = id, tab = WorkspaceTab.SESSIONS) }
        wakeObserver(id)
        launchStorage { app.settings.activeHost(id) }
    }

    private fun wakeObserver(host: String) {
        val rt = runtimes[host] ?: return
        val thread = ui(host).selectedThread ?: return
        if (!ui(host).observing(thread) || !state.value.chatVisible(host, foreground)) return
        rt.polls.hint(thread, SystemClock.elapsedRealtime(), immediate = true)
        rt.syncWake.trySend(Unit)
    }

    private val profileWrites = Mutex()
    private var replacingHosts = emptySet<String>()

    // Read Room under profileWrites. The Flow may still expose pre-restore credential IDs.
    private suspend fun storedProfile(id: String) = dao.savedHosts().firstOrNull { it.id == id }
        ?.let { wireJson.decodeFromString<HostProfile>(it.json) }

    // A null baseline means create only. Never infer the baseline from a later UI snapshot.
    fun saveProfile(profile: HostProfile, credentials: Map<String, Credential>,
        opened: HostProfile? = null, onSaved: (Boolean) -> Unit = {}) = viewModelScope.launch {
        if (!profileWrites.tryLock()) {
            message(tr(R.string.backup_busy))
            onSaved(false)
            return@launch
        }
        try {
            require(profile.name.isNotBlank()) { tr(R.string.ui_enter_a_connection_name) }
            require(profile.codexPath.isNotBlank() && '\n' !in profile.codexPath) { tr(R.string.ui_enter_the_codex_executable_path) }
            for (endpoint in profile.jumps + profile.endpoint) {
                require(endpoint.host.isNotBlank() && endpoint.username.isNotBlank() && endpoint.port in 1..65535) { tr(R.string.ui_enter_a_host_username_and_valid_port) }
            }
            val current = savedProfiles()
            val previous = current.find { it.id == profile.id }
            if (!HostProfilePolicy.matchesEditor(profile.id, opened, previous)) {
                message(tr(R.string.ssh_edit_outdated))
                onSaved(false)
                return@launch
            }
            val targetChanged = previous != null && !previous.sameFileTarget(profile)
            if (targetChanged) requireUnusedTarget(profile.id)
            fun checkTarget() {
                if (targetChanged) check(state.value.workspaces[profile.id]?.canChangeFileTarget == true) {
                    tr(R.string.ui_handle_file_before_target_change)
                }
            }
            checkTarget()
            val plan = withContext(Dispatchers.IO) {
                planProfileEdit(current, profile, credentials, app.secrets::read)
            }
            val updated = plan.hosts.single()
            val connectionChanged = previous != null && (previous.endpoint != updated.endpoint || previous.jumps != updated.jumps ||
                previous.codexPath != updated.codexPath || previous.socketPath != updated.socketPath)
            val needsReconnect = connectionChanged && (profile.id in desiredConnections || ui(profile.id).connection != ConnectionStatus.OFFLINE)
            if (targetChanged) flushEditor(profile.id)
            checkTarget()
            if (connectionChanged) disconnect(profile.id)
            val clean = applyProfilePlan(current, plan)
            if (targetChanged) update(profile.id) { it.resetFileTarget() }
            if (previous == null && state.value.profiles.none { it.id != profile.id }) selectHost(profile.id)
            message(tr(when {
                !clean -> R.string.backup_cleanup_failed
                needsReconnect -> R.string.ui_connection_saved_reconnect
                else -> R.string.ui_connection_saved
            }))
            onSaved(true)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { message(e.message ?: tr(R.string.ui_save_failed)); onSaved(false) }
        finally { profileWrites.unlock() }
    }
    fun deleteProfile(profile: HostProfile) = launchStorage {
        if (!profileWrites.tryLock()) {
            message(tr(R.string.backup_busy))
            return@launchStorage
        }
        try {
            val current = storedProfile(profile.id) ?: return@launchStorage
            if (!HostProfilePolicy.matchesEditor(profile.id, profile, current)) {
                message(tr(R.string.ssh_edit_outdated))
                return@launchStorage
            }
            replacingHosts = setOf(current.id)
            try { removeProfile(current) }
            finally { replacingHosts = emptySet() }
        } finally { profileWrites.unlock() }
    }
    private suspend fun removeProfile(profile: HostProfile) {
        disconnect(profile.id)
        historyEpochs.invalidate(profile.id)
        conversationCheckpoints.cancelMatching { it.first == profile.id }
        activeHistory.remove(profile.id)
        revokedHistory.remove(profile.id)
        trims.remove(profile.id)?.cancel()
        memoryBudgets.remove(profile.id)
        renderPending.remove(profile.id)
        dirtyResults.removeAll { it.first == profile.id }
        uploads.revoke(profile.id) { _, _ -> }
        dirtyEditors.remove(profile.id)
        editorDrafts.write(profile.id, null)
        persistence.keys.filter { it.contains(":${profile.id}:") }.forEach { persistence.remove(it)?.cancel() }
        retireHostImages(profile.id)
        clearHostImages(profile.id)
        val others = savedProfiles().filter { it.id != profile.id }
        val remainingHostKeys = others.flatMapTo(HashSet(), ::profileHostKeyNames)
        val unusedSecrets = profile.credentialIds() - others.flatMap { it.credentialIds() }.toSet()
        val unusedHostKeys = profileHostKeyNames(profile) - remainingHostKeys
        // Keep the owner bound while storage suspends and the composer is still visible.
        // Removing the workspace and retiring its draft writer must not yield in between.
        mutable.update { it.withoutArchiveUndo(profile.id).copy(workspaces = it.workspaces - profile.id) }
        localDrafts.forget(profile.id)
        cacheWrites.withLock {
            savedConversations.keys.removeAll { it.first == profile.id }
            draftWrites.withLock { dao.deleteWorkspace(profile.id) }
            accountCleanup.forget(profile.id)
        }
        app.settings.removeHost(profile.id, unusedHostKeys)
        withContext(Dispatchers.IO) { unusedSecrets.forEach(app.secrets::remove) }
    }

    override suspend fun credential(id: String) = withContext(Dispatchers.IO) { app.secrets.read(id) }
    override suspend fun knownHostKeyAlgorithms(route: String, host: String, port: Int): List<String> =
        app.settings.hostKeyAlgorithms(host, port, route)
    override suspend fun verifyHostKey(host: String, port: Int, algorithm: String, fingerprint: String): Boolean =
        verifyHostKey("", host, port, algorithm, fingerprint)
    override suspend fun verifyHostKey(route: String, host: String, port: Int, algorithm: String, fingerprint: String): Boolean = promptMutex.withLock {
        val previous = app.settings.fingerprint(host, port, route)
        if (previous == fingerprint) return@withLock true
        val answer = CompletableDeferred<Boolean>()
        val entry = ConnectionPrompt.HostKey(HostKeyChallenge(host, port, algorithm, fingerprint, previous, route), answer)
        withContext(Dispatchers.Main) { mutable.update { it.copy(prompt = entry) } }
        try {
            val trusted = withTimeout(110_000) { answer.await() }
            if (trusted) app.settings.trust(host, port, fingerprint, route, algorithm)
            trusted
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                mutable.update { if (it.prompt === entry) it.copy(prompt = null) else it }
            }
        }
    }
    override suspend fun keyboard(prompt: KeyboardPrompt): List<String> = promptMutex.withLock {
        val answer = CompletableDeferred<List<String>>()
        val entry = ConnectionPrompt.Keyboard(prompt, answer)
        withContext(Dispatchers.Main) { mutable.update { it.copy(prompt = entry) } }
        try { withTimeout(110_000) { answer.await() } }
        finally {
            withContext(NonCancellable + Dispatchers.Main) {
                mutable.update { if (it.prompt === entry) it.copy(prompt = null) else it }
            }
        }
    }

    fun connect(host: String? = state.value.activeHost, bootstrap: Boolean = false) {
        if (host == null) return
        if (host in replacingHosts) { message(tr(R.string.backup_busy)); return }
        retryBlocked.remove(host)
        desiredConnections += host
        if (runtimes[host] != null) { checkConnection(host); return }
        reconnectJobs.remove(host)?.cancel()
        startConnection(host, bootstrap, recovering = false)
    }

    private fun startConnection(host: String, bootstrap: Boolean = false, recovering: Boolean = true) {
        if (connections[host]?.isActive == true || runtimes[host] != null || host in retryBlocked) return
        val profile = state.value.profiles.firstOrNull { it.id == host } ?: return
        if (!hasNetwork()) {
            update(host) { it.copy(connection = ConnectionStatus.WAITING_NETWORK) }
            scheduleReconnect(host)
            return
        }
        val epoch = UUID.randomUUID().toString()
        connectionEpochs[host] = epoch
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            update(host) { it.copy(connection = if (recovering) ConnectionStatus.RECONNECTING else ConnectionStatus.CONNECTING,
                error = null, needsBootstrap = false, attentionSyncingThreads = attentionThreads(it),
                approvals = emptyList(), pendingQuestions = emptyList()) }
            var ssh: SshConnection? = null
            var rpc: RpcClient? = null
            var stage = "ssh"
            try {
                record("connect_start", "epoch=${epoch} attempt=${ui(host).reconnectAttempt}")
                // A login change replaces this client's RPC subscription only. Keep the
                // SSH channel used by independent transfers and terminal sessions.
                val reuse = if (proxyOnly.remove(host)) fileRuntimes[host]?.ssh?.takeIf { it.profile == profile } else null
                ssh = reuse ?: SshConnection.connect(profile, this@WorkbenchViewModel)
                fileRuntimes.remove(host)?.let { previous -> if (previous.ssh !== ssh) withContext(NonCancellable + Dispatchers.IO) { runCatching { previous.ssh.close() } } }
                fileRuntimes[host] = FileRuntime(ssh, RemoteFiles(ssh))
                stage = "cli_version"
                val cliVersion = ssh.command("${shellQuote(profile.codexPath)} --version").trim()
                if (!CodexCompatibility.isSupported(cliVersion)) throw UnsupportedServer(tr(R.string.ui_unsupported_cli_version_the_minimum_is_the , cliVersion.ifBlank { tr(R.string.ui_unknown) }, CodexCompatibility.MINIMUM_VERSION))
                val connection = ssh
                val (client, version) = connectSharedSocket(
                    customSocket = profile.socketPath.isNotBlank(),
                    allowBootstrap = bootstrap,
                    probe = {
                        stage = "proxy_initialize"
                        connectAppServer(connection)
                    },
                    bootstrap = {
                        stage = "bootstrap"
                        connection.bootstrap()
                    },
                )
                rpc = client
                val rt = Runtime(
                    ssh = connection,
                    rpc = client,
                    api = CodexApi(client),
                    files = RemoteFiles(connection),
                    scope = CoroutineScope(SupervisorJob(viewModelScope.coroutineContext[Job]) + Dispatchers.Main.immediate),
                )
                ensureActive()
                if (connectionEpochs[host] != epoch) {
                    rt.scope.cancel()
                    return@launch
                }
                runtimes[host] = rt
                record("proxy_ready", "epoch=${epoch} rpc=${client.epoch} cli=${CodexCompatibility.parse(cliVersion)} protocol=$version")
                // Cached reading stays available. No old writer, approval or send is
                // restored before account/read has identified this connection.
                stage = "account"
                rt.scope.launch { consume(host, rt) }
                if (runtimes[host] !== rt) return@launch
                establishAccount(host, rt, profile)
                if (runtimes[host] !== rt || !rt.rpc.isConnected) return@launch
                update(host) { it.copy(connection = ConnectionStatus.ONLINE, serverVersion = version,
                    error = null, reconnectAttempt = 0, loadingHistory = it.selectedThread != null) }
                refreshQuotaIfDue(host, rt)
                launchStorage { app.settings.reconnect(host, true) }
                update(host) { it.copy(collaborationModes = emptySet(), goalSupported = null, goalBusy = emptySet()) }
                stage = "synchronize"
                val restoreStarted = SystemClock.elapsedRealtime()
                coroutineScope {
                    val restore = async(start = CoroutineStart.UNDISPATCHED) { restoreSelectedThread(host, rt) }
                    startAncillarySync(host, rt, reportDaemonVersion = profile.socketPath.isBlank())
                    monitorResults(host, rt)
                    restore.await()
                    restorePendingAttention(host, rt)
                }
                ensureActive()
                if (runtimes[host] !== rt || connectionEpochs[host] != epoch) return@launch
                timing("connection_restore", restoreStarted)
                record("connected", "epoch=${epoch} version=$version")
            } catch (e: Exception) {
                val current = connectionEpochs[host] == epoch
                if (current) {
                    runtimes[host]?.takeIf { it.rpc === rpc }?.let { retireRuntime(host, it) }
                    if (e !is CancellationException || e is TimeoutCancellationException) {
                        val permanent = requiresAttention(e, stage)
                        if (permanent) retryBlocked += host
                        update(host) { it.copy(connection = if (permanent) ConnectionStatus.ERROR else recoveryStatus(),
                            error = when {
                                stage != "account" -> errorText(e)
                                e is UnverifiedAccount && e.signedOut -> tr(R.string.ui_run_codex_login_on_the_server_first)
                                else -> tr(R.string.history_account_unverified)
                            }, needsBootstrap = e is DaemonNotRunning,
                            approvals = emptyList(), pendingQuestions = emptyList()) }
                        record("connect_failed", "epoch=${epoch} stage=${stage} reason=${connectionDiagnostic(e)} retry=${!permanent}")
                    }
                }
                val closeSsh = ssh == null || fileRuntimes[host]?.ssh !== ssh
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { rpc?.close() }
                    if (closeSsh) runCatching { ssh?.close() }
                }
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
            } finally {
                if (connectionEpochs[host] == epoch) {
                    connections.remove(host)
                    if (runtimes[host] == null) scheduleReconnect(host)
                    else if (host in checkAgain) checkConnection(host)
                }
            }
        }
        connections[host] = job
        job.start()
    }

    private suspend fun connectAppServer(ssh: SshConnection): Pair<RpcClient, String> {
        val rpc = RpcClient(ProxyTransport(ssh), onTiming = { method, milliseconds, outcome ->
            syncTimings.add("rpc.$method.$outcome", milliseconds)
        }, onTraffic = { direction, bytes ->
            syncTimings.increment("rpc_${direction}_messages")
            syncTimings.increment("rpc_${direction}_bytes", bytes)
        }, clientVersion = BuildConfig.VERSION_NAME)
        try {
            val reported = CodexCompatibility.reportedServerVersion(rpc.connect())
            if (!CodexCompatibility.isSupported(reported)) {
                throw UnsupportedServer(tr(R.string.ui_the_socket_did_not_report_a_supported,
                    CodexCompatibility.versionText(reported) ?: tr(R.string.ui_unknown), CodexCompatibility.MINIMUM_VERSION))
            }
            return rpc to requireNotNull(CodexCompatibility.versionText(reported))
        } catch (e: Exception) {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { rpc.close() } }
            throw e
        }
    }

    private fun requiresAttention(error: Throwable, stage: String): Boolean {
        val causes = generateSequence(error) { it.cause }.take(8).toList()
        if (error is UnverifiedAccount) return error.signedOut
        if (stage == "account" && error is RpcException && error.code == -32603) return false
        if (causes.any { it is HostKeyRejected || it is UnsupportedServer || it is DaemonNotRunning ||
                it is SharedSocketUnavailable || it is SharedSocketInUse || it is SharedSocketAccessDenied ||
                it is SharedSocketNotReady }) return true
        if (stage == "proxy_initialize" && error is ClientStateException &&
            error.code == ClientErrorCode.PROXY_CONNECT_FAILED) return true
        if (causes.any { it is java.net.SocketException || it is java.net.SocketTimeoutException || it is java.io.EOFException }) return false
        return causes.any { it is RpcException || it.javaClass.simpleName == "UserAuthException" ||
            it is IllegalArgumentException || it is java.security.GeneralSecurityException } ||
            (stage == "ssh" && error is TimeoutCancellationException) ||
            ((stage == "cli_version" || stage == "bootstrap") && error is RemoteCommandFailed)
    }

    private fun hasNetwork() = network.activeNetwork != null
    private fun recoveryStatus() = if (hasNetwork()) ConnectionStatus.RECONNECTING else ConnectionStatus.WAITING_NETWORK

    /** Remove ownership before asynchronous close: late callbacks cannot change a new connection. */
    private fun retireRuntime(host: String, rt: Runtime) {
        if (runtimes[host] !== rt) return
        if (rt.account.ready) checkpointDisconnect(host, rt)
        rt.account.retire()
        runtimes.remove(host)
        rt.ancillary?.cancel()
        rt.scope.cancel()
        renderPending.remove(host)
        resultMonitors.remove(host)?.cancel()
        rt.rateLimitsRead?.cancel()
        rt.quotaRefresh.reset()
        rt.rpc.invalidate()
        update(host) { it.withStaleConnection(tr(R.string.history_permissions_unconfirmed)).copy(
            attentionSyncingThreads = attentionThreads(it), stoppingTurns = emptyMap(), historySyncingThreads = emptySet(),
            approvals = emptyList(), pendingQuestions = emptyList(), loadingHistory = false, loadingThreads = false,
            loadingAccountRateLimits = false) }
        // Keep the SSH transport for SFTP/terminal while only the Codex proxy
        // is being rebuilt. Full disconnect closes it below.
        viewModelScope.launch(Dispatchers.IO) { rt.rpc.close() }
    }

    fun disconnect(host: String? = state.value.activeHost) {
        if (host == null) return
        desiredConnections.remove(host)
        retryBlocked.remove(host)
        launchStorage { app.settings.reconnect(host, false) }
        releaseConnection(host)
    }

    private fun releaseConnection(host: String) {
        proxyOnly.remove(host)
        terminalOpenings.keys.filter { it.first == host }.toList().forEach { terminalOpenings.remove(it)?.cancel() }
        terminalManager.releaseHost(host, ui(host).terminals)
        cancelImageLoads(host)
        connectionEpochs[host] = UUID.randomUUID().toString()
        reconnectJobs.remove(host)?.cancel()
        healthChecks.remove(host)?.cancel()
        checkAgain.remove(host)
        connections.remove(host)?.cancel()
        runtimes[host]?.let { retireRuntime(host, it) }
        fileRuntimes.remove(host)?.let { runtime -> viewModelScope.launch(Dispatchers.IO) { runCatching { runtime.ssh.close() } } }
        update(host) { it.copy(connection = ConnectionStatus.OFFLINE, approvals = emptyList(), pendingQuestions = emptyList(), error = null, reconnectAttempt = 0,
            directoryRequest = null, editorRequest = it.editorRequest?.takeIf { request -> request.saving }, fileConflict = false,
            terminals = emptyList(), selectedTerminal = null, projectTerminals = emptyMap(), openingTerminalProjects = emptySet(), imageLoading = emptySet()) }
    }

    private fun reconnectOffline(immediate: Boolean = false) {
        if (!connectionActive) return
        desiredConnections.toList().forEach { host ->
            if (runtimes[host] == null && connections[host]?.isActive != true) scheduleReconnect(host, immediate)
        }
    }
    private fun scheduleReconnect(host: String, immediate: Boolean = false) {
        if (!connectionActive || host !in desiredConnections || host in retryBlocked || runtimes[host] != null) return
        if (immediate) reconnectJobs.remove(host)?.cancel()
        if (reconnectJobs[host]?.isActive == true) return
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            var attempt = 0
            while (isActive && connectionActive && host in desiredConnections && host !in retryBlocked) {
                if (runtimes[host] != null) break
                if (!hasNetwork()) {
                    update(host) { it.copy(connection = ConnectionStatus.WAITING_NETWORK) }
                    // A network callback wakes the next attempt; no connection attempts while offline.
                    break
                }
                update(host) { it.copy(connection = ConnectionStatus.RECONNECTING) }
                val base = listOf(1000L, 2000L, 4000L, 8000L, 15000L, 30000L)[attempt.coerceAtMost(5)]
                if (!(immediate && attempt == 0)) delay((base * Random.nextDouble(0.8, 1.2)).toLong().coerceAtMost(30_000))
                if (!connectionActive || !hasNetwork()) continue
                update(host) { it.copy(reconnectAttempt = it.reconnectAttempt + 1) }
                record("reconnect_attempt", "attempt=${ui(host).reconnectAttempt}")
                startConnection(host)
                connections[host]?.join()
                attempt++
            }
        }
        reconnectJobs[host] = job
        job.start()
    }

    private fun networkChanged(event: String) {
        val caps = network.activeNetwork?.let { network.getNetworkCapabilities(it) }
        val type = when {
            caps == null -> "none"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            else -> "other"
        }
        record("network", "${event} transport=${type} foreground=${foreground} keepAlive=${backgroundKeepAlive}")
        if (!connectionActive) return
        (runtimes.keys + connections.keys).toSet().forEach { checkConnection(it) }
        reconnectOffline(immediate = true)
    }

    private fun checkConnection(host: String) {
        if (!connectionActive) return
        if (connections[host]?.isActive == true) { checkAgain += host; return }
        val rt = runtimes[host] ?: return
        if (healthChecks[host]?.isActive == true) { checkAgain += host; return }
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                do {
                    checkAgain.remove(host)
                    if (runtimes[host] !== rt) return@launch
                    record("health_check", "epoch=${rt.rpc.epoch}")
                    try {
                        // Stable, read-only API; a response proves both proxy and daemon are reachable.
                        withTimeout(8_000) { rt.rpc.request("thread/loaded/list", buildJsonObject { put("limit", 1) }) }
                    } catch (e: RpcException) {
                        // A protocol error is also proof of liveness; never tear down SSH for it.
                        record("health_response", "rpc_error code=${e.code}")
                    }
                    if (runtimes[host] !== rt) return@launch
                    // A healthy transport stays usable while the selected conversation catches up.
                    ui(host).selectedThread?.let { thread ->
                        if (ui(host).conversations[thread]?.activeTurn != null) rt.sessions.dirty(thread)
                    }
                    restoreSelectedThread(host, rt)
                    restorePendingAttention(host, rt)
                } while (host in checkAgain && connectionActive)
                if (runtimes[host] === rt) {
                    update(host) { it.copy(connection = ConnectionStatus.ONLINE, error = null) }
                    monitorResults(host, rt)
                    record("health_ok", "epoch=${rt.rpc.epoch}")
                }
            } catch (e: Exception) {
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                if (runtimes[host] === rt) {
                    record("health_failed", "epoch=${rt.rpc.epoch} reason=${connectionDiagnostic(e)}")
                    if (e is RpcException && rt.rpc.isConnected) {
                        // A rejected thread resume/read does not make an otherwise healthy SSH
                        // connection unusable. Keep independent terminals and file transfers alive.
                        retryBlocked += host
                        update(host) { it.copy(connection = ConnectionStatus.ERROR, approvals = emptyList(), pendingQuestions = emptyList(),
                            error = tr(R.string.ui_the_server_is_connected_but_session_sync)) }
                        return@launch
                    }
                    retireRuntime(host, rt)
                    if (requiresAttention(e, "health")) retryBlocked += host
                    update(host) { it.copy(connection = if (host in retryBlocked) ConnectionStatus.ERROR else recoveryStatus(), error = errorText(e)) }
                    scheduleReconnect(host, immediate = true)
                }
            } finally {
                if (healthChecks[host] === currentCoroutineContext()[Job]) {
                    healthChecks.remove(host)
                    checkAgain.remove(host)
                }
            }
        }
        healthChecks[host] = job
        job.start()
    }

    fun onForeground() {
        foreground = true
        visible.value = true
        publication.flush()
        backgroundRelease.update(connectionActive)
        record("lifecycle", "foreground")
        (runtimes.keys + connections.keys).toSet().forEach { checkConnection(it) }
        reconnectOffline(immediate = true)
        state.value.activeHost?.let { host -> runtimes[host]?.let { refreshQuotaIfDue(host, it) } }
    }
    fun onBackground() {
        foreground = false
        runtimes.keys.toList().forEach(::cancelPageReads)
        visible.value = false
        backgroundRelease.update(connectionActive)
        runtimes.values.forEach { it.syncWake.trySend(Unit) }
        record("lifecycle", "background")
        if (backgroundKeepAlive) {
            reconnectOffline(immediate = true)
            flush()
            return
        }
        resultMonitors.values.forEach { it.cancel() }
        reconnectJobs.values.forEach { it.cancel() }; reconnectJobs.clear()
        healthChecks.values.forEach { it.cancel() }; healthChecks.clear(); checkAgain.clear()
        flush()
    }

    /** Called by the foreground service; the remote daemon remains authoritative. */
    fun setBackgroundKeepAlive(enabled: Boolean) {
        if (backgroundKeepAlive == enabled) return
        backgroundKeepAlive = enabled
        backgroundRelease.update(connectionActive)
        mutable.update { it.copy(backgroundKeepAlive = enabled) }
        record("keep_alive", if (enabled) "enabled" else "disabled")
        if (enabled) {
            reconnectOffline(immediate = true)
            runtimes.forEach { (host, runtime) -> monitorResults(host, runtime) }
        } else if (!foreground) {
            resultMonitors.values.forEach { it.cancel() }
            reconnectJobs.values.forEach { it.cancel() }; reconnectJobs.clear()
            healthChecks.values.forEach { it.cancel() }; healthChecks.clear(); checkAgain.clear()
        }
    }

    private suspend fun consume(host: String, rt: Runtime) {
        var failure: Throwable? = null
        try { for (event in rt.rpc.events) {
            if (runtimes[host] !== rt || !rt.rpc.isConnected) break
            val applyStarted = SystemClock.elapsedRealtime()
            val received = when (event) {
                is RpcEvent.Notification -> event.receivedNanos
                is RpcEvent.Request -> event.receivedNanos
                else -> null
            }
            received?.let { syncTimings.add("event_queue", (System.nanoTime() - it) / 1_000_000) }
            when (event) {
                is RpcEvent.Barrier -> event.applied.complete(Unit)
                is RpcEvent.Disconnected -> { failure = event.reason; break }
                is RpcEvent.Request -> {
                    val request = event.request
                    if (rt.switchingAccount) continue
                    if (request.supportedApproval) update(host) { ws ->
                        val previous = ws.approvals.firstOrNull { it.request.key == request.key }
                        ws.copy(approvals = ws.approvals.filterNot { it.request.key == request.key } +
                            (previous?.copy(request = request) ?: PendingApproval(request)))
                    }
                    else if (request.userQuestions != null) update(host) { ws ->
                        val previous = ws.pendingQuestions.firstOrNull { it.request.key == request.key }
                        ws.copy(pendingQuestions = ws.pendingQuestions.filterNot { it.request.key == request.key } +
                            (previous?.copy(request = request) ?: PendingQuestions(request)))
                    }
                    else if (request.isDynamicToolCall) {
                        message(tr(R.string.ui_dynamic_tool_unavailable, request.dynamicToolName ?: request.method, tr(R.string.ui_stop_task)))
                    }
                    else if (!ui(host).observing(request.threadId)) {
                        rt.rpc.rejectUnsupported(request)
                        message(tr(R.string.ui_this_client_cannot_handle_no_permission_was, request.method))
                    }
                }
                is RpcEvent.Notification -> {
                    val thread = event.params.string("threadId")
                    if (rt.switchingAccount && event.method != "account/updated") continue
                    if (thread != null && ui(host).obsoleteTurnEvent(thread, event.method, event.params)) continue
                    when (event.method) {
                        "account/updated" -> when (rt.account.updated(event.params.string("reason") == "workspaceRoutingReady")) {
                            AccountGate.Change.CHECK_AGAIN -> Unit // startup verification will re-read
                            AccountGate.Change.REVOKE_AND_CHECK_AGAIN -> revokeLogin(host, rt)
                            AccountGate.Change.ROUTING -> refineRouting(host, rt)
                            AccountGate.Change.REPLACE -> {
                                replaceAccount(host, rt)
                                return
                            }
                        }
                        "thread/settings/updated" -> if (thread != null &&
                            (event.params["threadId"] as? JsonPrimitive)?.isString == true &&
                            event.params["threadSettings"] is JsonObject) {
                            // During a manual retry the reader can still be marked read-only or
                            // lack a summary. A newer policy still invalidates its resume snapshot.
                            rt.permissionChanges.observe(thread, event.params.obj("threadSettings"))
                            val current = summary(host, thread)
                            if (current != null && !ui(host).observing(thread)) {
                                val next = current.withSettingsUpdate(event.params)
                                if (next !== current) rememberSummary(host, if (ui(host).requiresPermissionCheck(thread))
                                    next.copy(approvalPolicy = null, sandboxPolicy = null) else next)
                            }
                        }
                        "account/rateLimits/updated" -> if (!rt.switchingAccount) {
                            val ws = ui(host)
                            rt.quotaRefresh.observe(event.params)
                            val next = ws.quotaEvent(event.params, System.currentTimeMillis())
                            if (next !== ws) update(host) {
                                next.copy(loadingAccountRateLimits = rt.quotaRefresh.reading)
                            }
                        }
                        "turn/started", "turn/completed", "thread/tokenUsage/updated", "thread/compacted",
                        "item/started", "item/completed" -> if (thread != null) {
                            val ws = ui(host)
                            val next = ws.withContextEvent(thread, event.method, event.params, System.currentTimeMillis())
                            if (next !== ws) update(host) { next }
                        }
                    }
                    if (thread != null && event.method in setOf("thread/goal/updated", "thread/goal/cleared")) {
                        rt.goalVersion++
                        val goal = parseThreadGoal(event.params["goal"])
                        update(host) { it.copy(goalSupported = true, goals = if (goal == null) it.goals - thread else it.goals + (thread to goal)) }
                    }
                    if (event.method in setOf("turn/started", "turn/completed", "thread/status/changed", "thread/started", "thread/archived", "thread/unarchived", "thread/name/updated")) {
                        val changed = thread ?: event.params.obj("thread").string("id")
                        changed?.let { rt.statusVersions[it] = (rt.statusVersions[it] ?: 0) + 1 }
                        rt.overviewVersion++
                        val now = SystemClock.elapsedRealtime()
                        changed?.let { rt.polls.pushed(it, now) }
                        if (event.method in setOf("thread/started", "thread/archived", "thread/unarchived", "thread/name/updated")) {
                            rt.overviewAt = minOf(rt.overviewAt, now + 750)
                            if (event.method == "thread/started") rt.loadedAt = minOf(rt.loadedAt, now + 750)
                        }
                        rt.syncWake.trySend(Unit)
                    }
                    if (event.method == "thread/queue/changed" && thread != null) {
                        rt.scope.launch { syncRemoteQueue(host, rt, thread) }
                    }
                    if (event.method == "serverRequest/resolved") update(host) { ws -> ws.copy(approvals = ws.approvals.filterNot { it.request.id == event.params["requestId"] },
                        pendingQuestions = ws.pendingQuestions.filterNot { it.request.id == event.params["requestId"] }) }
                    if (event.method == "thread/started") {
                        val raw = threadSummary(event.params.obj("thread"))
                        val summary = raw.withSessionSettings(summary(host, raw.id))
                        rt.observedThreads[summary.id] = summary
                        update(host) { ws ->
                            if (ws.archived) return@update ws
                            val existing = ws.threads.firstOrNull { it.id == summary.id }
                            val merged = summary.copy(awaitingFirstMessage = existing?.awaitingFirstMessage == true)
                            ws.copy(threads = listOf(merged) + ws.threads.filterNot { it.id == summary.id })
                        }
                        rememberProjects(host, listOf(summary))
                    }
                    if (thread != null) {
                        if (event.method == "turn/completed") rt.sessions.dirty(thread)
                        if (event.method in setOf("thread/closed", "thread/archived", "thread/unarchived") ||
                            (event.method == "thread/status/changed" && event.params.obj("status").string("type") == "notLoaded")) {
                            rt.sessions.closed(thread)
                            rt.localQueue.pause(thread)
                            rt.historyWindow.invalidate(thread)
                            rt.detailReads[thread]?.cancel()
                            update(host) {
                                if (thread in it.updatingPermissions)
                                    it.pendingPolicyUnknown(thread, tr(R.string.history_permissions_unconfirmed))
                                else it.withStaleThread(thread)
                            }
                        }
                        if (event.method == "turn/started" || event.method == "turn/completed") {
                            val turn = event.params.obj("turn")
                            turn.string("id")?.let { turnId ->
                                val status = if (event.method == "turn/started") "inProgress" else turn.string("status").orEmpty()
                                update(host) { it.recordTurnEvent(thread, turnId, status) }
                                persistResults(host, thread)
                            }
                        }
                        // Hydrate the durable body before applying a delta. The ordered
                        // event consumer holds subsequent events while this read completes.
                        val epoch = historyEpochs[host]
                        val after = applyConversationNotification(thread, event.method, event.params,
                            current = { ui(host).conversations[thread] },
                            restore = { loadConversationCache(host, thread) },
                            isCurrent = { runtimes[host] === rt && rt.rpc.isConnected && epoch === historyEpochs[host] },
                        )
                        if (runtimes[host] !== rt || !rt.rpc.isConnected) break
                        if (epoch !== historyEpochs[host]) continue
                        var conversationChanged = false
                        update(host) { ws ->
                            val before = ws.conversations[thread]
                            val threads = when (event.method) {
                                "thread/name/updated" -> ws.threads.map { if (it.id == thread) it.copy(title = event.params.string("name") ?: it.title) else it }
                                "thread/status/changed" -> ws.threads.map { if (it.id == thread) it.copy(status = event.params.obj("status").string("type") ?: it.status) else it }
                                "thread/archived", "thread/unarchived" -> ws.threads.filterNot {
                                    it.id == thread && it.archived != (event.method == "thread/archived")
                                }
                                else -> ws.threads
                            }
                            conversationChanged = after != null && after != before
                            ws.copy(conversations = if (conversationChanged && after != null) ws.conversations + (thread to after) else ws.conversations, threads = threads,
                                threadListRevision = ws.threadListRevision +
                                    if (event.method in setOf("thread/archived", "thread/unarchived")) 1 else 0)
                        }
                        if (conversationChanged) {
                            if (Timeline.needsBaseline(event.method)) persistConversation(host, thread, immediate = event.method == "turn/completed")
                            if (ui(host).selectedThread == thread) ui(host).conversations[thread]?.let {
                                renderPending[host] = it to SystemClock.elapsedRealtime()
                            }
                        }
                        if (event.method == "turn/completed") {
                            val turn = event.params.obj("turn")
                            val completed = turn.string("id")?.takeIf { turn.string("status") == "completed" }
                            // A late failure for an older turn must not cancel a newer FIFO.
                            if (completed == null) turn.string("id")?.let { rt.localQueue.pause(thread, it) }
                            if (!ui(host).observing(thread)) rt.scope.launch {
                                try {
                                    // The event consumer must remain free to apply the history barrier.
                                    if (ui(host).selectedThread == thread) synchronizeHistory(host, thread, rt)
                                    if (completed != null) drainQueued(host, rt, thread, completed)
                                } catch (e: CancellationException) { throw e }
                                catch (e: RpcException) {
                                    if (e.requiresReadOnlyAccess() && runtimes[host] === rt) threadProblem(host, thread, e)
                                    else record("history_sync_failed", e.javaClass.simpleName)
                                }
                                catch (e: Exception) { record("history_sync_failed", e.javaClass.simpleName) }
                            }
                            rt.scope.launch { syncRemoteQueue(host, rt, thread) }
                        }
                    }
                }
            }
            // Critical protocol events bypass visual throttling; message order and
            // persistence are already applied to authoritative state above.
            when (event) {
                is RpcEvent.Request -> publication.flush()
                is RpcEvent.Notification -> when (event.method) {
                    "item/started", "item/completed", "turn/started", "turn/completed",
                    "thread/status/changed", "thread/queue/changed", "serverRequest/resolved", "error" -> publication.flush()
                }
                else -> Unit
            }
            if (received != null) timing("event_apply", applyStarted)
        }
        } catch (e: Exception) {
            failure = e
            if (e is CancellationException) throw e
        } finally {
            if (runtimes[host] === rt) {
                val reason = failure ?: rt.rpc.disconnectReason
                record("disconnected", "epoch=${rt.rpc.epoch} reason=${connectionDiagnostic(reason)} foreground=${foreground}")
                retireRuntime(host, rt)
                update(host) { it.copy(connection = recoveryStatus(), error = when (reason) {
                    is EventBacklog -> tr(R.string.ui_output_processing_is_behind_restoring_the_session)
                    is ProxyClosed -> if (reason.heartbeat) tr(R.string.ui_connection_heartbeat_timed_out_reconnecting) else tr(R.string.ui_the_remote_proxy_closed_reconnecting)
                    else -> tr(R.string.ui_connection_interrupted_restoring_the_original_session)
                }) }
                scheduleReconnect(host)
            }
        }
    }

    private fun record(event: String, detail: String) {
        if (diagnostic.size >= 200) diagnostic.removeFirst()
        diagnostic.addLast("${System.currentTimeMillis()} ${event} ${detail}")
    }
    private fun errorText(e: Throwable): String = when (e) {
        is UncertainDelivery -> tr(R.string.ui_uncertain_delivery)
        is ThreadUnavailable -> tr(R.string.ui_thread_unavailable_detail)
        is FileConflict -> tr(R.string.ui_the_file_changed_after_you_opened_it)
        is HostKeyRejected -> tr(R.string.ui_host_key_rejected_error)
        is DaemonNotRunning -> tr(R.string.ui_daemon_not_running_error)
        is SharedSocketUnavailable -> tr(R.string.ui_shared_socket_unavailable)
        is SharedSocketInUse -> tr(R.string.ui_shared_socket_in_use)
        is SharedSocketAccessDenied -> tr(R.string.ui_shared_socket_access_denied)
        is SharedSocketNotReady -> tr(R.string.ui_shared_socket_not_ready)
        is RemoteCommandFailed -> tr(R.string.ui_remote_command_failed_error)
        is RemoteCommandTimeout -> tr(R.string.ui_remote_command_timeout_error)
        is EventBacklog -> tr(R.string.ui_output_processing_is_behind_restoring_the_session)
        is ProxyClosed -> if (e.heartbeat) tr(R.string.ui_connection_heartbeat_timed_out_reconnecting) else tr(R.string.ui_the_remote_proxy_closed_reconnecting)
        is ClientArgumentException -> clientErrorText(e.code)
        is ClientStateException -> clientErrorText(e.code)
        is RpcException -> when (restoreFailure(e)) {
            RestoreFailure.WRITER -> tr(R.string.ui_thread_active_writer)
            RestoreFailure.MISSING -> tr(R.string.ui_thread_unavailable_detail)
            RestoreFailure.PROVIDER -> tr(R.string.session_provider_missing)
            RestoreFailure.PROTOCOL -> tr(R.string.session_protocol) + " (${e.code}) " + e.message.orEmpty().take(240)
            else -> e.message.orEmpty().take(500)
        }
        is UnsupportedServer -> e.message.orEmpty()
        else -> when {
            isOversizedCache(e) -> tr(R.string.ui_local_session_cache_was_too_large_and)
            e.javaClass.simpleName.contains("UserAuth") -> tr(R.string.ui_ssh_authentication_failed_check_the_username_key)
            e.javaClass.simpleName.contains("Transport") -> tr(R.string.ui_ssh_connection_failed_check_the_host_fingerprint)
            restoreFailure(e) == RestoreFailure.NETWORK -> tr(R.string.session_network)
            else -> e.message?.take(240) ?: tr(R.string.ui_operation_failed_check_the_connection_and_try)
        }
    }

    private fun clientErrorText(code: ClientErrorCode): String = tr(when (code) {
        ClientErrorCode.INVALID_SSH_ENDPOINT -> R.string.ui_enter_a_host_username_and_valid_port
        ClientErrorCode.MISSING_PRIVATE_KEY -> R.string.ui_import_private_key
        ClientErrorCode.PROXY_CONNECT_FAILED -> R.string.ui_proxy_connect_failed_error
        ClientErrorCode.CONNECTION_CLOSED -> R.string.ui_you_can_continue_after_reconnecting_your_draft
        ClientErrorCode.REQUEST_EXPIRED -> R.string.ui_request_expired_error
        ClientErrorCode.UNSUPPORTED_APPROVAL, ClientErrorCode.UNSUPPORTED_QUESTION -> R.string.ui_unsupported_request_error
        ClientErrorCode.APPROVAL_ALREADY_SUBMITTED, ClientErrorCode.ANSWER_ALREADY_SUBMITTED -> R.string.ui_submitted_waiting_for_server_confirmation
        ClientErrorCode.INCOMPLETE_ANSWERS -> R.string.ui_answer_every_question_error
        ClientErrorCode.INVALID_OPTION_ANSWER -> R.string.ui_select_provided_option_error
        ClientErrorCode.THREAD_ID_MISMATCH -> R.string.ui_thread_id_mismatch_error
        ClientErrorCode.INVALID_REMOTE_DIRECTORY -> R.string.ui_enter_an_absolute_remote_directory
        ClientErrorCode.PATH_OCCUPIED_BY_FILE -> R.string.ui_path_occupied_by_file_error
        ClientErrorCode.TEXT_TOO_LARGE_TO_EDIT -> R.string.ui_text_too_large_to_edit_error
        ClientErrorCode.NOT_EDITABLE_TEXT -> R.string.ui_not_editable_text_error
        ClientErrorCode.UNSUPPORTED_TEXT_ENCODING -> R.string.ui_unsupported_text_encoding_error
        ClientErrorCode.TEXT_EXCEEDS_SAVE_LIMIT -> R.string.ui_text_exceeds_save_limit_error
        ClientErrorCode.PREVIEW_TOO_LARGE -> R.string.ui_preview_too_large_error
        ClientErrorCode.REPEATED_MODEL_CURSOR -> R.string.ui_operation_failed_check_the_connection_and_try
        ClientErrorCode.OUTPUT_LIMIT_EXCEEDED -> R.string.ui_output_limit_exceeded_error
    })

    /** File and terminal actions use SSH independently from the Codex proxy. */
    private suspend fun waitForFileRuntime(host: String): FileRuntime? {
        fileRuntimes[host]?.let { return it }
        runtimes[host]?.let { runtime -> return FileRuntime(runtime.ssh, runtime.files) }
        if (!foreground || host in replacingHosts) return null
        desiredConnections += host
        connect(host)
        withTimeoutOrNull(45_000) {
            while (currentCoroutineContext().isActive) {
                fileRuntimes[host]?.let { return@withTimeoutOrNull it }
                if (host in retryBlocked && connections[host]?.isActive != true) break
                delay(200)
            }
            null
        }?.let { return it }
        return fileRuntimes[host]
    }

    private fun perform(host: String? = state.value.activeHost, block: suspend (String, Runtime) -> Unit) = viewModelScope.launch {
        if (host == null) return@launch
        val rt = runtimes[host] ?: run { message(tr(R.string.ui_you_can_continue_after_reconnecting_your_draft)); return@launch }
        if (ui(host).connection != ConnectionStatus.ONLINE || !rt.rpc.isConnected || rt.switchingAccount) return@launch
        try { block(host, rt) } catch (e: Exception) {
            if (runtimes[host] === rt && generateSequence<Throwable>(e) { it.cause }.take(8).any { it is TimeoutCancellationException }) {
                record("request_failed", "timeout"); checkConnection(host)
            }
            if (e !is CancellationException && runtimes[host] === rt) message(errorText(e))
        }
    }

    private fun FileRuntime.current(host: String) =
        fileRuntimes[host]?.ssh === ssh || runtimes[host]?.ssh === ssh

    private fun performFile(
        host: String? = state.value.activeHost,
        reconnect: Boolean = true,
        pending: (HostWorkspace) -> Boolean = { true },
        finish: ((HostWorkspace) -> HostWorkspace)? = null,
        block: suspend (String, FileRuntime) -> Unit,
    ) = viewModelScope.launch {
        if (host == null) return@launch
        try {
            // A write (including an explicitly confirmed overwrite) belongs to this connection only.
            val rt = if (reconnect) waitForFileRuntime(host) else fileRuntimes[host]
            if (!pending(ui(host))) return@launch
            if (rt == null || !rt.current(host)) message(tr(R.string.ui_remote_files_are_temporarily_unavailable_please_try))
            else block(host, rt)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { if (pending(ui(host))) message(errorText(e)) }
        finally { if (finish != null && pending(ui(host))) update(host, finish) }
    }

    fun refreshThreads(host: String? = state.value.activeHost, more: Boolean = false, background: Boolean = false) = perform(host) { id, rt ->
        refreshThreadsNow(id, rt, more, background)
    }
    private fun retainSettings(ws: HostWorkspace, page: Page<ThreadSummary>): Page<ThreadSummary> {
        val previous = ws.threads.associateBy { it.id }
        return page.copy(items = page.items.map { row ->
            row.withSessionSettings(previous[row.id] ?: ws.selectedSummary?.takeIf { it.id == row.id })
        })
    }

    private suspend fun refreshThreadsNow(id: String, rt: Runtime, more: Boolean = false, background: Boolean = false, observe: Boolean = true) {
        if (!background) update(id) { it.copy(loadingThreads = true) }
        try {
            val ws = ui(id)
            val response = rt.api.threads(if (more) ws.nextThreads else null, ws.archived)
            val page = retainSettings(ui(id), response)
            if (runtimes[id] !== rt || ui(id).archived != ws.archived ||
                ui(id).threadListRevision != ws.threadListRevision) return
            // Empty threads are not listed by the daemon until the first message.
            // Preserve them locally, including across explicit refresh and filters.
            val pending = ui(id).threads.filter { it.awaitingFirstMessage }
            val threads = (page.items + pending + if (background || more) ui(id).threads else emptyList()).distinctBy { it.id }
            update(id) { it.copy(threads = threads, nextThreads = if (background && ws.threads.isNotEmpty()) it.nextThreads else page.nextCursor) }
            rememberProjects(id, page.items)
            val rows = (page.items + pending).distinctBy { it.id }.map { ThreadRow(id, it.id, wireJson.encodeToString(it)) }
            cacheWrites.withLock {
                if (runtimes[id] !== rt || ui(id).threadListRevision != ws.threadListRevision) return
                if (!background && !more && !ws.archived) {
                    app.database.withTransaction {
                        dao.deleteThreads(id)
                        dao.putThreads(rows)
                    }
                    rt.persistedThreads.clear()
                } else dao.putThreads(rows)
            }
            if (runtimes[id] !== rt || ui(id).threadListRevision != ws.threadListRevision) return
            if (observe) observeResults(id, rt, if (background) (page.items + ws.threads.filter { ws.results[it.id]?.status == "inProgress" }).distinctBy { it.id } else page.items)
        } finally { if (!background && runtimes[id] === rt) update(id) { it.copy(loadingThreads = false) } }
    }

    fun refreshAccountRateLimits(host: String) {
        val rt = runtimes[host] ?: return
        if (rt.switchingAccount || ui(host).connection != ConnectionStatus.ONLINE || rt.rateLimitsRead?.isActive == true) return
        rt.quotaCheckedAt = SystemClock.elapsedRealtime()
        val ticket = rt.quotaRefresh.begin()
        update(host) { it.copy(loadingAccountRateLimits = true) }
        rt.rateLimitsRead = rt.scope.launch {
            val limits = try {
                rt.api.accountRateLimits()
            } catch (e: TimeoutCancellationException) {
                record("rate_limits_sync_failed", "timeout")
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                record("rate_limits_sync_failed", e.javaClass.simpleName)
                null
            }
            if (runtimes[host] === rt) rt.quotaRefresh.finish(ticket, limits)?.let { result ->
                update(host) { it.quotaRead(result.limits, System.currentTimeMillis()) }
            }
        }
    }

    private fun refreshQuotaIfDue(host: String, rt: Runtime) {
        if (!foreground || state.value.activeHost != host || ui(host).accountType != "chatgpt") return
        val since = rt.quotaCheckedAt
        if (since == null || SystemClock.elapsedRealtime() - since >= 15 * 60_000L) refreshAccountRateLimits(host)
    }

    private fun pauseAccount(host: String, rt: Runtime) {
        rt.historyScope = null
        rt.allowOfflineHistory = false
        rt.quotaRefresh.reset()
        rt.rateLimitsRead?.cancel()
        rt.quotaCheckedAt = null
        rt.localQueue.revokeAccess()
        rt.sessions.revokeAccess()
        rt.observedThreads.clear()
        rt.persistedThreads.clear()
        rt.loadedThreads = emptySet()
        rt.overviewVersion++
        rt.goalVersion++
        rt.forkParentLookup?.cancel()
        rt.forkParentLookups.clear()
        resultMonitors.remove(host)?.cancel()
        forgetAccountIndex(host)
    }

    private fun forgetAccountIndex(host: String) {
        revokeAttachmentUploads(host)
        localDrafts.detach(host)
        dirtyResults.removeAll { it.first == host }
        persistence.keys.filter { it.startsWith("results:$host:") }.forEach { persistence.remove(it)?.cancel() }
        revokedHistory += host
        invalidateHistory(host)
        retireHostImages(host)
        // Keep pending writes under the old owner. A new login must reload its own drafts.
        update(host) { it.resetUsage().copy(
            drafts = emptyMap(), draftReadFailures = emptySet(),
            notificationNonce = UUID.randomUUID().toString(),
            selectedThread = null, selectedSummary = null, threads = emptyList(), projectThreads = emptyMap(),
            threadListRevision = it.threadListRevision + 1, nextThreads = null,
            results = emptyMap(), goals = emptyMap(),
            approvals = emptyList(), pendingQuestions = emptyList(), attentionSyncingThreads = emptySet(),
            historySyncingThreads = emptySet(), loadingHistory = false, threadProblems = emptyMap(),
            stoppingTurns = emptyMap(), permissionEditorThread = null, goalEditorThread = null, modePickerThread = null,
        ) }
    }

    private class UnverifiedAccount(val signedOut: Boolean = false) : IllegalStateException()

    /** Caller holds cacheWrites. Cache entries stay encrypted for a later verified return. */
    private suspend fun detachAccount(host: String) {
        // The marker also disables offline reads. Retire it only after both stores are clean.
        dao.beginAccountCleanup(host)
        clearHostImages(host)
        try { withContext(Dispatchers.IO) { taskNotifier.dismissHost(host) } }
        catch (e: CancellationException) { throw e }
        catch (e: RuntimeException) { record("notification_cleanup_failed", e.javaClass.simpleName) }
        resultStore.clearHost(host)
        dao.deleteThreads(host)
        app.settings.resetAccount(host)
        historyStore.deactivate(host)
    }

    private fun revokeLogin(host: String, rt: Runtime) {
        pauseAccount(host, rt)
        // Queue revocation before a new account can bind. Never stop the daemon or
        // interrupt another client's turn. The old event receiver cannot be reused.
        launchStorage(start = CoroutineStart.UNDISPATCHED) { cacheWrites.withLock { accountCleanup.revoke(host) } }
    }

    private fun replaceAccount(host: String, rt: Runtime) {
        if (runtimes[host] !== rt) return
        rt.account.retire()
        revokeLogin(host, rt)
        proxyOnly += host
        retireRuntime(host, rt)
        update(host) { it.copy(connection = recoveryStatus(), error = tr(R.string.history_account_changed)) }
        scheduleReconnect(host)
    }

    /** Caller holds cacheWrites. Bind a pre-account draft only on its original route. */
    private suspend fun activateHistory(
        scope: ConversationScope, routedFrom: ConversationScope? = null, valid: () -> Boolean,
    ) = draftWrites.withLock {
        if (!valid()) return@withLock
        val owner = requireNotNull(scope.owner)
        val host = scope.hostId
        if (routedFrom != null) {
            // Make a pending destination visible to Room before UPDATE OR IGNORE.
            localDrafts.dirty(host).filter { it.owner == owner }.forEach { flushDraftLocked(it) }
            if (!valid()) return@withLock
        }
        val binding = historyStore.activate(scope, routedFrom)
        if (!valid()) return@withLock
        val preserved = binding.existingDrafts
        val visible = ui(host).drafts
        val replace = if (preserved.isEmpty()) emptySet() else visible.keys.intersect(preserved)
        if (replace.isNotEmpty()) {
            // In-flight writes and pickers still belong to the former editor.
            uploads.revoke(host, replace) { _, _ -> }
            replace.forEach { runtimes[host]?.localQueue?.pause(it) }
            update(host) { it.copy(drafts = it.drafts - replace) }
        }
        localDrafts.bind(host, owner, binding.previousDraftOwner, preserved)
        if (binding.previousDraftOwner != null) localDrafts.dirty(host).forEach(::scheduleDraft)
        // This read acquires cacheWrites after activation. Inactive threads reload on open.
        ui(host).selectedThread?.takeIf { it in replace }?.let { selected ->
            launchStorage { loadLocalDraft(host, selected) }
            if (state.value.activeHost == host && visible[selected] != Draft()) message(tr(R.string.history_existing_draft))
        }
    }

    private suspend fun establishAccount(host: String, rt: Runtime, profile: HostProfile) {
        fun current() = runtimes[host] === rt && rt.rpc.isConnected
        val verified = rt.account.verify(read = {
            val response = rt.api.account()
            rt.rpc.awaitEventsApplied()
            response
        }, bind = { response ->
            val ticket = rt.account.generation
            fun valid() = current() && ticket == rt.account.generation
            val read = profile.accountRead(response)
            if (read == AccountRead.Unverified) throw UnverifiedAccount()
            cacheWrites.withLock {
                if (!valid()) return@withLock
                if (read !is AccountRead.Verified) {
                    pauseAccount(host, rt)
                    withContext(NonCancellable) { accountCleanup.revoke(host) }
                    if (!valid()) return@withLock
                    throw UnverifiedAccount(signedOut = true)
                }
                accountCleanup.finish(host)
                if (!valid()) return@withLock
                val account = read.account
                val anonymous = account.type != "chatgpt"
                suspend fun binding(fresh: Boolean) = if (!anonymous) read.scope else
                    requireNotNull(profile.historyScope(response, app.settings.anonymousEpoch(host, fresh)))
                val stored = dao.historySource(host)
                var confirmed = binding(fresh = stored?.owner == null)
                if (!valid()) return@withLock
                val different = activeHistory[host]?.let { it != confirmed } == true ||
                    stored != null && (stored.target != confirmed.target || stored.owner != null && stored.owner != confirmed.owner)
                if (different) {
                    pauseAccount(host, rt)
                    withContext(NonCancellable) { accountCleanup.revoke(host) }
                    if (anonymous) confirmed = binding(fresh = false) // resetAccount just rotated the epoch
                    if (!valid()) return@withLock
                }
                // The network callback can create a workspace before the initial
                // Room collector. Check durable write markers before going online.
                val checks = app.settings.permissionChecks(host)
                if (!valid()) return@withLock
                activateHistory(confirmed, valid = ::valid)
                if (!valid()) return@withLock
                rt.historyScope = confirmed
                rt.allowOfflineHistory = false
                activeHistory[host] = confirmed
                revokedHistory.remove(host)
                val label = account.type?.let(::accountTypeLabel) ?: tr(R.string.ui_custom_model_provider)
                update(host) { it.copy(account = label, accountType = account.type, accountPlanType = account.planType)
                    .restorePermissionChecks(checks, tr(R.string.history_permissions_unconfirmed)) }
            }
        })
        if (!verified || !current()) throw UnverifiedAccount()
    }

    /** workspaceRoutingReady is explicitly for the same login. A stronger identity
     * may take over live snapshots only if the original principal still matches. */
    private fun refineRouting(host: String, rt: Runtime) {
        if (ui(host).accountType != "chatgpt") return
        rt.scope.launch {
            val previous = rt.historyScope ?: return@launch
            fun retryUnverified() {
                if (runtimes[host] !== rt || rt.historyScope != previous) return
                proxyOnly += host
                retireRuntime(host, rt)
                update(host) { it.copy(connection = recoveryStatus(), error = tr(R.string.history_account_unverified)) }
                scheduleReconnect(host)
            }
            try {
                val profile = rt.ssh.profile
                val response = rt.api.account()
                if (runtimes[host] !== rt || rt.historyScope != previous) return@launch
                val routed = when (val read = profile.accountRead(response)) {
                    AccountRead.Unverified -> return@launch retryUnverified()
                    AccountRead.SignedOut -> return@launch replaceAccount(host, rt)
                    is AccountRead.Verified -> read.scope
                }
                if (routed == previous) return@launch
                if (!profile.routesSameAccount(previous, response)) {
                    replaceAccount(host, rt)
                    return@launch
                }
                cacheWrites.withLock {
                    if (runtimes[host] !== rt || rt.historyScope != previous) return@launch
                    activateHistory(routed, previous) { runtimes[host] === rt && rt.account.ready }
                    if (runtimes[host] !== rt || !rt.account.ready) return@launch
                    savedConversations.keys.removeAll { it.first == host }
                    activeHistory[host] = routed
                    rt.historyScope = routed
                }
                for (id in ui(host).conversations.keys - ui(host).staleHistory) persistConversation(host, id)
            } catch (e: TimeoutCancellationException) { record("routing_read_failed", "timeout"); retryUnverified() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { record("routing_read_failed", e.javaClass.simpleName); retryUnverified() }
        }
    }

    private fun invalidateHistory(host: String) {
        mutable.update { it.withoutArchiveUndo(host) }
        historyEpochs.invalidate(host)
        conversationCheckpoints.cancelMatching { it.first == host }
        savedConversations.keys.removeAll { it.first == host }
        activeHistory.remove(host)
        renderPending.remove(host)
        runtimes[host]?.let { current ->
            current.detailReads.values.toList().forEach { it.cancel() }
            current.sessions.clearHistory()
            current.historyWindow.clear()
        }
        update(host) { it.resetHistory() }
    }

    private fun startAncillarySync(host: String, rt: Runtime, reportDaemonVersion: Boolean) {
        rt.ancillary = viewModelScope.launch {
            supervisorScope {
                suspend fun optional(name: String, work: suspend () -> Unit) {
                    try { work() }
                    catch (e: TimeoutCancellationException) { record(name, "timeout") }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { record(name, e.javaClass.simpleName) }
                }
                if (ui(host).archived) launch {
                    optional("filtered_list_sync_failed") { refreshThreadsNow(host, rt, background = true, observe = false) }
                }
                if (reportDaemonVersion) launch { optional("daemon_version_unavailable") {
                    val daemon = wireJson.parseToJsonElement(rt.ssh.version()).jsonObject
                    val version = daemon.string("appServerVersion")
                    if (runtimes[host] === rt) record("daemon_version",
                        "running=${daemon.string("status") == "running"} version=${CodexCompatibility.versionText(version)} supported=${CodexCompatibility.isSupported(version)}")
                } }
                launch { optional("modes_sync_failed") {
                    val modes = rt.api.collaborationModes()
                    if (runtimes[host] === rt) update(host) { it.copy(collaborationModes = modes) }
                } }
                launch { optional("models_sync_failed") {
                    val models = rt.api.models()
                    if (runtimes[host] === rt) update(host) { it.copy(models = models.map { model -> model.id to model.name }, modelOptions = models) }
                } }
            }
        }
    }

    private fun urgentThreads(host: String): Set<String> {
        val ws = ui(host)
        return listOfNotNull(ws.selectedThread).toSet() + ws.results.filterValues { it.status == "inProgress" }.keys +
            ws.threads.filter { it.status == "active" }.map { it.id }
    }

    private fun pollTargets(host: String, rt: Runtime): List<SessionPollSchedule.Target> {
        val ws = ui(host)
        val ids = rt.loadedThreads + urgentThreads(host) + ws.unresolvedSnapshots() + rt.polls.pendingIds() + rt.readingResults
        rt.polls.retain(ids)
        val visible = state.value.chatVisible(host, foreground)
        return ids.map { id ->
            val observing = ws.observing(id)
            SessionPollSchedule.Target(id, ws.selectedThread == id && (!observing || visible),
                ws.results[id]?.status == "inProgress" || summary(host, id)?.status == "active",
                rt.sessions.isSubscribed(id), observing)
        }
    }

    private fun monitorResults(host: String, rt: Runtime) {
        if (!connectionActive || rt.switchingAccount || runtimes[host] !== rt || ui(host).connection != ConnectionStatus.ONLINE) return
        // Startup / successful foreground health check requests one reconciliation.
        urgentThreads(host).forEach { rt.polls.hint(it, SystemClock.elapsedRealtime(), immediate = true) }
        rt.overviewAt = 0; rt.loadedAt = 0
        rt.syncWake.trySend(Unit)
        val previousMonitor = resultMonitors[host]
        if (previousMonitor?.isActive == true) return
        resultMonitors[host] = viewModelScope.launch {
            // Reusing the same connection after a quick background/foreground
            // transition must wait for canceled workers to release their slots.
            previousMonitor?.join()
            coroutineScope {
                while (isActive && connectionActive && runtimes[host] === rt) {
                    val now = SystemClock.elapsedRealtime()
                    if (ui(host).connection == ConnectionStatus.ONLINE) {
                        if (!rt.overviewReading && now >= rt.overviewAt) {
                            rt.overviewReading = true
                            rt.overviewAt = Long.MAX_VALUE
                            launch(start = CoroutineStart.UNDISPATCHED) {
                                try { discoverRecentResults(host, rt) }
                                catch (e: TimeoutCancellationException) { record("overview_sync_failed", "timeout") }
                                catch (e: CancellationException) { throw e }
                                catch (e: Exception) { record("overview_sync_failed", e.javaClass.simpleName) }
                                finally {
                                    rt.overviewReading = false
                                    rt.overviewAt = minOf(rt.overviewAt, SystemClock.elapsedRealtime() + if (foreground) 15_000 else 30_000)
                                    rt.syncWake.trySend(Unit)
                                }
                            }
                        }
                        if (!rt.loadedReading && now >= rt.loadedAt) {
                            rt.loadedReading = true
                            rt.loadedAt = Long.MAX_VALUE
                            launch(start = CoroutineStart.UNDISPATCHED) {
                                try {
                                    val loaded = withTimeout(8_000) { rt.api.loadedThreads().toSet() }
                                    (loaded - rt.loadedThreads).forEach { rt.polls.hint(it, SystemClock.elapsedRealtime(), immediate = true) }
                                    rt.loadedThreads = loaded
                                }
                                catch (e: TimeoutCancellationException) { record("loaded_sync_failed", "timeout") }
                                catch (e: CancellationException) { throw e }
                                catch (e: Exception) { record("loaded_sync_failed", e.javaClass.simpleName) }
                                finally {
                                    rt.loadedReading = false
                                    rt.loadedAt = minOf(rt.loadedAt, SystemClock.elapsedRealtime() + if (foreground) 15_000 else 30_000)
                                    rt.syncWake.trySend(Unit)
                                }
                            }
                        }
                        refreshQuotaIfDue(host, rt)
                        val candidates = pollTargets(host, rt)
                        val reads = rt.polls.reserve(candidates, rt.readingResults, now, foreground)
                        reads.forEach { target ->
                            rt.readingResults += target.id
                            launch(start = CoroutineStart.UNDISPATCHED) {
                                try { observeThreadResult(host, rt, target.id) }
                                finally { rt.readingResults.remove(target.id); rt.syncWake.trySend(Unit) }
                            }
                        }
                    }
                    val at = SystemClock.elapsedRealtime()
                    val pollDelay = rt.polls.delay(pollTargets(host, rt).filterNot { it.id in rt.readingResults }, at, foreground)
                    val discoveryDelay = minOf(if (rt.overviewReading) Long.MAX_VALUE else rt.overviewAt,
                        if (rt.loadedReading) Long.MAX_VALUE else rt.loadedAt) - at
                    // Under backlog, pace batches instead of spinning on due work.
                    val wait = minOf(pollDelay, discoveryDelay, 60_000L).coerceAtLeast(250L)
                    withTimeoutOrNull(wait) { rt.syncWake.receive() }
                }
            }
        }
    }

    private suspend fun discoverRecentResults(host: String, rt: Runtime) {
        val revision = ui(host).threadListRevision
        val version = rt.overviewVersion
        // Explicitly query non-archived sessions, regardless of the displayed page.
        val response = withTimeout(8_000) { rt.api.threads(archived = false) }
        val page = retainSettings(ui(host), response)
        if (runtimes[host] !== rt || ui(host).threadListRevision != revision || rt.overviewVersion != version) return
        page.items.forEach { rt.observedThreads[it.id] = it }
        update(host) { ws ->
            if (ws.archived) ws
            else ws.copy(threads = (page.items + ws.threads).distinctBy { it.id },
                nextThreads = if (ws.threads.isEmpty()) page.nextCursor else ws.nextThreads)
        }
        rememberProjects(host, page.items)
        // Never delete the paged cache or overwrite the archive list from a monitor.
        val changedRows = page.items.filter { rt.persistedThreads[it.id] != it }
        if (changedRows.isNotEmpty()) {
            val rows = withContext(Dispatchers.Default) { changedRows.map { ThreadRow(host, it.id, wireJson.encodeToString(it)) } }
            cacheWrites.withLock {
                if (runtimes[host] !== rt || ui(host).threadListRevision != revision || rt.overviewVersion != version) return
                dao.putThreads(rows)
            }
            if (runtimes[host] !== rt || ui(host).threadListRevision != revision || rt.overviewVersion != version) return
            changedRows.forEach { rt.persistedThreads[it.id] = it }
        }
        observeResults(host, rt, page.items)
        ui(host).selectedThread?.let { refreshGoal(host, it, rt) }
    }

    private suspend fun observeResults(host: String, rt: Runtime, summaries: List<ThreadSummary>) {
        val changed = summaries.filter { summary ->
            rt.observedThreads[summary.id] = summary
            val before = ui(host).results[summary.id]
            !summary.awaitingFirstMessage && (before == null || before.updatedAt != summary.updatedAt ||
                (summary.status == "active" && before.status != "inProgress"))
        }
        changed.forEach { rt.polls.hint(it.id, SystemClock.elapsedRealtime()) }
        if (changed.isNotEmpty()) rt.syncWake.trySend(Unit)
    }

    private suspend fun observeThreadResult(host: String, rt: Runtime, id: String) {
        val ws = ui(host)
        val permits = when {
            ws.selectedThread == id && (!ws.observing(id) || state.value.chatVisible(host, foreground)) -> rt.currentReads
            ws.results[id]?.status == "inProgress" || summary(host, id)?.status == "active" -> rt.activeReads
            else -> rt.idleReads
        }
        val queued = SystemClock.elapsedRealtime()
        permits.withPermit {
            if (runtimes[host] !== rt || !connectionActive) return@withPermit
            timing(if (permits === rt.idleReads) "status_queue_idle" else "status_queue_priority", queued)
            rt.polls.attempted(id, SystemClock.elapsedRealtime())
            val before = ui(host).results[id]
            val version = rt.statusVersions[id] ?: 0
            val revision = ui(host).threadListRevision
            var confirmed = false
            var changedStatus = false
            var canceled = false
            fun readScope() = ui(host).resultRead(id, rt.sessions.isSubscribed(id), state.value.chatVisible(host, foreground))
            try {
                val read = readScope()
                when (read) {
                    ResultRead.DEFER -> { confirmed = true; return@withPermit }
                    ResultRead.SNAPSHOT -> {
                        confirmed = refreshSnapshot(host, id, rt, polling = true)
                        return@withPermit
                    }
                    else -> Unit
                }
                // Loaded threads can include a CLI session outside the first
                // list page, and a brand-new thread with no persisted rollout.
                val summary = rt.observedThreads[id] ?: summary(host, id) ?: withTimeout(8_000) {
                    threadSummary(rt.api.read(id).obj("thread"))
                }
                val turn = withTimeout(8_000) { rt.api.latestTurnStatus(id) }
                if (runtimes[host] !== rt || ui(host).results[id] != before ||
                    (rt.statusVersions[id] ?: 0) != version || ui(host).threadListRevision != revision) return@withPermit
                if (readScope() != read) {
                    confirmed = true
                    rt.polls.hint(id, SystemClock.elapsedRealtime(), immediate = true)
                    return@withPermit
                }
                if (turn == null) {
                    // A peer can roll back the last turn without sending a completion event.
                    // Repair through the normal history lock, never attach or drain a queue here.
                    val current = ui(host)
                    if (read == ResultRead.NORMAL && rt.sessions.isSubscribed(id) && !summary.awaitingFirstMessage &&
                        (before != null || current.conversations[id]?.hasKnownTurns == true)) {
                        rt.sessions.dirty(id)
                        if (current.selectedThread == id && !current.loadingHistory) {
                            synchronizeHistory(host, id, rt, polling = true)
                            changedStatus = ui(host).results[id] != before
                        }
                    }
                    confirmed = true
                    return@withPermit
                }
                val turnId = turn.string("id")?.takeIf { it.isNotBlank() } ?: return@withPermit
                val rawStatus = turn.string("status") ?: return@withPermit
                if (rawStatus !in setOf("inProgress", "completed", "failed", "interrupted")) return@withPermit
                val status = if (read == ResultRead.STATUS_ONLY) snapshotStatus(rawStatus) else rawStatus
                confirmed = true
                val observed = summary.copy(status = if (status == "inProgress") "active" else "idle", awaitingFirstMessage = false)
                rt.observedThreads[id] = observed
                val receipt = observeResult(before, turnId, status, summary.updatedAt)
                val changed = before?.turnId != turnId || before?.status != status
                changedStatus = changed
                if (changed) { rt.overviewVersion++; rt.sessions.dirty(id) }
                update(host) { ws ->
                    val row = ws.threads.firstOrNull { it.id == id }
                    val rowChanged = row != null && (row.status != observed.status || row.awaitingFirstMessage)
                    if (receipt == before && !changed && !rowChanged) return@update ws
                    // Only update existing rows here. A metadata read does not
                    // establish whether an unknown thread belongs in archive view.
                    val conversation = ws.conversations[id]
                    ws.copy(results = ws.results + (id to receipt),
                        threads = ws.threads.map { if (it.id == id) it.copy(status = observed.status, awaitingFirstMessage = false) else it },
                        conversations = if (conversation != null && changed) ws.conversations + (id to conversation.copy(
                            activeTurn = if (status == "inProgress") turnId else null, status = status, stateRevision = conversation.stateRevision + 1)) else ws.conversations)
                }
                if (receipt != before) persistResults(host, id)
                if (read == ResultRead.STATUS_ONLY) return@withPermit
                // Full message history is fetched only for the selected session,
                // including when polling repairs a missed completion notification.
                if (ui(host).selectedThread == id && !ui(host).loadingHistory && !rt.sessions.isCurrent(id))
                    resumeThread(host, id, rt, polling = true)
                if (status == "completed" && changed) drainQueued(host, rt, id, turnId)
                if (status == "failed" || status == "interrupted") rt.localQueue.pause(id)
            } catch (e: TimeoutCancellationException) { record("result_sync_failed", "timeout") }
            catch (e: CancellationException) { canceled = true; throw e }
            catch (e: RpcException) {
                if (e.requiresReadOnlyAccess() && runtimes[host] === rt && !ui(host).observing(id)) threadProblem(host, id, e)
                else record("result_sync_failed", e.javaClass.simpleName)
            }
            catch (e: Exception) { record("result_sync_failed", e.javaClass.simpleName) }
            finally {
                // A newer push already supplied the result; do not replace its
                // fresh deadline with failure backoff from an obsolete read.
                if (!canceled && (rt.statusVersions[id] ?: 0) == version) {
                    if (confirmed) rt.polls.confirmed(id, changedStatus) else rt.polls.retry(id, SystemClock.elapsedRealtime())
                }
            }
        }
    }

    private fun persistResults(host: String, thread: String) {
        val pair = host to thread
        dirtyResults += pair
        val key = "results:${host}:${thread}"
        persistLater(key, 200) { flushResult(host, thread) }
    }

    private suspend fun flushResult(host: String, thread: String) {
        if ((host to thread) !in dirtyResults) return
        dirtyResults.flushLatest(host to thread, { ui(host).results[thread] }) { receipt ->
            if (receipt != null) resultStore.save(host, thread, receipt)
            else if (host in state.value.workspaces) resultStore.delete(host, thread)
        }
    }

    fun markResultRead(thread: String) {
        val host = state.value.activeHost ?: return
        if (!state.value.chatVisible(host, foreground) || ui(host).selectedThread != thread) return
        val receipt = ui(host).results[thread] ?: return
        if (!receipt.unread || ui(host).conversations[thread]?.items?.any { it.turnId == receipt.completedTurnId } != true) return
        update(host) { ws -> ws.copy(results = ws.results + (thread to receipt.copy(seenTurnId = receipt.completedTurnId))) }
        persistResults(host, thread)
    }

    fun showArchived(value: Boolean) {
        state.value.activeHost?.let { id ->
            update(id) { it.copy(archived = value) }
            refreshThreads(id)
        }
    }
    fun createThread(cwd: String) = viewModelScope.launch {
        val host = state.value.activeHost ?: return@launch
        val root = projectPath(cwd.trim())
        if (!root.startsWith('/') || '\n' in root || '\u0000' in root) {
            message(tr(R.string.ui_choose_a_valid_remote_project_directory_first))
            return@launch
        }
        val rt = runtimes[host]
        if (rt == null || rt.switchingAccount || ui(host).connection != ConnectionStatus.ONLINE || !rt.rpc.isConnected) {
            message(tr(R.string.ui_the_server_is_not_connected_reconnect_before))
            return@launch
        }
        if (!creatingThreads.add(host)) return@launch
        val originProject = ui(host).selectedProject
        val originThread = ui(host).selectedThread
        val originTab = state.value.tab
        update(host) { it.copy(creatingThreadCwd = root) }
        try {
            val identity = historyEpochs[host]
            val summary = rt.api.create(root).copy(awaitingFirstMessage = true)
            if (runtimes[host] !== rt || historyEpochs[host] !== identity) {
                message(tr(R.string.ui_session_created_open_it_from_the_project))
                return@launch
            }
            rt.sessions.created(summary.id)
            val createdRoot = projectPath(summary.cwd.ifBlank { root })
            rememberProjects(host, listOf(summary), listOf(createdRoot))
            update(host) { ws -> ws.copy(
                threads = listOf(summary) + ws.threads.filterNot { it.id == summary.id },
                conversations = if (summary.id in ws.conversations) ws.conversations
                    else ws.conversations + (summary.id to Conversation(summary.id)),
            ).installRestoredDraft(summary.id, Draft()) }
            // thread/start already attaches this client. A fresh thread may not have
            // persisted history yet; do not immediately resume it or read its turns.
            if (state.value.activeHost == host && state.value.tab == originTab &&
                ui(host).selectedProject == originProject && ui(host).selectedThread == originThread) {
                switchProject(host, createdRoot)
                update(host) { it.copy(selectedThread = summary.id, selectedSummary = summary,
                    archived = false, loadingHistory = false) }
                mutable.update { it.copy(tab = WorkspaceTab.SESSIONS) }
                launchStorage { app.settings.location(host, createdRoot, summary.id) }
            }
            persistSummary(host, summary)
        } catch (e: UncertainDelivery) {
            message(tr(R.string.ui_session_creation_is_unconfirmed_reconnect_and_check))
            if (runtimes[host] === rt) checkConnection(host)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            message(tr(R.string.ui_could_not_create_session , errorText(e)))
        } finally {
            creatingThreads.remove(host)
            update(host) { it.copy(creatingThreadCwd = null) }
        }
    }
    fun openThread(thread: String) {
        val host = state.value.activeHost ?: return
        mutable.update { it.copy(tab = WorkspaceTab.SESSIONS) }
        openThread(host, thread)
    }
    private fun openThread(host: String, thread: String, force: Boolean = false,
        retryWriterConflict: Boolean = false) = viewModelScope.launch {
        val opened = SystemClock.elapsedRealtime()
        val rt = runtimes[host]
        // A refresh already in progress when the write times out is not a user recheck.
        val reviewVersion = if (force && ui(host).requiresPermissionCheck(thread))
            rt?.sessions?.subscriptionVersion(thread) else null
        if (force) rt?.sessions?.dirty(thread)
        val summary = ui(host).threads.firstOrNull { it.id == thread } ?: ui(host).selectedSummary?.takeIf { it.id == thread }
        val root = summary?.cwd?.let(::projectPath) ?: ui(host).selectedProject
        if (root != ui(host).selectedProject) switchProject(host, root)
        update(host) { it.copy(selectedThread = thread, loadingHistory = runtimes[host]?.sessions?.isCurrent(thread) != true, selectedSummary = summary) }
        try {
            launchStorage { app.settings.location(host, root, thread) }
            loadCached(host, thread)
            timing("open_cache", opened)
            if (runtimes[host] !== rt || ui(host).selectedThread != thread) return@launch
            if (rt != null && rt.rpc.isConnected && ui(host).connection in setOf(ConnectionStatus.ONLINE, ConnectionStatus.ERROR)) {
                resumeThread(host, thread, rt, retryWriterConflict,
                    manualRefresh = reviewVersion == rt.sessions.subscriptionVersion(thread))
                if (runtimes[host] !== rt) return@launch
                if (ui(host).connection == ConnectionStatus.ERROR && ui(host).selectedThread == thread) {
                    retryBlocked.remove(host)
                    update(host) { it.copy(connection = ConnectionStatus.ONLINE, error = null) }
                    monitorResults(host, rt)
                }
                val selected = ui(host).selectedSummary?.takeIf { it.id == thread && it.cwd.isNotBlank() }
                if (selected != null && ui(host).selectedThread == thread) {
                    val cwd = selected.cwd
                    update(host) { it.copy(selectedProject = projectPath(cwd), filePath = it.filePath.ifBlank { cwd }) }
                    launchStorage { app.settings.lastProject(host, projectPath(cwd)) }
                }
            }
        } catch (e: Exception) {
            if (runtimes[host] === rt && (e !is CancellationException || e is TimeoutCancellationException))
                threadProblem(host, thread, e)
        } finally {
            timing("open_ready", opened)
            if (runtimes[host] === rt) update(host) { if (it.selectedThread == thread) it.copy(loadingHistory = false) else it }
        }
    }
    fun backToThreads() { state.value.activeHost?.let { id -> update(id) { it.copy(selectedThread = null, selectedSummary = null) }; launchStorage { app.settings.lastThread(id, null) } } }

    private fun attentionThreads(ws: HostWorkspace) = ws.attentionSyncingThreads +
        ws.approvals.map { it.request.threadId } + ws.pendingQuestions.map { it.request.threadId }

    private suspend fun restorePendingAttention(host: String, rt: Runtime) {
        // Requests may belong to conversations other than the one currently selected.
        for (thread in ui(host).attentionSyncingThreads) {
            if (runtimes[host] !== rt) return
            if (!ui(host).observing(thread)) resumeThread(host, thread, rt)
        }
    }

    private suspend fun attentionRestored(host: String, thread: String, rt: Runtime) {
        if (thread !in ui(host).attentionSyncingThreads) return
        rt.rpc.awaitEventsApplied()
        if (runtimes[host] === rt) update(host) { it.copy(attentionSyncingThreads = it.attentionSyncingThreads - thread) }
    }

    private suspend fun restoreSelectedThread(host: String, rt: Runtime) {
        do {
            val thread = ui(host).selectedThread ?: return
            update(host) { it.copy(loadingHistory = !rt.sessions.isCurrent(thread)) }
            try { resumeThread(host, thread, rt) }
            finally {
                if (runtimes[host] === rt) update(host) {
                    if (it.selectedThread == thread) it.copy(loadingHistory = false) else it
                }
            }
            if (runtimes[host] !== rt) return
        } while (ui(host).selectedThread != thread)
    }

    private fun summary(host: String, thread: String): ThreadSummary? =
        ui(host).threads.firstOrNull { it.id == thread } ?: ui(host).selectedSummary?.takeIf { it.id == thread }

    // Detaching an account drains earlier writes. Never reinsert a summary that
    // was waiting for the old account's cache lock when the user switched.
    private fun persistSummary(host: String, summary: ThreadSummary) {
        val epoch = historyEpochs[host]
        launchStorage {
            cacheWrites.withLock {
                if (epoch === historyEpochs[host] && host in state.value.workspaces)
                    dao.putThreads(listOf(ThreadRow(host, summary.id, wireJson.encodeToString(summary))))
            }
        }
    }

    private fun rememberSummary(host: String, summary: ThreadSummary) {
        update(host) { ws -> ws.afterSettings(summary) }
        rememberProjects(host, listOf(summary))
        persistSummary(host, summary)
    }

    private fun threadProblem(host: String, thread: String, error: Throwable) {
        val category = restoreFailure(error)
        val unavailable = category == RestoreFailure.MISSING
        val rpc = generateSequence(error) { it.cause }.take(8).filterIsInstance<RpcException>().firstOrNull()
        val writerConflict = category == RestoreFailure.WRITER
        val providerConflict = category == RestoreFailure.PROVIDER
        val readOnly = writerConflict || providerConflict
        if (!readOnly && ui(host).observing(thread)) {
            // A failed manual retry is not evidence that the session is writable.
            message(if (unavailable) errorText(error) else tr(R.string.observer_retry_failed))
            record("writer_retry_failed", error.javaClass.simpleName)
            return
        }
        val detail = tr(when (category) {
            RestoreFailure.WRITER -> R.string.observer_detail
            RestoreFailure.MISSING -> R.string.ui_thread_unavailable_detail
            RestoreFailure.NETWORK -> R.string.session_network
            RestoreFailure.SERVER -> R.string.session_server
            RestoreFailure.PROVIDER -> R.string.session_provider_missing
            RestoreFailure.PROTOCOL -> R.string.session_protocol
            RestoreFailure.OTHER -> R.string.session_unknown
        })
        // Raw errors are available on demand only in the current process.
        val diagnostic = if (rpc != null) "${rpc.method} (${rpc.code}) ${rpc.message.orEmpty().take(500)}"
            else errorText(error).take(500)
        if (readOnly) runtimes[host]?.let { rt ->
            rt.sessions.closed(thread)
            rt.historyWindow.invalidate(thread)
            rt.detailReads[thread]?.cancel()
            rt.localQueue.pause(thread)
            rt.statusVersions[thread] = (rt.statusVersions[thread] ?: 0) + 1
            rt.polls.hint(thread, SystemClock.elapsedRealtime(), immediate = true)
        }
        update(host) { ws ->
            val problem = ThreadProblem(detail, unavailable, writerConflict, diagnostic,
                recheckPermissions = ws.requiresPermissionCheck(thread) || readOnly && thread in ws.updatingPermissions,
                providerConflict = providerConflict)
            val next = ws.withStaleThread(thread).copy(threadProblems = ws.threadProblems + (thread to problem))
            if (!readOnly) next else next.copy(
                updatingPermissions = ws.updatingPermissions - thread,
                stoppingTurns = ws.stoppingTurns - thread,
                goalEditorThread = ws.goalEditorThread?.takeUnless { it == thread },
                permissionEditorThread = ws.permissionEditorThread?.takeUnless { it == thread },
                modePickerThread = ws.modePickerThread?.takeUnless { it == thread },
            )
        }
        if (readOnly) runtimes[host]?.syncWake?.trySend(Unit)
        val kind = when {
            writerConflict -> "active_writer"
            providerConflict -> "provider"
            unavailable -> "unavailable"
            else -> "request"
        }
        record("thread_restore_failed", "kind=$kind method=${rpc?.method ?: "unknown"} code=${rpc?.code ?: 0}")
    }

    private suspend fun resumeThread(host: String, thread: String, rt: Runtime, retryWriterConflict: Boolean = false,
        polling: Boolean = false, manualRefresh: Boolean = false) {
        if (runtimes[host] !== rt || rt.switchingAccount) return
        if (!ui(host).observing(thread) && !ui(host).canResumePermissions(thread, manualRefresh)) return
        val identity = historyEpochs[host]
        fun currentIdentity() = runtimes[host] === rt && historyEpochs[host] === identity && !rt.switchingAccount
        try {
            if (ui(host).conversations[thread] == null) rt.sessions.dirty(thread)
            val current = summary(host, thread)
            if (current?.archived != true) {
                rt.sessions.subscribeThread(thread, retryWriterConflict,
                    observing = { ui(host).observing(thread) },
                    onConflict = { error ->
                        if (runtimes[host] === rt) {
                            threadProblem(host, thread, error)
                            if (retryWriterConflict) message(tr(if (error.isThreadProviderConflict())
                                R.string.session_provider_missing else R.string.observer_still_busy))
                        }
                    },
                ) {
                    if (runtimes[host] !== rt || !ui(host).canResumePermissions(thread, manualRefresh)) return@subscribeThread false
                    val version = rt.sessions.subscriptionVersion(thread)
                    loadConversationCache(host, thread)
                    if (!currentIdentity() || rt.sessions.subscriptionVersion(thread) != version) return@subscribeThread false
                    val cached = ui(host).conversations[thread] ?: Conversation(thread, historyTruncated = true)
                    rt.historyWindow.startAttachment(thread, cached)
                    val proof = rt.historyWindow.beforeResume(cached)
                    if (runtimes[host] !== rt || rt.sessions.subscriptionVersion(thread) != version) return@subscribeThread false
                    val review = if (ui(host).requiresPermissionCheck(thread)) rt.permissionChanges.startReview(thread) else null
                    val resumed = review.use {
                        val snapshot = rt.api.resumeOrReadEmpty(thread)
                        if (review != null) rt.rpc.awaitEventsApplied()
                        if (!currentIdentity() || rt.sessions.subscriptionVersion(thread) != version) return@subscribeThread false
                        if (snapshot.id != thread) throw ClientStateException(ClientErrorCode.THREAD_ID_MISMATCH, "Server returned mismatched thread ID")
                        if (!ui(host).canResumePermissions(thread, manualRefresh, snapshot)) {
                            message(tr(R.string.history_permissions_incomplete))
                            return@subscribeThread false
                        }
                        if (review != null) {
                            val stable = cacheWrites.withLock {
                                rt.permissionChanges.finishReview(thread, review, current = {
                                    currentIdentity() && rt.rpc.isConnected
                                }) { pending -> app.settings.permissionCheck(host, thread, pending) }
                            }
                            if (!stable) {
                                if (currentIdentity()) message(tr(R.string.history_permissions_unconfirmed))
                                return@subscribeThread false
                            }
                            // History and queue reconciliation may fail independently. Keep
                            // their dispatch block, but accept later live policy updates.
                            update(host) { ws ->
                                val problem = ws.threadProblems.getValue(thread)
                                ws.copy(threadProblems = ws.threadProblems + (thread to problem.copy(recheckPermissions = false)))
                            }
                        }
                        snapshot
                    }
                    rt.historyWindow.resumed(thread, proof, resumed.resumeItemsRevision)
                    if (resumed.awaitingFirstMessage) rt.sessions.verifiedEmpty(thread, version)
                    rememberSummary(host, resumed)
                    !resumed.awaitingFirstMessage
                }
                if (!currentIdentity()) return
                if (ui(host).observing(thread)) {
                    if (!retryWriterConflict || !rt.sessions.isSubscribed(thread)) {
                        if (!rt.sessions.isSubscribed(thread) && ui(host).selectedThread == thread && state.value.chatVisible(host, foreground)) {
                            refreshSnapshot(host, thread, rt)
                        }
                        return
                    }
                    // Only a successful explicit subscription, never a history read, restores access.
                    update(host) { it.copy(threadProblems = it.threadProblems - thread) }
                }
                val firstInput = summary(host, thread)?.awaitingFirstMessage == true
                if (!rt.sessions.canSend(thread, rt.sessions.subscriptionVersion(thread), firstInput)) return
                if (firstInput) {
                    rt.historyWindow.invalidate(thread)
                    update(host) { it.copy(threadProblems = it.threadProblems - thread, staleHistory = it.staleHistory - thread) }
                    attentionRestored(host, thread, rt)
                    return
                }
            } else {
                if (ui(host).observing(thread)) {
                    refreshSnapshot(host, thread, rt)
                    return
                }
                rt.sessions.dirty(thread) // Archived threads have no live subscription.
            }
            val version = rt.sessions.subscriptionVersion(thread)
            fun attached() = currentIdentity() && !ui(host).observing(thread) &&
                rt.sessions.subscriptionVersion(thread) == version &&
                (current?.archived == true || rt.sessions.isSubscribed(thread))
            synchronizeHistory(host, thread, rt, polling = polling)
            if (!attached()) return
            if (current?.archived != true) {
                syncRemoteQueue(host, rt, thread)
                if (!attached()) return
                rt.scope.launch { refreshGoal(host, thread, rt) }
            }
            attentionRestored(host, thread, rt)
            if (attached() && !ui(host).requiresPermissionCheck(thread))
                update(host) { it.copy(threadProblems = it.threadProblems - thread) }
        } catch (e: ThreadUnavailable) {
            attentionRestored(host, thread, rt)
            if (currentIdentity()) threadProblem(host, thread, e)
        } catch (e: RpcException) {
            // A rejected thread lookup does not invalidate the healthy server
            // connection. Keep the failure scoped to this conversation.
            if (currentIdentity()) threadProblem(host, thread, e)
        }
    }

    /** No subscription, queue or goal requests for an occupied thread. Keep the last readable body on errors. */
    private suspend fun refreshSnapshot(host: String, thread: String, rt: Runtime, polling: Boolean = false): Boolean {
        if (!ui(host).observing(thread)) return false
        val subscription = rt.sessions.subscriptionVersion(thread)
        val identity = historyEpochs[host]
        val failure = try {
            synchronizeHistory(host, thread, rt, observing = true, polling = polling)
            null
        } catch (e: TimeoutCancellationException) { e }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { e }
        if (runtimes[host] !== rt || rt.switchingAccount || historyEpochs[host] !== identity ||
            rt.sessions.isSubscribed(thread) || rt.sessions.subscriptionVersion(thread) != subscription) return false
        // A preceding poll may have changed the error message while this request waited for the history lock.
        val problem = ui(host).threadProblems[thread]?.takeIf { it.readOnly } ?: return false
        val detail = tr(when {
            failure != null -> R.string.observer_sync_failed
            problem.providerConflict -> R.string.session_provider_missing
            else -> R.string.observer_detail
        })
        val diagnostic = problem.diagnostic.substringBefore("\n") + (failure?.let { "\n" + errorText(it).take(320) } ?: "")
        val updated = problem.copy(detail = detail, syncFailed = failure != null, diagnostic = diagnostic)
        if (updated != problem || failure != null) update(host) {
            (if (failure != null) it.withStaleThread(thread) else it).copy(threadProblems = it.threadProblems + (thread to updated))
        }
        if (failure != null) {
            record("snapshot_failed", failure.javaClass.simpleName)
            if (!polling) rt.polls.retry(thread, SystemClock.elapsedRealtime())
        }
        rt.syncWake.trySend(Unit)
        return failure == null
    }

    fun retryThreadWrite() {
        val host = state.value.activeHost ?: return
        val ws = ui(host)
        val thread = ws.selectedThread ?: return
        if (ws.observing(thread) && ws.connection == ConnectionStatus.ONLINE && !ws.loadingHistory &&
            thread !in ws.historySyncingThreads && summary(host, thread)?.archived != true) {
            openThread(host, thread, force = true, retryWriterConflict = true)
        }
    }

    fun removeEmptyRecord(thread: String) = launchStorage {
        val host = state.value.activeHost ?: return@launchStorage
        val epoch = historyEpochs[host]
        cacheWrites.withLock {
            if (epoch !== historyEpochs[host] || !canRemoveEmptyRecord(ui(host), thread)) return@launchStorage
            val original = summary(host, thread)
            val key = draftAddress(host, thread) ?: return@launchStorage
            // Read persisted data conservatively. A failed read/parse is not evidence
            // that a record is empty. Do not touch populated drafts or history.
            val empty = runCatching {
                val scope = requireNotNull(profileScope(host))
                val emptyHistory = historyStore.isEmpty(scope, thread)
                val draft = localDrafts.staged(key)
                    ?: dao.draft(host, thread, key.owner)?.let { wireJson.decodeFromString<Draft>(it.json) } ?: Draft()
                emptyHistory && draft.lastSubmission == null && draft.edit == null && draft.asyncQuestions == null &&
                    draft.text.isEmpty() && draft.attachments.isEmpty() && draft.delivery == "draft" && draft.pendingId == null && draft.queued.isEmpty()
            }.getOrElse { error ->
                if (error is CancellationException) throw error
                message(tr(R.string.ui_cannot_verify_that_the_local_record_is))
                return@launchStorage
            }
            if (epoch !== historyEpochs[host]) return@launchStorage
            if (!empty || !canRemoveEmptyRecord(ui(host), thread)) {
                message(tr(R.string.ui_this_session_still_has_local_content_its))
                return@launchStorage
            }
            dao.deleteThread(host, thread)
            suspend fun stillEmpty(): Boolean {
                if (epoch !== historyEpochs[host]) return false
                if (canRemoveEmptyRecord(ui(host), thread)) return true
                original?.let { dao.putThreads(listOf(ThreadRow(host, thread, wireJson.encodeToString(it)))) }
                return false
            }
            if (!stillEmpty()) return@launchStorage
            resultStore.delete(host, thread)
            if (!stillEmpty()) return@launchStorage
            draftWrites.withLock {
                if (!stillEmpty()) return@launchStorage
                dao.deleteDraft(host, thread, key.owner)
            }
            if (!stillEmpty()) return@launchStorage
            dirtyResults.remove(host to thread)
            localDrafts.discard(key)
            val selected = ui(host).selectedThread == thread
            update(host) { ws -> ws.copy(threads = ws.threads.filterNot { it.id == thread },
                selectedThread = if (selected) null else ws.selectedThread,
                selectedSummary = if (selected) null else ws.selectedSummary,
                results = ws.results - thread, drafts = ws.drafts - thread,
                threadProblems = ws.threadProblems - thread, threadListRevision = ws.threadListRevision + 1) }
            app.settings.clearLastThreadIf(host, thread)
        }
        message(tr(R.string.ui_empty_local_record_removed))
    }

    private fun profileScope(host: String): ConversationScope? =
        state.value.profiles.firstOrNull { it.id == host }?.let { ConversationScope.forProfile(it, null) }

    private fun readableScope(host: String): ConversationScope? {
        if (host in revokedHistory) return null
        val rt = runtimes[host]
        if (rt != null && !rt.allowOfflineHistory) return rt.historyScope
        return profileScope(host)
    }

    /** Authoritative history stays available even if Room or the local Keystore is temporarily unavailable. */
    private suspend fun loadConversationCache(host: String, thread: String) = cacheWrites.withLock {
        if (ui(host).conversations[thread]?.baselineLoaded == true) return@withLock
        val generation = historyEpochs[host]
        val scope = readableScope(host)
        var readFailed = false
        val saved = try { scope?.let { historyStore.load(it, thread) } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            readFailed = true
            record("cache_read_failed", e.javaClass.simpleName)
            null
        }
        if (generation != historyEpochs[host] || host !in state.value.workspaces || readableScope(host) != scope)
            return@withLock
        saved?.activeScope?.let { activeHistory[host] = it }
        if (saved != null && !saved.legacy) savedConversations[host to thread] = saved.conversation
        // A background subscription may rehydrate a previously evicted, known baseline.
        val continuous = !readFailed && saved?.activeScope != null && runtimes[host]?.let { rt ->
            rt.historyScope == saved.activeScope && rt.sessions.isSubscribed(thread) &&
                rt.historyWindow.sameGeneration(thread, rt.sessions.subscriptionVersion(thread))
        } == true
        val baseline = saved?.conversation?.let(Timeline::normalized) ?: Conversation(thread, historyTruncated = true)
        val position = saved?.position?.let { ReadingAnchor(it.itemKey, it.offset, it.turnId) }
        update(host) { ws ->
            if (ws.conversations[thread]?.baselineLoaded == true) ws
            else ws.copy(conversations = ws.conversations + (thread to baseline),
                staleHistory = if (readFailed || !continuous && saved != null) ws.staleHistory + thread else ws.staleHistory,
                lastHistorySync = if (saved == null || saved.legacy) ws.lastHistorySync else ws.lastHistorySync + (thread to saved.savedAt),
                readingAnchors = if (position == null) ws.readingAnchors else ws.readingAnchors + (thread to position))
        }
    }

    /** Called on scroll idle. The debounced disk operation owns the original account binding. */
    internal fun rememberReading(host: String, thread: String, anchor: ReadingAnchor?) {
        val ws = ui(host)
        if (ws.conversations[thread]?.baselineLoaded != true || ws.readingAnchors[thread] == anchor) return
        if (anchor != null && (anchor.itemKey.length !in 1..4096 || anchor.offset < 0 || (anchor.turnId?.length ?: 0) > 1024)) return
        update(host) { it.copy(readingAnchors = if (anchor == null) it.readingAnchors - thread
            else it.readingAnchors + (thread to anchor)) }
        val scope = activeHistory[host] ?: return
        val generation = historyEpochs[host]
        persistLater("position:$host:$thread", 260) {
            cacheWrites.withLock {
                if (generation == historyEpochs[host] && activeHistory[host] == scope)
                    historyStore.savePosition(scope, thread, anchor?.let { ReadingPosition(it.itemKey, it.offset, it.turnId) })
            }
        }
    }

    /** Called under cacheWrites so a saved owner cannot race activation on reconnect. */
    private suspend fun draftAddress(host: String, thread: String): DraftAddress? {
        if (host in revokedHistory) return null
        localDrafts.address(host, thread)?.let { return it }
        val scope = profileScope(host) ?: return null
        val owner = scope.offlineDraftOwner(dao.historySource(host)) ?: return null
        return DraftAddress(host, thread, owner)
    }

    private suspend fun loadLocalDraft(host: String, thread: String) {
        val epoch = historyEpochs[host]
        fun current() = host in state.value.workspaces && epoch === historyEpochs[host] && host !in revokedHistory
        cacheWrites.withLock {
            if (!current() || thread in ui(host).drafts) return@withLock
            val restored = try {
                val key = draftAddress(host, thread) ?: return@withLock
                if (!current()) return@withLock
                localDrafts.attach(host, key.owner)
                val pending = localDrafts.staged(key)
                if (pending != null) pending.restored() else {
                    val json = dao.draft(host, thread, key.owner)?.json
                    withContext(Dispatchers.Default) { restoreStoredDraft(json) }
                }
            } catch (e: android.database.SQLException) {
                storageFailed(e)
                null
            } catch (e: java.io.IOException) {
                storageFailed(e)
                null
            }
            if (current()) update(host) { it.installRestoredDraft(thread, restored) }
        }
    }

    fun retryLocalDraft() {
        val host = state.value.activeHost ?: return
        val thread = ui(host).selectedThread ?: return
        if (thread !in ui(host).draftReadFailures) return
        launchStorage {
            loadLocalDraft(host, thread)
            if (state.value.activeHost == host && ui(host).selectedThread == thread && thread in ui(host).draftReadFailures) {
                message(tr(R.string.ui_local_draft_unreadable))
            }
        }
    }

    private suspend fun loadCached(host: String, thread: String) {
        // Unblock editing first, even for a conversation with a very large cached timeline.
        loadLocalDraft(host, thread)
        loadConversationCache(host, thread)
    }

    private suspend fun synchronizeHistory(
        host: String, thread: String, rt: Runtime, more: Boolean = false, observing: Boolean = false,
        polling: Boolean = false, full: Boolean = false,
    ) {
        if (!observing && summary(host, thread)?.awaitingFirstMessage == true) return
        val subscription = rt.sessions.subscriptionVersion(thread)
        val generation = historyEpochs[host]
        fun currentAccess() = runtimes[host] === rt && rt.sessions.subscriptionVersion(thread) == subscription &&
            !rt.switchingAccount && ui(host).observing(thread) == observing &&
            (if (observing) !rt.sessions.isSubscribed(thread)
             else rt.sessions.isSubscribed(thread) || summary(host, thread)?.archived == true) &&
            historyEpochs[host] == generation
        if (!currentAccess()) return
        val showProgress = !polling && !more
        if (showProgress) {
            rt.historyReaders[thread] = (rt.historyReaders[thread] ?: 0) + 1
            update(host) { it.copy(historySyncingThreads = it.historySyncingThreads + thread) }
        }
        var recoverDetails: String? = null
        try {
            rt.sessions.history(thread, more, observing) {
                if (!currentAccess()) return@history false
                val started = SystemClock.elapsedRealtime()
                loadConversationCache(host, thread)
                if (!currentAccess()) return@history false
                val current = ui(host).conversations[thread] ?: Conversation(thread, baselineLoaded = false)
                val reset = !rt.historyWindow.sameGeneration(thread, subscription) ||
                    thread in ui(host).staleHistory
                val append = more && !reset && current.baselineLoaded && !current.historyTruncated
                // Older reads must never turn an unverified cursor into a new latest-page baseline.
                if (more && (!append || current.nextCursor == null)) return@history false
                val beforeReceipt = ui(host).results[thread]
                val position = if (reset && ui(host).selectedThread == thread) ui(host).readingAnchors[thread]?.turnId else null
                val response = rt.historyWindow.read(current, append, observing, polling, full, position, reset = reset)
                rt.rpc.awaitEventsApplied()
                if (!currentAccess()) return@history false
                val page = response.body
                val baseline = if (reset) rt.historyWindow.baseline(thread, current) else current
                fun reconcile(live: Conversation) = if (append) Timeline.older(live, page)
                    else response.refresh(baseline, live, reset)
                val atBarrier = ui(host).conversations[thread] ?: current
                val prepared = withContext(Dispatchers.Default) { reconcile(atBarrier) }
                if (!currentAccess()) return@history false
                val latest = page.historyTurns.lastOrNull()
                val now = System.currentTimeMillis()
                update(host) { ws ->
                    // Later deltas, completions and approvals may already have arrived during parsing.
                    val live = ws.conversations[thread] ?: current
                    val merged = if (live === atBarrier) prepared else reconcile(live)
                    val accept = !append && ws.results[thread] == beforeReceipt
                    val empty = accept && latest == null && merged.historyTurns.isEmpty() &&
                        merged.items.isEmpty() && merged.activeTurn == null
                    val results = when {
                        empty -> ws.results - thread
                        accept && latest != null -> ws.results + (thread to observeResult(beforeReceipt, latest.id,
                            if (observing) snapshotStatus(latest.status) else latest.status,
                            ws.threads.firstOrNull { it.id == thread }?.updatedAt ?: 0))
                        else -> ws.results
                    }
                    ws.copy(conversations = ws.conversations + (thread to merged), results = results,
                        contextUsage = if (empty) ws.contextUsage - thread else ws.contextUsage,
                        lastHistorySync = if (append) ws.lastHistorySync else ws.lastHistorySync + (thread to now),
                        staleHistory = if (append) ws.staleHistory else ws.staleHistory - thread)
                }
                rt.historyWindow.applied(thread, subscription)
                if (response.verified) syncTimings.increment("history_header_reuse")
                if (polling && ui(host).conversations[thread] == current && ui(host).results[thread] == beforeReceipt)
                    return@history true
                if (!append) {
                    rt.polls.pushed(thread, SystemClock.elapsedRealtime())
                    persistResults(host, thread)
                    // Recover just one recent detail page; continue on explicit demand. Never make
                    // history errors, review prompts or a blocked turn wait for the rest of the log.
                    recoverDetails = response.recoverDetails(polling)
                }
                persistConversation(host, thread, immediate = !append && page.activeTurn == null)
                timing(if (append) "history_older" else "history_latest", started)
                true
            }
        } finally {
            if (showProgress && runtimes[host] === rt) {
                val left = (rt.historyReaders[thread] ?: 1) - 1
                if (left == 0) {
                    rt.historyReaders.remove(thread)
                    update(host) { it.copy(historySyncingThreads = it.historySyncingThreads - thread) }
                } else rt.historyReaders[thread] = left
            }
        }
        if (!currentAccess() || ui(host).selectedThread != thread || !state.value.chatVisible(host, foreground)) return
        val current = ui(host).conversations[thread] ?: return
        val recovery = recoverDetails
        val request = when {
            recovery != null -> current.detailRequest(recovery) as? DetailRequest.Items
            polling && observing && rt.detailReads[thread]?.isActive != true ->
                rt.savedDetails.next(current, SystemClock.elapsedRealtime())
            else -> null
        }
        if (request != null && request.cursor == null) readHistory(host, thread, request, automatic = true)
    }

    private suspend fun readDetailPage(host: String, thread: String, rt: Runtime, request: DetailRequest,
        automatic: Boolean, valid: () -> Boolean): Boolean {
        var applied = false
        rt.sessions.history(thread, more = true) {
            if (!valid()) return@history false
            val current = ui(host).conversations[thread] ?: return@history false
            val check = when (request) {
                is DetailRequest.Items -> if (request.savedCheck) current.savedCheck()
                    else current.detailRequest(request.turn, defer = request.defer)
                is DetailRequest.Output -> current.detailRequest(request.turn, request.item)
            }
            if (check != request) return@history false
            val response = rt.api.readDetail(current, request, automatic)
            rt.rpc.awaitEventsApplied()
            if (!valid()) return@history false
            val live = ui(host).conversations[thread] ?: return@history false
            val prepared = withContext(Dispatchers.Default) { request.merge(current, live, response) }
            if (!valid()) return@history false
            val latest = ui(host).conversations[thread] ?: return@history false
            val after = if (latest === live) prepared else request.merge(current, latest, response)
            if (after == latest) return@history false
            update(host) { it.copy(conversations = it.conversations + (thread to after)) }
            persistConversation(host, thread)
            applied = true
            true
        }
        return applied
    }

    /** One owner per thread. A user can cancel a large download between pages or during an RPC. */
    private fun readHistory(
        host: String, thread: String, request: DetailRequest? = null, full: Boolean = false, automatic: Boolean = false,
        locate: ReadingAnchor? = null,
    ) {
        val rt = runtimes[host] ?: return
        val subscription = rt.sessions.subscriptionVersion(thread)
        val generation = historyEpochs[host]
        val observer = ui(host).observing(thread)
        fun valid(): Boolean {
            val ws = ui(host)
            return runtimes[host] === rt && ws.connection == ConnectionStatus.ONLINE && rt.rpc.isConnected &&
                state.value.chatVisible(host, foreground) && ws.selectedThread == thread && thread !in ws.staleHistory &&
                (locate == null || ws.readingAnchors[thread] == locate) &&
                generation == historyEpochs[host] && observer == ws.observing(thread) &&
                subscription == rt.sessions.subscriptionVersion(thread) && rt.historyWindow.sameGeneration(thread, subscription)
        }
        if (!valid()) return
        val running = rt.detailReads[thread]
        if (running?.isActive == true) {
            if (automatic || running !== rt.savedCheck) return
            running.cancel() // Reader actions take precedence over a background detail check.
        }
        val silent = request is DetailRequest.Items && request.savedCheck
        val job = rt.scope.launch(start = CoroutineStart.LAZY) {
            try {
                val seen = mutableSetOf<DetailRequest>()
                val cursors = mutableSetOf<String>()
                while (isActive && valid()) {
                    val current = ui(host).conversations[thread] ?: break
                    if (locate != null && current.historyTurns.any { it.id == locate.turnId }) break
                    val next = if (full) current.nextDetail() else request
                    if (next == null && current.nextCursor == null) {
                        if (locate != null) message(tr(R.string.history_anchor_gone))
                        break
                    }
                    if (full || locate != null) {
                        val withinBudget = withContext(Dispatchers.Default) {
                            current.withinBulkBudget(java.lang.Runtime.getRuntime().maxMemory())
                        }
                        if (!valid()) break
                        if (!withinBudget) {
                            message(tr(R.string.history_bulk_limit))
                            break
                        }
                    }
                    if (!silent) update(host) { ws -> ws.copy(loadingDetails = ws.loadingDetails + (thread to next?.turn.orEmpty()),
                        loadingFullHistory = if (full) ws.loadingFullHistory + thread else ws.loadingFullHistory) }
                    if (next != null) {
                        check(seen.add(next)) { "Repeated detail cursor" }
                        if (!readDetailPage(host, thread, rt, next, automatic, ::valid)) break
                    } else {
                        val cursor = current.nextCursor ?: break
                        check(cursors.add(cursor)) { "Repeated history cursor" }
                        synchronizeHistory(host, thread, rt, more = true, observing = observer, full = full)
                        if (ui(host).conversations[thread]?.nextCursor == cursor) break
                    }
                    if (!full && locate == null) break
                    yield()
                }
            } catch (e: Exception) {
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                if (valid()) {
                    if (silent && e is RpcException && e.code == -32601) rt.savedDetails.unsupported()
                    record("history_detail_failed", e.javaClass.simpleName)
                    if (!automatic) message(tr(R.string.history_read_failed))
                    if (e is TimeoutCancellationException) checkConnection(host)
                }
            } finally {
                if (rt.savedCheck === currentCoroutineContext()[Job]) rt.savedCheck = null
                if (rt.detailReads[thread] === currentCoroutineContext()[Job]) {
                    rt.detailReads.remove(thread)
                    if (!silent && runtimes[host] === rt) update(host) {
                        it.copy(loadingDetails = it.loadingDetails - thread, loadingFullHistory = it.loadingFullHistory - thread)
                    }
                }
            }
        }
        if (silent) rt.savedCheck = job
        rt.detailReads[thread] = job
        job.start()
    }

    internal fun loadTurnDetails(turn: String, item: String? = null) {
        val host = state.value.activeHost ?: return
        val thread = ui(host).selectedThread ?: return
        val request = ui(host).conversations[thread]?.detailRequest(turn, item) ?: return
        readHistory(host, thread, request)
    }

    internal fun locateReadingPosition() {
        val host = state.value.activeHost ?: return
        val thread = ui(host).selectedThread ?: return
        val anchor = ui(host).readingAnchors[thread]?.takeIf { !it.turnId.isNullOrBlank() } ?: return
        readHistory(host, thread, locate = anchor)
    }

    fun loadOlder(full: Boolean = false) {
        val host = state.value.activeHost ?: return
        val thread = ui(host).selectedThread ?: return
        readHistory(host, thread, full = full)
    }

    internal fun cancelHistoryLoad() {
        val host = state.value.activeHost ?: return
        runtimes[host]?.detailReads?.get(ui(host).selectedThread)?.cancel()
    }

    fun refreshConversation() {
        val host = state.value.activeHost ?: return
        ui(host).selectedThread?.let { openThread(host, it, force = true) }
    }

    // Check the live workspace at dispatch, including after draft persistence, queue or file I/O.
    private suspend fun <T> writeThread(host: String, thread: String, rt: Runtime,
        subscription: Long? = null, firstMessage: Boolean = false, write: suspend () -> T): T {
        check(runtimes[host] === rt && rt.rpc.isConnected && !rt.switchingAccount) {
            tr(R.string.ui_restore_this_session_before_sending_your_draft)
        }
        ui(host).threadProblems[thread]?.takeIf { it.readOnly }?.let { error(it.detail) }
        if (subscription != null) check(thread !in ui(host).staleHistory && thread !in ui(host).updatingPermissions &&
            rt.sessions.canSend(thread, subscription, firstMessage && summary(host, thread)?.awaitingFirstMessage == true)) {
            tr(R.string.ui_restore_this_session_before_sending_your_draft)
        }
        return try { write() } catch (e: RpcException) {
            if (runtimes[host] === rt && e.requiresReadOnlyAccess() &&
                (subscription == null || subscription == rt.sessions.subscriptionVersion(thread))) {
                threadProblem(host, thread, e)
            }
            throw e
        }
    }

    fun rename(thread: String, name: String) = perform { host, rt ->
        writeThread(host, thread, rt) { rt.api.rename(thread, name) }
        refreshThreads(host)
    }
    fun archive(thread: String, value: Boolean, host: String? = state.value.activeHost, allowUndo: Boolean = false,
        restoreSummary: ThreadSummary? = null) = perform(host) { id, rt ->
        if (thread in ui(id).archivingThreads || thread in ui(id).updatingPermissions || ui(id).observing(thread)) return@perform
        val epoch = historyEpochs[id]
        val original = summary(id, thread) ?: restoreSummary
        if (value && (original?.status == "active" || ui(id).results[thread]?.status == "inProgress" ||
                ui(id).conversations[thread]?.activeTurn != null || ui(id).approvals.any { it.request.threadId == thread } ||
                ui(id).pendingQuestions.any { it.request.threadId == thread })) {
            message(tr(R.string.ui_this_session_is_running_or_waiting_for))
            return@perform
        }
        update(id) { it.copy(archivingThreads = it.archivingThreads + thread) }
        try {
            writeThread(id, thread, rt) { rt.api.archive(thread, value) }
            if (runtimes[id] !== rt || epoch !== historyEpochs[id]) return@perform
            rt.sessions.closed(thread)
            // Only remove after acknowledgement; invalidate older list snapshots.
            update(id) { ws -> ws.copy(threads = ws.threads.filterNot { it.id == thread } +
                if (ws.archived == value) listOfNotNull(original?.copy(archived = value)) else emptyList(),
                threadListRevision = ws.threadListRevision + 1,
                selectedThread = if (ws.selectedThread == thread) null else ws.selectedThread,
                selectedSummary = if (ws.selectedThread == thread) null else ws.selectedSummary) }
            if (value && allowUndo && original != null) mutable.update {
                it.copy(archiveUndo = ArchiveUndo(id, original))
            }
            original?.let { persistSummary(id, it.copy(archived = value)) }
            launchStorage {
                cacheWrites.withLock {
                    if (epoch === historyEpochs[id]) app.settings.clearLastThreadIf(id, thread)
                }
            }
            refreshThreads(id, background = true)
        } finally {
            if (epoch === historyEpochs[id]) update(id) { it.copy(archivingThreads = it.archivingThreads - thread) }
        }
    }
    fun dismissArchiveUndo(token: String) {
        mutable.update { if (it.archiveUndo?.token == token) it.copy(archiveUndo = null) else it }
    }
    fun undoArchive(undo: ArchiveUndo) {
        if (state.value.archiveUndo != undo) return
        dismissArchiveUndo(undo.token)
        if (ui(undo.host).connection != ConnectionStatus.ONLINE) {
            message(tr(R.string.ui_the_original_server_is_disconnected_reconnect_and))
            return
        }
        archive(undo.thread, false, host = undo.host, restoreSummary = undo.summary)
    }
    private suspend fun refreshGoal(host: String, thread: String, rt: Runtime) {
        if (runtimes[host] !== rt || ui(host).observing(thread) || ui(host).goalSupported == false || thread in ui(host).goalBusy) return
        val version = rt.goalVersion
        try {
            val goal = withTimeout(8_000) { rt.api.goal(thread) }
            if (runtimes[host] === rt && !ui(host).observing(thread) && rt.goalVersion == version) update(host) {
                it.copy(goalSupported = true, goals = if (goal == null) it.goals - thread else it.goals + (thread to goal))
            }
        } catch (e: RpcException) {
            if (runtimes[host] === rt && e.requiresReadOnlyAccess()) threadProblem(host, thread, e)
            else if (runtimes[host] === rt && e.code == -32601) update(host) { it.copy(goalSupported = false) }
        } catch (e: TimeoutCancellationException) { record("goal_sync_failed", "timeout") }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { record("goal_sync_failed", e.javaClass.simpleName) }
    }
    fun executePlan() = perform { host, rt ->
        val thread = ui(host).selectedThread ?: return@perform
        if (ui(host).observing(thread) || thread in ui(host).updatingPermissions) return@perform
        val draft = ui(host).drafts[thread] ?: return@perform
        if (draft.mode != "plan" || draft.edit != null || draft.delivery != "draft" ||
            draft.text.isNotBlank() || draft.attachments.isNotEmpty() || ui(host).conversations[thread]?.activeTurn != null) return@perform
        val conversation = ui(host).conversations[thread] ?: return@perform
        val latestTurn = conversation.items.lastOrNull()?.turnId
        if (ui(host).results[thread]?.status != "completed" || conversation.items.none {
            it.turnId == latestTurn && it.kind == "plan" && it.complete
        }) return@perform
        if ("default" !in ui(host).collaborationModes) { message(tr(R.string.ui_mode_unavailable)); return@perform }
        updateDraft(host, thread) { it.copy(mode = "default", text = tr(R.string.ui_plan_execute_prompt)) }
        sendInput(host, rt, thread, edited = false)
    }
    fun showModePicker(show: Boolean = true) {
        val host = state.value.activeHost ?: return
        update(host) { it.copy(modePickerThread = if (show) it.selectedThread else null) }
    }
    fun selectMode(mode: String) {
        val host = state.value.activeHost ?: return
        val thread = ui(host).selectedThread ?: return
        if (mode !in ui(host).collaborationModes) { message(tr(R.string.ui_mode_unavailable)); return }
        updateMessageInput(host, thread, ui(host).drafts[thread]?.edit?.id) { it.copy(mode = mode) }
    }
    fun showGoalEditor(show: Boolean = true) {
        val host = state.value.activeHost ?: return
        update(host) { it.copy(goalEditorThread = if (show) it.selectedThread else null) }
        if (show) {
            val thread = ui(host).selectedThread ?: return
            val rt = runtimes[host] ?: return
            viewModelScope.launch { refreshGoal(host, thread, rt) }
        }
    }
    fun changeGoal(thread: String, objective: String? = null, status: String? = null, clear: Boolean = false, budget: Long? = null) = perform { host, rt ->
        val ws = ui(host)
        if (!ws.canEditSession(thread, summary(host, thread)?.archived != false) || thread in ws.goalBusy) return@perform
        val subscription = rt.sessions.subscriptionVersion(thread)
        if (ws.goalSupported != true) { message(tr(R.string.ui_goal_unavailable)); return@perform }
        if (objective != null && objective.isBlank()) return@perform
        val originalText = ws.drafts[thread]?.text
        rt.goalVersion++
        update(host) { it.copy(goalBusy = it.goalBusy + thread) }
        try {
            val version = rt.goalVersion
            val goal = writeThread(host, thread, rt, subscription) {
                if (clear) { rt.api.clearGoal(thread); null } else rt.api.setGoal(thread, objective, status, budget)
            }
            if (runtimes[host] === rt) update(host) { it.copy(
                goals = if (rt.goalVersion != version) it.goals else if (goal == null) it.goals - thread else it.goals + (thread to goal),
                goalEditorThread = null) }
            if (runtimes[host] === rt && objective != null && originalText != null && sessionCommand(originalText)?.name == "/goal") {
                updateDraft(host, thread) { if (it.text == originalText) it.copy(text = "") else it }
            }
        } finally {
            if (runtimes[host] === rt) {
                rt.goalVersion++
                update(host) { it.copy(goalBusy = it.goalBusy - thread) }
                refreshGoal(host, thread, rt)
            }
        }
    }

    fun selectModel(model: String?) {
        val host = state.value.activeHost ?: return
        val thread = ui(host).selectedThread ?: return
        if (model != null && ui(host).modelOptions.none { it.id == model }) return
        updateMessageInput(host, thread, ui(host).drafts[thread]?.edit?.id) { it.selectingModel(model) }
    }
    fun selectEffort(effort: String?) {
        val host = state.value.activeHost ?: return
        val thread = ui(host).selectedThread ?: return
        val draft = ui(host).drafts[thread] ?: Draft()
        val input = draft.edit?.input ?: draft.input()
        val settings = input.copy(effort = effort).resolveSettings(ui(host).modelOptions, summary(host, thread))
        if (!settings.supported) return
        updateMessageInput(host, thread, draft.edit?.id) { it.copy(effort = effort) }
    }
    fun showPermissionEditor(show: Boolean = true) {
        val host = state.value.activeHost ?: return
        update(host) { it.copy(permissionEditorThread = if (show) it.selectedThread else null) }
    }
    fun applyPermissions(approval: String, sandbox: String) = perform { host, rt ->
        val thread = ui(host).selectedThread ?: return@perform
        if (!ui(host).canEditSession(thread, summary(host, thread)?.archived != false)) return@perform
        val subscription = rt.sessions.subscriptionVersion(thread)
        val useRequestedPolicy = writeThread(host, thread, rt, subscription) {
            rt.permissionChanges.submit(thread, current = { runtimes[host] === rt },
                update = { change -> update(host, change) }, unconfirmed = tr(R.string.history_permissions_unconfirmed),
                readyToWrite = {
                    val ws = ui(host)
                    rt.rpc.isConnected && !rt.switchingAccount && ws.connection == ConnectionStatus.ONLINE &&
                        thread !in ws.staleHistory && thread !in ws.threadProblems && thread in ws.updatingPermissions
                },
                checkpoint = { pending ->
                    cacheWrites.withLock {
                        if (runtimes[host] === rt && rt.sessions.subscriptionVersion(thread) == subscription)
                            app.settings.permissionCheck(host, thread, pending)
                    }
                },
                invalidateHistory = {
                    rt.historyWindow.invalidate(thread)
                    rt.detailReads[thread]?.cancel()
                    summary(host, thread)?.let { rememberSummary(host, it) }
                }) {
                rt.api.updatePermissions(thread, approval, sandbox)
            }
        }
        if (useRequestedPolicy) summary(host, thread)?.let {
            rememberSummary(host, it.copy(approvalPolicy = approval, sandboxPolicy = sandbox))
        }
    }
    fun reloadModels() = perform { host, rt ->
        val models = rt.api.models()
        if (runtimes[host] === rt) update(host) { it.copy(modelOptions = models, models = models.map { model -> model.id to model.name }) }
    }

    private fun updateDraft(host: String, thread: String, block: (Draft) -> Draft) {
        if (thread !in ui(host).drafts) return
        update(host) { ws ->
            val current = ws.drafts[thread] ?: return@update ws
            ws.copy(drafts = ws.drafts + (thread to block(current)))
        }
        persistDraft(host, thread)
    }
    fun draftText(value: String) { val s = state.value; val host = s.activeHost ?: return; val thread = s.workspace.selectedThread ?: return
        updateMessageInput(host, thread, s.draft.edit?.id) { it.copy(text = value) }
    }
    internal fun editInterruptedInput(target: ComposerTarget?, itemKey: String): Boolean {
        if (target == null) return false
        val current = state.value
        val item = current.interruptedPrompt(target, itemKey) ?: return false
        val input = inputForInterruptedMessage(current.workspace, target.thread, item)
        return beginRevision(target, InterruptedInputEdit(UUID.randomUUID().toString(), item.turnId, item.id, input))
    }

    internal fun recoverInterruptedInput(target: ComposerTarget?, expected: SubmittedInput): Boolean {
        if (target == null) return false
        val saved = state.value.recoverableSubmission(target, expected) ?: return false
        return beginRevision(target, InterruptedInputEdit(UUID.randomUUID().toString(), saved.turnId, null,
            saved.input, localSubmissionId = saved.clientMessageId))
    }

    private fun beginRevision(target: ComposerTarget, edit: InterruptedInputEdit): Boolean {
        updateDraft(target.host, target.thread) { it.copy(edit = edit) }
        return state.value.draft.edit?.id == edit.id
    }

    fun cancelInterruptedEdit() {
        val s = state.value; val host = s.activeHost ?: return; val thread = s.workspace.selectedThread ?: return
        val edit = s.draft.edit?.takeIf { it.delivery == "draft" } ?: return
        edit.input.attachments.forEach { uploads.cancel(it.id) }
        updateDraft(host, thread) { if (it.edit?.id == edit.id) it.copy(edit = null) else it }
    }

    /** Capture the edit id before asynchronous uploads so late results cannot enter another draft. */
    private fun updateMessageInput(host: String, thread: String, editId: String?, block: (MessageInput) -> MessageInput) {
        updateDraft(host, thread) { draft ->
            if (editId == null) {
                if (draft.delivery == "draft") draft.withInput(block(draft.input())) else draft
            } else draft.edit?.takeIf { it.id == editId && it.delivery == "draft" }?.let { edit ->
                draft.copy(edit = edit.copy(input = block(edit.input), error = null))
            } ?: draft
        }
    }

    internal fun resolveUncertain(request: DraftUnlock) {
        if (state.value.pendingDraftUnlock() != request) return
        updateDraft(request.target.host, request.target.thread) { draft ->
            val edit = draft.edit
            if (edit != null) draft.copy(edit = edit.copy(delivery = "draft", pendingId = null, error = null))
            else draft.copy(delivery = "draft", pendingId = null)
        }
    }
    fun send(appendWhenIdle: Boolean = false) = perform { host, rt ->
        val thread = ui(host).selectedThread ?: return@perform
        if (ui(host).observing(thread) || thread in ui(host).updatingPermissions) return@perform
        val draft = ui(host).drafts[thread] ?: return@perform
        if (draft.delivery != "draft" || draft.edit != null) return@perform
        val command = sessionCommand(draft.text)
        if (command != null) {
            when (command.name) {
                "/goal" -> {
                    showGoalEditor()
                    return@perform
                }
                "/plan" -> {
                    if (command.argument.isBlank()) {
                        updateDraft(host, thread) { it.copy(text = "") }
                        showModePicker()
                        return@perform
                    }
                    if ("plan" !in ui(host).collaborationModes) { message(tr(R.string.ui_mode_unavailable)); return@perform }
                    if (sessionCommand(command.argument) != null) {
                        message(tr(R.string.history_command_local))
                        return@perform
                    }
                    updateDraft(host, thread) { it.copy(mode = "plan", text = command.argument) }
                }
                // Panels are opened by the composer. A stale callback must not send the command.
                else -> { message(tr(R.string.history_command_local)); return@perform }
            }
        }
        if (appendWhenIdle || ui(host).conversations[thread]?.activeTurn != null) {
            queueDraft(host, rt, thread)
            return@perform
        }
        val waiting = if (command == null) rt.localQueue.waitingAfter(ui(host), thread) else null
        sendInput(host, rt, thread, edited = false, after = waiting)
    }
    fun resendInterruptedInput() = perform { host, rt ->
        val thread = ui(host).selectedThread ?: return@perform
        sendInput(host, rt, thread, edited = true)
    }

    /** Inject the current composer input into the active turn through the official API. */
    fun steer() = perform { host, rt ->
        val thread = ui(host).selectedThread ?: return@perform
        if (ui(host).observing(thread)) return@perform
        val turn = ui(host).conversations[thread]?.activeTurn ?: return@perform
        val draft = ui(host).drafts[thread] ?: return@perform
        if (draft.delivery != "draft" || draft.edit != null) return@perform
        val input = draft.input()
        if (input.attachments.any { it.state != "ready" } || (input.text.isBlank() && input.attachments.isEmpty())) return@perform
        if (sessionCommand(input.text) != null) { message(tr(R.string.ui_steer_commands_not_supported)); return@perform }
        val subscription = rt.sessions.subscriptionVersion(thread)
        val messageId = UUID.randomUUID().toString()
        val text = (listOf(input.text) + input.attachments.filterNot { it.image }.map { tr(R.string.ui_attachment, it.remotePath) })
            .filter { it.isNotBlank() }.joinToString("\n\n")
        val images = input.attachments.filter { it.image }.map { it.remotePath }
        updateDraft(host, thread) { it.copy(delivery = "sending", pendingId = messageId) }
        try {
            flushDraft(host, thread)
            check(ui(host).drafts[thread]?.sending(messageId) == true && thread !in ui(host).threadProblems &&
                ui(host).conversations[thread]?.activeTurn == turn && thread !in ui(host).stoppingTurns) {
                tr(R.string.ui_restore_this_session_before_sending_your_draft)
            }
            writeThread(host, thread, rt, subscription) { rt.api.steer(thread, turn, text, images, messageId) }
        } catch (e: Exception) {
            updateDraft(host, thread) { it.rejectQueueAdd(messageId, e) }
            withContext(NonCancellable) { flushDraft(host, thread) }
            if (e is RpcException && e.code == -32601) {
                message(tr(R.string.ui_steer_unavailable)); return@perform
            }
            throw e
        }
        updateDraft(host, thread) { it.acceptedSteer(messageId) }
        flushDraft(host, thread)
    }

    /** Fence the draft before suspending so a second tap cannot enqueue the same input. */
    private suspend fun queueDraft(host: String, rt: Runtime, thread: String) {
        val ws = ui(host)
        val active = ws.conversations[thread]?.activeTurn
        val draft = ws.drafts[thread] ?: return
        val itemId = UUID.randomUUID().toString()
        val subscription = rt.sessions.subscriptionVersion(thread)
        val trigger = (active ?: ws.results[thread]?.turnId)?.let { rt.localQueue.trigger(thread, it) }
        val pending = draft.beginQueueAdd(itemId) ?: return
        val input = draft.input()
        if (sessionCommand(input.text) != null) {
            message(tr(R.string.ui_queue_commands_not_supported)); return
        }
        val settings = input.resolveSettings(ws.modelOptions, summary(host, thread))
        input.settingsProblem(settings, ws)?.let { message(tr(it)); return }
        if (draft.queueRoute(rt.queueSupported) == QueueRoute.WAIT_FOR_REMOTE) {
            message(tr(R.string.ui_queue_wait_for_remote)); return
        }
        if (active == null) {
            val appended = draft.appendToLocalQueue(itemId, settings)
            if (appended == null) { message(tr(R.string.queue_item_moved)); return }
            rt.localQueue.add(itemId, trigger)
            updateDraft(host, thread) { appended }
            flushDraft(host, thread)
            val receipt = ws.results[thread]
            if (receipt?.status == "completed" && appended.queued.first().error == null) {
                message(tr(R.string.ui_queued_locally))
                drainQueued(host, rt, thread, receipt.turnId)
            } else message(tr(R.string.ui_queue_paused))
            return
        }
        val text = (listOf(input.text) + input.attachments.filterNot { it.image }.map { tr(R.string.ui_attachment, it.remotePath) })
            .filter { it.isNotBlank() }.joinToString("\n\n")
        val images = input.attachments.filter { it.image }.map { it.remotePath }
        updateDraft(host, thread) { pending }
        val queuedLocally = try {
            flushDraft(host, thread)
            rt.queue(thread).remote.withLock {
                val route = ui(host).drafts[thread]?.queueRoute(rt.queueSupported)
                check(route != QueueRoute.WAIT_FOR_REMOTE) { tr(R.string.ui_queue_wait_for_remote) }
                check(runtimes[host] === rt && rt.rpc.isConnected && rt.sessions.canSend(thread, subscription) &&
                    summary(host, thread)?.archived != true &&
                    ui(host).canEnqueue(thread, active, itemId, route == QueueRoute.LOCAL)) {
                    tr(R.string.ui_restore_this_session_before_sending_your_draft)
                }
                val remoteId = if (route == QueueRoute.REMOTE) {
                    try {
                        val response = writeThread(host, thread, rt, subscription) { rt.api.queueAdd(thread, text, images, itemId) }
                        rt.queueSupported = true
                        response.obj("queuedSubmission").getValue("id").jsonPrimitive.content
                    } catch (e: RpcException) {
                        if (e.requiresReadOnlyAccess() || !queueApiUnavailable(e)) throw e
                        rt.queueSupported = false
                        check(ui(host).drafts[thread]?.queueRoute(false) == QueueRoute.LOCAL) {
                            tr(R.string.ui_queue_wait_for_remote)
                        }
                        null
                    }
                } else null
                if (remoteId == null) rt.localQueue.add(itemId, trigger)
                val item = QueuedInput(itemId, input.forQueue(settings), remoteId = remoteId)
                updateDraft(host, thread) { it.acceptQueueAdd(item, input) }
                remoteId == null
            }
        } catch (e: Exception) {
            updateDraft(host, thread) { it.rejectQueueAdd(itemId, e) }
            withContext(NonCancellable) { flushDraft(host, thread) }
            throw e
        }
        flushDraft(host, thread)
        message(tr(if (queuedLocally) R.string.ui_queued_locally else R.string.ui_message_queued))
        // The turn may have completed during persistence or while the server rejected the queue API.
        if (queuedLocally) drainQueued(host, rt, thread, active)
    }

    fun removeQueuedInput(id: String) = takeQueuedInput(id, edit = false)
    fun editQueuedInput(id: String) = takeQueuedInput(id, edit = true)

    private fun takeQueuedInput(id: String, edit: Boolean) {
        val snapshot = state.value
        val host = snapshot.activeHost ?: return
        val thread = snapshot.workspace.selectedThread ?: return
        val item = snapshot.draft.queued.firstOrNull { it.id == id } ?: return
        if (snapshot.draft.delivery != "draft" || thread in snapshot.workspace.threadProblems ||
            edit && !snapshot.draft.canReceiveQueuedInput()) return
        if (item.remoteId == null) {
            runtimes[host]?.localQueue?.remove(id)
            updateDraft(host, thread) { draft ->
                val remaining = draft.copy(queued = draft.queued.filterNot { it.id == id })
                if (edit) remaining.withInput(item.input) else remaining
            }
            return
        }
        perform(host) { _, rt ->
            val subscription = rt.sessions.subscriptionVersion(thread)
            rt.queue(thread).remote.withLock {
                val ws = ui(host)
                if (runtimes[host] !== rt || thread in ws.threadProblems || ws.loadingHistory ||
                    ws.selectedThread != thread) return@withLock
                val draft = ws.drafts[thread] ?: return@withLock
                if (item !in draft.queued || edit && !draft.canReceiveQueuedInput()) return@withLock
                if (edit) updateDraft(host, thread) { it.beginQueuedEdit(item) }
                val deleted = try {
                    if (edit) flushDraft(host, thread)
                    check(runtimes[host] === rt && thread !in ui(host).threadProblems) {
                        tr(R.string.ui_restore_this_session_before_sending_your_draft)
                    }
                    writeThread(host, thread, rt, subscription) { rt.api.queueDelete(thread, item.remoteId) }
                } catch (e: Exception) {
                    if (edit) {
                        updateDraft(host, thread) { current ->
                            val result = current.rejectQueueAdd(item.id, e)
                            if (current.pendingId == item.id && result.delivery == "draft") result.withInput(draft.input())
                            else result
                        }
                        withContext(NonCancellable) { flushDraft(host, thread) }
                    }
                    throw e
                }
                updateDraft(host, thread) { current ->
                    if (edit) current.finishQueuedEdit(item, draft, deleted)
                    else current.copy(queued = current.queued.filterNot { it.id == id })
                }
                flushDraft(host, thread)
                if (!deleted) message(tr(R.string.queue_item_moved))
            }
        }
    }

    private fun queueApiUnavailable(error: RpcException): Boolean =
        error.code == -32601 || error.message.orEmpty().contains("experimental", ignoreCase = true) ||
            error.message.orEmpty().contains("queue", ignoreCase = true) &&
            error.message.orEmpty().contains("unavailable", ignoreCase = true)

    private fun parseQueuedInput(raw: JsonObject): QueuedInput {
        val id = raw.getValue("id").jsonPrimitive.content
        val elements = raw.array("input")
        val text = elements.mapNotNull { element ->
            element.jsonObject.takeIf { it.string("type") == "text" }?.string("text")
        }.joinToString("\n\n")
        val attachments = elements.mapIndexedNotNull { index, element ->
            val input = element.jsonObject
            if (input.string("type") != "localImage") return@mapIndexedNotNull null
            val path = input.string("path") ?: return@mapIndexedNotNull null
            Attachment("remote:$id:$index", path.substringAfterLast('/'), image = true, remotePath = path, state = "ready")
        }
        return QueuedInput(id, MessageInput(text, attachments), remoteId = id)
    }

    private suspend fun syncRemoteQueue(host: String, rt: Runtime, thread: String) {
        val subscription = rt.sessions.subscriptionVersion(thread)
        fun current() = rt.queueSupported != false && runtimes[host] === rt && rt.rpc.isConnected &&
            rt.sessions.subscriptionVersion(thread) == subscription && !ui(host).observing(thread)
        if (!current()) return
        try {
            rt.queue(thread).remote.withLock {
                if (!current()) return
                val remote = mutableListOf<QueuedInput>()
                val cursors = mutableSetOf<String>()
                var cursor: String? = null
                do {
                    val page = rt.api.queueList(thread, cursor)
                    if (!current()) return
                    rt.queueSupported = true
                    page.items.mapTo(remote, ::parseQueuedInput)
                    cursor = page.nextCursor
                    if (cursor != null && !cursors.add(cursor)) return
                } while (cursor != null)
                val draft = ui(host).drafts[thread] ?: return
                val next = draft.mergeRemoteQueue(remote)
                if (next != draft) {
                    updateDraft(host, thread) { next }
                    flushDraft(host, thread)
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: RpcException) {
            if (!current()) return
            if (e.requiresReadOnlyAccess()) threadProblem(host, thread, e)
            else if (queueApiUnavailable(e)) rt.queueSupported = false else record("queue_sync_failed", e.javaClass.simpleName)
        } catch (e: Exception) { record("queue_sync_failed", e.javaClass.simpleName) }
    }

    /** Drain only the queue owned by the completed turn. Never consult the visible composer. */
    private fun drainQueued(host: String, rt: Runtime, thread: String, completedTurn: String) {
        if (ui(host).drafts[thread]?.queued.isNullOrEmpty()) return
        perform(host) { _, current ->
            if (current !== rt || !rt.sessions.isSubscribed(thread)) return@perform
            val ws = ui(host)
            val target = rt.queue(thread).claim(ws, completedTurn, rt.localQueue) ?: return@perform
            sendInput(host, rt, target.thread, edited = false, queued = target.item, after = target.after)
        }
    }

    private suspend fun sendInput(host: String, rt: Runtime, thread: String, edited: Boolean,
                                  queued: QueuedInput? = null, after: LocalQueue.Trigger? = null) {
        val ws = ui(host)
        if (thread in ws.threadProblems || thread in ws.staleHistory || thread in ws.updatingPermissions ||
            (ws.selectedThread == thread && ws.loadingHistory) || thread in ws.historySyncingThreads) {
            message(tr(R.string.ui_restore_this_session_before_sending_your_draft)); return
        }
        if (summary(host, thread)?.archived == true || ws.conversations[thread]?.activeTurn != null || thread in ws.stoppingTurns) return
        val draft = ws.drafts[thread] ?: return
        val edit = draft.edit
        if (draft.delivery != "draft" || (edited && edit?.delivery != "draft") || (!edited && edit != null)) return
        if (edited && interruptedSource(ws, thread)?.matches(edit) != true) {
            message(tr(R.string.ui_edit_task_changed)); return
        }
        val session = summary(host, thread)
        val input = if (edited) edit!!.forResend(ws.modelOptions, session) else queued?.input ?: draft.input()
        if (sessionCommand(input.text) != null) {
            val detail = tr(if (edited) R.string.ui_edit_command_hint else R.string.history_command_local)
            if (queued != null) updateDraft(host, thread) { it.blockQueuedSend(queued, detail) }
            message(detail)
            return
        }
        val settings = input.resolveSettings(ws.modelOptions, session)
        val problem = when {
            input.attachments.any { it.state != "ready" } -> R.string.ui_upload_interrupted_select_the_file_again
            input.text.isBlank() && input.attachments.isEmpty() -> if (queued != null) R.string.ui_queue_empty else return
            else -> input.settingsProblem(settings, ws)
        }
        if (problem != null) {
            val detail = tr(problem)
            if (queued != null) updateDraft(host, thread) { it.blockQueuedSend(queued, detail) }
            message(detail)
            return
        }
        val firstMessage = queued == null && !edited && summary(host, thread)?.awaitingFirstMessage == true
        val subscription = rt.sessions.subscriptionVersion(thread)
        val messageId = queued?.id ?: UUID.randomUUID().toString()
        val submitted = input.submission(settings)
        updateDraft(host, thread) {
            if (queued != null) it.beginQueuedSend(queued)
            else if (edited) it.copy(edit = edit!!.copy(delivery = "sending", pendingId = messageId, error = null))
            else it.copy(delivery = "sending", pendingId = messageId)
        }
        val response = try {
            // The original/edit input and its delivery fence reach disk before any mutation.
            flushDraft(host, thread)
            if (edited) {
                val missingPath = rt.files.readableFiles(input.attachments.map { it.remotePath })
                if (missingPath != null) {
                    val missingName = input.attachments.firstOrNull { it.remotePath == missingPath }?.name ?: missingPath
                    throw IllegalArgumentException(tr(R.string.ui_edit_attachment_unavailable, missingName))
                }
                val latest = rt.api.latestTurnStatus(thread)
                rt.rpc.awaitEventsApplied()
                if (latest?.string("id") != edit!!.turnId || latest.string("status") != "interrupted") {
                    rt.sessions.dirty(thread)
                    synchronizeHistory(host, thread, rt)
                    error(tr(R.string.ui_edit_task_changed))
                }
                check(interruptedSource(ui(host), thread)?.matches(edit) == true) {
                    tr(R.string.ui_edit_task_changed)
                }
            }
            val current = ui(host)
            check(thread !in current.threadProblems && current.drafts[thread]?.sending(messageId, edited) == true &&
                thread !in current.archivingThreads && summary(host, thread)?.archived != true &&
                (queued == null || after != null) && (after == null || rt.localQueue.ready(current, after)) &&
                current.conversations[thread]?.activeTurn == null) {
                tr(R.string.ui_restore_this_session_before_sending_your_draft)
            }
            val text = (listOf(input.text) + input.attachments.filterNot { it.image }.map { tr(R.string.ui_attachment, it.remotePath) })
                .filter { it.isNotBlank() }.joinToString("\n\n")
            writeThread(host, thread, rt, subscription, firstMessage) {
                rt.api.send(thread, text, input.attachments.filter { it.image }.map { it.remotePath },
                    if (input.mode != null) submitted.model else input.model, messageId, if (input.mode != null) submitted.effort else settings.effortOverride, input.mode)
            }
        } catch (e: Exception) {
            updateDraft(host, thread) {
                if (!it.sending(messageId, edited)) return@updateDraft it
                val delivery = if (e is UncertainDelivery) "uncertain" else "draft"
                if (queued != null) it.failQueuedSend(queued, draft, errorText(e), e is UncertainDelivery)
                else if (edited) it.copy(edit = it.edit?.let { current ->
                    if (current.id == edit!!.id) current.copy(delivery = delivery, error = errorText(e),
                        pendingId = messageId.takeIf { delivery == "uncertain" }) else current
                }) else it.copy(delivery = delivery, pendingId = messageId.takeIf { delivery == "uncertain" })
            }
            withContext(NonCancellable) { flushDraft(host, thread) }
            throw e
        }
        // An accepted turn must never become sendable again because a later disk/sync operation fails.
        val turn = response.obj("turn").getValue("id").jsonPrimitive.content
        if (ui(host).drafts[thread]?.sending(messageId, edited) != true) return
        if (after != null) rt.localQueue.accepted(after, turn)
        if (runtimes[host] === rt) summary(host, thread)?.let {
            rememberSummary(host, it.copy(model = submitted.model, reasoningEffort = submitted.effort))
        }
        updateDraft(host, thread) {
            if (queued != null) it.acceptQueuedSend(queued, draft, submitted, turn)
            else it.acceptedSubmission(submitted, turn, messageId, edited)
        }
        flushDraft(host, thread)
        // A short turn may finish before its start acknowledgement clears the sending fence.
        if (after != null) drainQueued(host, rt, thread, turn)
        if (firstMessage && runtimes[host] === rt) {
            summary(host, thread)?.let { rememberSummary(host, it.copy(awaitingFirstMessage = false)) }
            rt.sessions.dirty(thread)
            try { resumeThread(host, thread, rt) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                message(tr(R.string.ui_message_sent_restoring_session_state_please_do))
                record("first_turn_sync_failed", e.javaClass.simpleName); checkConnection(host)
            }
        }
    }

    internal fun interrupt(target: StopTarget?) = perform { host, rt ->
        if (target == null || host != target.host || target != state.value.stopTarget()) return@perform
        val thread = target.thread
        val turn = target.turn
        if (thread in ui(host).stoppingTurns) return@perform
        rt.localQueue.pause(thread)
        update(host) { it.copy(stoppingTurns = it.stoppingTurns + (thread to turn)) }
        try { writeThread(host, thread, rt) { rt.api.interrupt(thread, turn) } }
        catch (e: Exception) {
            update(host) { ws ->
                if (ws.notificationNonce == target.nonce && ws.stoppingTurns[thread] == turn)
                    ws.copy(stoppingTurns = ws.stoppingTurns - thread) else ws
            }
            throw e
        }
    }
    /** Notification action: only for a still-pending request on a live connection. */
    fun approveFromNotification(host: String, requestKey: String, decision: String): Boolean {
        val pending = ui(host).approvals.firstOrNull { it.request.key == requestKey && !it.submitted } ?: return false
        val rt = runtimes[host] ?: return false
        if (ui(host).connection != ConnectionStatus.ONLINE || !rt.rpc.isConnected) return false
        if (ui(host).observing(pending.request.threadId)) return false
        approve(pending.request, decision)
        return ui(host).approvals.any { it.request.key == requestKey && it.submitted }
    }

    /** Opens the conversation a notification refers to, switching server if needed. */
    fun openFromNotification(host: String, thread: String,
        nonce: String? = state.value.workspaces[host]?.notificationNonce) = viewModelScope.launch {
        // A profile update can still be in progress. Revalidate after suspension.
        withTimeoutOrNull(10_000) { state.first { s -> s.profiles.any { it.id == host } && host in s.workspaces } } ?: return@launch
        if (!state.value.acceptsTaskNotice(host, nonce)) return@launch
        if (state.value.activeHost != host) selectHost(host)
        mutable.update { it.copy(tab = WorkspaceTab.SESSIONS, previewImage = null,
            notificationNavigationId = UUID.randomUUID().toString()) }
        openThread(host, thread)
    }

    fun approve(request: ServerRequest, decision: String) {
        val host = state.value.workspaces.entries.firstOrNull { (_, ws) -> ws.approvals.any { it.request.key == request.key } }?.key ?: return
        val rt = runtimes[host] ?: return
        if (ui(host).connection != ConnectionStatus.ONLINE || !rt.rpc.isConnected) return
        if (ui(host).observing(request.threadId)) return
        try {
            rt.rpc.approve(request, decision)
        } catch (e: Exception) { message(errorText(e)) }
        finally {
            if (rt.rpc.approvalSubmitted(request)) update(host) {
                it.copy(approvals = it.approvals.map { p -> if (p.request.key == request.key) p.copy(submitted = true) else p })
            }
        }
    }

    /** Async question replies steer only their own running turn, never a new one or a normal draft. */
    internal fun answerAsyncQuestions(host: String, thread: String, batch: AsyncQuestionBatch,
        answers: Map<String, List<String>>) = perform(host) { _, rt ->
        val subscription = rt.sessions.subscriptionVersion(thread)
        fun current() = runtimes[host] === rt && rt.rpc.isConnected && rt.sessions.isSubscribed(thread) &&
            ui(host).canAnswerAsync(thread, batch)
        if (state.value.activeHost != host || ui(host).selectedThread != thread || !current()) {
            message(tr(R.string.ui_question_async_changed)); return@perform
        }
        val text = batch.encodeResponse(answers)
        val clientId = UUID.randomUUID().toString()
        val pending = ui(host).drafts[thread]?.beginAsyncAnswer(batch, clientId,
            skippedIds = answers.filterValues { it.isEmpty() }.keys) ?: return@perform
        if (text == null) {
            // Skipping every async question is a local dismissal, not an empty user message.
            updateDraft(host, thread) { pending.finishAsyncAnswer(batch, clientId, AnswerDelivery.ACCEPTED) }
            message(tr(R.string.ui_question_skipped))
            flushDraft(host, thread)
            return@perform
        }
        updateDraft(host, thread) { pending }
        try {
            flushDraft(host, thread)
            check(current() && ui(host).drafts[thread]?.asyncDelivery(batch)?.clientId == clientId) {
                tr(R.string.ui_question_async_changed)
            }
            writeThread(host, thread, rt, subscription) {
                rt.api.steer(thread, batch.turnId, text, emptyList(), clientId)
            }
        } catch (e: Exception) {
            val outcome = if (e is UncertainDelivery) AnswerDelivery.UNCERTAIN else AnswerDelivery.REJECTED
            updateDraft(host, thread) { it.finishAsyncAnswer(batch, clientId, outcome) }
            withContext(NonCancellable) { flushDraft(host, thread) }
            if (e is RpcException && e.code == -32601) {
                message(tr(R.string.ui_question_async_not_supported)); return@perform
            }
            throw e
        }
        updateDraft(host, thread) { it.finishAsyncAnswer(batch, clientId, AnswerDelivery.ACCEPTED) }
        if (state.value.activeHost == host && ui(host).selectedThread == thread) message(tr(R.string.ui_question_answered))
        flushDraft(host, thread)
    }

    internal fun unlockAsyncAnswer(host: String, thread: String, batch: AsyncQuestionBatch, clientId: String) {
        if (state.value.activeHost != host || ui(host).selectedThread != thread) return
        updateDraft(host, thread) {
            if (it.asyncDelivery(batch)?.uncertain == true) it.finishAsyncAnswer(batch, clientId, AnswerDelivery.REJECTED)
            else it
        }
    }

    fun answerQuestions(request: ServerRequest, answers: Map<String, List<String>>) {
        val host = state.value.workspaces.entries.firstOrNull { (_, ws) -> ws.pendingQuestions.any { it.request.key == request.key } }?.key ?: return
        val rt = runtimes[host] ?: return
        if (ui(host).connection != ConnectionStatus.ONLINE || !rt.rpc.isConnected) return
        if (ui(host).observing(request.threadId)) return
        try {
            rt.rpc.answerQuestions(request, answers)
        } catch (e: Exception) { message(errorText(e)) }
        finally {
            if (rt.rpc.questionsSubmitted(request)) update(host) {
                it.copy(pendingQuestions = it.pendingQuestions.map { p -> if (p.request.key == request.key) p.copy(submitted = true) else p })
            }
        }
    }

    fun listFiles(path: String? = null) {
        val host = state.value.activeHost ?: return
        val ws = ui(host)
        val request = DirectoryRequest(ws.selectedProject ?: return, path ?: ws.filePath.takeIf { it.isNotBlank() })
        update(host) { it.beginListing(request) }
        performFile(host, pending = { it.directoryRequest === request }, finish = { it.copy(directoryRequest = null) }) { _, rt ->
            val cwd = request.path ?: rt.files.home()
            if (ui(host).directoryRequest !== request || !rt.current(host)) return@performFile
            val entries = rt.files.list(cwd)
            if (rt.current(host) && ui(host).directoryRequest === request) update(host) { it.listed(request, cwd, entries) }
        }
    }

    fun editFile(path: String, reload: Boolean = false) {
        val host = state.value.activeHost ?: return
        val request = ui(host).openRequest(path, reload) ?: return
        update(host) { it.startEditorRequest(request) }
        performFile(host, pending = { it.editorRequest === request }, finish = { it.finishedEditorRequest(request) }) { _, rt ->
            val text = rt.files.readText(request.path)
            if (!rt.current(host) || ui(host).editorRequest !== request) return@performFile
            update(host) { it.finishedEditorRequest(request, text) }
            if (reload) persistEditor(host, immediately = true)
        }
    }

    fun editorText(text: String) {
        val host = state.value.activeHost ?: return
        if (ui(host).editor == null) return
        update(host) { it.copy(editorText = text) }
        persistEditor(host)
    }

    fun closeEditor(discard: Boolean = false) {
        val host = state.value.activeHost ?: return
        val ws = ui(host)
        if (ws.editorRequest?.saving == true || ws.dirtyEditor && !discard) return
        update(host) { it.copy(editor = null, editorText = "", fileConflict = false, editorRequest = null) }
        persistEditor(host, immediately = true)
    }

    fun keepEditing() {
        state.value.activeHost?.let { host -> update(host) { it.copy(fileConflict = false) } }
    }

    fun saveFile(overwrite: Boolean = false) {
        val host = state.value.activeHost ?: return
        val request = ui(host).saveRequest(overwrite) ?: return
        update(host) { it.startEditorRequest(request) }
        performFile(host, reconnect = false, pending = { it.editorRequest === request },
            finish = { it.finishedEditorRequest(request) }) { _, rt ->
            val saved = try {
                rt.files.saveText(checkNotNull(request.original), request.text, request.overwrite)
            } catch (_: FileConflict) {
                if (rt.current(host) && ui(host).editorRequest === request)
                    update(host) { it.finishedEditorRequest(request, conflict = true) }
                return@performFile
            }
            if (ui(host).editorRequest !== request || !rt.current(host)) return@performFile
            update(host) { it.finishedEditorRequest(request, saved) }
            persistEditor(host, immediately = true)
            message(tr(R.string.ui_file_saved))
        }
    }

    private fun persistEditor(host: String, immediately: Boolean = false) {
        dirtyEditors += host
        persistLater("editor:$host:draft", if (immediately) 0 else 200) { flushEditor(host) }
    }

    private val editorWrites = Mutex()
    private suspend fun flushEditor(host: String) = editorWrites.withLock {
        if (state.value.workspaces[host]?.restoringEditor != false) return@withLock
        dirtyEditors.flushLatest(host, {
            val ws = ui(host)
            ws.editor?.takeIf { it.text != ws.editorText }?.let {
                EditorDraft(it.path, it.text, it.sha256, ws.editorText)
            }
        }) { editorDrafts.write(host, it) }
    }
    fun attachRemote(file: RemoteFile) {
        val target = state.value.composerTarget() ?: run { message(tr(R.string.ui_choose_a_session_first)); return }
        updateMessageInput(target.host, target.thread, target.editId) { it.copy(attachments = it.attachments +
            Attachment(UUID.randomUUID().toString(), file.name, image = imageName(file.name), remotePath = file.path, state = "ready")) }
        selectTab(WorkspaceTab.SESSIONS)
    }

    internal fun beginAttachmentPicker(visible: WorkbenchState): String? {
        if (visible.composerTarget() != state.value.composerTarget()) return null
        return uploads.pick(visible)
    }

    internal fun finishAttachmentPicker(ticket: String?, uri: Uri?, image: Boolean) {
        val target = uploads.take(ticket, state.value)
        if (uri == null) return
        if (target == null) { message(tr(R.string.ui_upload_interrupted_select_the_file_again)); return }
        upload(uri, image, target)
    }

    /** Direct in-app selection. An asynchronous picker must use its original ticket instead. */
    fun upload(uri: Uri, image: Boolean) {
        val target = state.value.composerTarget() ?: run { message(tr(R.string.ui_select_a_session_first)); return }
        upload(uri, image, target)
    }

    private fun upload(uri: Uri, image: Boolean, target: ComposerTarget) {
        val id = UUID.randomUUID().toString()
        updateMessageInput(target.host, target.thread, target.editId) { it.copy(attachments = it.attachments +
            Attachment(id, if (image) tr(R.string.ui_image) else tr(R.string.ui_attachment_57), uri.toString(), image)) }
        startAttachmentUpload(target, id, uri, image)
    }

    fun retryAttachment(id: String) {
        val s = state.value
        val target = s.composerTarget() ?: return
        val input = s.draft.edit?.input ?: s.draft.input()
        val item = input.attachments.firstOrNull { it.id == id && it.state == "failed" } ?: return
        val uri = item.localUri.takeIf { it.isNotBlank() }?.let(Uri::parse) ?: return
        updateMessageInput(target.host, target.thread, target.editId) {
            it.copy(attachments = it.attachments.map { a -> if (a.id == id) a.copy(state = "uploading", error = null) else a })
        }
        startAttachmentUpload(target, id, uri, item.image)
    }

    private fun failAttachment(target: ComposerTarget, id: String, reason: String) {
        if (target.uploading(state.value, id)) {
            updateMessageInput(target.host, target.thread, target.editId) { it.interruptUpload(id, reason) }
        }
    }

    private fun revokeAttachmentUploads(host: String) {
        uploads.revoke(host) { target, id ->
            failAttachment(target, id, tr(R.string.ui_upload_interrupted_select_the_file_again))
        }
    }

    private fun startAttachmentUpload(target: ComposerTarget, id: String, uri: Uri, image: Boolean) {
        if (!target.uploading(state.value, id)) return
        val (host, _, thread, editId) = target
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val owner = coroutineContext.job
            try {
                // An SSH file connection can survive a Codex logout. Require the verified runtime
                // before transferring any bytes, including after a suspended content provider call.
                val rt = runtimes[host] ?: error(tr(R.string.ui_remote_files_are_temporarily_unavailable))
                fun requireTarget() {
                    owner.ensureActive()
                    check(uploads.canTransfer(id, owner, state.value) && runtimes[host] === rt &&
                        !rt.switchingAccount && rt.rpc.isConnected) { tr(R.string.ui_upload_interrupted_select_the_file_again) }
                }
                requireTarget()
                val name = withContext(Dispatchers.IO) {
                    app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    }
                } ?: if (image) "image.jpg" else "attachment"
                requireTarget()
                updateMessageInput(host, thread, editId) { it.copy(attachments = it.attachments.map { a ->
                    if (a.id == id) a.copy(name = name) else a
                }) }
                val cwd = summary(host, thread)?.cwd ?: error(tr(R.string.ui_cannot_determine_the_session_working_directory))
                val path = withContext(Dispatchers.IO) {
                    app.contentResolver.openInputStream(uri)?.use { source ->
                        withContext(Dispatchers.Main.immediate) { requireTarget() }
                        rt.files.upload(cwd, name, source)
                    } ?: error(tr(R.string.ui_cannot_open_file))
                }
                requireTarget()
                updateMessageInput(host, thread, editId) { it.copy(attachments = it.attachments.map { a ->
                    if (a.id == id) a.copy(remotePath = path, state = "ready", error = null) else a
                }) }
                deleteAppSharedCapture(uri)
            } catch (e: CancellationException) {
                if (uploads.current(id, owner)) failAttachment(target, id, tr(R.string.ui_upload_interrupted_select_the_file_again))
                throw e
            } catch (e: Exception) {
                if (uploads.current(id, owner)) failAttachment(target, id, errorText(e))
            } finally {
                uploads.finish(id, owner)
            }
        }
        uploads.register(id, target, job)
    }

    private fun deleteAppSharedCapture(uri: Uri) {
        if (uri.scheme != "content" || uri.authority != "${app.packageName}.files") return
        val fileName = uri.lastPathSegment?.takeIf { '/' !in it && it != ".." && it != "." } ?: return
        val sharedDir = File(app.cacheDir, "shared")
        val target = File(sharedDir, fileName)
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                if (target.canonicalFile.parentFile == sharedDir.canonicalFile) target.delete()
            }
        }
    }
    fun removeAttachment(id: String) {
        val s = state.value; val host = s.activeHost ?: return; val thread = s.workspace.selectedThread ?: return
        if (s.draft.composerDraft().attachments.none { it.id == id }) return
        uploads.cancel(id)
        val editId = s.draft.edit?.id
        updateMessageInput(host, thread, editId) { it.copy(attachments = it.attachments.filterNot { a -> a.id == id }) }
    }
    fun download(path: String, uri: Uri) = performFile { _, rt -> withContext(Dispatchers.IO) {
        app.contentResolver.openOutputStream(uri, "w")?.use { rt.files.download(path, it) } ?: error(tr(R.string.ui_cannot_open_the_save_location))
    }; message(tr(R.string.ui_download_complete)) }
    private fun cancelImageLoads(host: String) {
        imageLoads.keys.filter { it.first == host }.forEach { imageLoads.remove(it)?.cancel() }
    }

    private fun retireHostImages(host: String) {
        clearingHostImages += host
        cancelImageLoads(host)
        mutable.update { it.withoutHostImages(host) }
    }

    private suspend fun clearHostImages(host: String) {
        clearingHostImages += host
        imageCache.clearHost(host)
        clearingHostImages -= host
    }

    private fun requestImage(path: String, show: Boolean) {
        if (clearingImages) return
        val host = state.value.activeHost ?: return
        if (host in clearingHostImages) return
        val key = host to path
        val generation = imageGeneration
        val owner = historyEpochs[host]
        fun current() = generation == imageGeneration && host in state.value.workspaces && owner === historyEpochs[host]
        if (imageLoads[key]?.isActive == true) {
            if (show) viewModelScope.launch {
                imageLoads[key]?.join()
                if (current() && host == state.value.activeHost) ui(host).imagePreviews[path]?.let { file ->
                    mutable.update { it.copy(previewImage = file) }
                }
            }
            return
        }
        update(host) { it.copy(imageLoading = it.imageLoading + path) }
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val entry = imageCache.get("$host:$path", { state.value.previewImage }, host = host) { output ->
                    val rt = withContext(Dispatchers.Main) { waitForFileRuntime(host) }
                        ?: error(tr(R.string.ui_remote_files_are_temporarily_unavailable))
                    rt.files.download(path, output, maxBytes = 20L * 1024 * 1024)
                }
                ensureActive()
                if (!current()) return@launch
                mutable.update { all -> all.copy(workspaces = all.workspaces.mapValues { (id, ws) ->
                    ws.copy(imagePreviews = ws.imagePreviews.filterValues { it in entry.retained } +
                        if (id == host) mapOf(path to entry.file.absolutePath) else emptyMap())
                }, previewImage = if (show && all.activeHost == host) entry.file.absolutePath else all.previewImage) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { message(errorText(e)) }
            finally {
                if (imageLoads[key] === currentCoroutineContext()[Job]) {
                    imageLoads.remove(key)
                    update(host) { it.copy(imageLoading = it.imageLoading - path) }
                }
            }
        }
        imageLoads[key] = job
        job.start()
    }
    fun loadImagePreview(path: String) = requestImage(path, show = false)
    fun previewImage(path: String) = requestImage(path, show = true)
    fun dismissImage() { mutable.update { it.copy(previewImage = null) } }

    fun ensureTerminal() {
        val ws = state.value.workspace
        if (ws.connection == ConnectionStatus.ONLINE && ws.terminals.none { it.projectPath == ws.selectedProject }) newTerminal()
    }

    fun newTerminal(): Job? {
        val host = state.value.activeHost ?: return null
        val project = ui(host).selectedProject ?: return null
        val key = host to project
        terminalOpenings[key]?.let { return it }
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val rt = waitForFileRuntime(host) ?: error(tr(R.string.ui_terminal_connection_unavailable))
                openTerminal(host, project, rt)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { message(errorText(e)) }
            finally {
                if (terminalOpenings[key] === currentCoroutineContext()[Job]) {
                    terminalOpenings.remove(key)
                    update(host) { it.copy(openingTerminalProjects = it.openingTerminalProjects - project) }
                }
            }
        }
        terminalOpenings[key] = job
        update(host) { it.copy(openingTerminalProjects = it.openingTerminalProjects + project) }
        job.start()
        return job
    }

    private suspend fun openTerminal(host: String, project: String, rt: FileRuntime) {
        val remote = rt.ssh.terminal(cwd = project.ifBlank { ui(host).filePath })
        if (fileRuntimes[host] !== rt) {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { remote.close() } }
            return
        }
        val tab = terminalManager.createTab(host, project, remote)
        update(host) { it.copy(terminals = it.terminals + tab,
            selectedTerminal = if (it.selectedProject == project) tab.id else it.selectedTerminal,
            projectTerminals = it.projectTerminals + (project to tab.id)) }
    }
    fun selectTerminal(id: String) { state.value.activeHost?.let { host -> update(host) { ws ->
        val tab = ws.terminals.firstOrNull { it.id == id && it.projectPath == ws.selectedProject }
        if (tab == null) ws else ws.copy(selectedTerminal = id, projectTerminals = ws.projectTerminals + (tab.projectPath to id))
    } } }
    fun closeTerminal(id: String) {
        state.value.activeHost?.let { host ->
            terminalManager.closeTab(host, ui(host).terminals.firstOrNull { it.id == id })
            update(host) { ws ->
                val remaining = ws.terminals.filterNot { it.id == id }
                val selected = if (ws.selectedTerminal == id) remaining.firstOrNull { it.projectPath == ws.selectedProject }?.id else ws.selectedTerminal
                ws.copy(terminals = remaining, selectedTerminal = selected, projectTerminals = ws.projectTerminals.filterValues { it != id })
            }
        }
    }
    fun dismissClipboard() { mutable.update { it.copy(clipboardRequest = null) } }

    private fun persistConversation(host: String, thread: String, immediate: Boolean = false) {
        if (ui(host).conversations[thread]?.baselineLoaded == true && thread !in ui(host).staleHistory)
            conversationCheckpoints.changed(host to thread, immediate)
    }

    /** Capture before withStaleConnection(). No newer page can be overwritten:
     * the handoff takes its place in cacheWrites before another restore can start. */
    private fun checkpointDisconnect(host: String, rt: Runtime) {
        val scope = rt.historyScope ?: return
        if (activeHistory[host] != scope) return
        val epoch = historyEpochs[host]
        val ws = ui(host)
        val snapshots = conversationCheckpoints.takeMatching { it.first == host }.mapNotNull { (_, thread) ->
            ws.conversations[thread]?.takeIf { it.baselineLoaded && thread !in ws.staleHistory }
        }
        if (snapshots.isEmpty()) return
        launchStorage(start = CoroutineStart.UNDISPATCHED) {
            cacheWrites.withLock {
                if (epoch !== historyEpochs[host] || activeHistory[host] != scope) return@withLock
                for (snapshot in snapshots) {
                    if (epoch !== historyEpochs[host] || activeHistory[host] != scope) break
                    saveConversation(host, snapshot.threadId, snapshot, disconnected = true)
                }
            }
        }
    }

    private suspend fun writeConversation(host: String, thread: String) = cacheWrites.withLock {
        val conversation = ui(host).conversations[thread]?.takeIf { it.baselineLoaded } ?: return@withLock
        saveConversation(host, thread, conversation)
    }

    /** Caller owns cacheWrites. Commit the baseline only after the atomic Room patch succeeds. */
    private suspend fun saveConversation(host: String, thread: String, conversation: Conversation,
        disconnected: Boolean = false) {
        val generation = historyEpochs[host]
        val started = SystemClock.elapsedRealtime()
        val previous = savedConversations[host to thread]
        val scope = activeHistory[host] ?: return
        if (!disconnected && (thread in ui(host).staleHistory || runtimes[host]?.let { it.historyScope != scope } == true)) return
        if (conversation.historyTruncated && conversation.items.isEmpty() && conversation.historyTurns.isEmpty()) return
        val patch = historyStore.save(scope, thread, previous, conversation) ?: return
        timing("cache_write", started)
        if (generation != historyEpochs[host] || host !in state.value.workspaces || activeHistory[host] != scope) return
        if (patch.empty) { syncTimings.increment("cache_unchanged"); return }
        if (previous == null) ui(host).readingAnchors[thread]?.let {
            historyStore.savePosition(scope, thread, ReadingPosition(it.itemKey, it.offset, it.turnId))
        }
        syncTimings.increment("cache_items_written", patch.changed.size.toLong())
        syncTimings.increment("cache_characters_written", patch.characters)
        if (generation == historyEpochs[host] && host in state.value.workspaces)
            savedConversations[host to thread] = patch.snapshot
    }
    private fun persistLater(key: String, milliseconds: Long, block: suspend () -> Unit) {
        persistence.remove(key)?.cancel()
        val job = launchStorage(start = CoroutineStart.LAZY) {
            try { delay(milliseconds); block() }
            finally { if (persistence[key] === currentCoroutineContext()[Job]) persistence.remove(key) }
        }
        persistence[key] = job
        job.start()
    }
    private fun persistDraft(host: String, thread: String) {
        val draft = ui(host).drafts[thread] ?: return
        scheduleDraft(localDrafts.stage(host, thread, draft))
    }

    private fun scheduleDraft(key: DraftAddress) {
        persistLater("draft:${key.host}:${key.owner}:${key.thread}", 200) { flushDraft(key) }
    }

    private suspend fun flushDraft(host: String, thread: String) {
        val draft = ui(host).drafts[thread] ?: return
        flushDraft(localDrafts.stage(host, thread, draft))
    }

    private suspend fun flushDraft(key: DraftAddress) = draftWrites.withLock { flushDraftLocked(key) }

    private suspend fun flushDraftLocked(key: DraftAddress) {
        localDrafts.flush(key) { draft ->
            dao.putDraft(DraftRow(key.host, key.thread, wireJson.encodeToString(draft), key.owner))
        }
    }
    fun flush() = launchStorage {
        // Flush only entries with pending local mutations rather than rewriting every host unconditionally.
        dirtyEditors.toList().forEach { host -> flushEditor(host) }
        dirtyResults.toList().forEach { (host, thread) -> flushResult(host, thread) }
        localDrafts.dirty().forEach { flushDraft(it) }
        state.value.workspaces.forEach { (host, ws) ->
            ws.conversations.keys.forEach { thread -> writeConversation(host, thread) }
        }
    }

    private fun isOversizedCache(error: Throwable): Boolean {
        return generateSequence(error) { it.cause }.any { cause ->
            cause.javaClass.simpleName in setOf("CursorWindowAllocationException", "SQLiteBlobTooBigException") ||
                cause.message?.contains("CursorWindow", ignoreCase = true) == true ||
                cause.message?.contains("Row too big", ignoreCase = true) == true
        }
    }
    fun clearCache(onComplete: () -> Unit = {}) = launchStorage {
        imageGeneration++
        imageLoads.values.forEach { it.cancel() }; imageLoads.clear()
        mutable.update { all -> all.copy(previewImage = null, workspaces = all.workspaces.mapValues { (_, ws) ->
            ws.copy(imagePreviews = emptyMap(), imageLoading = emptySet())
        }) }
        clearingImages = true
        try {
            imageCache.clear()
            StorageUsage.clearSharedTemporaryFiles(app)
        } finally { clearingImages = false }
        cacheWrites.withLock {
            // Invalidate at the actual clear boundary, after any suspended image
            // cleanup and previous body IO, so neither can reinstall an old base.
            historyEpochs.clear()
            conversationCheckpoints.clear()
            trims.values.forEach { it.cancel() }; trims.clear()
            memoryBudgets.clear()
            savedConversations.clear()
            runtimes.values.forEach { rt ->
                rt.detailReads.values.toList().forEach { it.cancel() }
                rt.sessions.clearHistory()
                rt.historyWindow.clear()
            }
            mutable.update { all -> all.copy(workspaces = all.workspaces.mapValues { (_, ws) -> ws.resetHistory().copy(
                threads = emptyList(), projectThreads = emptyMap(), nextThreads = null, archivingThreads = emptySet(),
                threadListRevision = ws.threadListRevision + 1) }) }
            runtimes.values.forEach {
                it.persistedThreads.clear()
                it.forkParentLookup?.cancel()
                it.forkParentLookups.clear()
            }
            app.settings.clearForkProjects()
            historyStore.clear()
            dao.clearThreads()
        }
        message(tr(R.string.ui_local_session_cache_cleared_drafts_are_preserved))
        withContext(Dispatchers.Main.immediate) { onComplete() }
    }
    fun exportDiagnostics(uri: Uri) = viewModelScope.launch {
        try {
            val content = "${app.getString(R.string.app_name)} ${BuildConfig.VERSION_NAME}\nProtocol compatibility ${tr(R.string.ui_0_164_0_and_newer_0_x)}\n" + diagnostic.joinToString("\n") +
                "\n\nSync timings (local aggregates, milliseconds)\n" + syncTimings.report() +
                "\n\nLast crash (safe category, screen, class names and stack frames only)\n" + withContext(Dispatchers.IO) { app.crashes.read() }
            withContext(Dispatchers.IO) { app.contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray()) } ?: error(tr(R.string.ui_cannot_open_the_save_location)) }
            message(tr(R.string.ui_diagnostics_exported_without_credentials_or_message_content))
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { record("export_failed", e.javaClass.simpleName); message(tr(R.string.ui_could_not_export_diagnostics_choose_a_writable)) }
    }

    private suspend fun savedProfiles(): List<HostProfile> =
        dao.savedHosts().map { wireJson.decodeFromString<HostProfile>(it.json) }

    private fun profileTransfer(failure: Int, password: CharArray? = null, action: suspend () -> Unit) =
        viewModelScope.launch {
            if (!profileWrites.tryLock()) {
                message(tr(R.string.backup_busy))
                return@launch
            }
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (_: ServerBackup.AmbiguousRestore) { message(tr(R.string.backup_ambiguous)) }
            catch (_: Exception) { message(tr(failure)) }
            finally { profileWrites.unlock() }
        }.also { job ->
            // Including cancellation before the launch block starts.
            job.invokeOnCompletion { password?.fill('\u0000') }
        }

    fun exportServerBackup(uri: Uri, password: CharArray? = null) =
        profileTransfer(R.string.ui_server_backup_export_failed, password) {
            withContext(Dispatchers.IO) {
                require(uri.scheme == android.content.ContentResolver.SCHEME_CONTENT)
                val profiles = savedProfiles()
                require(profiles.isNotEmpty())
                val bytes = if (password == null) HostProfileBackup.encode(profiles)
                    else ServerBackup.encrypt(profiles, password, app.secrets::read)
                try {
                    ensureActive()
                    val destination = app.contentResolver.openOutputStream(uri, "wt") ?: error("Cannot open backup file")
                    destination.use { it.write(bytes) }
                } finally { bytes.fill(0) }
            }
            message(tr(if (password == null) R.string.ui_server_backup_exported else R.string.backup_full_saved))
        }

    internal fun importSshConfig(
        config: OpenSshConfig, names: Set<String>, keys: Map<String, Credential>, defaultUser: String,
    ) = profileTransfer(R.string.ssh_config_failed) {
        val current = savedProfiles()
        val plan = withContext(Dispatchers.Default) { config.plan(names, keys, current, defaultUser) }
        if (plan.hosts.isNotEmpty() && !commitRestore(current, plan)) return@profileTransfer
        val missing = plan.hosts.flatMap { it.jumps + it.endpoint }.count {
            it.auth == AuthKind.PRIVATE_KEY && it.credentialId !in plan.secrets
        }
        message(AppStrings.quantity(R.plurals.ssh_config_result, missing, plan.hosts.size, plan.skipped, missing))
    }

    private suspend fun commitRestore(current: List<HostProfile>, plan: RestorePlan): Boolean {
        if (plan.replacements.any { ui(it).connection != ConnectionStatus.OFFLINE || it in desiredConnections ||
                it in fileRuntimes || it in runtimes || connections[it]?.isActive == true }) {
            message(tr(R.string.backup_disconnect))
            return false
        }
        val clean = applyProfilePlan(current, plan)
        if (!clean) message(tr(R.string.backup_cleanup_failed))
        return clean
    }

    private suspend fun requireUnusedTarget(host: String) {
        val ws = ui(host)
        check(ws.selectedThread == null && ws.drafts.isEmpty() && ws.conversations.isEmpty() &&
            ws.threads.isEmpty() && !dao.hasWorkspaceData(host)) { tr(R.string.history_new_connection) }
    }

    private suspend fun applyProfilePlan(current: List<HostProfile>, plan: RestorePlan): Boolean {
        currentCoroutineContext().ensureActive()
        replacingHosts = plan.replacements
        try {
            val changed = plan.hosts.filter { host ->
                val old = current.firstOrNull { it.id == host.id } ?: return@filter false
                if (!old.sameFileTarget(host)) requireUnusedTarget(host.id)
                ConversationScope.forProfile(old, null) != ConversationScope.forProfile(host, null)
            }
            // Finish or undo staged Keystore writes even if the Activity is closed during commit.
            return withContext(NonCancellable + Dispatchers.IO) {
                plan.commit(app.secrets::save, app.secrets::remove) {
                    app.database.withTransaction {
                        check(savedProfiles().associateBy { it.id } == current.associateBy { it.id })
                        val (updates, adds) = plan.hosts.map { HostRow(it.id, wireJson.encodeToString(it)) }
                            .partition { it.id in plan.replacements }
                        if (adds.isNotEmpty()) dao.insertHosts(adds)
                        updates.forEach { dao.putHost(it) }
                        // A socket or executable change can reach a different Codex installation.
                        // Commit route changes and offline revocation together, even on process death.
                        changed.forEach { dao.beginAccountCleanup(it.id) }
                    }
                }
            }.also {
                // Clear every affected workspace before the first potentially failing storage call.
                changed.forEach { forgetAccountIndex(it.id) }
                for (profile in changed) cacheWrites.withLock { accountCleanup.finish(profile.id) }
            }
        } finally { replacingHosts = emptySet() }
    }

    internal fun importServerBackup(file: ByteArray, password: CharArray?, overwrite: Boolean) =
        profileTransfer(R.string.ui_server_backup_import_failed, password) {
            val backup = try {
                withContext(Dispatchers.Default) { ServerBackup.decode(file, password) }
            } catch (_: javax.crypto.BadPaddingException) {
                message(tr(R.string.backup_bad_password))
                return@profileTransfer
            }
            val current = savedProfiles()
            val plan = withContext(Dispatchers.Default) { backup.plan(current, overwrite) }
            if (plan.hosts.isEmpty()) {
                message(tr(R.string.ui_server_backup_no_new_connections))
            } else if (commitRestore(current, plan)) {
                val updated = plan.replacements.size
                message(if (password == null && updated == 0 && plan.skipped == 0)
                    tr(R.string.ui_server_backup_imported, plan.hosts.size)
                else tr(if (password == null) R.string.backup_import_plain else R.string.backup_import_full,
                    plan.hosts.size - updated, updated, plan.skipped))
            }
        }.also { job -> job.invokeOnCompletion { file.fill(0) } }

    override fun onCleared() {
        network.unregisterNetworkCallback(networkCallback)
        terminalManager.clearAll(state.value.workspaces.values.flatMap { it.terminals })
        runtimes.values.forEach { it.scope.cancel() }
        val rpc = runtimes.values.map { it.rpc }
        val ssh = fileRuntimes.values.map { it.ssh }
        CoroutineScope(Dispatchers.IO).launch {
            rpc.forEach { runCatching { it.close() } }
            ssh.forEach { runCatching { it.close() } }
        }
        super.onCleared()
    }
}

fun imageName(name: String) = name.substringAfterLast('.').lowercase() in setOf("png", "jpg", "jpeg", "webp", "gif")

/** Bind editor actions and delayed picker callbacks to the login, conversation and editor that created them. */
internal data class ComposerTarget(val host: String, val nonce: String, val thread: String, val editId: String?) {
    /** A failure belongs to the original draft even if another conversation is on screen. */
    fun uploading(state: WorkbenchState, id: String): Boolean {
        val ws = state.workspaces[host]?.takeIf { it.notificationNonce == nonce } ?: return false
        val draft = ws.drafts[thread] ?: return false
        val items = if (editId == null) draft.attachments else
            draft.edit?.takeIf { it.id == editId }?.input?.attachments ?: return false
        return items.any { it.id == id && it.state == "uploading" }
    }
}

/** A confirmation is valid only for the delivery the user checked in the remote history. */
internal data class DraftUnlock(val target: ComposerTarget, val pendingId: String?)

internal fun WorkbenchState.pendingDraftUnlock(): DraftUnlock? {
    val target = composerTarget("uncertain") ?: return null
    val pending = if (target.editId != null) draft.edit?.pendingId else draft.pendingId
    return DraftUnlock(target, pending)
}

internal fun WorkbenchState.composerTarget(): ComposerTarget? = composerTarget("draft")

private fun WorkbenchState.composerTarget(delivery: String): ComposerTarget? {
    val host = activeHost ?: return null
    val ws = workspaces[host] ?: return null
    val thread = ws.selectedThread ?: return null
    val draft = ws.drafts[thread] ?: return null
    if (ws.notificationNonce.isEmpty() || ws.observing(thread) || (draft.edit?.delivery ?: draft.delivery) != delivery) return null
    return ComposerTarget(host, ws.notificationNonce, thread, draft.edit?.id)
}

internal fun MessageInput.interruptUpload(id: String, reason: String) = copy(attachments = attachments.map {
    if (it.id == id && it.state == "uploading") it.copy(state = "failed", error = reason) else it
})

/** Main-thread ownership of external picker results and uploads, including immediate retries. */
internal class AttachmentTransfers {
    private var pending: Pair<String, ComposerTarget>? = null
    private data class Transfer(val target: ComposerTarget, val job: Job)
    private val active = mutableMapOf<String, Transfer>()

    fun pick(state: WorkbenchState): String? {
        val target = state.composerTarget() ?: return null
        return UUID.randomUUID().toString().also { pending = it to target }
    }

    fun take(ticket: String?, state: WorkbenchState): ComposerTarget? {
        val target = pending?.takeIf { it.first == ticket }?.second ?: return null
        pending = null
        return target.takeIf { it == state.composerTarget() }
    }

    fun register(id: String, target: ComposerTarget, job: Job) {
        cancel(id)
        active[id] = Transfer(target, job)
        job.start()
    }

    fun current(id: String, job: Job) = active[id]?.job === job
    fun canTransfer(id: String, job: Job, state: WorkbenchState): Boolean {
        val target = active[id]?.takeIf { it.job === job && job.isActive }?.target ?: return false
        return target == state.composerTarget() && target.uploading(state, id)
    }
    fun finish(id: String, job: Job) { if (current(id, job)) active.remove(id) }
    fun cancel(id: String) { active.remove(id)?.job?.cancel() }

    fun revoke(host: String, threads: Set<String>? = null, interrupt: (ComposerTarget, String) -> Unit) {
        fun matches(target: ComposerTarget) = target.host == host && (threads == null || target.thread in threads)
        pending = pending?.takeUnless { matches(it.second) }
        active.filterValues { matches(it.target) }.forEach { (id, transfer) ->
            cancel(id)
            interrupt(transfer.target, id)
        }
    }
}
