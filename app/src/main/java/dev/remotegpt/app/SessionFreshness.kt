package dev.remotegpt.app

import dev.remotegpt.app.data.ConversationScope
import dev.remotegpt.client.*
import kotlinx.serialization.json.*

// An account/read result is short lived. Only a route-bound digest can leave this function.
// Non-ChatGPT backends have no stable principal in the public API. The authenticated
// SSH user + route + provider mode is the narrowest observable identity there.
internal fun HostProfile.historyScope(response: JsonObject, anonymousEpoch: String = ""): ConversationScope? {
    val raw = response.obj("account")
    val identity = when (val type = parseCodexAccount(response).type) {
        "chatgpt" -> {
            fun JsonObject.field(name: String) = (get(name) as? JsonPrimitive)?.takeIf { it.isString }
                ?.content?.trim()?.takeIf { it.isNotEmpty() }
            val user = response.field("userId") ?: raw.field("email")?.lowercase() ?: return null
            val account = response.obj("workspaceRouting").field("chatgptAccountId")
                ?: raw.field("workspaceName").orEmpty()
            "chatgpt/${user.length}:$user/$account"
        }
        null -> if (response["requiresOpenaiAuth"] == JsonPrimitive(false) &&
            (response["account"] == null || response["account"] == JsonNull)) "custom" else return null
        else -> type
    }
    val isolated = if (raw.string("type") == "chatgpt" || anonymousEpoch.isBlank()) identity
        else "$identity/${anonymousEpoch.length}:$anonymousEpoch"
    return ConversationScope.forProfile(this, isolated)
}

/** Only a positive logout may drop the last offline binding. An incomplete
 * account/read is retryable even when the transport itself is healthy. */
internal sealed interface AccountRead {
    data class Verified(val scope: ConversationScope, val account: CodexAccount) : AccountRead
    data object SignedOut : AccountRead
    data object Unverified : AccountRead
}

internal fun HostProfile.accountRead(response: JsonObject): AccountRead {
    if (response["account"] == JsonNull && response["requiresOpenaiAuth"] == JsonPrimitive(true))
        return AccountRead.SignedOut
    val scope = historyScope(response) ?: return AccountRead.Unverified
    return AccountRead.Verified(scope, parseCodexAccount(response))
}

/** A routing notification is a refinement, never evidence for a different user or workspace. */
internal fun HostProfile.routesSameAccount(
    previous: ConversationScope?, response: JsonObject,
): Boolean {
    if (previous == null || parseCodexAccount(response).type != "chatgpt" ||
        response.obj("workspaceRouting").string("chatgptAccountId").isNullOrBlank()) return false
    val withoutRouting = response - "workspaceRouting"
    return historyScope(JsonObject(withoutRouting)) == previous ||
        historyScope(JsonObject(withoutRouting - "userId")) == previous
}

/** Main dispatcher only. Keep the transport private until account/read and all earlier
 * events have settled. An identity change on an established transport retires that
 * transport permanently, so queued requests cannot cross an account boundary. */
internal class AccountGate {
    var generation = 0L
        private set
    var ready = false
        private set
    private var retired = false

    enum class Change { CHECK_AGAIN, REVOKE_AND_CHECK_AGAIN, ROUTING, REPLACE }

    fun updated(routing: Boolean): Change {
        if (retired) return Change.REPLACE
        if (!ready) {
            generation++
            // API key responses have no stable user ID. A login event while
            // binding must rotate their namespace before the next read too.
            return if (routing) Change.CHECK_AGAIN else Change.REVOKE_AND_CHECK_AGAIN
        }
        if (routing) return Change.ROUTING
        retire()
        return Change.REPLACE
    }

    fun retire() {
        generation++
        retired = true
        ready = false
    }

    suspend fun <T> verify(read: suspend () -> T, bind: suspend (T) -> Unit): Boolean {
        check(!ready && !retired)
        repeat(3) {
            val ticket = generation
            val identity = read()
            if (retired) return false
            if (ticket != generation) return@repeat
            bind(identity)
            if (retired) return false
            if (ticket == generation) {
                ready = true
                return true
            }
        }
        return false
    }
}

internal fun HostWorkspace.withContextEvent(thread: String, method: String, params: JsonObject, now: Long): HostWorkspace {
    if (observing(thread)) return this
    val old = contextUsage[thread]
    val next = reduceCodexContext(old, method, params, now)
    return if (next === old) this else copy(contextUsage = if (next == null) contextUsage - thread
        else contextUsage + (thread to next))
}

internal fun HostWorkspace.withStaleThread(thread: String): HostWorkspace {
    val old = contextUsage[thread]
    // Refresh failures can be repaired while a settings write is still in flight.
    // Only the owner of that write or the loss of its subscription may release it.
    return copy(staleHistory = staleHistory + thread,
        permissionEditorThread = permissionEditorThread?.takeUnless { it == thread },
        goalEditorThread = goalEditorThread?.takeUnless { it == thread },
        contextUsage = if (old == null) contextUsage else contextUsage + (thread to old.copy(stale = true, compacting = false)))
}

