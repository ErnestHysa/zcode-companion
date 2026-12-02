package com.zcode.android.features.tasks

import com.zcode.android.core.common.error.AppError
import com.zcode.android.domain.model.Task
import com.zcode.android.domain.model.WorkspaceOption
import com.zcode.android.domain.state.ConnectionPhase
import com.zcode.android.features.tasks.port.TaskSearchHit
import com.zcode.android.features.tasks.port.TaskSearchResult
import com.zcode.android.features.tasks.port.TasksPort
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class Vc61SearchDebounceTest {

    @Test
    fun `rapid typing issues only one debounced searchTasks call for the final query`() = runTest {
        val queries = mutableListOf<String>()
        val port = object : TasksPort {
            override val tasks: StateFlow<List<Task>> = MutableStateFlow(emptyList())
            override val phase: StateFlow<ConnectionPhase> = MutableStateFlow(ConnectionPhase.CONNECTED)
            override val taskLoadError: StateFlow<AppError?> = MutableStateFlow(null)
            override val lastRefreshAtMs: StateFlow<Long?> = MutableStateFlow(null)
            override val endpointName: StateFlow<String?> = MutableStateFlow("Test")
            override val suggestRepair: StateFlow<Boolean> = MutableStateFlow(false)
            override suspend fun refresh(): Boolean = true
            override fun retryConnection() = Unit
            override fun repairPairing() = Unit
            override fun observeWorkspaces(): Flow<List<WorkspaceOption>> = flowOf(emptyList())
            override suspend fun createTask(
                workspaceKey: String,
                firstText: String,
                provider: String?,
                model: String?,
            ): Boolean = false
            override suspend fun searchTasks(query: String, limit: Int): TaskSearchResult {
                queries += query
                return TaskSearchResult(
                    hits = listOf(TaskSearchHit(taskId = "t1", title = "Match $query", snippet = null)),
                    total = 1,
                    hasMore = false,
                )
            }
        }
        val vm = TasksViewModel(port, backgroundScope)
        vm.search("a")
        advanceTimeBy(100)
        vm.search("ab")
        advanceTimeBy(100)
        vm.search("abc")
        advanceTimeBy(300)
        runCurrent()

        assertEquals(listOf("abc"), queries)
        assertEquals(1, vm.state.value.searchResults.size)
    }
}
