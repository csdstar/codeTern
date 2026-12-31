package dev.remotegpt.app

import dev.remotegpt.app.ui.effortIndex
import dev.remotegpt.app.ui.effortLabel
import dev.remotegpt.client.ModelOption
import dev.remotegpt.client.ThreadSummary
import dev.remotegpt.client.wireJson
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class ModelSettingsTest {
    @Test fun appliedPolicyPersistsAcrossListAndModelChangesWithoutInventingUnknownValues() {
        val original = ThreadSummary("t", "title", "/work", model = "a", approvalPolicy = "on-request",
            sandboxPolicy = "workspace-write")
        val updated = original.copy(approvalPolicy = "never", sandboxPolicy = "danger-full-access")
        val state = HostWorkspace(threads = listOf(original), selectedThread = "t", selectedSummary = original)
            .afterSettings(updated)
        val list = ThreadSummary("t", "new", "/work", model = "b").withSessionSettings(state.threads.single())
        assertEquals(PermissionSettings("never", "danger-full-access"), list.editorPermissions())
        assertEquals(updated, state.selectedSummary)
        assertEquals(PermissionSettings("", ""), ThreadSummary("u", "", "").withSessionSettings(updated).editorPermissions())
        val uncertain = state.pendingPolicyUnknown("t", "Unconfirmed")
        assertNull(uncertain.selectedSummary?.approvalPolicy)
        assertNull(uncertain.threads.single().sandboxPolicy)
        assertFalse(uncertain.canEditSession("t", false))
        assertEquals("a", uncertain.selectedSummary?.model)
        val restricted = state.afterSettings(updated.copy(approvalPolicy = null, sandboxPolicy = null))
        assertEquals(PermissionSettings("", ""), restricted.threads.single().editorPermissions())
        assertEquals(restricted.threads.single(), restricted.selectedSummary)
    }

    @Test fun staleAndReadOnlyThreadsCannotUseTheSettingsOrGoalEditors() {
        val online = HostWorkspace(connection = ConnectionStatus.ONLINE, selectedThread = "t")
        assertTrue(online.canEditSession("t", false))
        assertFalse(online.canEditSession("other", false))
        assertFalse(online.canEditSession("t", true))
        assertFalse(online.copy(loadingHistory = true).canEditSession("t", false))
        assertFalse(online.copy(historySyncingThreads = setOf("t")).canEditSession("t", false))
        assertFalse(online.copy(staleHistory = setOf("t")).canEditSession("t", false))
        assertFalse(online.copy(connection = ConnectionStatus.CHECKING).canEditSession("t", false))
        assertFalse(online.copy(threadProblems = mapOf("t" to ThreadProblem("occupied", writerConflict = true)))
            .canEditSession("t", false))
    }

    private val levels = listOf("low", "medium", "xhigh", "max", "persistent", "Custom-v2")
    private val models = listOf(
        ModelOption("a", "Model A", levels, "medium", true),
        ModelOption("b", "Model B", listOf("fast", "slow"), "slow", false),
        ModelOption("auto", "Automatic", listOf("fast", "slow"), null, false),
        ModelOption("fixed", "Fixed", listOf("only"), null, false),
    )
    private val ws = HostWorkspace(modelOptions = models, collaborationModes = setOf("default", "plan"))
    private val session = ThreadSummary("thread", "Research", "/work", model = "a", reasoningEffort = "max")

    @Test fun dragAndAccessibilityRespectDiscreteStepsEvenForTwoLevels() {
        assertEquals(0, effortIndex(.49f, 2, 0))
        assertEquals(1, effortIndex(.5f, 2, 0))
        assertEquals(1, effortIndex(.05f, 2, 0, incremental = true))
        assertEquals(0, effortIndex(.95f, 2, 1, incremental = true))
        assertEquals(0, effortIndex(-1f, 2, 0, incremental = true))
        assertEquals(5, effortIndex(6f, levels.size, 1))
        assertEquals(3, effortIndex(3.2f, levels.size, 1, incremental = true))
    }

    @Test fun labelsAndSubmittedValuesRoundTripWithoutTranslationOrCasingChanges() {
        for (level in levels) {
            val draft = Draft(text = "test", effort = level)
            val input = wireJson.decodeFromString<Draft>(wireJson.encodeToString(draft)).restored().input()
            val settings = input.resolveSettings(models, session)
            assertEquals(level, effortLabel(settings.effort))
            assertEquals(level, settings.effortOverride)
            assertEquals(level, input.submission(settings).effort)
            assertNull(input.settingsProblem(settings, ws))
        }
        assertEquals("default", effortLabel(null))
    }

    @Test fun inheritanceUsesSessionBeforeModelDefaultsButDoesNotForceEitherOnServer() {
        val input = MessageInput("hello")
        val current = input.resolveSettings(models, session)
        assertEquals("a", current.model)
        assertEquals("max", current.effort)
        assertNull(current.effortOverride)
        val initial = input.resolveSettings(models, null)
        assertEquals("a", initial.model)
        assertEquals("medium", initial.effort)
        assertNull(initial.effortOverride)
        assertNull(input.resolveSettings(emptyList(), null).effort)
    }

    @Test fun changingTheModelResetsOnlyTheEffortAndOnlyWhenTheModelChanges() {
        val chosen = MessageInput("draft", model = "a", effort = "xhigh", mode = "plan")
        assertSame(chosen, chosen.selectingModel("a"))
        val next = chosen.selectingModel("b")
        assertEquals(chosen.copy(model = "b", effort = null), next)
        val settings = next.resolveSettings(models, session)
        assertEquals("slow", settings.effortOverride)
        assertEquals("slow", next.submission(settings).effort)
        assertEquals("max", next.selectingModel(null).resolveSettings(models, session).effort)
        assertEquals("medium", chosen.copy(effort = null).resolveSettings(models, session).effort)
    }

    @Test fun noDefaultMeansNoOldEffortEvenWhenStartingAPlanOrEditingAStoppedTurn() {
        val draft = Draft("unrelated", model = "a", effort = "persistent")
        for (mode in listOf(null, "plan", "default")) {
            val edit = InterruptedInputEdit("edit", "t", "m", MessageInput("revised", model = "auto", mode = mode))
            val input = draft.copy(edit = edit).composerDraft().input()
            val settings = input.resolveSettings(models, session)
            assertNull(settings.effort)
            assertNull(settings.effortOverride)
            assertNull(input.settingsProblem(settings, ws))
            assertEquals(input, input.submission(settings))
        }
        val single = MessageInput(model = "fixed").resolveSettings(models, session)
        assertEquals("only", single.effort)
        assertNull(single.effortOverride)
    }

    @Test fun invalidDraftAndUnloadedCapabilitiesHaveSeparateRecoveryPaths() {
        val old = MessageInput("old", model = "a", effort = "discontinued")
        fun problem(input: MessageInput, workspace: HostWorkspace = ws) =
            input.settingsProblem(input.resolveSettings(workspace.modelOptions, session), workspace)
        assertEquals(R.string.ui_the_current_model_does_not_support_this, problem(old))
        assertEquals(R.string.ui_reload_before_effort, problem(old, HostWorkspace()))
        assertEquals(R.string.ui_model_unavailable, problem(old.copy(model = "retired")))
        assertEquals(R.string.ui_mode_unavailable, problem(old.copy(mode = "unknown")))
        assertNull(problem(old.copy(effort = null)))
        assertNull(problem(old.selectingModel(null)))
    }

    @Test fun aModeDoesNotForwardAnInheritedSettingWhichIsNoLongerSupported() {
        val retired = session.copy(reasoningEffort = "retired")
        val plan = MessageInput("plan", mode = "plan")
        val settings = plan.resolveSettings(models, retired)
        assertEquals("medium", plan.submission(settings).effort)
        assertNull(plan.resolveSettings(models, retired.copy(model = "auto")).effort)
        assertNull(plan.resolveSettings(emptyList(), retired).effort)
    }

    @Test fun queuedChoicesStayOnTheVisibleModelButAnUntouchedPromptInherits() {
        val nextSession = session.copy(model = "b", reasoningEffort = "fast")
        for (prompt in listOf(MessageInput("level", effort = "max"), MessageInput("mode", mode = "plan"))) {
            val queued = prompt.forQueue(prompt.resolveSettings(models, session))
            val later = queued.resolveSettings(models, nextSession)
            assertEquals("a", queued.model)
            assertEquals("max", later.effortOverride)
            assertNull(queued.settingsProblem(later, ws))
        }
        val plain = MessageInput("plain")
        assertSame(plain, plain.forQueue(plain.resolveSettings(models, session)))
    }

    @Test fun aListRefreshKeepsKnownSettingsWithoutCarryingThemIntoAnotherModelOrThread() {
        val previous = session.copy(forkedFromId = "source")
        val row = ThreadSummary("thread", "Renamed", "/work")
        assertEquals(previous.copy(title = "Renamed"), row.withSessionSettings(previous))
        assertNull(row.copy(model = "b").withSessionSettings(previous).reasoningEffort)
        assertEquals("low", row.copy(reasoningEffort = "low").withSessionSettings(previous).reasoningEffort)
        val unrelated = row.copy(id = "other")
        assertSame(unrelated, unrelated.withSessionSettings(previous))
    }
}
