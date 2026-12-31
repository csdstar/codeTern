package dev.remotegpt.app

import dev.remotegpt.client.ThreadSummary

internal fun ThreadSummary.forkSourceId(known: Map<String, ThreadSummary>) = forkedFromId ?: known[id]?.forkedFromId

internal fun Map<String, ThreadSummary>.withThreadSummaries(threads: List<ThreadSummary>) =
    this + threads.associateBy({ it.id }, { thread ->
        val source = thread.forkSourceId(this)
        if (source != thread.forkedFromId) thread.copy(forkedFromId = source) else thread
    })

/** Keep just the metadata needed to group cached forks and label their sources. */
internal fun Map<String, ThreadSummary>.forkProjectMetadata(): List<ThreadSummary> {
    val sourceIds = values.mapNotNullTo(mutableSetOf(), ThreadSummary::forkedFromId)
    return values.filter { it.forkedFromId != null || it.id in sourceIds }
        .map { ThreadSummary(it.id, it.title, it.cwd, forkedFromId = it.forkedFromId) }
}

internal class ForkParentLookups {
    private val retryAfter = mutableMapOf<String, Long>()

    fun next(known: Map<String, ThreadSummary>, now: Long): String? {
        val id = known.values.firstNotNullOfOrNull { thread ->
            thread.forkedFromId?.takeIf { thread.cwd.isCodexWorktree() && it !in known && now >= (retryAfter[it] ?: 0L) }
        } ?: return null
        // Discovery runs regularly. A transient failure can retry on a later
        // pass without repeatedly reading the same source within one batch.
        retryAfter[id] = now + 15_000
        return id
    }

    /** Only metadata for explicitly linked worktrees. Never attach to another session for a label. */
    suspend fun resolve(
        threads: List<ThreadSummary>, cached: Map<String, ThreadSummary>, now: Long,
        read: suspend (String) -> ThreadSummary?,
    ): Map<String, ThreadSummary> {
        val known = cached.withThreadSummaries(threads).toMutableMap()
        val found = mutableMapOf<String, ThreadSummary>()
        repeat(4) {
            val id = next(known, now) ?: return found
            val parent = read(id)
            if (parent?.id == id && parent.cwd.isProjectRoot()) {
                found[id] = parent
                known[id] = parent
                resolved(id)
            }
        }
        return found
    }

    fun resolved(id: String) { retryAfter.remove(id) }
    fun clear() { retryAfter.clear() }
}

/** Project-list grouping never changes the session or workspace working directory. */
internal class ThreadProjects(known: Map<String, ThreadSummary>, visible: List<ThreadSummary>) {
    private val sessions = known.withThreadSummaries(visible)

    fun parent(thread: ThreadSummary) = thread.forkSourceId(sessions)?.let(sessions::get)

    fun path(thread: ThreadSummary): String {
        val cwd = projectPath(thread.cwd)
        var path = cwd
        var current = thread
        val visited = mutableSetOf(thread.id)
        while (path.isCodexWorktree()) {
            if (visited.size > MAX_FORK_DEPTH) return cwd
            val parent = parent(current) ?: break
            if (!visited.add(parent.id)) return cwd
            if (!parent.cwd.isProjectRoot()) return cwd
            current = parent
            path = projectPath(parent.cwd)
        }
        return path
    }

    fun isHidden(thread: ThreadSummary, hidden: Set<String>): Boolean =
        projectPath(thread.cwd) in hidden || path(thread) in hidden

    fun profiles(saved: List<ProjectProfile>, threadsByProject: Map<String, List<ThreadSummary>>, hidden: Set<String>): List<ProjectProfile> {
        // Legacy caches may already contain a project card for the fork's worktree.
        // Keep independently used paths, even if another thread at that path moved.
        val redundant = sessions.values.groupBy { projectPath(it.cwd) }.filter { (cwd, threads) ->
            threads.all { path(it) != cwd }
        }
        val retained = saved.filterNot { profile ->
            val forks = redundant[profile.path] ?: return@filterNot false
            profile.name == projectName(profile.path) || forks.all { isHidden(it, hidden) }
        }
        return (retained + threadsByProject.keys.map { ProjectProfile(it) })
            .distinctBy { it.path }.filterNot { it.path in hidden }
    }
}
