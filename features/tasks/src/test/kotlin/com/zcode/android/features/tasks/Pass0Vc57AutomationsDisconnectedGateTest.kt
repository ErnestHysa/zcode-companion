package com.zcode.android.features.tasks

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.zcode.android.core.ui.theme.ZCodeTheme
import com.zcode.android.features.tasks.port.AutomationsPort
import com.zcode.android.features.tasks.ui.AutomationsSection
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import androidx.compose.runtime.mutableStateOf

/**
 * F-VC57-C: `AutomationsSection` previously ran `LaunchedEffect(port, connected) { load() }`
 * WITHOUT gating on `if (!connected) return@LaunchedEffect`, firing `listAutomations` on
 * every navigation back to Tasks while RECOVERING/DEGRADED (stealing seq=1 ahead of
 * `bridge.open` and causing Desktop 3.18.1 `remote.rpcFrame.conflictingDuplicate`).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class Pass0Vc57AutomationsDisconnectedGateTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun `F-VC57-C - AutomationsSection makes zero lists calls while disconnected and loads once connected`() {
        val calls = AtomicInteger(0)
        val port = object : AutomationsPort {
            override suspend fun lists(): AutomationsPort.Lists {
                calls.incrementAndGet()
                return AutomationsPort.Lists(emptyList(), emptyList(), null)
            }
            override suspend fun create(workspaceKey: String, write: AutomationsPort.AutomationWrite): Boolean = false
            override suspend fun update(automationId: String, write: AutomationsPort.AutomationWrite): Boolean = false
            override suspend fun delete(automationId: String): Boolean = false
            override suspend fun setEnabled(automationId: String, enabled: Boolean): Boolean = false
            override suspend fun runNow(automationId: String): Boolean = false
        }
        val connected = mutableStateOf(false)
        rule.setContent {
            ZCodeTheme {
                AutomationsSection(port = port, connected = connected.value)
            }
        }
        rule.waitForIdle()
        assertEquals("must NOT fire listAutomations while disconnected", 0, calls.get())

        connected.value = true
        rule.waitForIdle()
        assertEquals("must load once connected flips to true", 1, calls.get())
    }
}
