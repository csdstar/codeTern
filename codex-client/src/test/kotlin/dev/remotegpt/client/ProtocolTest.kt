package dev.remotegpt.client

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Test
import kotlin.test.*

private class FixtureTransport(override var isOpen: Boolean = true) : MessageTransport {
    val sent = mutableListOf<JsonObject>()
    lateinit var incoming: (String) -> Unit
    lateinit var disconnected: (Throwable?) -> Unit
    override suspend fun connect(onMessage: (String) -> Unit, onClosed: (Throwable?) -> Unit) { incoming = onMessage; disconnected = onClosed }
    override fun send(text: String) {
        check(isOpen) { "Transport is closed" }
        val obj = wireJson.parseToJsonElement(text).jsonObject
        sent += obj
        if (obj.string("method") == "initialize") incoming(jsonObject("id" to obj["id"], "result" to buildJsonObject { put("userAgent", "codex/0.165.0") }).toString())
    }
    fun respond(msg: JsonObject, result: JsonObject) = incoming(jsonObject("id" to msg["id"], "result" to result).toString())
    override fun close() = Unit
}

class ProtocolTest {
    @Test fun dynamicToolRejectionDoesNotEchoArgumentsOrGrantPermission() = runTest {
        val transport = FixtureTransport()
        val rpc = RpcClient(transport)
        rpc.connect()
        transport.incoming("""{"id":88,"method":"item/tool/call","params":{"namespace":"desktop","tool":"draw","arguments":{"note":"private-payload"}}}""")
        val request = (rpc.events.receive() as RpcEvent.Request).request
        assertEquals("desktop.draw", request.unavailableToolLabel)
        assertFalse(request.supportedApproval)
        rpc.rejectUnsupported(request)
        val reply = transport.sent.last()
        assertEquals(-32601, reply.obj("error")["code"]?.jsonPrimitive?.int)
        assertFalse(reply.containsKey("result"))
        assertFalse(reply.toString().contains("private-payload"))
        rpc.close()
    }

    @Test fun modelPagesKeepAdvertisedEffortOrderAndUseOnlySupportedDefaults() = runTest {
        val t = FixtureTransport()
        val rpc = RpcClient(t)
        rpc.connect()
        val api = CodexApi(rpc)
        val result = async { api.models() }
        testScheduler.runCurrent()
        assertEquals("model/list", t.sent.last().string("method"))
        assertFalse("cursor" in t.sent.last().obj("params"))
        t.respond(t.sent.last(), wireJson.parseToJsonElement("""
            {"data":[
              {"model":"hidden","hidden":true,"isDefault":true},
              {"model":"provider/custom","displayName":"Example Model","isDefault":true,"hidden":false,
               "supportedReasoningEfforts":[{"reasoningEffort":"xhigh"},"max","xhigh",
                 {"reasoningEffort":"persistent"},"Custom-v2","max"],
               "defaultReasoningEffort":"persistent"}
            ],"nextCursor":"second"}
        """).jsonObject)
        testScheduler.runCurrent()
        assertEquals("second", t.sent.last().obj("params").string("cursor"))
        t.respond(t.sent.last(), wireJson.parseToJsonElement("""
            {"data":[
              {"model":"provider/custom","supportedReasoningEfforts":["stale"]},
              {"model":"legacy","displayName":" ","supportedReasoningEfforts":["high","low"],
               "defaultReasoningEffort":"unsupported"}
            ],"nextCursor":" "}
        """).jsonObject)
        val models = result.await()
        assertEquals(listOf(
            ModelOption("provider/custom", "Example Model", listOf("xhigh", "max", "persistent", "Custom-v2"), "persistent", true),
            ModelOption("legacy", "legacy", listOf("high", "low"), null, false),
        ), models)
        for (model in models) {
            val sent = async { api.send("thread", "hello", emptyList(), model.id, "message", model.defaultEffort) }
            testScheduler.runCurrent()
            val request = t.sent.last()
            assertEquals("turn/start", request.string("method"))
            val params = request.obj("params")
            assertEquals(model.id, params.string("model"))
            if (model.defaultEffort == null) assertFalse("effort" in params)
            else assertEquals("persistent", params.string("effort"))
            t.respond(request, buildJsonObject {})
            sent.await()
        }
        rpc.close()
    }

