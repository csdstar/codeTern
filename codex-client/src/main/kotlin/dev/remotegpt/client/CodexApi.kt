package dev.remotegpt.client

import kotlinx.coroutines.delay
import kotlinx.serialization.json.*

class CodexApi(val rpc: RpcClient) {
    private fun configuredThread(result: JsonObject): ThreadSummary {
        val thread = threadSummary(result.obj("thread"))
        return thread.copy(
            model = result.string("model") ?: thread.model,
            reasoningEffort = result.string("reasoningEffort") ?: thread.reasoningEffort,
            // Nested metadata can predate a settings change. Only absent fields
            // may inherit it. Explicit nulls and unsupported policies stay unknown.
            approvalPolicy = if ("approvalPolicy" in result) parseApprovalPolicy(result) else thread.approvalPolicy,
            sandboxPolicy = if ("sandboxPolicy" in result || "sandbox" in result) parseSandboxPolicy(result)
                else thread.sandboxPolicy,
        )
    }
    suspend fun threads(cursor: String? = null, archived: Boolean = false): Page<ThreadSummary> {
        val result = rpc.request("thread/list", jsonObject("limit" to JsonPrimitive(40), "cursor" to str(cursor),
            "archived" to JsonPrimitive(archived),
            "modelProviders" to JsonArray(emptyList()), "sortKey" to JsonPrimitive("updated_at")))
        return Page(result.array("data").map { threadSummary(it.jsonObject, archived) }.distinctBy { it.id }, result.string("nextCursor"))
    }

