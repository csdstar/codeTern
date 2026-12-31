package dev.remotegpt.app

import dev.remotegpt.client.ThreadSummary
import dev.remotegpt.client.threadSummary
import dev.remotegpt.client.wireJson
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class ProjectThreadsTest {
    private val root = ThreadSummary("p", "Study", "/lab/work")
    private val branch = ThreadSummary("child", "Experiment", "/home/demo/.codex/worktrees/abcd/work", forkedFromId = root.id)
    private val initial = HostWorkspace(projects = listOf(ProjectProfile(root.cwd), ProjectProfile(branch.cwd)),
        threads = listOf(root, branch), selectedProject = branch.cwd)

    @Test fun metadataDecodesOldCacheAndIgnoresInvalidParents() {
        val old = """{"id":"child","title":"title","cwd":"/work"}"""
        assertNull(wireJson.decodeFromString<ThreadSummary>(old).forkedFromId)
        fun from(value: String) = threadSummary(wireJson.parseToJsonElement(
            """{"id":"child","cwd":"/work","forkedFromId":$value}""").jsonObject).forkedFromId
        assertEquals("parent", from("\"parent\""))
        listOf("null", "123", "{}", "\"child\"", "\" \"").forEach { assertNull(from(it)) }
    }

    @Test fun verifiedSourceGroupsBranchesWithoutChangingTheirExecutionDirectories() {
        val ws = initial.copy(results = mapOf(branch.id to ResultReceipt(completedTurnId = "new")))
        val listing = projectThreads(ws)
        assertEquals(root.cwd, listing.entries.single().first.path)
        assertEquals(listOf(branch, root), listing.entries.single().second)
        assertSame(branch, listing.entries.single().second.first())
        assertEquals(branch.cwd, ws.selectedProject)
        assertEquals(root.cwd, listing.displayPaths[branch.cwd])
        assertEquals(root.title, listing.sourceTitles[branch.id])
    }

    @Test fun noGuessingFromFolderNamesAndNoHiddenSourceDisclosure() {
        val orphan = initial.copy(threads = listOf(branch))
        assertEquals(listOf(branch), projectThreads(orphan).entries.last().second)
        val hidden = projectThreads(initial.copy(hiddenProjects = setOf(root.cwd)))
        // Hiding an upstream project must hide its worktree sessions too.
        assertTrue(hidden.entries.isEmpty())
        assertTrue(hidden.sourceTitles.isEmpty())
        val direct = branch.copy(cwd = "/lab/another")
        val independent = initial.copy(projects = listOf(ProjectProfile(root.cwd), ProjectProfile(direct.cwd)),
            threads = listOf(root, direct))
        assertEquals(listOf(direct), projectThreads(independent).entries.last().second)
        val other = branch.copy(id = "other", forkedFromId = null)
        assertEquals(listOf(other), projectThreads(initial.copy(threads = listOf(root, branch, other))).entries.last().second)
        val renamed = initial.copy(projects = listOf(ProjectProfile(root.cwd), ProjectProfile(branch.cwd, "Custom")))
        assertEquals("Custom", projectThreads(renamed).entries.last().first.name)
    }

    @Test fun offPageAncestorsAreMetadataOnlyAndCyclesFallBackToActualPath() = runTest {
        val middle = branch.copy(id = "middle", title = "Intermediate")
        val child = branch.copy(forkedFromId = "middle")
        val lookup = ForkParentLookups()
        val requests = mutableListOf<String>()
        val sources = lookup.resolve(listOf(child), emptyMap(), 1_000) { id ->
            requests += id
            if (id == middle.id) middle else root.copy(archived = true)
        }
        assertEquals(listOf("middle", root.id), requests)
        val ws = HostWorkspace(projects = listOf(ProjectProfile(branch.cwd)), threads = listOf(child), projectThreads = sources)
        val listing = projectThreads(ws)
        assertEquals(root.cwd, listing.entries.single().first.path)
        assertEquals(listOf(child), listing.entries.single().second)
        assertEquals("Intermediate", listing.sourceTitles[child.id])
        val cycle = ws.copy(projectThreads = mapOf(middle.id to middle.copy(forkedFromId = child.id)))
        assertEquals(branch.cwd, projectThreads(cycle).entries.single().first.path)
    }

    @Test fun missingParentsHaveABoundedReadBudgetAndMismatchedRepliesAreIgnored() = runTest {
        val children = List(12) { branch.copy(id = "t$it", forkedFromId = "missing$it") }
        val requests = mutableListOf<String>()
        val lookup = ForkParentLookups()
        repeat(2) {
            val result = lookup.resolve(children, emptyMap(), 1_000) { id -> requests += id; root }
            assertTrue(result.isEmpty())
            assertEquals(4 * (it + 1), requests.size)
        }
        assertEquals(requests.size, requests.distinct().size)
        assertTrue(lookup.resolve(listOf(branch.copy(cwd = "/other")), emptyMap(), 1_000) { error("not a worktree") }.isEmpty())
    }
}
