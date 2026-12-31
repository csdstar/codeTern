package dev.remotegpt.app

import dev.remotegpt.client.ThreadSummary

internal const val MAX_FORK_DEPTH = 16

internal fun String.isCodexWorktree(): Boolean {
    if (!startsWith('/')) return false
    val tail = substringAfter("/.codex/worktrees/", "").trimEnd('/')
    return '/' in tail && tail.split('/').none { it.isEmpty() || it == "." || it == ".." }
}

internal fun String.isProjectRoot() = startsWith('/') && none(Char::isISOControl) &&
    split('/').none { it == "." || it == ".." }

internal data class ProjectThreads(
    val entries: List<Pair<ProjectProfile, List<ThreadSummary>>>,
    val sourceTitles: Map<String, String>,
    val displayPaths: Map<String, String>,
)

/** Presentation only. A label or group must never change cwd, terminal paths, or the target for a new turn. */
internal fun projectThreads(ws: HostWorkspace): ProjectThreads {
    val grouping = ThreadProjects(ws.projectThreads, ws.threads)
    val titles = mutableMapOf<String, String>()
    val moved = mutableMapOf<String, String>()
    val groups = linkedMapOf<String, MutableList<ThreadSummary>>()
    val included = mutableSetOf<String>()
    for (item in ws.threads) {
        if (!included.add(item.id) || ws.archived && item.awaitingFirstMessage ||
            grouping.isHidden(item, ws.hiddenProjects)) continue
        val source = grouping.parent(item)
        if (source != null && source.title.isNotBlank() && !grouping.isHidden(source, ws.hiddenProjects)) {
            titles[item.id] = source.title
        }
        val path = grouping.path(item)
        val cwd = projectPath(item.cwd)
        if (path != cwd) moved[cwd] = path
        groups.getOrPut(path) { mutableListOf() }.add(item)
    }
    val order = compareByDescending<ThreadSummary> { ws.results[it.id]?.unread == true }.thenByDescending { it.updatedAt }
    val entries = grouping.profiles(ws.projects, groups, ws.hiddenProjects)
        .map { it to groups[it.path].orEmpty().sortedWith(order) }
    return ProjectThreads(entries, titles, moved.filterKeys { it !in groups })
}
