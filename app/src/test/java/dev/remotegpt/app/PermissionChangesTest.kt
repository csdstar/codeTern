package dev.remotegpt.app

import dev.remotegpt.client.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class PermissionChangesTest {
    private val summary = ThreadSummary("a", "title", "/work", approvalPolicy = "on-request", sandboxPolicy = "read-only")
    private val draft = Draft(queued = listOf(QueuedInput("q", MessageInput("next"))))
    private val initial = HostWorkspace(connection = ConnectionStatus.ONLINE, selectedThread = "a",
        selectedSummary = summary, threads = listOf(summary), drafts = mapOf("a" to draft),
        results = mapOf("a" to ResultReceipt("one", "completed")))
    private var ws = initial
    private val sync = SessionSync().apply { created("a") }
    private val queue = LocalQueue(sync).apply { add("q", trigger("a", "one")) }
    private val changes = PermissionChanges(sync, queue)
    private var invalidations = 0
    private suspend fun submit(write: suspend () -> Unit) = changes.submit("a",
        current = { true }, update = { ws = it(ws) }, unconfirmed = "check again",
        invalidateHistory = { invalidations++ }, write = write)

    private val report = buildJsonObject {
        put("approvalPolicy", "never")
        put("sandboxPolicy", buildJsonObject { put("type", "dangerFullAccess") })
    }

    @Test fun settingsReportDuringFailedRefreshCannotUnlockOrConfirmATimedOutWrite() = runTest {
        val completion = CompletableDeferred<Unit>()
        val change = async(start = CoroutineStart.UNDISPATCHED) { submit { completion.await() } }
        changes.observe("a", report)
        ws = ws.afterSettings(summary.withSettingsUpdate(buildJsonObject {
            put("threadId", "a")
            put("threadSettings", report)
        }))
        ws = ws.withStaleThread("a").copy(threadProblems = mapOf("a" to ThreadProblem("refresh failed")))
        // A history repair clears ordinary errors before the settings RPC times out.
        ws = ws.copy(staleHistory = emptySet(), threadProblems = emptyMap())
        assertFalse(ws.canEditSession("a", false))
        assertNull(queue.claim(ws, "a", "one"))
        ws = ws.copy(selectedThread = "b", selectedSummary = null)
        completion.completeExceptionally(UncertainDelivery("thread/settings/update", Exception("timeout")))
        assertFalse(change.await())
        assertEquals(1, invalidations)
        assertFalse(sync.isSubscribed("a"))
        assertTrue(ws.requiresPermissionCheck("a"))
        assertTrue(ws.updatingPermissions.isEmpty())
        assertNull(ws.threads.single().approvalPolicy)
        assertNull(ws.threads.single().sandboxPolicy)
        assertEquals(draft, ws.drafts["a"])
        assertFalse(ws.canResumePermissions("a", manual = false))
        assertFalse(ws.canResumePermissions("a", manual = false, resumed = summary))
        assertTrue(ws.canResumePermissions("b", manual = false))
        for (incomplete in listOf(summary.copy(approvalPolicy = null), summary.copy(sandboxPolicy = null),
            summary.copy(id = "other"), summary.copy(awaitingFirstMessage = true))) {
            assertFalse(ws.canResumePermissions("a", manual = true, resumed = incomplete))
        }
        assertTrue(ws.canResumePermissions("a", manual = true, resumed = summary))
        sync.created("a")
        assertNull(queue.claim(initial, "a", "one"))
    }

    @Test fun matchingOrMalformedReportDoesNotReplaceARequestAcknowledgement() = runTest {
        for (settings in listOf(report, buildJsonObject {
            put("approvalPolicy", JsonPrimitive(false))
            put("sandboxPolicy", JsonPrimitive(3))
        })) {
            sync.created("a")
            ws = initial
            assertFalse(submit {
                changes.observe("a", settings)
                throw UncertainDelivery("thread/settings/update", Exception())
            })
            assertTrue(ws.requiresPermissionCheck("a"))
            assertFalse(sync.isSubscribed("a"))
        }
    }

    @Test fun onlyAcknowledgedWritesUseTheRequestedPolicyOrTheLatestFullReport() = runTest {
        assertTrue(submit {
            changes.observe("b", report)
            changes.observe("a", buildJsonObject { put("model", "other") })
        })
        assertFalse(submit { changes.observe("a", report) })
        val failure = RpcException(-32601, "unsupported", "thread/settings/update")
        assertSame(failure, runCatching { submit { throw failure } }.exceptionOrNull())
        assertEquals(0, invalidations)
        assertEquals(initial, ws)
        assertNotNull(queue.claim(ws, "a", "one"))
    }

    @Test fun lateOutcomeCannotClearOrRevokeAReplacementSubscription() = runTest {
        val old = CompletableDeferred<Unit>()
        val prior = async(start = CoroutineStart.UNDISPATCHED) { submit { old.await() } }
        sync.closed("a")
        ws = initial
        sync.created("a")
        val next = CompletableDeferred<Unit>()
        val pending = async(start = CoroutineStart.UNDISPATCHED) { submit { next.await() } }
        old.completeExceptionally(UncertainDelivery("thread/settings/update", Exception()))
        assertFalse(prior.await())
        assertTrue(sync.isSubscribed("a"))
        assertTrue("a" in ws.updatingPermissions)
        assertEquals(0, invalidations)
        next.complete(Unit)
        assertTrue(pending.await())
        assertEquals(initial, ws)
    }

    @Test fun disconnectPreservesManualChecksForEveryPendingThreadAcrossReconnect() {
        val pending = initial.copy(updatingPermissions = setOf("a", "b"),
            threadProblems = mapOf("other" to ThreadProblem("busy", writerConflict = true)))
        val reconnected = pending.withStaleConnection("verify both").copy(connection = ConnectionStatus.ONLINE)
        assertTrue(reconnected.updatingPermissions.isEmpty())
        assertTrue(reconnected.observing("other"))
        assertNull(reconnected.selectedSummary?.approvalPolicy)
        assertNull(reconnected.selectedSummary?.sandboxPolicy)
        assertEquals(draft, reconnected.drafts["a"])
        for (thread in listOf("a", "b")) {
            assertTrue(thread in reconnected.staleHistory)
            assertEquals("verify both", reconnected.threadProblems[thread]?.detail)
            assertFalse(reconnected.canResumePermissions(thread, manual = false))
        }
        assertEquals(reconnected, reconnected.withStaleConnection("second interruption"))
    }

    @Test fun cancellationAfterDispatchStillRevokesQueueAuthority() = runTest {
        val write = launch(start = CoroutineStart.UNDISPATCHED) { submit { CompletableDeferred<Unit>().await() } }
        write.cancelAndJoin()
        assertTrue(write.isCancelled)
        assertTrue(ws.requiresPermissionCheck("a"))
        assertEquals(1, invalidations)
        assertEquals(draft, ws.drafts["a"])
        assertFalse(sync.isSubscribed("a"))
    }
}
