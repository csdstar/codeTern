package dev.remotegpt.app

import dev.remotegpt.app.data.*
import dev.remotegpt.client.*
import java.security.GeneralSecurityException
import javax.crypto.KeyGenerator
import org.junit.Assert.*
import org.junit.Test

class HistoryStorageTest {
    private val profile = HostProfile(id = "sample", endpoint = SshEndpoint("server.example", 22, "person"))
    private fun scope(profile: HostProfile = this.profile, account: String? = "account") =
        ConversationScope.forProfile(profile, account)

    @Test fun onlyServerRouteAndAccountDefineIdentity() {
        val base = scope()
        assertNull(scope(account = null).owner)
        assertNull(scope(account = " ").owner)
        assertEquals(base.target, scope(account = "other").target)
        assertNotEquals(base.owner, scope(account = "other").owner)
        assertEquals(base, scope(profile.copy(name = "New name", defaultCwd = "/new",
            endpoint = profile.endpoint.copy(credentialId = "rotated", auth = AuthKind.PASSWORD))))
        for (change in listOf(
            profile.copy(id = "another"),
            profile.copy(endpoint = profile.endpoint.copy(host = "other.example")),
            profile.copy(endpoint = profile.endpoint.copy(port = 2222)),
            profile.copy(endpoint = profile.endpoint.copy(username = "other")),
            profile.copy(jumps = listOf(SshEndpoint("bastion.example", 22, "person"))),
            profile.copy(socketPath = "/run/user/codex.sock"),
            profile.copy(codexPath = "/opt/codex"),
        )) {
            assertNotEquals(base.target, scope(change).target)
            assertNotEquals(base.owner, scope(change).owner)
        }
        val route = scope(profile.copy(jumps = listOf(profile.endpoint.copy(host = "b"), profile.endpoint)))
        assertNotEquals(route, scope(profile.copy(jumps = listOf(profile.endpoint, profile.endpoint.copy(host = "b")))))
        assertFalse(base.toString().contains("account"))
        assertFalse(base.toString().contains("server.example"))
    }

    @Test fun independentNoncesAndAuthenticatedBindingPreventCrossRowRestores() {
        val master = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val other = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val cipher = HistoryCipher.forEntry(master, "target", "space", "thread", null)
        val copy = HistoryCipher.forEntry(master, "target", "space", "thread", cipher.wrappedKey)
        val content = "实验 private text 😀".repeat(5_000)
        val sealed = cipher.encrypt("item:one", content, 4)
        assertEquals(content, copy.decrypt("item:one", sealed, 4))
        assertNotEquals(sealed, cipher.encrypt("item:one", content, 4))
        assertFalse(sealed.contains("private text"))
        fun rejected(action: () -> Any) {
            try { action(); fail("Expected integrity check to reject the payload") }
            catch (_: GeneralSecurityException) { }
            catch (_: IllegalArgumentException) { }
        }
        rejected { HistoryCipher.forEntry(master, "target", "space", "other", cipher.wrappedKey) }
        rejected { HistoryCipher.forEntry(master, "target", "other", "thread", cipher.wrappedKey) }
        rejected { HistoryCipher.forEntry(master, "other", "space", "thread", cipher.wrappedKey) }
        rejected { HistoryCipher.forEntry(other, "target", "space", "thread", cipher.wrappedKey) }
        rejected { copy.decrypt("header", sealed, 4) }
        rejected { copy.decrypt("item:two", sealed, 4) }
        rejected { copy.decrypt("item:one", sealed, 3) }
        rejected { copy.decrypt("item:one", sealed.dropLast(4), 4) }
        rejected { copy.decrypt("item:one", "invalid!", 4) }
    }

    @Test fun budgetUsesAccessOrderButNeverExtendsAgeAndHandlesOversizedRows() {
        val budget = HistoryLimits(maxAgeMs = 100, maxEntries = 2, maxBytes = 10)
        fun row(id: String, size: Long, savedAt: Long = 200) = HistoryBudgetRow("owner", id, savedAt, size)
        val entries = listOf(row("expired", 1, 100), row("too large", Long.MAX_VALUE), row("new", 6),
            row("bad", -1), row("big", 5), row("exact", 4, 101), row("last", 1))
        assertEquals(listOf("expired", "too large", "bad", "big", "last"),
            budget.evictions(entries, 200).map { it.threadId })
        assertEquals(listOf("last"), budget.evictions(listOf(row("a", 1), row("b", 1), row("last", 1)), 200)
            .map { it.threadId })
    }