internal fun HostWorkspace.withStaleConnection(unconfirmed: String): HostWorkspace {
    // A detached runtime cannot finish its pending writes. Convert them to manual
    // checks before a replacement connection can start restoring subscriptions.
    val offline = restorePermissionChecks(updatingPermissions, unconfirmed)
    return offline.copy(
        staleHistory = offline.staleHistory + conversations.keys, permissionEditorThread = null, goalEditorThread = null,
        contextUsage = offline.contextUsage.mapValues { it.value.copy(stale = true, compacting = false) },
        rateLimitsStale = true, loadingAccountRateLimits = false,
        loadingDetails = emptyMap(), loadingFullHistory = emptySet(),
    )
}

internal fun HostWorkspace.resetUsage() = copy(
    account = "", accountType = null, accountPlanType = null,
    updatingPermissions = emptySet(), permissionEditorThread = null,
    model = null, models = emptyList(), modelOptions = emptyList(), collaborationModes = emptySet(),
    modePickerThread = null, goalSupported = null, goalBusy = emptySet(), archivingThreads = emptySet(),
    accountRateLimits = null, accountRateLimitsUpdatedAt = null, loadingAccountRateLimits = false,
    rateLimitsStale = false, accountRateLimitError = false, contextUsage = emptyMap(),
)

internal fun WorkbenchState.withoutArchiveUndo(host: String): WorkbenchState =
    if (archiveUndo?.host == host) copy(archiveUndo = null) else this

internal fun WorkbenchState.withoutHostImages(host: String): WorkbenchState {
    val ws = workspaces[host] ?: return this
    val visible = previewImage?.takeUnless { it in ws.imagePreviews.values }
    return copy(previewImage = visible, workspaces = workspaces + (host to
        ws.copy(imagePreviews = emptyMap(), imageLoading = emptySet())))
}

internal fun HostWorkspace.resetHistory() = copy(
    conversations = emptyMap(), staleHistory = emptySet(), lastHistorySync = emptyMap(),
    readingAnchors = emptyMap(), loadingDetails = emptyMap(), loadingFullHistory = emptySet(),
)

/** Keep the last good report on timeouts. An event seen while a read was in flight wins. */
internal fun HostWorkspace.quotaRead(limits: AccountRateLimits?, now: Long) = if (limits == null)
    copy(loadingAccountRateLimits = false, rateLimitsStale = true, accountRateLimitError = true)
else copy(accountRateLimits = limits, accountRateLimitsUpdatedAt = now,
    accountPlanType = knownCodexPlan(limits.planType.orEmpty()) ?: accountPlanType,
    rateLimitsStale = false, loadingAccountRateLimits = false, accountRateLimitError = false)

internal fun HostWorkspace.quotaEvent(params: JsonObject, now: Long): HostWorkspace {
    // A sparse delta cannot certify a previous connection's other quota windows.
    val previous = accountRateLimits.takeUnless { rateLimitsStale }
    val next = mergeAccountRateLimits(previous, params) ?: return this
    if (next === previous) return this
    return quotaRead(next, now)
}

/** Caller serializes operations with cacheWrites. An interrupted logout must
 * finish before another login (including an indistinguishable API key) can bind. */
internal class AccountCleanup(
    private val persisted: suspend (String) -> Boolean = { false },
    private val detach: suspend (String) -> Unit,
) {
    private val pending = mutableSetOf<String>()

    suspend fun revoke(host: String) {
        pending += host
        finish(host)
    }

    suspend fun finish(host: String) {
        if (host !in pending && !persisted(host)) return
        detach(host)
        pending.remove(host)
    }

    fun forget(host: String) { pending.remove(host) }
}

/** Tokens are process-local. Deleting a host and creating it again never revives a suspended operation. */
internal class HistoryEpochs {
    private val active = mutableMapOf<String, Any>()
    operator fun get(host: String): Any = active.getOrPut(host) { Any() }
    fun invalidate(host: String) { active.remove(host) }
    fun clear() { active.clear() }
}

/** Only body delivery may enrich a completed turn. A delayed start must not
 * replace the active turn's usage, change the receipt, or schedule queue work. */
internal fun HostWorkspace.obsoleteTurnEvent(thread: String, method: String, params: JsonObject): Boolean {
    val start = method == "turn/started"
    if (!start && method != "thread/tokenUsage/updated") return false
    val id = (if (start) params.obj("turn").string("id") else params.string("turnId"))
        ?.takeIf { it.isNotBlank() } ?: return true
    val receipt = results[thread]
    val body = conversations[thread]
    if (!start) {
        // A final usage report can arrive after completion, even before the first report.
        val newest = body?.activeTurn ?: body?.historyTurns?.lastOrNull()?.id ?: receipt?.turnId
        if (newest == id) return false
    }
    if (receipt?.turnId == id && receipt.status in setOf("failed", "completed", "interrupted")) return true
    return Timeline.ended(body, id)
}
