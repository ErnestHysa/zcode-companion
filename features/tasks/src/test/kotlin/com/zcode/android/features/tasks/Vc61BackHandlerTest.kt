package com.zcode.android.features.tasks

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.zcode.android.core.ui.theme.ThemeMode
import com.zcode.android.core.ui.theme.ZCodeTheme
import com.zcode.android.domain.ids.WorkspaceIdentityKey
import com.zcode.android.domain.model.Task
import com.zcode.android.domain.model.TaskStatus
import com.zcode.android.domain.state.ConnectionPhase
import com.zcode.android.features.tasks.ui.TaskListScreen
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class Vc61BackHandlerTest {

    @get:Rule
    val rule = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Test
    fun `system back closes open search field and clears query`() {
        var clearedTo: String? = null
        val task = Task("t1", "Alpha", TaskStatus.IDLE, WorkspaceIdentityKey("/ws/a"), 1L, System.currentTimeMillis())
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
                    onSearch = { clearedTo = it },
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("tasks_search_fab").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("tasks_search_field").assertIsDisplayed()

        rule.runOnUiThread {
            rule.activity.onBackPressedDispatcher.onBackPressed()
        }
        rule.waitForIdle()
        rule.onNodeWithTag("tasks_search_field").assertDoesNotExist()
        assertEquals("", clearedTo)
    }
}
