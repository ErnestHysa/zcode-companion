package com.zcode.android.features.tasks

import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.zcode.android.core.ui.theme.ThemeMode
import com.zcode.android.core.ui.theme.ZCodeTheme
import com.zcode.android.domain.model.AutomationRow
import com.zcode.android.features.tasks.port.AutomationsPort
import com.zcode.android.features.tasks.ui.AutomationsSection
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class Vc61AutomationsTouchTargetTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun `automation row action buttons meet 48dp minimum touch target height`() {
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
        for (tag in listOf("automation_run_a1", "automation_pause_a1", "automation_history_a1", "automation_edit_a1", "automation_delete_a1")) {
            val bounds = rule.onNodeWithTag(tag).getBoundsInRoot()
            val height = bounds.bottom - bounds.top
            assertTrue("$tag height must be >= 48.dp, was $height", height >= 48.dp)
        }
    }
}
