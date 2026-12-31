package dev.remotegpt.app

import android.graphics.Bitmap
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.unit.dp
import dev.remotegpt.app.ui.connectionLabel
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.remotegpt.app.ui.HostDetailsScreen
import dev.remotegpt.app.ui.WorkbenchTheme
import dev.remotegpt.client.AccountRateLimitBucket
import dev.remotegpt.client.AccountRateLimits
import dev.remotegpt.client.HostProfile
import dev.remotegpt.client.RateLimitWindow
import dev.remotegpt.client.SshEndpoint
import java.io.File
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HostDetailsDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun remoteEnvironmentShowsLoadingUnavailableAndAccountWindows() {
        val arguments = InstrumentationRegistry.getArguments()
        val theme = arguments.getString("quotaTheme") ?: "system"
        val scrollQuota = arguments.getString("quotaScroll") == "true"
        val development = HostProfile(name = "Development", endpoint = SshEndpoint(host = "dev.example", username = "dev"))
        val staging = HostProfile(name = "Staging", endpoint = SshEndpoint(host = "staging.example", username = "dev"))
        var profile by mutableStateOf(development)
        var workspaces by mutableStateOf(mapOf(development.id to HostWorkspace(connection = ConnectionStatus.ONLINE,
                account = "developer@example.com", serverVersion = "0.180.0"),
            staging.id to HostWorkspace(connection = ConnectionStatus.ONLINE,
                account = "staging@example.com", serverVersion = "0.180.0",
                accountRateLimits = AccountRateLimits(RateLimitWindow(80, null, null), null))))
        val opened = mutableListOf<String>()
        fun updateDevelopment(change: (HostWorkspace) -> HostWorkspace) {
            workspaces = workspaces + (development.id to change(workspaces.getValue(development.id)))
        }
        fun openEnvironment() {
            val label = hasText(tr(R.string.ui_remote_environment))
            if (scrollQuota) compose.onNode(hasScrollAction()).performScrollToNode(label)
            compose.onNode(label).performClick()
        }
        fun visibleQuota(node: SemanticsNodeInteraction) {
            if (scrollQuota) node.performScrollTo()
            node.assertIsDisplayed()
        }
        fun visibleQuota(text: String) = visibleQuota(compose.onNodeWithText(text))
        compose.setContent { WorkbenchTheme(theme) {
            HostDetailsScreen(profile, workspaces.getValue(profile.id), {}, {}, {}, {}, onOpenEnvironment = {
                opened += profile.id
                if (profile.id == development.id) updateDevelopment { it.copy(loadingAccountRateLimits = true) }
            })
        } }
        val proLabel = tr(R.string.ui_codex_pro_plan)
        val modelsLabel = tr(R.string.ui_independent_model_limits)
        openEnvironment()
        visibleQuota(tr(R.string.ui_loading_usage_limits))
        compose.onNodeWithText(proLabel).assertDoesNotExist()
        compose.onNodeWithText(modelsLabel).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf(development.id), opened)
            updateDevelopment { it.copy(loadingAccountRateLimits = false) }
        }
        visibleQuota(tr(R.string.ui_usage_limits_unavailable))
        val primaryReset = 1790000000L
        val secondaryReset = 1790500000L
        val modelName = "Example model"
        val modelQuota = AccountRateLimitBucket("example-model", modelName, RateLimitWindow(48, 1_440, primaryReset + 3_600), null)
        compose.runOnIdle {
            updateDevelopment { it.copy(accountRateLimits = AccountRateLimits(
                RateLimitWindow(25, 300, primaryReset), RateLimitWindow(62, 10_080, secondaryReset),
                planType = "pro", additionalBuckets = listOf(modelQuota))) }
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val locale = context.resources.configuration.locales[0] ?: Locale.getDefault()
        val percentage = NumberFormat.getPercentInstance(locale)
        fun used(value: Double) = tr(R.string.ui_usage_window_used, percentage.format(value))
        fun remaining(value: Double) = tr(R.string.ui_usage_window_remaining, percentage.format(value))
        fun progress(value: Float) = SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo,
            ProgressBarRangeInfo(value, 0f..1f))
        val date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale)
        val duration = MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.WIDE)
        visibleQuota(proLabel)
        visibleQuota(tr(R.string.ui_codex_usage_limits))
        visibleQuota(duration.format(Measure(5, MeasureUnit.HOUR)))
        visibleQuota(duration.format(Measure(7, MeasureUnit.DAY)))
        visibleQuota("developer@example.com")
        visibleQuota(used(.25))
        visibleQuota(used(.62))
        visibleQuota(remaining(.75))
        visibleQuota(remaining(.38))
        visibleQuota(compose.onNode(progress(.25f)))
        visibleQuota(compose.onNode(progress(.62f)))
        visibleQuota(tr(R.string.ui_usage_window_reset, date.format(Date(primaryReset * 1000))))
        visibleQuota(tr(R.string.ui_usage_window_reset, date.format(Date(secondaryReset * 1000))))
        visibleQuota(modelsLabel)
        visibleQuota(modelName)
        visibleQuota(used(.48))
        visibleQuota(remaining(.52))
        visibleQuota(compose.onNode(progress(.48f)))
        compose.onNodeWithText(tr(R.string.ui_close)).assertIsDisplayed()
        compose.onNodeWithText(tr(R.string.ui_usage_limits_unavailable)).assertDoesNotExist()
        if (arguments.getString("captureScreenshot") == "true") {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val screenshot = instrumentation.uiAutomation.takeScreenshot()
            try {
                File(instrumentation.targetContext.filesDir, "codex-usage-limits.png").outputStream().use {
                    screenshot.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
            } finally {
                screenshot.recycle()
            }
        }

        compose.runOnIdle {
            updateDevelopment { it.copy(accountPlanType = "pro", accountRateLimits = AccountRateLimits(
                RateLimitWindow(0, 300, primaryReset), RateLimitWindow(62, 10_080, secondaryReset))) }
        }
        visibleQuota(proLabel)
        compose.onNodeWithText(modelsLabel).assertDoesNotExist()
        visibleQuota(used(0.0))
        visibleQuota(remaining(1.0))
        visibleQuota(compose.onNode(progress(0f)))

        compose.runOnIdle {
            updateDevelopment { it.copy(accountRateLimits = AccountRateLimits(null, null,
                additionalBuckets = listOf(modelQuota.copy(name = null)))) }
        }
        visibleQuota(tr(R.string.ui_usage_limits_unavailable))
        visibleQuota(modelsLabel)
        visibleQuota("example-model")
        visibleQuota(used(.48))
        compose.onNode(progress(.62f)).assertDoesNotExist()

        compose.runOnIdle { profile = staging }
        compose.onNodeWithText(tr(R.string.ui_codex_usage_limits)).assertDoesNotExist()
        openEnvironment()
        visibleQuota("staging@example.com")
        compose.onNodeWithText(proLabel).assertDoesNotExist()
        compose.onNodeWithText(modelsLabel).assertDoesNotExist()
        visibleQuota(used(.8))
        visibleQuota(remaining(.2))
        visibleQuota(compose.onNode(progress(.8f)))
        compose.onNodeWithText(used(.62)).assertDoesNotExist()
        visibleQuota(tr(R.string.ui_primary_usage_window))
        visibleQuota(tr(R.string.ui_usage_window_reset_unavailable))
        visibleQuota(tr(R.string.ui_secondary_usage_window))
        visibleQuota(tr(R.string.ui_usage_limits_unavailable))
        compose.runOnIdle { assertEquals(listOf(development.id, staging.id), opened) }
        compose.onNodeWithText(tr(R.string.ui_close)).assertIsDisplayed().performClick()
        compose.onNodeWithText(tr(R.string.ui_codex_usage_limits)).assertDoesNotExist()
    }

    @Test fun usageIsRequestedOnDemandAndRefreshCanShowUnavailableWithoutStaleProgress() {
        val profile = HostProfile(name = "Development", endpoint = SshEndpoint(host = "dev.example", username = "dev"))
        var workspace by mutableStateOf(HostWorkspace(connection = ConnectionStatus.ONLINE))
        var reads = 0
        compose.setContent { WorkbenchTheme {
            HostDetailsScreen(profile, workspace, {}, {}, {}, {}, onOpenEnvironment = {
                reads++
                workspace = workspace.copy(accountRateLimits = if (reads == 1) {
                    AccountRateLimits(RateLimitWindow(28, 300, null), null)
                } else null)
            })
        } }
        compose.runOnIdle { assertEquals(0, reads) }
        compose.onNodeWithText(tr(R.string.ui_remote_environment)).performScrollTo().performClick()
        val progress = SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo,
            ProgressBarRangeInfo(.28f, 0f..1f))
        compose.onNode(progress).assertExists()
        compose.onNodeWithContentDescription(tr(R.string.usage_refresh)).performClick()
        compose.onNodeWithText(tr(R.string.ui_usage_limits_unavailable)).assertExists()
        compose.onNode(progress).assertDoesNotExist()
        compose.runOnIdle { assertEquals(2, reads) }
    }

    @Test fun connectionActionsStayInSettingsAndFollowTheConnectionState() {
        var workspace by mutableStateOf(HostWorkspace())
        var connections = 0
        var disconnections = 0
        var edits = 0
        val profile = HostProfile(name = "Development", endpoint = SshEndpoint(host = "dev.example", username = "dev"))
        compose.setContent { WorkbenchTheme {
            HostDetailsScreen(profile, workspace, {}, { edits++ },
                onConnect = { connections++; workspace = workspace.copy(connection = ConnectionStatus.CONNECTING) },
                onDisconnect = { disconnections++; workspace = workspace.copy(connection = ConnectionStatus.OFFLINE) })
        } }
        compose.onNodeWithText(tr(R.string.ui_connect)).assertDoesNotExist()
        compose.onNodeWithText(tr(R.string.ui_connection_overview)).assertIsDisplayed()
        compose.onNodeWithText(tr(R.string.ui_authentication)).assertIsDisplayed()
        compose.onNodeWithText(tr(R.string.ui_jump_hosts)).assertIsDisplayed()
        compose.onNodeWithText(tr(R.string.ui_remote_codex)).assertIsDisplayed()
        compose.onNodeWithContentDescription(tr(R.string.ui_connect)).assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, connectionLabel(ConnectionStatus.OFFLINE))).performClick()
        compose.onNodeWithContentDescription(tr(R.string.ui_cancel_connection)).assertIsDisplayed().performClick()
        assertEquals(1, connections)
        assertEquals(1, disconnections)
        compose.onNodeWithContentDescription(tr(R.string.ui_connect)).assertIsDisplayed()

        compose.runOnIdle { workspace = workspace.copy(connection = ConnectionStatus.ONLINE, serverVersion = "0.165.0") }
        compose.onNodeWithText(tr(R.string.ui_open_projects)).assertDoesNotExist()
        compose.onAllNodesWithContentDescription(tr(R.string.ui_disconnect)).assertCountEquals(1)
        compose.onNodeWithContentDescription(tr(R.string.ui_disconnect))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, connectionLabel(ConnectionStatus.ONLINE)))
        compose.onNodeWithText(tr(R.string.ui_remote_environment)).performClick()
        compose.onNodeWithText(tr(R.string.ui_app_server) + " · 0.165.0").assertIsDisplayed()
        compose.onNodeWithText(tr(R.string.ui_close)).performClick()
        compose.onNodeWithText(tr(R.string.ui_connection_overview)).performClick()
        assertEquals(1, edits)
        assertEquals(ConnectionStatus.ONLINE, workspace.connection)
        compose.onNodeWithContentDescription(tr(R.string.ui_disconnect)).performClick()
        compose.onNodeWithText(tr(R.string.ui_remote_environment)).assertDoesNotExist()
        assertEquals(2, disconnections)

        compose.runOnIdle { workspace = workspace.copy(connection = ConnectionStatus.WAITING_NETWORK) }
        compose.onNodeWithContentDescription(tr(R.string.ui_stop_reconnecting)).performClick()
        assertEquals(ConnectionStatus.OFFLINE, workspace.connection)
        assertEquals(3, disconnections)

        compose.runOnIdle { workspace = workspace.copy(connection = ConnectionStatus.ERROR, needsBootstrap = true) }
        compose.onNodeWithContentDescription(tr(R.string.ui_set_up_and_connect)).performClick()
        assertEquals(2, connections)
        compose.onNodeWithContentDescription(tr(R.string.ui_cancel_connection)).assertIsDisplayed()
    }
}
