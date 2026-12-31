package dev.remotegpt.app

import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.remotegpt.app.ui.CodexStatusChip
import dev.remotegpt.app.ui.CodexStatusSheet
import dev.remotegpt.app.ui.WorkbenchTheme
import dev.remotegpt.app.ui.localResetTime
import dev.remotegpt.client.*
import java.text.NumberFormat
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** No SSH, login, network, API credentials, clock changes or external data. */
@RunWith(AndroidJUnit4::class)
class CodexStatusDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val sample = CodexContextUsage("turn", 44_000L, 112_000L, 400_000L, 1_710_000_000_000L)
    private val online = HostWorkspace(
        connection = ConnectionStatus.ONLINE, serverVersion = "0.180.0",
        selectedThread = "example-session", contextUsage = mapOf("example-session" to sample),
        selectedSummary = ThreadSummary("example-session", "Private title", "/example", "active",
            model = "example-model", reasoningEffort = "high", approvalPolicy = "on-request", sandboxPolicy = "workspace-write"),
        account = "private@example.com", accountType = "chatgpt", accountPlanType = "pro",
        accountRateLimitsUpdatedAt = 1_720_000_000_000L,
        accountRateLimits = AccountRateLimits(RateLimitWindow(18, 300, 4_102_444_800L),
            RateLimitWindow(54, 10_080, 4_102_544_800L)),
    )
    private val locale get() = InstrumentationRegistry.getInstrumentation()
        .targetContext.resources.configuration.locales[0] ?: Locale.getDefault()
    private fun percent(value: Int) = NumberFormat.getPercentInstance(locale).format(value / 100.0)
    private fun state(ws: HostWorkspace) = WorkbenchState(activeHost = "test", workspaces = mapOf("test" to ws))
    private fun visible(text: String) = compose.onNodeWithText(text, useUnmergedTree = true).performScrollTo().assertIsDisplayed()

    @Test fun compactDarkStatusOpensRefreshesAndRoutesPermissionsWithoutShowingPrivateAccount() {
        var open by mutableStateOf(false)
        var refreshes = 0
        var permissions = 0
        compose.setContent {
            WorkbenchTheme("dark") {
                CodexStatusChip(state(online), { open = true }, Modifier.testTag("status"))
                if (open) CodexStatusSheet(state(online), { open = false }, { refreshes++ }, { permissions++ })
            }
        }
        compose.onNodeWithTag("status").assertHasClickAction()
            .assert(hasText(percent(68), substring = true)).assert(hasText(percent(82), substring = true))
            .assert(hasText(percent(46), substring = true)).performClick()
        compose.onNodeWithText(tr(R.string.codex_status_title)).assertIsDisplayed()
        compose.onNodeWithContentDescription(tr(R.string.codex_status_refresh)).performClick()
        visible(percent(68))
        visible(NumberFormat.getIntegerInstance(locale).format(400_000))
        visible("ChatGPT")
        visible("Pro")
        visible(tr(R.string.ui_usage_window_remaining, percent(82)))
        visible(tr(R.string.ui_usage_window_remaining, percent(46)))
        visible("example-model")
        visible("on-request")
        visible("workspace-write")
        compose.onNodeWithText("private@example.com", substring = true, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText(tr(R.string.ui_permissions)).performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(1, refreshes)
            assertEquals(1, permissions)
            assertEquals(false, open)
        }
    }

    @Test fun pendingAndUnconfirmedPermissionsHideOldValuesEvenIfAListRefreshRestoresThem() {
        val thread = requireNotNull(online.selectedThread)
        var workspace by mutableStateOf(online.copy(updatingPermissions = setOf(thread)))
        compose.setContent {
            WorkbenchTheme("light") { CodexStatusSheet(state(workspace), {}, {}) }
        }
        fun verifyHidden(note: Int) {
            visible(tr(note))
            compose.onNodeWithText("on-request", useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithText("workspace-write", useUnmergedTree = true).assertDoesNotExist()
        }
        verifyHidden(R.string.history_permissions_pending)
        compose.runOnIdle {
            workspace = workspace.pendingPolicyUnknown(thread, "unconfirmed")
                .afterSettings(requireNotNull(online.selectedSummary))
        }
        verifyHidden(R.string.history_permissions_unconfirmed)
        compose.runOnIdle { workspace = online }
        visible("on-request")
        visible("workspace-write")
    }

    @Test fun lightLargeTextHandlesDisconnectionExpiryAuthAndSessionSwitch() {
        var workspace by mutableStateOf(online.copy(connection = ConnectionStatus.WAITING_NETWORK,
            accountRateLimits = AccountRateLimits(RateLimitWindow(18, 300, 1L), null)))
        compose.setContent {
            WorkbenchTheme("light") {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.8f)) {
                    CodexStatusChip(state(workspace), {}, Modifier.width(300.dp).testTag("status"))
                    CodexStatusSheet(state(workspace), {}, {})
                }
            }
        }
        compose.onNodeWithTag("status").assert(!hasText(percent(68), substring = true))
        compose.onNodeWithContentDescription(tr(R.string.codex_status_refresh)).assertIsNotEnabled()
        visible(tr(R.string.codex_status_stale_context))
        visible(tr(R.string.codex_status_stale_quota))
        visible(tr(R.string.codex_status_last_report, localResetTime(1_720_000_000L, locale, ZoneId.systemDefault())))
        visible(tr(R.string.codex_status_expired))
        compose.onNodeWithText(tr(R.string.ui_permissions)).assertDoesNotExist()
        compose.runOnIdle {
            workspace = online.copy(accountType = "apiKey", accountPlanType = null, accountRateLimits = null,
                accountRateLimitsUpdatedAt = null, selectedThread = "next-session")
        }
        compose.onNodeWithContentDescription(tr(R.string.codex_status_refresh)).assertIsEnabled()
        visible(tr(R.string.codex_status_waiting))
        visible(tr(R.string.ui_account_api_key))
        visible(tr(R.string.codex_status_no_quota))
        visible("next-session")
        compose.onNodeWithText("example-model", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("ChatGPT", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText(percent(68), substring = true, useUnmergedTree = true).assertDoesNotExist()
    }
}
