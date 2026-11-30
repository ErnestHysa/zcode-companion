package com.zcode.android.features.tasks

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.zcode.android.core.common.error.AppError
import com.zcode.android.core.ui.theme.ZCodeTheme
import com.zcode.android.domain.model.Task
import com.zcode.android.domain.model.WorkspaceOption
import com.zcode.android.domain.state.ConnectionPhase
import com.zcode.android.features.tasks.port.TasksPort
import com.zcode.android.features.tasks.ui.CreateTaskSheet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * F-VC56-B/C (field 2026-11-30, S23 Ultra):
 *  - `CreateTaskSheet` accepts a model + thinking level from `modelPickerWithThought`,
 *    displays `"provider/model · level"` on the model chip, and forwards all 5 values
 *    into `onCreateWithThought`.
 *  - Creating a scratch workspace remains reachable even when `workspaces` is empty, and
 *    a refused scratch-workspace RPC surfaces a visible `createNotice` (never silent).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class Pass0Vc56ThinkingLevelAndScratchNoticeTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun `F-VC56-C - CreateTaskSheet shows picked thinking level on chip and forwards it on confirm`() {
        var captured: List<String?>? = null
        rule.setContent {
            ZCodeTheme {
                CreateTaskSheet(
                    workspaces = listOf(WorkspaceOption("/ws/poke", "PokemonFAN", "/ws/poke", projectId = "proj-1")),
                    creating = false,
                    onDismiss = {},
                    onCreate = { _, _, _, _ -> },
                    onCreateWithThought = { key, text, provider, model, thought ->
                        captured = listOf(key, text, provider, model, thought)
                    },
                    modelPickerWithThought = { _, _, onPick, _ ->
                        TextButton(
                            onClick = { onPick("account:zai-individual-coding-plan", "glm-5.3-flash", "high") },
                            modifier = Modifier.testTag("fake_pick_with_thought"),
                        ) { Text("Pick flash high") }
                    },
                )
            }
        }
        rule.waitForIdle()

        rule.onNodeWithTag("create_task_text").performTextInput("Inspect PokemonFAN tests")
        rule.onNodeWithTag("create_model_chip").performClick()
        rule.waitForIdle()

        rule.onNodeWithTag("fake_pick_with_thought").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("account:zai-individual-coding-plan/glm-5.3-flash · high").assertIsDisplayed()

        rule.onNodeWithTag("create_task_confirm").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(
            listOf("/ws/poke", "Inspect PokemonFAN tests", "account:zai-individual-coding-plan", "glm-5.3-flash", "high"),
            captured,
        )
    }

    @Test
    fun `F-VC56-B - CreateTaskSheet still allows New scratch workspace when workspaces list is empty`() {
        var captured: List<String?>? = null
        rule.setContent {
            ZCodeTheme {
                CreateTaskSheet(
                    workspaces = emptyList(),
                    creating = false,
                    onDismiss = {},
                    onCreate = { _, _, _, _ -> },
                    onCreateWithThought = { key, text, provider, model, thought ->
                        captured = listOf(key, text, provider, model, thought)
                    },
                )
            }
        }
        rule.waitForIdle()

        rule.onNodeWithTag("create_workspace_picker").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("create_workspace_scratch").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("create_scratch_name").performScrollTo().performTextInput("zcodetests")
        rule.onNodeWithTag("create_task_text").performScrollTo().performTextInput("Say hi")
        rule.onNodeWithTag("create_task_confirm").performScrollTo().performClick()
        rule.waitForIdle()

        assertEquals(listOf("scratch:zcodetests", "Say hi", null, null, null), captured)
    }

    @Test
    fun `F-VC56-B - refused scratch workspace sets visible createNotice instead of failing silently`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val fakePort = object : TasksPort {
                override val tasks: Flow<List<Task>> = flowOf(emptyList())
                override val phase: StateFlow<ConnectionPhase> = MutableStateFlow(ConnectionPhase.CONNECTED)
                override val taskLoadError: StateFlow<AppError?> = MutableStateFlow(null)
                override val lastRefreshAtMs: StateFlow<Long?> = MutableStateFlow(null)
                override val endpointName: StateFlow<String?> = MutableStateFlow("MacBook")
                override val suggestRepair: StateFlow<Boolean> = MutableStateFlow(false)
                override suspend fun refresh(): Boolean = true
                override fun retryConnection() = Unit
                override fun repairPairing() = Unit
                override fun observeWorkspaces(): Flow<List<WorkspaceOption>> = flowOf(emptyList())
                override suspend fun createTask(workspaceKey: String, firstText: String, provider: String?, model: String?): Boolean = true
                override suspend fun createScratchWorkspace(name: String): String? = null // refused!
            }
            val vm = TasksViewModel(fakePort, scope)
            val createdId = runBlocking {
                vm.createScratchTaskReturningId("zcodetests", "Hello", "zai", "glm-5.3-flash", "high")
            }
            assertNull(createdId)
            val notice = vm.state.value.createNotice
            assertNotNull("refused scratch workspace must surface a visible notice", notice)
            assertTrue("notice should name the failed workspace, got: $notice", notice!!.contains("zcodetests"))
        } finally {
            scope.cancel()
        }
    }
}
