package com.zcode.android.features.tasks

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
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
class Vc61LifecycleBadgeTest {

    @get:Rule
    val rule = createComposeRule()

    private fun row(id: String, status: String) = AutomationRow(
        automationId = id,
        title = "Auto $id",
        prompt = "run",
        cronExpr = "0 * * * *",
        mode = "new",
        targetTaskId = null,
        enabled = true,
        lifecycleStatus = status,
        nextRunAt = null,
        lastRunAt = null,
        runCount = 0,
        lastError = null,
        recurring = true,
        maxRuns = null,
        scheduleRule = null,
        workspaceKey = "/ws/a",
        locationKind = "local",
    )

    @Test
    fun `known lifecycleStatus maps to localized label and unknown passes through verbatim`() {
        val port = object : AutomationsPort {
            override suspend fun lists() = AutomationsPort.Lists(
                automations = listOf(row("a1", "active"), row("a2", "weird")),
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
        rule.onNodeWithText("On · Active").assertIsDisplayed()
        rule.onNodeWithText("On · weird").assertIsDisplayed()
    }
}