    suspend fun resume(id: String): JsonObject {
        val params = jsonObject("threadId" to str(id), "excludeTurns" to JsonPrimitive(true))
        return try {
            rpc.request("thread/resume", params)
        } catch (e: RpcException) {
            // This specific readiness failure can briefly occur while the rollout store starts.
            // Do not retry writer conflicts, generic method errors, timeouts, or mutations.
            if (e.method != "thread/resume" || e.code != -32601 || e.message?.trim() != "list_turns is not supported yet") throw e
            delay(300)
            rpc.request("thread/resume", params)
        }
    }
    suspend fun read(id: String) = rpc.request("thread/read", jsonObject("threadId" to str(id)))
    /** Read-only discovery across every loaded-thread page, independent of UI filters. */
    suspend fun loadedThreads(): List<String> {
        val ids = linkedSetOf<String>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val page = rpc.request("thread/loaded/list", jsonObject("limit" to JsonPrimitive(100), "cursor" to str(cursor)))
            ids += page.array("data").mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            cursor = page.string("nextCursor")
            check(cursor == null || cursors.add(cursor)) { "Repeated loaded-thread cursor" }
        } while (cursor != null)
        return ids.toList()
    }

    /** Only a well-formed, exhausted page can signal a rollback to zero turns. */
    suspend fun latestTurnStatus(id: String): JsonObject? {
        val page = historyHeaders(id, limit = 1)
        val rows = page.historyRows()
        if (rows.isEmpty()) {
            check(page.historyCursor() == null) { "Incomplete empty history header" }
            return null
        }
        return rows.singleOrNull() as? JsonObject ?: error("Invalid latest history header")
    }

    suspend fun historyHeaders(id: String, limit: Int = 4, cursor: String? = null) =
        turns(id, cursor, limit, "notLoaded")

    suspend fun historySummary(id: String, cursor: String? = null, limit: Int = 4,
        allowFullFallback: Boolean = true): JsonObject = try {
        turns(id, cursor, limit, "summary")
    } catch (error: RpcException) {
        // Never turn background polling into an unbounded history transfer.
        if (!allowFullFallback || !error.unknownVariant("thread/turns/list", "summary")) throw error
        history(id, cursor, limit = 1)
    }

    suspend fun history(id: String, cursor: String? = null, limit: Int = 20) =
        turns(id, cursor, limit, "full")

    private suspend fun turns(id: String, cursor: String?, limit: Int, view: String): JsonObject {
        require(id.isNotBlank() && limit > 0 && cursor?.isBlank() != true)
        return rpc.request("thread/turns/list", jsonObject("threadId" to str(id), "cursor" to str(cursor),
            "limit" to JsonPrimitive(limit), "sortDirection" to str("desc"), "itemsView" to str(view)))
    }

    suspend fun turnItems(id: String, turnId: String, cursor: String? = null, limit: Int = 40,
        deferOutput: Boolean = true, known: Conversation? = null): JsonObject {
        require(id.isNotBlank() && turnId.isNotBlank() && limit > 0 && cursor?.isBlank() != true)
        val params = buildJsonObject {
            put("threadId", id); put("turnId", turnId); put("sortDirection", "asc"); put("limit", limit)
            cursor?.let { put("cursor", it) }
            if (deferOutput) putJsonObject("deferOutput") {
                put("commandExecution", true); put("mcpToolCall", true)
            }
        }
        return try {
            rpc.request("thread/items/list", params)
        } catch (error: RpcException) {
            if (cursor != null || known == null || !error.missingItemList()) throw error
            singleTurnItems(id, turnId, known) ?: throw error
        }
    }

    suspend fun readOutput(id: String, turnId: String, itemId: String): JsonObject {
        require(id.isNotBlank() && turnId.isNotBlank() && itemId.isNotBlank())
        return rpc.request("thread/items/read", buildJsonObject {
            put("threadId", id); put("turnId", turnId)
            putJsonArray("itemIds") { add(itemId) }
        })
    }

    /** Open the same thread, including empty threads created by older clients. */
    suspend fun resumeOrReadEmpty(id: String): ThreadSummary {
        fun verifiedThread(result: JsonObject): ThreadSummary {
            val thread = configuredThread(result)
            if (thread.id != id) throw ClientStateException(ClientErrorCode.THREAD_ID_MISMATCH, "Server returned mismatched thread ID")
            return thread
        }
        suspend fun resumed(): ThreadSummary {
            val response = resume(id)
            return verifiedThread(response).copy(resumeItemsRevision = response.revisionOrNull())
        }
        try {
            return resumed()
        } catch (e: RpcException) {
            if (e.code != -32600 || e.message != "no rollout found for thread id $id") throw e
        }
        // Missing rollout alone is not evidence of an empty thread: it could be
        // deleted or corrupt. Require live metadata AND the explicit empty-history
        // response; do not infer lifecycle from a title or an old local cache flag.
        val metadata = try {
            verifiedThread(read(id))
        } catch (e: RpcException) {
            if (e.code == -32600 && e.message in setOf("thread not loaded: $id", "no rollout found for thread id $id")) {
                throw ThreadUnavailable(id, e)
            }
            throw e
        }
        try {
            history(id, limit = 1)
        } catch (e: RpcException) {
            if (e.code == -32600 && e.message ==
                "thread $id is not materialized yet; thread/turns/list is unavailable before first user message") {
                return metadata.copy(awaitingFirstMessage = true)
            }
            throw e
        }
        // Another client may have sent the first message during these reads.
        // Retry subscription once, never thread/start or turn/start.
        return resumed()
    }

    suspend fun create(cwd: String): ThreadSummary {
        if (!cwd.startsWith('/')) throw ClientArgumentException(ClientErrorCode.INVALID_REMOTE_DIRECTORY, "Enter an absolute remote directory")
        return configuredThread(rpc.request("thread/start", buildJsonObject {
            put("cwd", cwd); put("sandbox", "workspace-write"); put("approvalPolicy", "on-request")
            put("approvalsReviewer", "user")
        }, mutation = true))
    }

    // An RPC result without a usable identifier is not an acknowledgement. Retain the
    // original input for review even if the server already performed the mutation.
    private fun JsonObject.requireReceipt(method: String, field: String): JsonObject {
        val id = obj(field)["id"] as? JsonPrimitive
        if (id?.isString != true || id.content.isBlank()) {
            throw UncertainDelivery(method, IllegalStateException("Missing $field ID"))
        }
        return this
    }

    suspend fun send(thread: String, text: String, images: List<String>, model: String?, clientMessageId: String, effort: String? = null, mode: String? = null): JsonObject {
        return rpc.request("turn/start", buildJsonObject {
            put("threadId", thread); put("clientUserMessageId", clientMessageId)
            mode?.let { put("collaborationMode", collaborationSettings(it, requireNotNull(model), effort)) }
            model?.let { put("model", it) }
            effort?.let { put("effort", it) }
            put("input", userInput(text, images))
        }, mutation = true).requireReceipt("turn/start", "turn")
    }

    /** Official server-side queue. Older App Servers reject these experimental methods. */
    suspend fun queueAdd(thread: String, text: String, images: List<String>, clientMessageId: String): JsonObject =
        rpc.request("thread/queue/add", buildJsonObject {
            put("threadId", thread); put("clientUserMessageId", clientMessageId)
            put("input", userInput(text, images))
        }, mutation = true).requireReceipt("thread/queue/add", "queuedSubmission")

    suspend fun queueList(thread: String, cursor: String? = null, limit: Int = 100): Page<JsonObject> {
        val result = rpc.request("thread/queue/list", buildJsonObject {
            put("threadId", thread); cursor?.let { put("cursor", it) }; put("limit", JsonPrimitive(limit))
        })
        // A partial snapshot must not erase previously confirmed entries. Accept both the
        // original flat rows and the wrapped format used by newer queue implementations.
        val rows = result["data"] as? JsonArray ?: error("Missing queue data")
        val items = rows.map { row ->
            val entry = row.jsonObject
            val input = entry["queuedSubmission"]?.jsonObject ?: entry
            val id = input["id"] as? JsonPrimitive
            check(id?.isString == true && id.content.isNotBlank() && input["input"] is JsonArray) { "Invalid queue entry" }
            input
        }
        val next = result["nextCursor"]?.takeUnless { it == JsonNull }?.let {
            check(it is JsonPrimitive && it.isString) { "Invalid queue cursor" }
            it.content.takeIf(String::isNotBlank)
        }
        return Page(items, next)
    }

    suspend fun queueUpdate(thread: String, queuedId: String, text: String, images: List<String>): JsonObject =
        rpc.request("thread/queue/update", buildJsonObject {
            put("threadId", thread); put("queuedSubmissionId", queuedId)
            put("input", userInput(text, images))
        }, mutation = true)

    suspend fun queueDelete(thread: String, queuedId: String): Boolean {
        val result = rpc.request("thread/queue/delete", jsonObject("threadId" to str(thread), "queuedSubmissionId" to str(queuedId)), true)
        return (result["deleted"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            ?: throw UncertainDelivery("thread/queue/delete", IllegalStateException("Missing deletion result"))
    }

    suspend fun queueReorder(thread: String, queuedIds: List<String>) = rpc.request("thread/queue/reorder", buildJsonObject {
        put("threadId", thread); putJsonArray("queuedSubmissionIds") { queuedIds.forEach(::add) }
    }, mutation = true)

    suspend fun queueStart(thread: String, queuedId: String? = null) = rpc.request("thread/queue/start", buildJsonObject {
        put("threadId", thread); queuedId?.let { put("queuedSubmissionId", it) }
    }, mutation = true)

    suspend fun steer(thread: String, turn: String, text: String, images: List<String>, clientMessageId: String): JsonObject =
        rpc.request("turn/steer", buildJsonObject {
            put("threadId", thread); put("expectedTurnId", turn); put("clientUserMessageId", clientMessageId)
            put("input", userInput(text, images))
        }, mutation = true).also { response ->
            val confirmed = response["turnId"] as? JsonPrimitive
            if (confirmed?.isString != true || confirmed.content != turn) {
                throw UncertainDelivery("turn/steer", IllegalStateException("Missing or mismatched turnId"))
            }
        }

    private fun userInput(text: String, images: List<String>) = buildJsonArray {
        if (text.isNotBlank()) add(buildJsonObject { put("type", "text"); put("text", text) })
        images.forEach { path -> add(buildJsonObject { put("type", "localImage"); put("path", path) }) }
    }

    suspend fun collaborationModes(): Set<String> = rpc.request("collaborationMode/list").array("data")
        .mapNotNull { (it as? JsonObject)?.string("mode") }.toSet()
    suspend fun goal(thread: String): ThreadGoal? = parseThreadGoal(rpc.request("thread/goal/get",
        buildJsonObject { put("threadId", thread) })["goal"])
    suspend fun setGoal(thread: String, objective: String? = null, status: String? = null, budget: Long? = null): ThreadGoal? =
        parseThreadGoal(rpc.request("thread/goal/set", buildJsonObject {
            put("threadId", thread); put("origin", "user")
            objective?.let { put("objective", it) }; status?.let { put("status", it) }
            budget?.let { require(it > 0); put("tokenBudget", it) }
        }, mutation = true)["goal"])
    suspend fun clearGoal(thread: String) { rpc.request("thread/goal/clear", buildJsonObject {
        put("threadId", thread); put("origin", "user")
    }, mutation = true) }
    suspend fun updatePermissions(thread: String, approval: String, sandbox: String) {
        require(approval in setOf("untrusted", "on-request", "never"))
        require(sandbox in setOf("read-only", "workspace-write", "danger-full-access"))
        rpc.request("thread/settings/update", buildJsonObject {
            put("threadId", thread); put("approvalPolicy", approval); put("sandboxPolicy", buildJsonObject {
                put("type", when (sandbox) { "read-only" -> "readOnly"; "danger-full-access" -> "dangerFullAccess"; else -> "workspaceWrite" })
                if (sandbox == "read-only") put("networkAccess", false)
                if (sandbox == "workspace-write") { putJsonArray("writableRoots") {}; put("networkAccess", false); put("excludeTmpdirEnvVar", false); put("excludeSlashTmp", false) }
            })
        }, mutation = true, requireObjectResult = true)
    }

    suspend fun interrupt(thread: String, turn: String) = rpc.request("turn/interrupt", jsonObject("threadId" to str(thread), "turnId" to str(turn)), true)
    suspend fun rename(thread: String, name: String) = rpc.request("thread/name/set", jsonObject("threadId" to str(thread), "name" to str(name)), true)
    suspend fun archive(thread: String, archived: Boolean) = rpc.request(if (archived) "thread/archive" else "thread/unarchive", jsonObject("threadId" to str(thread)), true)
    suspend fun models(): List<ModelOption> {
        // Keep wire values intact. Numeric and boolean primitives are not option names.
        fun text(value: JsonElement?): String? = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.isNotBlank() && it.none(Char::isISOControl) }

        val result = linkedMapOf<String, ModelOption>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val page = rpc.request("model/list", jsonObject("cursor" to str(cursor), "limit" to JsonPrimitive(100)))
            for (entry in page.array("data")) {
                val obj = entry as? JsonObject ?: continue
                val hidden = obj["hidden"]
                if (hidden != null && hidden != JsonNull && hidden != JsonPrimitive(false)) continue
                val id = text(obj["model"]) ?: continue
                if (id in result) continue
                val efforts = obj.array("supportedReasoningEfforts").mapNotNull { value ->
                    text(if (value is JsonObject) value["reasoningEffort"] else value)
                }.distinct()
                // A default that is absent from this model's choices must stay server-side.
                val default = text(obj["defaultReasoningEffort"])?.takeIf { it in efforts }
                result[id] = ModelOption(id, text(obj["displayName"]) ?: id, efforts, default,
                    obj["isDefault"] == JsonPrimitive(true))
            }
            cursor = text(page["nextCursor"])
            if (cursor != null && !cursors.add(cursor)) {
                throw ClientStateException(ClientErrorCode.REPEATED_MODEL_CURSOR, "Repeated model pagination cursor")
            }
        } while (cursor != null)
        return result.values.toList()
    }
    suspend fun account() = rpc.request("account/read", buildJsonObject { put("refreshToken", false) })

    suspend fun accountRateLimits(): AccountRateLimits? =
        parseAccountRateLimits(rpc.request("account/rateLimits/read"))
}