    @Test fun malformedModelFieldsCannotInjectOptionsOrDiscardValidSiblings() = runTest {
        val t = FixtureTransport()
        val rpc = RpcClient(t)
        rpc.connect()
        val result = async { CodexApi(rpc).models() }
        testScheduler.runCurrent()
        t.respond(t.sent.last(), wireJson.parseToJsonElement("""
            {"data":[
              null, 12, [], "text", {}, {"model":false}, {"model":{}}, {"model":" "},
              {"model":"unavailable","hidden":{}},
              {"model":"plain","displayName":12,"isDefault":"true","defaultReasoningEffort":"high"},
              {"model":"empty","supportedReasoningEfforts":{},"defaultReasoningEffort":"low"},
              {"model":"mixed","isDefault":[],"defaultReasoningEffort":false,
               "supportedReasoningEfforts":[null,false,12,""," ",{},[],{"reasoningEffort":12},
                 {"reasoningEffort":false},{"reasoningEffort":" "},"bad\nvalue","low",{"reasoningEffort":"max"}]}
            ],"nextCursor":19}
        """).jsonObject)
        assertEquals(listOf(
            ModelOption("plain", "plain", emptyList(), null, false),
            ModelOption("empty", "empty", emptyList(), null, false),
            ModelOption("mixed", "mixed", listOf("low", "max"), null, false),
        ), result.await())
        assertEquals(1, t.sent.count { it.string("method") == "model/list" })
        rpc.close()
    }

    @Test fun repeatedModelCursorStillStopsPagination() = runTest {
        val t = FixtureTransport()
        val rpc = RpcClient(t)
        rpc.connect()
        val result = async { runCatching { CodexApi(rpc).models() } }
        repeat(2) {
            testScheduler.runCurrent()
            t.respond(t.sent.last(), buildJsonObject { put("nextCursor", "same") })
        }
        val error = assertIs<ClientStateException>(result.await().exceptionOrNull())
        assertEquals(ClientErrorCode.REPEATED_MODEL_CURSOR, error.code)
        rpc.close()
    }

    @Test fun usageReadSendsOnlyTheServerScopedQuery() = runTest {
        val transport = FixtureTransport()
        val rpc = RpcClient(transport)
        rpc.connect()
        val result = async { CodexApi(rpc).rateLimits() }
        yield()
        val request = transport.sent.last()
        assertEquals("account/rateLimits/read", request.string("method"))
        assertTrue(request.obj("params").isEmpty())
        transport.respond(request, buildJsonObject {
            putJsonObject("rateLimits") { putJsonObject("primary") { put("usedPercent", 27) } }
        })
        assertEquals(27, result.await().single().usedPercent)
        assertEquals(listOf("account/rateLimits/read"), transport.sent.drop(2).map { it.string("method") })
        rpc.close()
    }

    @Test fun patchKindDistinguishesWholeFilesFromHunksAndOldRecords() {
        val change = Timeline.parseItem(buildJsonObject {
            put("id", "f")
            put("type", "fileChange")
            putJsonArray("changes") {
                for ((kind, content) in listOf("add" to "one\n\nthree\n", "delete" to "last",
                    "update" to "--- old\n+++ new\n@@ -1 +1 @@\n-abc\n+xyz")) {
                    addJsonObject {
                        put("path", "src/$kind")
                        putJsonObject("kind") { put("type", kind) }
                        put("diff", content)
                    }
                }
            }
        }, "t", true)
        assertEquals(listOf(3 to 0, 0 to 1, 1 to 1), change.fileEdits.map { it.lineCounts })
        assertEquals("one\n\nthree\n", change.fileEdits.first().diff)
        assertNull(change.fileEdits.first().copy(truncated = true).lineCounts)
        assertNull(wireJson.decodeFromString<FileEdit>("""{"path":"example","diff":"raw"}""").lineCounts)
    }

