package com.zcode.android.features.tasks

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.zcode.android.core.ui.theme.ZCodeTheme
import com.zcode.android.features.tasks.port.AutomationsPort
import com.zcode.android.features.tasks.ui.AutomationsSection
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Connect-race (found LIVE on the rig, whole-campaign verification 2026-10-21;
 * tightened in F-VC57-C, 2026-11-30):
 * the section must NOT fire `lists()` while `connected == false` (on reconnects,
 * `activeWorkspaceTarget` is already populated, so pre-connect calls fired real
 * `listAutomations` RPCs ahead of `bridge.open` — stealing seq=1 and spamming
 * closed channels, mirroring `WorkflowsHub`'s `if (!connected) return@LaunchedEffect`
 * gate). Once `connected` flips to `true`, `lists()` runs and renders the real state.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class AutomationsConnectRaceTest {

    @get:Rule
    val rule = createComposeRule()

    /** Call 1 can simulate a transient fault; later calls succeed. */
    private class ConnectRacingPort(private val failFirstCall: Boolean = false) : AutomationsPort {
        var calls = 0
        override suspend fun lists(): AutomationsPort.Lists {
            calls += 1
            return if (failFirstCall && calls == 1) {
                AutomationsPort.Lists(null, null, "no active workspace")
            } else {
                AutomationsPort.Lists(emptyList(), null, null)
            }
        }

        override suspend fun create(workspaceKey: String, write: AutomationsPort.AutomationWrite): Boolean = false
        override suspend fun update(automationId: String, write: AutomationsPort.AutomationWrite): Boolean = false
        override suspend fun delete(automationId: String): Boolean = false
        override suspend fun setEnabled(automationId: String, enabled: Boolean): Boolean = false
        override suspend fun runNow(automationId: String): Boolean = false
    }

    @Test
    fun `load waits for CONNECTED and recovers after a transient post-connect error on reconnect`() {
        val port = ConnectRacingPort(failFirstCall = true)
        val connected = mutableStateOf(false)
        rule.setContent { ZCodeTheme { AutomationsSection(port = port, connected = connected.value) } }
        rule.waitForIdle()
        // F-VC57-C: disconnected composition makes zero RPCs and flashes no error.
        org.junit.Assert.assertEquals(0, port.calls)
        rule.onAllNodesWithTag("automations_error").assertCountEquals(0)

        connected.value = true // hub.phase → CONNECTED (call 1 fails transiently)
        rule.waitForIdle()
        org.junit.Assert.assertEquals(1, port.calls)
        rule.onNodeWithTag("automations_error").assertExists()

        connected.value = false // drop → still zero disconnected calls
        rule.waitForIdle()
        org.junit.Assert.assertEquals(1, port.calls)

        connected.value = true // reconnect → retries and renders real empty state
        rule.waitForIdle()
        org.junit.Assert.assertEquals(2, port.calls)
        rule.onAllNodesWithTag("automations_error").assertCountEquals(0)
        rule.onNodeWithTag("automations_empty").assertExists()
    }

    @Test
    fun `no load fires while the connection stays disconnected`() {
        val port = ConnectRacingPort()
        rule.setContent { ZCodeTheme { AutomationsSection(port = port, connected = false) } }
        rule.waitForIdle()
        org.junit.Assert.assertEquals(0, port.calls)
    }
}
