package com.zcode.android.features.tasks

import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.zcode.android.core.ui.theme.ThemeMode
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
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class Vc61TaskRowTrailingMenuTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun `task row overflow menu is positioned trailing after the title`() {
        val task = Task(
            taskId = "t1",
            title = "Fix auth token refresh",
            status = TaskStatus.IDLE,
            workspace = WorkspaceIdentityKey("/ws/a"),
            createdAtMs = 1L,
            updatedAtMs = System.currentTimeMillis(),
        )
        rule.setContent {
            ZCodeTheme(themeMode = ThemeMode.LIGHT) {
                TaskListScreen(
                    state = TasksUiState(
                        phase = ConnectionPhase.CONNECTED,
                        loadState = TasksUiState.Load.READY,
                        groups = listOf(TaskGroup("/ws/a", "WS A", listOf(task))),
                        taskCount = 1,
                    ),
                    onTaskClick = {},
                    onOpenSettings = {},
                    onOpenConnection = {},
                    onRetry = {},
                    onRefresh = {},
                    onDeleteTask = {},
                )
            }
        }
        rule.waitForIdle()
        val titleBounds = rule.onNodeWithText("Fix auth token refresh", useUnmergedTree = true).getBoundsInRoot()
        val menuBounds = rule.onNodeWithTag("task_actions_t1", useUnmergedTree = true).getBoundsInRoot()
        assertTrue(
            "Overflow menu must be trailing (menu.left=${menuBounds.left} > title.left=${titleBounds.left})",
            menuBounds.left > titleBounds.left,
        )
    }
}
