package dev.remotegpt.app

import dev.remotegpt.client.RpcException
import dev.remotegpt.client.SessionSync
import dev.remotegpt.client.ThreadSummary
import dev.remotegpt.client.UncertainDelivery
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject

/** Owned by one connection on the state dispatcher. A notification describes current
 * settings but carries no request ID, so even a matching report cannot confirm a write. */
internal class PermissionChanges(private val sessions: SessionSync, private val queue: LocalQueue) {
    private class Change(var reported: Boolean = false)
    private val active = mutableMapOf<String, Change>()

    private val reviews = mutableMapOf<String, Any>()

    fun observe(thread: String, settings: JsonObject) {
        if ("approvalPolicy" in settings || "sandboxPolicy" in settings) reviews.remove(thread)
        if ("approvalPolicy" in settings && "sandboxPolicy" in settings) active[thread]?.reported = true
    }

    /** A newer policy received while clearing the durable marker invalidates
     * the resume snapshot. The subscription mutex serializes reviews per thread. */
    suspend fun finishReview(thread: String, checkpoint: suspend (Boolean) -> Unit): Boolean {
        val ticket = Any()
        reviews[thread] = ticket
        try {
            checkpoint(false)
            if (reviews[thread] === ticket) return true
            checkpoint(true)
            return false
        } finally {
            if (reviews[thread] === ticket) reviews.remove(thread)
        }
    }

    /** Called inside writeThread after checking the subscription. Return true only
     * for a successful ACK without a newer complete server report. */
    suspend fun submit(
        thread: String, current: () -> Boolean, update: ((HostWorkspace) -> HostWorkspace) -> Unit,
        unconfirmed: String, invalidateHistory: () -> Unit, checkpoint: suspend (Boolean) -> Unit,
        readyToWrite: () -> Boolean, write: suspend () -> Unit,
    ): Boolean {
        val version = sessions.subscriptionVersion(thread)
        val change = Change()
        active[thread] = change
        fun ownsRequest() = current() && active[thread] === change && sessions.canSend(thread, version)
        fun uncertain() {
            if (!ownsRequest()) return
            queue.pause(thread)
            sessions.closed(thread)
            update { it.pendingPolicyUnknown(thread, unconfirmed) }
            invalidateHistory()
        }
        suspend fun confirmed() {
            if (!ownsRequest()) return
            try { checkpoint(false) }
            catch (e: Exception) {
                uncertain()
                throw e
            }
        }
        update { it.copy(updatingPermissions = it.updatingPermissions + thread, permissionEditorThread = null) }
        try {
            // A process death at any point after this write requires a manual read.
            checkpoint(true)
            if (!ownsRequest()) return false
            if (!readyToWrite()) {
                uncertain()
                return false
            }
            // Reports observed while persisting the marker predate the RPC.
            change.reported = false
            try { write() }
            catch (e: RpcException) {
                confirmed() // explicit rejection, no change was applied
                throw e
            }
            confirmed()
            return ownsRequest() && !change.reported
        } catch (_: UncertainDelivery) {
            uncertain()
            return false
        } catch (e: CancellationException) {
            uncertain()
            throw e
        } finally {
            if (ownsRequest()) update { it.copy(updatingPermissions = it.updatingPermissions - thread) }
            if (active[thread] === change) active.remove(thread)
        }
    }
}

internal fun HostWorkspace.restorePermissionChecks(threads: Set<String>, detail: String): HostWorkspace =
    threads.fold(this) { ws, thread ->
        val problem = ws.threadProblems[thread]
        when {
            problem?.recheckPermissions == true -> ws
            problem?.writerConflict == true -> ws.copy(threadProblems = ws.threadProblems +
                (thread to problem.copy(recheckPermissions = true)))
            else -> ws.pendingPolicyUnknown(thread, detail)
        }
    }

internal fun HostWorkspace.requiresPermissionCheck(thread: String) =
    threadProblems[thread]?.recheckPermissions == true

/** Neither a cached summary, a partial resume nor an unattended poll can clear
 * an ambiguous permission change. The existing Check again action re-reads it. */
internal fun HostWorkspace.canResumePermissions(thread: String, manual: Boolean, resumed: ThreadSummary? = null) =
    !requiresPermissionCheck(thread) || manual && (resumed == null || resumed.id == thread &&
        !resumed.awaitingFirstMessage && resumed.approvalPolicy != null && resumed.sandboxPolicy != null)
