package com.zcode.android.features.tasks

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.zcode.android.core.ui.theme.ThemeMode
import com.zcode.android.core.ui.theme.ZCodeTheme
import com.zcode.android.domain.model.AutomationRow
import com.zcode.android.domain.model.OffPeakTaskRow
import com.zcode.android.features.tasks.port.AutomationsPort
import com.zcode.android.features.tasks.ui.AutomationsSection
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class Vc61FriendlyFaultCopyTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun `raw fault strings in automation lastError and offpeak failureReason are routed through friendlyFaultMessage`() {
        val port = object : AutomationsPort {
            override suspend fun lists() = AutomationsPort.Lists(
                automations = listOf(
                    AutomationRow(
                        automationId = "a1",
                        title = "Nightly check",
                        prompt = "run checks",
                        cronExpr = "0 * * * *",
                        mode = "new",
                        targetTaskId = null,
                        enabled = true,
                        lifecycleStatus = "active",
                        nextRunAt = null,
                        lastRunAt = null,
                        runCount = 2,
                        lastError = "fault.not_found: missing handler",
                        recurring = true,
                        maxRuns = null,
                        scheduleRule = null,
                        workspaceKey = "/ws/a",
                        locationKind = "local",
                    ),
                ),
                offPeak = listOf(
                    OffPeakTaskRow(
                        offPeakTaskId = "op1",
                        title = "Off-peak job",
                        status = "failed",
                        queuePosition = null,
                        sessionId = null,
                        workspaceKey = "/ws/a",
                        createdAt = System.currentTimeMillis(),
                        failureReason = "fault.not_found: queue gone",
                    ),
                ),
                error = null,
            )
            override suspend fun create(workspaceKey: String, write: AutomationsPort.AutomationWrite): Boolean = false
            override suspend fun update(automationId: String, write: AutomationsPort.AutomationWrite): Boolean = false
            override suspend fun delete(automationId: String): Boolean = false
            override suspend fun setEnabled(automationId: String, enabled: Boolean): Boolean = false
            override suspend fun runNow(automationId: String): Boolean = false
        }
        rule.setContent {
            ZCodeTheme(themeMode = ThemeMode.LIGHT) {
                AutomationsSection(
                    port = port,
                    connected = true,
                )
            }
        }
        rule.waitForIdle()

        assertTrue(
            "Raw fault. prefix must not leak to the UI",
            rule.onAllNodesWithText("fault.", substring = true).fetchSemanticsNodes().isEmpty(),
        )
    }
}
