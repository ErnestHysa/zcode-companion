package com.zcode.android.features.tasks

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.zcode.android.core.ui.theme.ThemeMode
import com.zcode.android.core.ui.theme.ZCodeTheme
import com.zcode.android.domain.model.AutomationRow
import com.zcode.android.features.tasks.port.AutomationsPort
import com.zcode.android.features.tasks.ui.AutomationsSection
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class Vc61RelativeTimeFallbackTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun `automation nextRunAt beyond 7 days falls back to messageTimeLabel instead of blank tail`() {
        val thirtyDaysAgo = System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000
        val port = object : AutomationsPort {
            override suspend fun lists() = AutomationsPort.Lists(
                automations = listOf(
                    AutomationRow(
                        automationId = "a1",
                        title = "Monthly audit",
                        prompt = "audit",
                        cronExpr = "0 9 1 * *",
                        mode = "new",
                        targetTaskId = null,
                        enabled = true,
                        lifecycleStatus = "active",
                        nextRunAt = thirtyDaysAgo,
                        lastRunAt = null,
                        runCount = 1,
                        lastError = null,
                        recurring = true,
                        maxRuns = null,
                        scheduleRule = null,
                        workspaceKey = "/ws/a",
                        locationKind = "local",
                    ),
                ),
                offPeak = emptyList(),
                error = null,
            )
            override suspend fun create(workspaceKey: String, write: AutomationsPort.AutomationWrite) = false
            override suspend fun update(automationId: String, write: AutomationsPort.AutomationWrite) = false
            override suspend fun delete(automationId: String) = false
            override suspend fun setEnabled(automationId: String, enabled: Boolean) = false
            override suspend fun runNow(automationId: String) = false
        }
        rule.setContent {
            ZCodeTheme(themeMode = ThemeMode.LIGHT) {
                AutomationsSection(port = port, connected = true)
            }
        }
        rule.waitForIdle()
        // Must NOT render a dangling "Next " with empty tail
        rule.onAllNodesWithText("Next ", substring = false).assertCountEquals(0)
        rule.onAllNodesWithText("Next ", substring = true).assertCountEquals(1)
    }
}
