package dev.remotegpt.app

import dev.remotegpt.app.data.*
import dev.remotegpt.client.*
import java.security.GeneralSecurityException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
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

    @Test fun pendingCleanupAtomicallyBlocksOfflineAccessAndKeepsOnlyBoundLegacyOwnership() {
        val account = scope()
        val offline = scope(account = null)
        val active = HistorySourceRow(profile.id, account.target, account.owner, null)
        assertEquals(account, offline.active(active))
        for (prior in listOf(null, active.copy(owner = null), active, active.copy(legacyOwner = account.owner))) {
            val revoked = prior.beginCleanup(profile.id)
            assertTrue(revoked.cleanupPending)
            assertNull(revoked.owner)
            assertNotEquals(account.target, revoked.target)
            assertNull(offline.active(revoked))
            assertEquals(revoked, revoked.beginCleanup(profile.id))
            val cleared = revoked.deactivated()
            if (prior?.legacyOwner == null) assertNull(cleared)
            else {
                assertEquals(prior.copy(owner = null), cleared)
                assertFalse(checkNotNull(cleared).cleanupPending)
                assertNull(offline.active(cleared))
            }
        }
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

    @Test fun invalidLegacyRowsAndNoncontiguousHeadersNeverBecomeTrustedBaselines() {
        val one = Conversation("one", listOf(TimelineItem("a", "turn", "agentMessage", "ok", true)))
        val two = one.copy(threadId = "two")
        assertNull(decodeConversationCache(listOf(wireJson.encodeToString(one), wireJson.encodeToString(two))))
        val header = ConversationChunkRow("host", "one", 0, encodeConversationCache(one).single())
        assertEquals(one, decodeStoredConversation(ConversationCacheRows(listOf(header), emptyList())))
        assertNull(decodeStoredConversation(ConversationCacheRows(listOf(header.copy(chunkIndex = 2)), emptyList())))
        val orphan = ConversationItemRow("host", "one", "unknown", 0, "{}")
        assertNull(decodeStoredConversation(ConversationCacheRows(listOf(header), listOf(orphan))))
        val patch = planConversationCache(null, one)
        val json = patch.changed.values.single().single()
        val item = orphan.copy(itemKey = cacheTag(one.items.single().identityKey), json = json)
        val rows = ConversationCacheRows(listOf(header.copy(json = checkNotNull(patch.header))), listOf(item))
        assertEquals(one, decodeStoredConversation(rows, ::cacheTag))
        assertNull(decodeStoredConversation(rows.copy(items = listOf(item.copy(chunkIndex = 1))), ::cacheTag))
        assertNull(decodeStoredConversation(rows.copy(items = listOf(item.copy(json = "{}"))), ::cacheTag))
    }

    @Test fun payloadBudgetKeepsCompleteTurnsAndLimitsStructuredAndSingleHugeMessages() {
        val large = "x".repeat(1024 * 1024)
        val turns = (1..20).map { HistoryTurn("t$it", "completed", true) }
        val messages = turns.flatMap { turn -> listOf(
            TimelineItem("q", turn.id, "userMessage", "question", true),
            TimelineItem("a", turn.id, "agentMessage", large, true),
        ) }
        val input = Conversation("thread", messages, nextCursor = "old", historyTurns = turns, itemsRevision = "rev")
        val compact = compactConversation(input)
        assertEquals(turns.takeLast(3), compact.historyTurns)
        assertEquals(messages.takeLast(6), compact.items)
        assertTrue(compact.historyTruncated)
        assertNull(compact.itemsRevision)
        assertNull(compact.nextCursor)
        assertEquals(compact, compactConversation(compact))

        val oversized = "x".repeat(MAX_CACHE_CHARS.toInt() + 1)
        val finalTurn = HistoryTurn("last", "completed", false)
        val prompt = TimelineItem("q", "last", "userMessage", "question", true)
        val result = TimelineItem("a", "last", "agentMessage", "answer", true)
        val dynamic = TimelineItem("tool", "last", "dynamicToolCall", "", true,
            dynamicToolCall = DynamicToolCallDetails("view", arguments = JsonPrimitive(oversized)))
        val full = input.copy(items = listOf(prompt, dynamic, result), historyTurns = listOf(finalTurn))
        val summary = planConversationCache(null, full).snapshot
        assertEquals(listOf(prompt, result), summary.items)
        assertTrue(summary.historyTruncated)
        assertTrue(summary.historyTurns.single().summary)
        assertNull(summary.itemsRevision)
        val omitted = compactConversation(full.copy(items = listOf(prompt, result.copy(text = oversized))))
        assertEquals(listOf(prompt), omitted.items)
        assertTrue(omitted.historyTurns.single().summary)
        assertTrue(omitted.historyTruncated)
        assertEquals(omitted, compactConversation(omitted))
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
