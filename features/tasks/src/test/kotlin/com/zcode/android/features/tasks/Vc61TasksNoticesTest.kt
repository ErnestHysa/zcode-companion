package com.zcode.android.features.tasks

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.zcode.android.core.ui.theme.ThemeMode
import com.zcode.android.core.ui.theme.ZCodeTheme
import com.zcode.android.domain.ids.WorkspaceIdentityKey
import com.zcode.android.domain.model.Task
import com.zcode.android.domain.model.TaskStatus
import com.zcode.android.domain.state.ConnectionPhase
import com.zcode.android.features.tasks.ui.TaskListScreen
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [30], qualifiers = "zh-rCN")
class Vc61TasksNoticesTest {

    @get:Rule
    val rule = createComposeRule()

    private fun sampleTask() = Task(
        taskId = "t1",
        title = "Sample task",
        status = TaskStatus.IDLE,
        workspace = WorkspaceIdentityKey("/ws/a"),
        createdAtMs = 1L,
        updatedAtMs = System.currentTimeMillis(),
    )

    @Test
    fun `typed create and action notices render localized zh copy with explicit tone`() {
        assertFalse(TasksNotice.TaskCreated.isError)
        assertTrue(TasksNotice.TaskDeleteFailed.isError)

        rule.setContent {
            ZCodeTheme(themeMode = ThemeMode.LIGHT) {
                TaskListScreen(
                    state = TasksUiState(
                        phase = ConnectionPhase.CONNECTED,
                        loadState = TasksUiState.Load.READY,
                        groups = listOf(TaskGroup("/ws/a", "WS A", listOf(sampleTask()))),
                        taskCount = 1,
                        createNotice = TasksNotice.TaskCreated.fallbackText,
                        createNoticeTyped = TasksNotice.TaskCreated,
                        actionNotice = TasksNotice.TaskDeleteFailed.fallbackText,
                        actionNoticeTyped = TasksNotice.TaskDeleteFailed,
                    ),
                    onTaskClick = {},
                    onOpenSettings = {},
                    onOpenConnection = {},
                    onRetry = {},
                    onRefresh = {},
                    createNotice = TasksNotice.TaskCreated.fallbackText,
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("tasks_create_notice").assertIsDisplayed()
        rule.onNode(
            hasTestTag("tasks_create_notice") and hasAnyDescendant(hasText("任务已创建", substring = true)),
        ).assertIsDisplayed()
        rule.onNodeWithTag("tasks_action_notice").assertIsDisplayed()
        rule.onNode(
            hasTestTag("tasks_action_notice") and hasAnyDescendant(hasText("无法删除任务", substring = true)),
        ).assertIsDisplayed()
    }
}
