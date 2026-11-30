package com.zcode.android.features.tasks

import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.zcode.android.core.ui.theme.ZCodeTheme
import com.zcode.android.domain.ids.WorkspaceIdentityKey
import com.zcode.android.domain.model.Task
import com.zcode.android.domain.model.TaskStatus
import com.zcode.android.domain.state.ConnectionPhase
import com.zcode.android.features.tasks.ui.TaskListScreen
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * F-VC54-A (field 2026-11-29, vc54): the dead-credential wedge's UI half. The relay
 * rejects a stored credential with AUTH_FAILED → the hub lands FAILED with an EMPTY
 * task list (no cached rows) — and the Re-pair strip only ever rendered inside
 * ReadyBody (non-empty list), so the state that needs it most never showed it.
 * Contract: the strip renders in EVERY load state when [TasksUiState.suggestRepair]
 * is set, and its action fires the re-pair verb.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class Pass0Vc54RepairStripTest {

    @get:Rule
    val rule = createComposeRule()

    private fun task(id: String) = Task(
        taskId = id,
        title = "Task $id",
        status = TaskStatus.IDLE,
        workspace = WorkspaceIdentityKey("/synthetic/ws-one"),
        createdAtMs = 1,
        updatedAtMs = System.currentTimeMillis(),
    )

    @Test
    fun `F-VC54-A - the Re-pair strip renders on the EMPTY body (the wedge state) and fires re-pair`() {
        var repairRequested = false
        rule.setContent {
            ZCodeTheme(themeMode = com.zcode.android.core.ui.theme.ThemeMode.LIGHT) {
                TaskListScreen(
                    state = TasksUiState(
                        phase = ConnectionPhase.FAILED,
                        loadState = TasksUiState.Load.EMPTY,
                        endpointName = "Pass0Book",
                        suggestRepair = true,
                    ),
                    onTaskClick = {}, onOpenSettings = {}, onOpenConnection = {}, onRetry = {}, onRefresh = {},
                    onRepairPairing = { repairRequested = true },
                )
            }
        }
        rule.onNodeWithTag("tasks_repair_strip")
            .assertExists("the dead-credential state (FAILED + EMPTY) must offer Re-pair — pre-fix this state rendered no affordance at all")
        rule.onNodeWithText("Re-pair").performClick()
        assertTrue("the strip's action fires the re-pair verb", repairRequested)
    }

    @Test
    fun `the Re-pair strip keeps rendering on the READY body (existing contract)`() {
        rule.setContent {
            ZCodeTheme(themeMode = com.zcode.android.core.ui.theme.ThemeMode.LIGHT) {
                TaskListScreen(
                    state = TasksUiState(
                        phase = ConnectionPhase.DEGRADED,
                        loadState = TasksUiState.Load.READY,
                        groups = listOf(TaskGroup("/synthetic/ws-one", "Synthetic One", listOf(task("t1")))),
                        taskCount = 1,
                        endpointName = "Pass0Book",
                        suggestRepair = true,
                    ),
                    onTaskClick = {}, onOpenSettings = {}, onOpenConnection = {}, onRetry = {}, onRefresh = {},
                    onRepairPairing = {},
                )
            }
        }
        rule.onNodeWithTag("tasks_repair_strip").assertExists()
    }
}
