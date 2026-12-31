package dev.remotegpt.app

import dev.remotegpt.client.ThreadSummary

private const val MAX_FORK_DEPTH = 16

private fun String.isCodexWorktree(): Boolean {
    if (!startsWith('/')) return false
    val tail = substringAfter("/.codex/worktrees/", "").trimEnd('/')
    return '/' in tail && tail.split('/').none { it.isEmpty() || it == "." || it == ".." }
}

private fun String.isProjectRoot() = startsWith('/') && none(Char::isISOControl) &&
    split('/').none { it == "." || it == ".." }

/** Follow only explicit server IDs. At most four metadata reads per pass, once per missing parent per connection. */
internal class ForkSourceLookup {
    private val attempted = mutableSetOf<String>()

    suspend fun resolve(
        threads: List<ThreadSummary>,
        cached: Map<String, ThreadSummary>,
        read: suspend (String) -> ThreadSummary?,
    ): Map<String, ThreadSummary> {
        val known = threads.associateBy { it.id }
        val parents = mutableMapOf<String, ThreadSummary>()
        var budget = 4
        for (thread in threads) {
            if (thread.forkedFromId == null) continue
            var current = thread
            val seen = mutableSetOf(thread.id)
            for (depth in 0 until MAX_FORK_DEPTH) {
                val id = current.forkedFromId ?: break
                if (!seen.add(id)) break
                val parent = known[id] ?: parents[id] ?: cached[id] ?: run {
                    if (!current.cwd.isCodexWorktree() || budget <= 0 || !attempted.add(id)) null
                    else {
                        budget--
                        read(id)
                    }
                }
                if (parent == null || parent.id != id || !parent.cwd.isProjectRoot()) break
                parents[id] = parent
                if (!parent.cwd.isCodexWorktree()) break
                current = parent
            }
        }
        return parents
    }
}

internal data class ProjectThreads(
    val entries: List<Pair<ProjectProfile, List<ThreadSummary>>>,
    val sourceTitles: Map<String, String>,
    val displayPaths: Map<String, String>,
)

/** Presentation only. A label or group must never change cwd, terminal paths, or the target for a new turn. */
internal fun projectThreads(ws: HostWorkspace): ProjectThreads {
    val known = ws.forkSources + ws.threads.associateBy { it.id }
    val projects = ws.projects.filterNot { it.path in ws.hiddenProjects }.associateByTo(linkedMapOf()) { it.path }
    val titles = mutableMapOf<String, String>()
    val groups = mutableMapOf<String, MutableList<ThreadSummary>>()
    val moved = mutableMapOf<String, String>()
    val seen = mutableSetOf<String>()
    for (thread in ws.threads) {
        val actual = projectPath(thread.cwd)
        if (actual in ws.hiddenProjects || (ws.archived && thread.awaitingFirstMessage) || !seen.add(thread.id)) continue
        var group = actual
        if (thread.forkedFromId != null) {
            val source = known[thread.forkedFromId]
            if (source != null && projectPath(source.cwd) !in ws.hiddenProjects && source.title.isNotBlank())
                titles[thread.id] = source.title
            if (actual.isCodexWorktree()) {
                var current = thread
                val visited = mutableSetOf(thread.id)
                for (depth in 0 until MAX_FORK_DEPTH) {
                    val parent = known[current.forkedFromId ?: break] ?: break
                    val path = projectPath(parent.cwd)
                    if (!visited.add(parent.id) || !path.isProjectRoot() || path in ws.hiddenProjects) break
                    if (!path.isCodexWorktree()) {
                        group = path
                        projects.putIfAbsent(path, ProjectProfile(path))
                        moved[actual] = path
                        break
                    }
                    current = parent
                }
            }
        }
        groups.getOrPut(group) { mutableListOf() }.add(thread)
    }
    val order = compareByDescending<ThreadSummary> { ws.results[it.id]?.unread == true }.thenByDescending { it.updatedAt }
    val entries = projects.values.mapNotNull { project ->
        val path = project.path
        val members = groups[path]
        // Keep custom labels and worktrees that still have independent conversations.
        if (members == null && path in moved && project.name == projectName(path)) null
        else project to members.orEmpty().sortedWith(order)
    }
    return ProjectThreads(entries, titles, moved.filterKeys { it !in groups })
}
