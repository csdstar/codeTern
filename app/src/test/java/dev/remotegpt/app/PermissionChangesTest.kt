package dev.remotegpt.app

import dev.remotegpt.client.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
    private val markers = mutableListOf<Boolean>()
    private var checkpoint: suspend (Boolean) -> Unit = { markers += it }
    private suspend fun submit(write: suspend () -> Unit) = changes.submit("a",
        current = { true }, update = { ws = it(ws) }, unconfirmed = "check again",
        invalidateHistory = { invalidations++ }, checkpoint = checkpoint,
        readyToWrite = { "a" !in ws.staleHistory && "a" !in ws.threadProblems }, write = write)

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

    @Test fun checkpointPrecedesDispatchAndOnlyDefiniteOutcomesClearIt() = runTest {
        assertTrue(submit { assertEquals(listOf(true), markers) })
        assertEquals(listOf(true, false), markers)
        markers.clear()
        assertTrue(runCatching { submit { throw RpcException(-32601, "unsupported") } }.isFailure)
        assertEquals(listOf(true, false), markers)
        markers.clear()
        assertFalse(submit { throw UncertainDelivery("thread/settings/update", Exception()) })
        assertEquals(listOf(true), markers)
        val restored = initial.restorePermissionChecks(setOf("a"), "retry")
        assertFalse(restored.canResumePermissions("a", manual = false, resumed = summary))
        assertFalse(restored.canEditSession("a", false))
        assertEquals(draft, restored.drafts["a"])
    }

    @Test fun failedOrStaleCheckpointCannotSendPermissions() = runTest {
        var calls = 0
        checkpoint = { throw java.io.IOException("cannot save") }
        assertTrue(runCatching { submit { calls++ } }.exceptionOrNull() is java.io.IOException)
        assertEquals(initial, ws)
        checkpoint = { sync.closed("a"); ws = initial }
        assertFalse(submit { calls++ })
        assertEquals(0, calls)
    }

    @Test fun preWriteNotificationCannotOverrideAnAckAndPreWriteFailureBlocksDispatch() = runTest {
        checkpoint = { if (it) changes.observe("a", report) }
        assertTrue(submit {})
        checkpoint = { if (it) ws = ws.withStaleThread("a") }
        assertFalse(submit { fail("Stale subscription cannot write after waiting for storage") })
        assertTrue(ws.requiresPermissionCheck("a"))
    }

    @Test fun restoringChecksAgainCannotEraseExistingWriterConflicts() {
        val occupied = initial.copy(threadProblems = mapOf("a" to ThreadProblem("busy", writerConflict = true)))
        val restored = occupied.restorePermissionChecks(setOf("a"), "verify")
        assertTrue(restored.observing("a"))
        assertTrue(restored.requiresPermissionCheck("a"))
        assertSame(restored, restored.restorePermissionChecks(setOf("a"), "later"))
    }

    @Test fun overlappingPolicyReportRestoresTheManualCheckBeforeUnlocking() = runTest {
        assertFalse(changes.finishReview("a") {
            markers += it
            changes.observe("a", buildJsonObject { put("approvalPolicy", "never") })
        })
        assertEquals(listOf(false, true), markers)
        assertTrue(changes.finishReview("a") {
            changes.observe("b", report)
            changes.observe("a", buildJsonObject { put("model", "new") })
        })
        val empty = HostWorkspace(drafts = mapOf("a" to Draft()), threadProblems = mapOf(
            "a" to ThreadProblem("unavailable", unavailable = true, recheckPermissions = true)))
        assertFalse(canRemoveEmptyRecord(empty, "a"))
    }

    @Test fun policyChangedDuringResumeCannotClearEvenBeforeTheStorageLock() = runTest {
        val review = changes.startReview("a")
        changes.observe("a", buildJsonObject { put("sandboxPolicy", "readOnly") })
        assertFalse(changes.finishReview("a", review) { markers += it })
        assertTrue(markers.isEmpty())

        val next = changes.startReview("a")
        changes.observe("b", report)
        changes.observe("a", buildJsonObject { put("effort", "high") })
        assertTrue(changes.finishReview("a", next) { markers += it })
        assertEquals(listOf(false), markers)
    }

    @Test fun replacementRuntimeCannotAcceptAReviewAlreadyClearingStorage() = runTest {
        var current = true
        assertFalse(changes.finishReview("a", current = { current }) { pending ->
            markers += pending
            current = false
        })
        assertEquals(listOf(false, true), markers)
        assertFalse(changes.finishReview("a", current = { false }) { fail("Retired connection wrote to storage") })
    }

    @Test fun subscriptionChangeDuringReviewCannotClearTheDurableCheck() = runTest {
        sync.closed("a")
        val clearing = CompletableDeferred<Unit>()
        val review = async(start = CoroutineStart.UNDISPATCHED) {
            changes.finishReview("a") { pending ->
                markers += pending
                if (!pending) clearing.await()
            }
        }
        sync.closed("a") // thread/closed while the DataStore edit is suspended
        clearing.complete(Unit)
        assertFalse(review.await())
        assertEquals(listOf(false, true), markers)
    }

    @Test fun cancelledReviewRestoresTheDurableCheckEvenIfStorageAlreadyCommitted() = runTest {
        val markerCleared = CompletableDeferred<Unit>()
        val review = launch(start = CoroutineStart.UNDISPATCHED) {
            changes.finishReview("a") { pending ->
                if (pending) currentCoroutineContext().ensureActive()
                markers += pending
                if (!pending) markerCleared.await()
            }
        }
        review.cancelAndJoin()
        assertTrue(review.isCancelled)
        assertEquals(listOf(false, true), markers)
    }

    @Test fun aFailedRepairCannotHideExplicitReviewCancellation() = runTest {
        val cancelled = CancellationException("review cancelled")
        val diskError = java.io.IOException("storage not writable")
        val failure = runCatching {
            changes.finishReview("a") { pending ->
                if (pending) throw diskError
                throw cancelled
            }
        }.exceptionOrNull()
        assertSame(cancelled, failure)
        // Gradle enables coroutine stacktrace recovery. withContext can rethrow a copy
        // whose cause is the original IOException. Preserve the identity check on that chain.
        val repair = cancelled.suppressed.single()
        assertTrue(repair is java.io.IOException)
        assertTrue(generateSequence(repair) { it.cause }.any { it === diskError })
    }

    @Test fun failedClearRequiresAReadEvenAfterAnAcknowledgement() = runTest {
        checkpoint = { if (!it) throw java.io.IOException("cannot clear") }
        assertTrue(runCatching { submit {} }.exceptionOrNull() is java.io.IOException)
        assertTrue(ws.requiresPermissionCheck("a"))
        assertFalse(sync.isSubscribed("a"))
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
