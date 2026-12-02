package com.zcode.android.features.tasks

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.zcode.android.core.ui.theme.ThemeMode
import com.zcode.android.core.ui.theme.ZCodeTheme
import com.zcode.android.domain.ids.WorkspaceIdentityKey
import com.zcode.android.domain.model.Task
import com.zcode.android.domain.model.TaskStatus
import com.zcode.android.domain.model.WorkspaceOption
import com.zcode.android.domain.state.ConnectionPhase
import com.zcode.android.features.tasks.ui.TaskListScreen
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [30], qualifiers = "w360dp-h640dp-xhdpi")
class Vc61ChipOverflowTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun `long workspace switcher chip and provider badge render cleanly at 360dp`() {
        val longLabel = "very-long-descriptive-workspace-name-exceeding-forty-chars"
        val ws = WorkspaceOption(key = "/ws/long", path = "/ws/long", label = longLabel)
        val wsB = WorkspaceOption(key = "/ws/b", path = "/ws/b", label = "B")
        val task = Task(
            taskId = "t1",
            title = "Task with long provider",
            status = TaskStatus.IDLE,
            workspace = WorkspaceIdentityKey("/ws/long"),
            provider = "anthropic-claude-opus-very-long-provider-id",
            createdAtMs = 1L,
            updatedAtMs = System.currentTimeMillis(),
        )
        rule.setContent {
            ZCodeTheme(themeMode = ThemeMode.LIGHT) {
                TaskListScreen(
                    state = TasksUiState(
                        phase = ConnectionPhase.CONNECTED,
                        loadState = TasksUiState.Load.READY,
                        groups = listOf(TaskGroup("/ws/long", longLabel, listOf(task))),
                        taskCount = 1,
                        workspaces = listOf(ws, wsB),
                    ),
                    onTaskClick = {},
                    onOpenSettings = {},
                    onOpenConnection = {},
                    onRetry = {},
                    onRefresh = {},
                    workspaces = listOf(ws, wsB),
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("tasks_workspace_switcher").assertIsDisplayed()
        rule.onNodeWithTag("tasks_ws_${ws.key.hashCode()}").assertExists()
        rule.onNodeWithTag("task_provider_t1", useUnmergedTree = true).assertExists()
    }
}