    @Test fun savedImagesAndToolFailuresKeepTheirMeaning() {
        val image = Timeline.parseItem(buildJsonObject {
            put("id", "i"); put("type", "imageGeneration"); put("savedPath", "/result.png")
        }, "t", true)
        assertEquals(listOf("/result.png"), image.imagePaths)
        val call = Timeline.parseItem(buildJsonObject {
            put("id", "m"); put("type", "mcpToolCall"); put("tool", "inspect")
            putJsonObject("error") { put("message", "Unavailable") }
        }, "t", true)
        assertTrue(call.failed)
        assertTrue("Unavailable" in call.text && "inspect" in call.text)
    }

    @Test fun restoreFailuresRetainTheirRecoveryCategory() {
        assertEquals(RestoreFailure.NETWORK, restoreFailure(java.net.SocketException()))
        assertEquals(RestoreFailure.SERVER, restoreFailure(DaemonNotRunning()))
        assertEquals(RestoreFailure.MISSING, restoreFailure(ThreadUnavailable("t", Exception())))
        assertEquals(RestoreFailure.PROTOCOL, restoreFailure(UnsupportedServer("old")))
        assertEquals(RestoreFailure.PROTOCOL, restoreFailure(RpcException(-32601, "unknown method")))
        assertEquals(RestoreFailure.OTHER, restoreFailure(Exception("unknown")))
    }

    @Test fun `active writer refusal keeps history readable without sending mutations`() = runTest {
        val t = FixtureTransport()
        val rpc = RpcClient(t)
        rpc.connect()
        val api = CodexApi(rpc)
        val opening = async { runCatching { api.resumeOrReadEmpty("t") } }
        yield()
        val request = t.sent.last()
        t.incoming(jsonObject("id" to request["id"], "error" to buildJsonObject {
            put("code", -32600)
            put("message", "thread t already has an active writer")
        }).toString())
        yield()
        assertEquals("thread/read", t.sent.last().string("method"))
        t.respond(t.sent.last(), buildJsonObject { putJsonObject("thread") { put("id", "t") } })
        val opened = opening.await().getOrThrow()
        assertEquals("t", opened.summary.id)
        assertEquals(-32600, opened.conflict?.code)
        assertEquals(listOf("thread/resume", "thread/read"), t.sent.drop(2).map { it.string("method") })
        rpc.close()
    }

    @Test fun writerConflictIsNotInferredFromAllInvalidRequestErrors() = runTest {
        val t = FixtureTransport()
        val rpc = RpcClient(t)
        rpc.connect()
        val opening = async { runCatching { CodexApi(rpc).resumeOrReadEmpty("t") } }
        yield()
        t.incoming(jsonObject("id" to t.sent.last()["id"], "error" to buildJsonObject {
            put("code", -32600)
            put("message", "configuration missing")
        }).toString())
        assertIs<RpcException>(opening.await().exceptionOrNull())
        assertEquals("thread/resume", t.sent.last().string("method"))
        rpc.close()
    }

