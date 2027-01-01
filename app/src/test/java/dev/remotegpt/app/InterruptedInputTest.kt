package dev.remotegpt.app

import dev.remotegpt.client.*
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class InterruptedInputTest {
    @Test fun malformedDraftsCannotReplaceTheStoredRowWithAnEmptyComposer() {
        assertEquals(Draft(), restoreStoredDraft(null))
        assertEquals(Draft("old"), restoreStoredDraft("""{"text":"old","futureSetting":true}"""))
        for (json in listOf("", "null", "{", """{"attachments":false}""", """{"text":"draft","queued":[{}]}""")) {
            assertNull(restoreStoredDraft(json))
        }
        val initial = HostWorkspace(drafts = mapOf("other" to Draft("leave this alone")))
        val blocked = initial.installRestoredDraft("thread", restoreStoredDraft("{"))
        assertEquals(setOf("thread"), blocked.draftReadFailures)
        assertEquals(initial.drafts, blocked.drafts)
        assertFalse(canRemoveEmptyRecord(blocked, "thread"))
        val retried = blocked.installRestoredDraft("thread", restoreStoredDraft("""{"text":"kept","delivery":"sending"}"""))
        assertTrue(retried.draftReadFailures.isEmpty())
        assertEquals("kept", retried.drafts["thread"]?.text)
        assertEquals("uncertain", retried.drafts["thread"]?.delivery)
        assertSame(retried, retried.installRestoredDraft("thread", null))
    }

    @Test fun modeSurvivesSubmissionStorageAndInterruptedEditing() {
        val draft = Draft(text = "Plan this", mode = "plan", delivery = "sending", pendingId = "id")
        val sent = draft.acceptedSubmission(draft.input(), "turn", "id", edited = false)
        val restored = wireJson.decodeFromString<Draft>(wireJson.encodeToString(sent))
        assertEquals("plan", restored.mode)
        assertEquals("plan", restored.lastSubmission!!.input.mode)
        val edited = restored.copy(edit = InterruptedInputEdit("edit", "turn", "item", restored.lastSubmission!!.input.copy(mode = "default")))
        assertEquals("default", edited.composerDraft().mode)
        assertEquals("plan", edited.mode)
        assertNull(wireJson.decodeFromString<Draft>("{}").mode)
    }

    private val prompt = TimelineItem("prompt", "turn", "userMessage", "original", true)
    private val photo = Attachment("photo", "photo.png", image = true, remotePath = "/tmp/photo.png", state = "ready")
    private val file = Attachment("file", "note.txt", remotePath = "/tmp/note.txt", state = "ready")
    private val original = MessageInput("original", listOf(photo, file), "model-a", "high")
    private fun workspace() = HostWorkspace(selectedThread = "thread",
        threads = listOf(ThreadSummary("thread", "Test", "/tmp")),
        conversations = mapOf("thread" to Conversation("thread", listOf(prompt,
            TimelineItem("answer", "turn", "agentMessage", "partial", true)), status = "interrupted")),
        results = mapOf("thread" to ResultReceipt("turn", "interrupted")))

    @Test fun steeringKeepsTheOriginalInterruptedPromptAndDoesNotConsumeNextTurnOptions() {
        val pending = Draft("later hint", attachments = listOf(file), delivery = "sending", pendingId = "steer",
            model = "next", effort = "xhigh", mode = "plan",
            lastSubmission = SubmittedInput("turn", "message", original))
        assertSame(pending, pending.acceptedSteer("late"))
        val accepted = pending.acceptedSteer("steer")
        assertEquals(MessageInput(model = "next", effort = "xhigh", mode = "plan"), accepted.input())
        assertEquals("draft", accepted.delivery)
        assertNull(accepted.pendingId)
        val ws = workspace().copy(drafts = mapOf("thread" to accepted))
        assertEquals(original, inputForInterruptedMessage(ws, "thread", prompt))
    }

    @Test fun resendInheritsUnlistedSettingsOnlyFromTheExactCurrentSession() {
        val session = ThreadSummary("thread", "Test", "/tmp", model = original.model, reasoningEffort = original.effort)
        val choices = listOf(ModelOption("another", "Other", listOf("low"), "low", true))
        val edit = InterruptedInputEdit("edit", "turn", "item", original)
        val inherited = edit.forResend(choices, session)
        assertEquals(original.copy(model = null, effort = null), inherited)
        val settings = inherited.resolveSettings(choices, session)
        assertNull(inherited.settingsProblem(settings, workspace().copy(modelOptions = choices)))
        assertNull(settings.effortOverride)
        assertEquals(original, inherited.submission(settings))
        assertSame(original, edit.forResend(choices, null))
        assertSame(original, edit.forResend(choices, session.copy(model = "another")))
        assertSame(original, edit.forResend(choices, session.copy(reasoningEffort = "low")))
        assertSame(original, edit.forResend(listOf(ModelOption("model-a", "A", listOf("high"), null, false)), session))
        val plan = original.copy(mode = "plan")
        assertSame(plan, edit.copy(input = plan).forResend(choices, session))
    }

    @Test fun stopTargetTracksLiveTurnAndRejectsPreviousLoginSnapshotsAndObservers() {
        fun target(ws: HostWorkspace) = WorkbenchState(activeHost = "h", workspaces = mapOf("h" to ws)).stopTarget()
        fun active(turn: String) = mapOf("thread" to Conversation("thread", activeTurn = turn))
        val ws = workspace().copy(connection = ConnectionStatus.ONLINE, notificationNonce = "login",
            conversations = active("one"))
        val previous = requireNotNull(target(ws))
        assertEquals("one", previous.turn)
        assertNotEquals(previous, target(ws.copy(notificationNonce = "login-2")))
        assertNotEquals(previous, target(ws.copy(conversations = active("two"))))
        assertNull(target(ws.copy(staleHistory = setOf("thread"))))
        assertNull(target(ws.copy(threadProblems = mapOf("thread" to ThreadProblem("occupied", writerConflict = true)))))
        assertNull(target(ws.copy(connection = ConnectionStatus.OFFLINE)))
        assertNull(target(ws.copy(conversations = active(""))))
    }

    @Test fun editTargetsTheVisibleTurnAndRejectsStaleCallbacksAcrossLoginRefreshOrEditorChanges() {
        val ws = workspace().copy(notificationNonce = "login", drafts = mapOf("thread" to Draft("unsent")))
        fun state(workspace: HostWorkspace) = WorkbenchState(activeHost = "host", workspaces = mapOf("host" to workspace))
        val screen = state(ws)
        val target = requireNotNull(screen.composerTarget())
        assertEquals(prompt, screen.interruptedPrompt(target, prompt.identityKey))
        assertNull(screen.interruptedPrompt(target, prompt.copy(turnId = "earlier").identityKey))
        assertNull(state(ws.copy(notificationNonce = "another")).interruptedPrompt(target, prompt.identityKey))
        assertNull(state(ws.copy(historySyncingThreads = setOf("thread"))).interruptedPrompt(target, prompt.identityKey))
        assertNull(state(ws.copy(selectedThread = "other")).interruptedPrompt(target, prompt.identityKey))
        val edit = InterruptedInputEdit("e", "turn", "prompt", original)
        val editing = state(ws.copy(drafts = mapOf("thread" to Draft("unsent", edit = edit))))
        assertNotEquals(target, editing.composerTarget())
        assertNull(editing.interruptedPrompt(target, prompt.identityKey))
        assertNull(editing.interruptedPrompt(editing.composerTarget(), prompt.identityKey))
        assertEquals("unsent", editing.draft.text)
    }

    @Test fun onlyConfirmedLatestInterruptedPromptIsEditable() {
        val ws = workspace()
        assertEquals(prompt, editableInterruptedMessage(ws, "thread"))
        for (status in listOf("inProgress", "completed", "failed", ""))
            assertNull(editableInterruptedMessage(ws.copy(results = mapOf("thread" to ResultReceipt("turn", status))), "thread"))
        assertNull(editableInterruptedMessage(ws.copy(stoppingTurns = mapOf("thread" to "turn")), "thread"))
        assertNull(editableInterruptedMessage(ws.copy(loadingHistory = true), "thread"))
        assertNull(editableInterruptedMessage(ws.copy(historySyncingThreads = setOf("thread")), "thread"))
        assertNull(editableInterruptedMessage(ws.copy(threads = ws.threads.map { it.copy(archived = true) }), "thread"))
        val next = ws.conversations.getValue("thread").copy(items = listOf(prompt, prompt.copy(id = "next", turnId = "new")))
        assertNull(editableInterruptedMessage(ws.copy(conversations = mapOf("thread" to next)), "thread"))
        assertNull(editableInterruptedMessage(ws.copy(conversations = mapOf("thread" to next.copy(activeTurn = "new"))), "thread"))
    }

    @Test fun anEmptyStoppedTurnCanOnlyRecoverItsOwnAcknowledgedLocalCopy() {
        val saved = SubmittedInput("turn", "client-1", original)
        val before = prompt.copy(turnId = "before")
        val previous = HistoryTurn("before", "completed", true)
        val stopped = HistoryTurn("turn", "interrupted", true)
        val history = Conversation("thread", listOf(before), historyTurns = listOf(previous, stopped))
        fun workspaceWith(c: Conversation = history, ack: SubmittedInput? = saved) = workspace().copy(
            connection = ConnectionStatus.ONLINE, notificationNonce = "login", conversations = mapOf("thread" to c),
            drafts = mapOf("thread" to Draft("next", lastSubmission = ack)))
        fun screen(ws: HostWorkspace) = WorkbenchState(activeHost = "h", workspaces = mapOf("h" to ws))
        val firstTurn = Timeline.history("thread", wireJson.decodeFromString(
            """{"data":[{"id":"turn","status":"interrupted","itemsView":"summary","items":[]}],"nextCursor":null}"""))
        assertTrue(firstTurn.items.isEmpty())
        assertEquals(saved, interruptedSource(workspaceWith(firstTurn), "thread")?.local)
        val ws = workspaceWith()
        val source = requireNotNull(interruptedSource(ws, "thread"))
        assertNull(source.item)
        assertSame(saved, source.local)
        assertSame(before, history.items.single())
        val target = requireNotNull(screen(ws).composerTarget())
        assertEquals(saved, screen(ws).recoverableSubmission(target, saved))
        assertNull(screen(ws.copy(notificationNonce = "new")).recoverableSubmission(target, saved))
        assertNull(screen(ws).recoverableSubmission(target, saved.copy(clientMessageId = "wrong")))

        val edit = InterruptedInputEdit("revision", saved.turnId, null, saved.input, localSubmissionId = saved.clientMessageId)
        val persisted = requireNotNull(restoreStoredDraft(wireJson.encodeToString(screen(ws).draft.copy(edit = edit))))
        assertTrue(source.matches(persisted.edit))
        assertEquals("next", persisted.text)
        assertEquals(original, persisted.edit!!.input)
        assertFalse(source.matches(edit.copy(localSubmissionId = "different")))
        assertFalse(source.matches(edit.copy(itemId = "different")))
        assertFalse(source.matches(edit.copy(turnId = "other")))
        assertFalse(source.matches(edit.copy(localSubmissionId = null)))
        for (unavailable in listOf(
            workspaceWith(ack = null), workspaceWith(ack = saved.copy(turnId = "another")),
            workspaceWith(ack = saved.copy(clientMessageId = "")),
            workspaceWith(history.copy(activeTurn = "later")),
            workspaceWith(history.copy(historyTurns = listOf(previous, stopped.copy(status = "completed")))),
            workspaceWith(history.copy(historyTurns = listOf(stopped, previous))),
            workspaceWith(history.copy(items = listOf(prompt.copy(turnId = "later")))),
            ws.copy(connection = ConnectionStatus.OFFLINE), ws.copy(staleHistory = setOf("thread")),
            ws.copy(threadProblems = mapOf("thread" to ThreadProblem("busy", writerConflict = true))),
        )) assertNull(interruptedSource(unavailable, "thread"))
        val reloaded = workspaceWith(history.copy(items = listOf(before, prompt)))
        assertNull(screen(reloaded).recoverableSubmission(target, saved))
        val actual = requireNotNull(interruptedSource(reloaded, "thread"))
        assertEquals(prompt, actual.item)
        assertFalse(actual.matches(edit))
        assertTrue(actual.matches(edit.copy(itemId = prompt.id, localSubmissionId = null)))
    }

    @Test fun submittedSnapshotRestoresOriginalAttachmentsAndSettingsWithoutParsingWireText() {
        val draft = Draft(text = "next task", lastSubmission = SubmittedInput("turn", "client-id", original))
        val ws = workspace().copy(drafts = mapOf("thread" to draft))
        assertEquals(original, inputForInterruptedMessage(ws, "thread", prompt.copy(text = "original\n\nAttachment: /tmp/note.txt")))
        val fallback = inputForInterruptedMessage(ws, "thread", prompt.copy(turnId = "other", text = "literal attachment reference", imagePaths = listOf("/tmp/old.png")))
        assertEquals("literal attachment reference", fallback.text)
        assertEquals(listOf("/tmp/old.png"), fallback.attachments.map { it.remotePath })
        assertTrue(fallback.attachments.single().image)
    }

    @Test fun successfulRevisionKeepsOrdinaryDraftAndCapturesTheNewSubmission() {
        val edit = InterruptedInputEdit("edit", "turn", "prompt", original.copy(text = "revised"), delivery = "sending", pendingId = "send-2")
        val draft = Draft(text = "next task", attachments = listOf(file), model = "next-model", effort = "low",
            edit = edit, lastSubmission = SubmittedInput("turn", "send-1", original))
        val after = draft.acceptedSubmission(edit.input, "turn-2", "send-2", edited = true)
        assertEquals(draft.input(), after.input())
        assertNull(after.edit)
        assertEquals(SubmittedInput("turn-2", "send-2", edit.input), after.lastSubmission)
        assertEquals(draft.input(), draft.copy(edit = null).input())
    }

    @Test fun ordinarySendClearsOnlyItsComposerAndPersistsRecoverableInput() {
        val draft = Draft(text = original.text, attachments = original.attachments, model = original.model, effort = original.effort,
            delivery = "sending", pendingId = "send")
        val after = draft.acceptedSubmission(original, "turn", "send", edited = false)
        assertEquals("", after.text)
        assertTrue(after.attachments.isEmpty())
        assertEquals("draft", after.delivery)
        assertNull(after.pendingId)
        assertEquals(original, after.lastSubmission!!.input)
    }

    @Test fun ordinarySendPreservesQueuedInputs() {
        val queued = QueuedInput("queued-1", MessageInput("follow-up"))
        val after = Draft(text = original.text, queued = listOf(queued), delivery = "sending", pendingId = "send")
            .acceptedSubmission(original, "turn", "send", edited = false)
        assertEquals(listOf(queued), after.queued)
        val restored = wireJson.decodeFromString<Draft>(wireJson.encodeToString(after))
        assertEquals(listOf(queued), restored.queued)
    }

    @Test fun delayedReceiptsCannotClearANewerComposerOrInterruptedEdit() {
        val next = Draft(text = "replacement", delivery = "sending", pendingId = "new")
        assertSame(next, next.acceptedSubmission(original, "old", "delayed", edited = false))
        val edited = next.copy(edit = InterruptedInputEdit("edit", "turn", "prompt", original,
            delivery = "sending", pendingId = "new-edit"))
        assertSame(edited, edited.acceptedSubmission(original, "old", "new", edited = true))
        val uncertain = next.copy(delivery = "uncertain")
        assertSame(uncertain, uncertain.acceptedSubmission(original, "old", "new", edited = false))
    }

    @Test fun processDeathRestoresSendingRevisionAsUncertainWithoutChangingOtherDraft() {
        val draft = Draft(text = "ordinary", lastSubmission = SubmittedInput("turn", "send-1", original),
            edit = InterruptedInputEdit("edit", "turn", "prompt", original.copy(text = "edited 中文"), "sending", "send-2"))
        val restored = wireJson.decodeFromString<Draft>(wireJson.encodeToString(draft)).restored()
        assertEquals("uncertain", restored.edit!!.delivery)
        assertEquals("send-2", restored.edit!!.pendingId)
        assertEquals(draft.edit!!.input, restored.edit!!.input)
        assertEquals(draft.input(), restored.input())
        assertEquals(draft.lastSubmission, restored.lastSubmission)
        val old = wireJson.decodeFromString<Draft>("""{"text":"old draft"}""").restored()
        assertEquals("old draft", old.text)
        assertNull(old.edit)
        assertNull(old.lastSubmission)
    }
}