    @Test fun compactWindowKeepsWholeTurnsAndEmptyFailuresWithFreshPagingBoundary() {
        val turns = (1..25).map { HistoryTurn("t$it", "completed", false) } +
            HistoryTurn("empty", "failed", true, error = "stopped")
        val items = (1..25).flatMap { n -> listOf("userMessage", "commandExecution", "agentMessage").map {
            TimelineItem("$n-$it", "t$n", it, "content", true)
        } }
        val original = Conversation("thread", items, nextCursor = "old", historyTurns = turns, itemsRevision = "rev")
        val saved = compactConversation(original)
        assertEquals(turns.drop(4), saved.historyTurns)
        assertEquals(items.drop(12), saved.items)
        assertEquals(63, saved.items.size)
        assertTrue(saved.historyTruncated)
        assertNull(saved.nextCursor)
        assertNull(saved.itemsRevision)
        assertEquals(saved, compactConversation(saved))
        val sparse = original.copy(items = items.take(3), historyTurns = turns + (1..80).map {
            HistoryTurn("empty-$it", "completed", true)
        })
        val tail = compactConversation(sparse)
        assertEquals(sparse.historyTurns.takeLast(64), tail.historyTurns)
        assertTrue(tail.items.isEmpty())
        assertTrue(tail.historyTruncated)
        assertNull(tail.itemsRevision)
    }

    @Test fun oneHugeTurnKeepsQuestionAndFinalAnswerAndCanRefetchTools() {
        val prompt = TimelineItem("u", "turn", "userMessage", "question", true)
        val answer = TimelineItem("a", "turn", "agentMessage", "answer", true)
        val tools = (1..80).map { TimelineItem("cmd$it", "turn", "commandExecution", "output", true) }
        val turn = HistoryTurn("turn", "completed", false)
        val original = Conversation("thread", listOf(prompt) + tools + answer, nextCursor = "stale",
            historyTurns = listOf(turn), itemsRevision = "stale-revision")
        val saved = planConversationCache(null, original).snapshot
        assertEquals(listOf(prompt, answer), saved.items)
        assertEquals(turn.copy(summary = true), saved.historyTurns.single())
        assertTrue(saved.historyTruncated)
        assertNull(saved.nextCursor)
        assertNull(saved.itemsRevision)
        assertEquals(saved, compactConversation(saved))
    }

    @Test fun completeSummaryKeepsRevisionButLostDetailsAndPartialTurnsNeverReuseOne() {
        val summary = HistoryTurn("turn", "completed", true)
        val original = Conversation("thread", listOf(TimelineItem("a", "turn", "agentMessage", "reply", true)),
            nextCursor = "earlier", historyTurns = listOf(summary), itemsRevision = "new")
        assertEquals(original, compactConversation(original))
        val detail = summary.copy(summary = false)
        val partial = summary.copy(nextCursor = "old-detail", detailCount = 2)
        val cropped = listOf(
            original.copy(historyTurns = listOf(partial)),
            original.copy(historyTurns = listOf(detail), items = listOf(
                TimelineItem("cmd", "turn", "commandExecution", "a".repeat(10_000), true))),
            original.copy(historyTurns = listOf(detail), items = listOf(
                original.items.single().copy(imagePaths = List(9) { "$it.png" }))),
            original.copy(historyTurns = listOf(detail), items = listOf(
                TimelineItem("patch", "turn", "fileChange", "", true,
                    fileEdits = listOf(FileEdit("file", "+".repeat(9_000)))))),
        )
        for (body in cropped) {
            val saved = compactConversation(body)
            assertNull(saved.itemsRevision)
            assertEquals(summary, saved.historyTurns.single())
            assertEquals(saved, compactConversation(saved))
        }
        val deferred = original.copy(items = listOf(TimelineItem("cmd", "turn", "commandExecution", "",
            complete = true, outputDeferred = true)), historyTurns = listOf(detail))
        assertTrue(decodeConversationCache(encodeConversationCache(deferred))!!.items.single().outputDeferred)
    }
}