    @Test fun `plan and execute turns carry real mode settings while ordinary turns inherit`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect(); val api = CodexApi(rpc)
        for (mode in listOf(null, "plan", "default")) {
            val response = async { api.send("thread", "hello", emptyList(), "model", "id", "high", mode) }
            yield()
            val request = t.sent.last()
            assertEquals("turn/start", request.string("method"))
            val params = request.obj("params")
            if (mode == null) assertFalse(params.containsKey("collaborationMode"))
            else {
                assertEquals(mode, params.obj("collaborationMode").string("mode"))
                assertEquals("model", params.obj("collaborationMode").obj("settings").string("model"))
                assertEquals("high", params.obj("collaborationMode").obj("settings").string("reasoning_effort"))
                assertEquals(JsonNull, params.obj("collaborationMode").obj("settings")["developer_instructions"])
            }
            t.respond(request, buildJsonObject { }); response.await()
        }
        rpc.close()
    }
    @Test fun `official queue and steer methods use v2 protocol names and preconditions`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect(); val api = CodexApi(rpc)
        val queued = async { api.queueAdd("thread", "follow up", listOf("/tmp/a.png"), "client-1") }
        yield()
        val add = t.sent.last()
        assertEquals("thread/queue/add", add.string("method"))
        assertEquals("client-1", add.obj("params").string("clientUserMessageId"))
        assertEquals("localImage", add.obj("params").array("input")[1].jsonObject.string("type"))
        t.respond(add, buildJsonObject { putJsonObject("queuedSubmission") { put("id", "queued-1") } })
        assertEquals("queued-1", queued.await().obj("queuedSubmission").string("id"))

        val steering = async { api.steer("thread", "turn-1", "change direction", emptyList(), "client-2") }
        yield()
        val steer = t.sent.last()
        assertEquals("turn/steer", steer.string("method"))
        assertEquals("turn-1", steer.obj("params").string("expectedTurnId"))
        t.respond(steer, buildJsonObject { put("turnId", "turn-1") })
        steering.await()
        rpc.close()
    }

    @Test fun steerRequiresAcknowledgementFromTheSameTurn() = runTest {
        val transport = FixtureTransport()
        val rpc = RpcClient(transport)
        rpc.connect()
        val api = CodexApi(rpc)
        for (ack in listOf("{}", """{"turnId":"different"}""", """{"turnId":1}""")) {
            val result = async { runCatching { api.steer("thread", "1", "answer", emptyList(), "local") } }
            yield()
            val request = transport.sent.last()
            assertEquals("1", request.obj("params").string("expectedTurnId"))
            transport.respond(request, wireJson.parseToJsonElement(ack).jsonObject)
            assertEquals("turn/steer", (result.await().exceptionOrNull() as? UncertainDelivery)?.method)
        }
        assertEquals(3, transport.sent.count { it.string("method") == "turn/steer" })
        rpc.close()
    }

    @Test fun `goal mutations carry user origin and do not start a turn`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect(); val api = CodexApi(rpc)
        val setting = async { api.setGoal("thread", "Ship it", budget = 10000) }; yield()
        val set = t.sent.last()
        assertEquals("thread/goal/set", set.string("method"))
        assertEquals("user", set.obj("params").string("origin"))
        assertEquals(10000, set.obj("params")["tokenBudget"]?.jsonPrimitive?.int)
        t.respond(set, buildJsonObject { putJsonObject("goal") { put("objective", "Ship it"); put("status", "active"); put("tokensUsed", 42) } })
        assertEquals(42L, setting.await()?.tokensUsed)
        val pause = async { api.setGoal("thread", status = "paused") }; yield()
        val pauseRequest = t.sent.last()
        assertFalse(pauseRequest.obj("params").containsKey("objective"))
        assertFalse(pauseRequest.obj("params").containsKey("tokenBudget"))
        assertEquals("paused", pauseRequest.obj("params").string("status"))
        t.respond(pauseRequest, buildJsonObject { put("goal", JsonNull) }); pause.await()
        val clearing = async { api.clearGoal("thread") }; yield()
        assertEquals("thread/goal/clear", t.sent.last().string("method"))
        assertEquals("user", t.sent.last().obj("params").string("origin"))
        t.respond(t.sent.last(), buildJsonObject { }); clearing.await()
        assertTrue(t.sent.none { it.string("method") == "turn/start" })
        rpc.close()
    }

    @Test fun `traffic sizes match UTF8 without exposing message contents`() = runTest {
        val texts = listOf("plain", "中文😀", "\uD800", "\uDC00", "a\uD800b")
        texts.forEach { assertEquals(it.toByteArray(Charsets.UTF_8).size.toLong(), utf8Size(it)) }
        val t = FixtureTransport()
        val traffic = mutableListOf<Pair<String, Long>>()
        val rpc = RpcClient(t, onTraffic = { direction, bytes -> traffic += direction to bytes })
        rpc.connect()
        assertTrue(traffic.any { it.first == "rx" && it.second > 0 })
        assertEquals(t.sent.sumOf { it.toString().toByteArray().size.toLong() }, traffic.filter { it.first == "tx" }.sumOf { it.second })
        rpc.close()
        val safe = RpcClient(FixtureTransport(), onTraffic = { _, _ -> error("diagnostics failed") })
        safe.connect()
        safe.close()
    }

    private val questionParams = """{"threadId":"thread","turnId":"turn","itemId":"call-q","isBlocking":false,"questions":[{"id":"scope","header":"Scope","question":"How far?","isOther":true,"options":[{"label":"Structures","description":"Prepare structures"}]}]}"""

    @Test fun `questions use response IDs and cannot be resubmitted after submission or remote resolution`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect()
        t.incoming("""{"id":0,"method":"item/tool/requestUserInput","params":$questionParams}""")
        val request = (rpc.events.receive() as RpcEvent.Request).request
        assertFalse(request.supportedApproval)
        assertFalse(request.isBlocking)
        assertEquals("How far?", request.userQuestions?.single()?.question)
        val before = t.sent.size
        assertFailsWith<IllegalArgumentException> { rpc.answerQuestions(request, mapOf("wrong" to listOf("A"))) }
        assertFailsWith<IllegalArgumentException> { rpc.answerQuestions(request, mapOf("scope" to listOf(""))) }
        assertEquals(before, t.sent.size)
        rpc.answerQuestions(request, mapOf("scope" to listOf("Custom answer")))
        assertEquals(JsonPrimitive(0), t.sent.last()["id"])
        assertEquals(wireJson.parseToJsonElement("""{"answers":{"scope":{"answers":["Custom answer"]}}}"""), t.sent.last()["result"])
        assertFailsWith<IllegalStateException> { rpc.answerQuestions(request, mapOf("scope" to listOf("Structures"))) }
        t.incoming("""{"method":"serverRequest/resolved","params":{"threadId":"thread","requestId":0}}""")
        assertFailsWith<IllegalArgumentException> { rpc.answerQuestions(request, mapOf("scope" to listOf("Structures"))) }
        rpc.close()
    }

    @Test fun `questions resolved elsewhere and old connection questions cannot be answered`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect()
        t.incoming("""{"id":"q","method":"item/tool/requestUserInput","params":$questionParams}""")
        val request = (rpc.events.receive() as RpcEvent.Request).request
        assertFailsWith<IllegalArgumentException> { rpc.answerQuestions(request.copy(epoch = "old"), mapOf("scope" to listOf("A"))) }
        t.incoming("""{"method":"serverRequest/resolved","params":{"threadId":"thread","requestId":"q"}}""")
        assertFailsWith<IllegalArgumentException> { rpc.answerQuestions(request, mapOf("scope" to listOf("A"))) }
        rpc.close()
    }

    @Test fun questionResponsesKeepSkippedIdsAndAllowOneLabelWithANote() = runTest {
        val t = FixtureTransport()
        val rpc = RpcClient(t)
        rpc.connect()
        t.incoming("""
            {"id":"mixed","method":"item/tool/requestUserInput","params":{
              "threadId":"thread","turnId":"turn","itemId":"item","questions":[
                {"id":"pick","header":"","question":"Pick","options":[
                  {"label":"A","description":""},{"label":"B","description":""}]},
                {"id":"other","header":"","question":"Other","isOther":true,"options":[
                  {"label":"C","description":""}]},
                {"id":"free","header":"","question":"Describe","options":null},
                {"id":"skip","header":"","question":"Next","isSecret":true,"options":[
                  {"label":"D","description":""}]}
              ]
            }}
        """)
        val request = (rpc.events.receive() as RpcEvent.Request).request
        val valid = mapOf("pick" to listOf("A", "user_note: extra"), "other" to listOf("My choice"),
            "free" to listOf("Details"), "skip" to emptyList<String>())
        val before = t.sent.size
        val invalid = listOf(
            valid - "skip", valid + ("wrong" to emptyList<String>()),
            valid + ("pick" to listOf("")), valid + ("pick" to listOf("A", "B")),
            valid + ("pick" to listOf("A", "note: extra")),
            valid + ("pick" to listOf("A", "user_note:   ")),
            valid + ("pick" to listOf("unknown", "user_note: extra")),
            valid + ("pick" to listOf("A", "user_note: extra", "user_note: more")),
            valid + ("other" to listOf("custom", "user_note: extra")),
            valid + ("free" to listOf("Details", "user_note: extra")),
            valid + ("skip" to listOf("D", "user_note: extra")),
        )
        for (answers in invalid) {
            assertFailsWith<IllegalArgumentException> { rpc.answerQuestions(request, answers) }
        }
        assertEquals(before, t.sent.size)
        assertFalse(rpc.questionsSubmitted(request))
        rpc.answerQuestions(request, valid)
        assertEquals(wireJson.parseToJsonElement("""
            {"id":"mixed","result":{"answers":{
              "pick":{"answers":["A","user_note: extra"]},"other":{"answers":["My choice"]},
              "free":{"answers":["Details"]},"skip":{"answers":[]}
            }}}
        """), t.sent.last())
        assertTrue(rpc.questionsSubmitted(request))
        rpc.close()
    }

    @Test fun skippingEveryQuestionStillRequiresEachQuestionId() = runTest {
        val t = FixtureTransport()
        val rpc = RpcClient(t)
        rpc.connect()
        t.incoming("""{"id":42,"method":"item/tool/requestUserInput","params":$questionParams}""")
        val request = (rpc.events.receive() as RpcEvent.Request).request
        assertFailsWith<IllegalArgumentException> { rpc.answerQuestions(request, emptyMap()) }
        val skipped = mapOf("scope" to emptyList<String>())
        rpc.answerQuestions(request, skipped)
        assertEquals(wireJson.parseToJsonElement("""{"id":42,"result":{"answers":{"scope":{"answers":[]}}}}"""),
            t.sent.last())
        assertFailsWith<IllegalStateException> { rpc.answerQuestions(request, skipped) }
        rpc.close()
    }

    @Test fun `invalid question requests fail validation instead of exposing a partial form`() {
        val params = wireJson.parseToJsonElement(questionParams).jsonObject
        assertNotNull(UserQuestions.parseRequest(params))
        val question = params.array("questions").single()
        assertNull(UserQuestions.parseRequest(JsonObject(params + ("questions" to JsonArray(listOf(question, question))))))
        assertNull(UserQuestions.parseRequest(JsonObject(params + ("questions" to JsonArray(listOf(JsonNull))))))
        assertNull(UserQuestions.parseRequest(JsonObject(params + ("questions" to JsonArray(emptyList())))))
        assertNull(UserQuestions.parseRequest(JsonObject(params - "threadId")))
    }

    @Test fun `question options are enforced unless the server permits free text`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect()
        val params = questionParams.replace("\"isOther\":true", "\"isOther\":false").replace("\"isBlocking\":false,", "")
        t.incoming("""{"id":5,"method":"item/tool/requestUserInput","params":$params}""")
        val request = (rpc.events.receive() as RpcEvent.Request).request
        assertTrue(request.isBlocking)
        assertFailsWith<IllegalArgumentException> { rpc.answerQuestions(request, mapOf("scope" to listOf("invented"))) }
        assertFalse(rpc.questionsSubmitted(request))
        rpc.answerQuestions(request, mapOf("scope" to listOf("Structures")))
        assertTrue(rpc.questionsSubmitted(request))
        rpc.close()
    }

    @Test fun `timing callback is optional and cannot change request delivery`() = runTest {
        val t = FixtureTransport()
        val timings = mutableListOf<Triple<String, Long, String>>()
        val rpc = RpcClient(t, onTiming = { method, elapsed, outcome ->
            timings += Triple(method, elapsed, outcome)
            error("diagnostic sink failure")
        })
        rpc.connect()
        val response = async { rpc.request("thread/read", buildJsonObject { put("threadId", "private-session") }) }
        testScheduler.runCurrent()
        t.respond(t.sent.last(), buildJsonObject { put("text", "private-message") })
        assertEquals("private-message", response.await().string("text"))
        assertEquals(listOf("initialize", "thread/read"), timings.map { it.first })
        assertTrue(timings.all { it.second >= 0 && it.third == "ok" })
        assertFalse(timings.toString().contains("private"))
        rpc.close()
    }

    @Test fun `initialization uses official framing and opts into collaboration mode APIs`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t, clientVersion = "0.1.59"); rpc.connect()
        assertEquals(listOf("initialize", "initialized"), t.sent.map { it.string("method") })
        assertFalse(t.sent.first().containsKey("jsonrpc"))
        val client = t.sent.first().obj("params").obj("clientInfo")
        assertEquals("0.1.59", client.string("version"))
        assertEquals("CodeTern", client.string("title"))
        assertEquals("remote_gpt_android", client.string("name"))
        assertEquals(true, t.sent.first().obj("params").obj("capabilities")["experimentalApi"]?.jsonPrimitive?.boolean)
        rpc.close()
    }

    @Test fun `closed transport rejects approval and question submission before fencing`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect()
        t.incoming("""{"id":"a-1","method":"item/commandExecution/requestApproval","params":{"threadId":"thread","command":"pwd"}}""")
        val approval = (rpc.events.receive() as RpcEvent.Request).request
        t.incoming("""{"id":"q-1","method":"item/tool/requestUserInput","params":$questionParams}""")
        val question = (rpc.events.receive() as RpcEvent.Request).request
        t.isOpen = false
        assertFailsWith<IllegalStateException> { rpc.approve(approval, "accept") }
        assertFalse(rpc.approvalSubmitted(approval))
        assertFailsWith<IllegalStateException> { rpc.answerQuestions(question, mapOf("scope" to listOf("Structures"))) }
        assertFalse(rpc.questionsSubmitted(question))
        t.isOpen = true
        rpc.approve(approval, "accept")
        assertTrue(rpc.approvalSubmitted(approval))
        rpc.close()
    }

    @Test fun `ssh prompt bridge cancels immediately when parent connection job is cancelled`() = runBlocking {
        val parent = Job()
        val entered = CompletableDeferred<Unit>()
        val worker = async(Dispatchers.Default) {
            runPromptInterruptibly(parent) {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        entered.await()
        parent.cancel()
        withTimeout(2_000) {
            assertFailsWith<CancellationException> { worker.await() }
        }
        val jumps = listOf(SshEndpoint("jump1.example", 22, "u"), SshEndpoint("jump2.example", 2222, "u"))
        assertEquals("", hopRoutePrefix(jumps, 0))
        assertEquals("jump1.example:22", hopRoutePrefix(jumps, 1))
        assertEquals("jump1.example:22->jump2.example:2222", hopRoutePrefix(jumps, 2))
    }

    @Test fun `out of order results are matched to their requests`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect()
        val a = async { rpc.request("thread/list") }; val b = async { rpc.request("model/list") }
        testScheduler.runCurrent()
        t.respond(t.sent.last(), buildJsonObject { put("value", "models") })
        t.respond(t.sent[t.sent.lastIndex - 1], buildJsonObject { put("value", "threads") })
        assertEquals("models", b.await().string("value")); assertEquals("threads", a.await().string("value")); rpc.close()
    }

    @Test fun `lost response to mutation is uncertain and is never retried`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t, 100); rpc.connect()
        assertFailsWith<UncertainDelivery> { rpc.request("turn/start", mutation = true) }
        assertEquals(1, t.sent.count { it.string("method") == "turn/start" }); rpc.close()
    }

    @Test fun `server rejection is distinct from uncertain delivery`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect()
        val result = async { runCatching { rpc.request("turn/start", mutation = true) } }
        testScheduler.runCurrent()
        t.incoming(jsonObject("id" to t.sent.last()["id"], "error" to buildJsonObject { put("code", -32602); put("message", "invalid") }).toString())
        assertIs<RpcException>(result.await().exceptionOrNull()); rpc.close()
    }

    @Test fun `approval resolved by another client cannot be answered again`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect()
        t.incoming("""{"id":"server-1","method":"item/commandExecution/requestApproval","params":{"threadId":"thread","command":"pwd"}}""")
        val request = (rpc.events.receive() as RpcEvent.Request).request
        rpc.approve(request, "accept")
        assertEquals("accept", t.sent.last().obj("result").string("decision"))
        t.incoming("""{"method":"serverRequest/resolved","params":{"threadId":"thread","requestId":"server-1"}}""")
        assertFailsWith<IllegalArgumentException> { rpc.approve(request, "accept") }; rpc.close()
    }

    @Test fun `old connection approval cannot be replayed into new connection`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect()
        val old = ServerRequest("old-epoch", JsonPrimitive(1), "item/fileChange/requestApproval", JsonObject(emptyMap()))
        assertFailsWith<IllegalArgumentException> { rpc.approve(old, "accept") }; rpc.close()
    }

    @Test fun `unsupported server request fails closed without granting permissions`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect()
        t.incoming("""{"id":77,"method":"new/permission/request","params":{"unknown":true}}""")
        val req = (rpc.events.receive() as RpcEvent.Request).request
        assertFalse(req.supportedApproval)
        rpc.rejectUnsupported(req)
        assertEquals(-32601, t.sent.last().obj("error")["code"]?.jsonPrimitive?.int)
        assertFalse(t.sent.last().containsKey("result")); rpc.close()
    }

    @Test fun `transport disconnection releases pending requests`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect()
        val pending = async { runCatching { rpc.request("thread/read") } }
        testScheduler.runCurrent(); t.disconnected(IllegalStateException("offline"))
        assertTrue(pending.await().isFailure); assertIs<RpcEvent.Disconnected>(rpc.events.receive())
    }

    @Test fun `timeline final item replaces deltas and ignores late deltas`() {
        val start = Conversation("t")
        val delta = wireJson.parseToJsonElement("""{"threadId":"t","turnId":"turn","itemId":"i","delta":"hel"}""").jsonObject
        val partial = Timeline.notification(start, "item/agentMessage/delta", delta)
        val final = wireJson.parseToJsonElement("""{"threadId":"t","turnId":"turn","item":{"id":"i","type":"agentMessage","text":"hello","newField":123}}""").jsonObject
        val completed = Timeline.notification(partial, "item/completed", final)
        assertEquals("hello", Timeline.notification(completed, "item/agentMessage/delta", delta).items.single().text)
        assertEquals(completed, Timeline.notification(completed, "item/completed", final))
    }

    @Test fun `image view items expose their remote path for the client image viewer`() {
        val item = Timeline.parseItem(
            buildJsonObject {
                put("id", "image-item")
                put("type", "imageView")
                put("path", "/tmp/remote/plan.png")
            }, "turn", true,
        )
        assertEquals("imageView", item.kind)
        assertEquals(listOf("/tmp/remote/plan.png"), item.imagePaths)
        assertTrue(item.text.isEmpty())
        assertTrue(item.complete)
    }

    @Test fun `pagination retains newer live version of overlapping items`() {
        val fresh = TimelineItem("i", "turn", "agentMessage", "new", true)
        val old = fresh.copy(text = "old")
        val merged = Timeline.older(Conversation("t", listOf(fresh)), Conversation("t", listOf(old), nextCursor = "next"))
        assertEquals(listOf(fresh), merged.items); assertEquals("next", merged.nextCursor)
    }

    @Test fun `unknown item is visible and does not break history`() {
        val item = Timeline.parseItem(buildJsonObject { put("id", "x"); put("type", "futureTool") }, "turn", true)
        assertTrue(item.text.contains("futureTool"))
    }

    @Test fun `history refresh preserves older loaded pages and completed events during fetch`() {
        val old = TimelineItem("old", "turn0", "agentMessage", "older", true)
        val partial = TimelineItem("i", "turn1", "agentMessage", "hel")
        val before = Conversation("t", listOf(old, partial), "turn1", "cursor-old", "active")
        val finished = partial.copy(text = "hello", complete = true)
        val arrived = TimelineItem("new", "turn2", "agentMessage", "next", true)
        val live = before.copy(items = listOf(old, finished, arrived), activeTurn = null, status = "completed")
        val page = Conversation("t", listOf(partial), "turn1", "cursor-new", "active")
        val merged = Timeline.refresh(before, live, page)
        assertEquals(listOf(old, finished, arrived), merged.items)
        assertNull(merged.activeTurn)
        assertEquals("cursor-old", merged.nextCursor)
    }

    @Test fun `authoritative refresh replaces stale cached text`() {
        val stale = TimelineItem("i", "turn", "agentMessage", "stale", true)
        val before = Conversation("t", listOf(stale))
        val page = before.copy(items = listOf(stale.copy(text = "server")))
        assertEquals("server", Timeline.refresh(before, before, page).items.single().text)
    }

    @Test fun `shell parameters cannot break out of single quoted argument`() {
        assertEquals("'a'\"'\"'b'", shellQuote("a'b"))
        assertEquals("'\$(whoami)'", shellQuote("\$(whoami)"))
        assertFailsWith<IllegalArgumentException> { shellQuote("a\u0000b") }
    }
}
