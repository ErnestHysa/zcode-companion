package com.zcode.android.features.tasks

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.zcode.android.core.ui.theme.ZCodeTheme
import com.zcode.android.domain.ids.WorkspaceIdentityKey
import com.zcode.android.domain.model.Task
import com.zcode.android.domain.model.TaskGroupColor
import com.zcode.android.domain.model.TaskGroupInfo
import com.zcode.android.domain.model.TaskStatus
import com.zcode.android.domain.model.WorkspaceOption
import com.zcode.android.domain.state.ConnectionPhase
import com.zcode.android.features.tasks.ui.TaskListScreen
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * F-VC58-B regression pins:
 *  1. EVERY workspace header renders a consistent pencil edit icon (`workspace_edit_*`)
 *     regardless of whether Desktop has a legacy `workspace-group-*` task group for it.
 *  2. Tapping the pencil opens `WorkspaceEditorSheet`, allowing BOTH rename and color pick.
 *  3. Legacy `workspace-group-*` groups whose title duplicates their parent workspace are
 *     deduplicated (their color migrates onto `WorkspaceHeader`), while user-created custom
 *     groups still render their own `GroupHeader`.
 *  4. Aliases and persisted `workspaceOrder` apply to `WorkspaceHeader` sections too.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class Pass0Vc58WorkspaceEditParityTest {

    @get:Rule
    val rule = createComposeRule()

    private fun sampleTask(id: String, wsKey: String, wsLabel: String) = Task(
        taskId = id,
        workspace = WorkspaceIdentityKey(wsKey),
        title = "Task $id",
        status = TaskStatus.IDLE,
        createdAtMs = 1_796_000_000_000L,
        updatedAtMs = 1_796_100_000_000L,
        workspaceLabel = wsLabel,
    )

    @Test
    fun `every workspace header has a pencil editor for name and color and deduplicates legacy workspace-group headers`() {
        val ws1 = "/Users/ernest/Desktop/pragma"
        val ws2 = "/Users/ernest/Desktop/DEVPROJECTS/zcode/android-native"
        val t1 = sampleTask("t1", ws1, "pragma")
        val t2 = sampleTask("t2", ws2, "android-native")
        val legacyGroup = TaskGroupInfo("workspace-group-16a2d6419a0d8053872dc79b", "pragma", TaskGroupColor.BLUE)
        val customGroup = TaskGroupInfo("custom-sprint-1", "Sprint 1", TaskGroupColor.GREEN)

        val state = TasksUiState(
            phase = ConnectionPhase.CONNECTED,
            loadState = TasksUiState.Load.READY,
            groups = listOf(
                TaskGroup(ws1, "pragma", listOf(t1)),
                TaskGroup(ws2, "android-native", listOf(t2)),
            ),
            taskGroups = listOf(legacyGroup, customGroup),
            groupMembership = mapOf("t1" to legacyGroup.id, "t2" to customGroup.id),
        )
        var renamed: Pair<String, String?>? = null
        var recolored: Pair<String, String?>? = null

        rule.setContent {
            ZCodeTheme {
                TaskListScreen(
                    state = state,
                    onTaskClick = {},
                    onOpenSettings = {},
                    onOpenConnection = {},
                    onRetry = {},
                    onRefresh = {},
                    workspaces = listOf(
                        WorkspaceOption(ws1, "pragma", ws1, projectId = "proj-1"),
                        WorkspaceOption(ws2, "android-native", ws2, projectId = "proj-2"),
                    ),
                    onWorkspaceRenamed = { k, a -> renamed = k to a },
                    onWorkspaceRecolored = { k, c -> recolored = k to c },
                    workspaceAliases = mapOf(ws2 to "Android Companion"),
                )
            }
        }
        rule.waitForIdle()

        // BOTH workspaces have the edit pencil button, and alias renders in WorkspaceHeader
        rule.onNodeWithTag("workspace_edit_${ws1.hashCode()}").assertExists()
        rule.onNodeWithTag("workspace_edit_${ws2.hashCode()}").assertExists()
        rule.onNodeWithTag("tasks_group_collapse_${ws2.hashCode()}").assertTextContains("Android Companion", substring = true)

        // Legacy workspace-group duplicate header is suppressed; custom group header stays visible
        rule.onAllNodesWithTag("task_group_header_${legacyGroup.id}").assertCountEquals(0)
        rule.onNodeWithTag("task_group_header_${customGroup.id}").assertExists()

        // Inherited color dot from legacy group renders on ws1's WorkspaceHeader
        rule.onNodeWithTag("tasks_group_color_${ws1.hashCode()}", useUnmergedTree = true).assertExists()

        // Tap ws2's pencil -> edit name + pick purple -> Save persists both
        rule.onNodeWithTag("workspace_edit_${ws2.hashCode()}").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("workspace_editor_sheet").assertExists()
        rule.onNodeWithTag("workspace_editor_name").performTextReplacement("ZCode Android")
        rule.onNodeWithTag("workspace_color_purple_1").performClick()
        rule.onNodeWithTag("workspace_editor_save").performClick()
        rule.waitForIdle()

        assertEquals(ws2 to "ZCode Android", renamed)
        assertEquals(ws2 to "purple", recolored)
    }
}
