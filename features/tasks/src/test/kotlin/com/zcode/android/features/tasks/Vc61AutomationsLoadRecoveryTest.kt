package com.zcode.android.features.tasks

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.zcode.android.core.ui.theme.ThemeMode
import com.zcode.android.core.ui.theme.ZCodeTheme
import com.zcode.android.features.tasks.port.AutomationsPort
import com.zcode.android.features.tasks.ui.AutomationsSection
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class Vc61AutomationsLoadRecoveryTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun `when port lists throws once, error face renders with retry and recovers on tap`() {
        var calls = 0
        val port = object : AutomationsPort {
            override suspend fun lists(): AutomationsPort.Lists {
                calls++
                if (calls == 1) throw RuntimeException("channel closed: transport died")
                return AutomationsPort.Lists(emptyList(), emptyList(), null)
            }
            override suspend fun create(workspaceKey: String, write: AutomationsPort.AutomationWrite): Boolean = false
            override suspend fun update(automationId: String, write: AutomationsPort.AutomationWrite): Boolean = false
            override suspend fun delete(automationId: String): Boolean = false
            override suspend fun setEnabled(automationId: String, enabled: Boolean): Boolean = false
            override suspend fun runNow(automationId: String): Boolean = false
        }
        rule.setContent {
            ZCodeTheme(themeMode = ThemeMode.LIGHT) {
                AutomationsSection(port = port, connected = true)
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("automations_error").assertIsDisplayed()
        rule.onNodeWithText("Retry").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("automations_empty").assertIsDisplayed()
    }
}
