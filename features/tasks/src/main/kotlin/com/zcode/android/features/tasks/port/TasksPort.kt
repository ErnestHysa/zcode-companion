package com.zcode.android.features.tasks.port

import com.zcode.android.core.common.error.AppError
import com.zcode.android.domain.model.Task
import com.zcode.android.domain.state.ConnectionPhase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Consumer-side port for the task list (INV-2/INV-6: the feature never sees
 * `core:transport` — the composition root implements this against the hub).
 */
interface TasksPort {
    /** Every task of the paired endpoint across workspaces (grouped in the UI). */
    val tasks: Flow<List<Task>>

    val phase: StateFlow<ConnectionPhase>

    /** Bootstrap/task-load failure — the list shows cached rows + an error strip. */
    val taskLoadError: StateFlow<AppError?>

    val lastRefreshAtMs: StateFlow<Long?>

    val endpointName: StateFlow<String?>

    /** Pull-to-refresh: bootstrap → projection replace (ETag-validated where the plane offers one). */
    suspend fun refresh(): Boolean

    /** Degraded/Failed → manual retry (§14.4.1). */
    fun retryConnection()

    /** Round-4: stale-pairing repair (desktop-disconnected Degraded + old QR) → unpair → re-scan. */
    val suggestRepair: StateFlow<Boolean>

    /** User accepted the re-pair suggestion: wipe the stale pairing (gate flips to pairing). */
    fun repairPairing()

    /** Workspaces offered by the desktop (the new-task picker). */
    fun observeWorkspaces(): Flow<List<com.zcode.android.domain.model.WorkspaceOption>>

    /**
     * G13 (vc51): the sessions-index live plane (sessionId → index entry) —
     * cross-session row activity without manual refresh. Default empty = the
     * modeled-not-wired shape (the row badge simply stays absent).
     */
    fun observeSessionsIndex(): Flow<Map<String, com.zcode.android.domain.model.SessionIndexEntry>> =
        kotlinx.coroutines.flow.flowOf(emptyMap())

    /** Phase 7 field: create a task in an existing workspace; first message starts the turn. */
    suspend fun createTask(
        workspaceKey: String,
        firstText: String,
        provider: String? = null,
        model: String? = null,
    ): Boolean

    /**
     * F-VC56-B/C: create a task carrying the user-selected thinking/reasoning level,
     * returning the desktop-assigned sessionId (or empty string if accepted without an id,
     * or null when refused). Default delegates to [createTask] so existing fakes compile unchanged.
     */
    suspend fun createTaskReturningId(
        workspaceKey: String,
        firstText: String,
        provider: String? = null,
        model: String? = null,
        thought: String? = null,
    ): String? = if (createTask(workspaceKey, firstText, provider, model)) "" else null

    /**
     * Phase 4C (C7): `createScratchWorkspace` on the shipped facade (`{name}` →
     * `{path}`) — the phone could never START a scratch workspace. Null = refused
     * or unavailable (the sheet keeps the regular picker).
     */
    suspend fun createScratchWorkspace(name: String): String? = null

    // ---------------------------------------------------------------- Phase 4D (L6.3+J4 / H1.1)

    /**
     * The task lifecycle on the `zcode-task` channel (shipped 3.14.5 facade): delete
     * ("records cannot be recovered" — a typed confirm precedes), rename, and
     * archive/unarchive ("can be restored later"). Null/false results are honest
     * refusals; the UI toasts and refreshes, never guesses.
     */
    suspend fun deleteTask(taskId: String): Boolean = false
    suspend fun renameTask(taskId: String, title: String): Boolean = false
    suspend fun setTaskArchived(taskId: String, archived: Boolean): Boolean = false

    /**
     * H1.1: the desktop's full-text task search (listTaskList; snippets included).
     * F-P43-A (pass 43): the wire's pagination answer {items, total, hasMore} is
     * threaded WHOLE — the desktop NEVER silently truncates (its renderer keeps all
     * three and shows taskList.showMore); the phone's pane renders the count face +
     * a show-more re-query (the desktop's expanded shape) instead of the bare
     * limited list.
     */
    suspend fun searchTasks(query: String, limit: Int = 20): TaskSearchResult =
        TaskSearchResult(emptyList(), 0, false)

    // ---------------------------------------------------------------- Phase 5A (A3.8–A3.10)

    /** `setTaskPinned` — the pinned section is a wire fact; false = refused. */
    suspend fun setTaskPinned(taskId: String, pinned: Boolean): Boolean = false

    /** `setTaskUnread` — mark-read passes the row's `unreadAt` as `expectedUnreadAt` (CAS-style). */
    suspend fun setTaskUnread(taskId: String, unread: Boolean, expectedUnreadAt: Long? = null): Boolean = false

    /** `resumeTask` — re-open a finished task's session (the desktop's "continue"). */
    suspend fun resumeTask(taskId: String): Boolean = false

    /** `listArchivedTasks` — null = unavailable (the viewer renders its error face). */
    suspend fun listArchivedTasks(): List<com.zcode.android.domain.model.TaskMeta>? = null

    /** `deleteArchivedTask` — permanent ("records cannot be recovered"); a confirm precedes. */
    suspend fun deleteArchivedTask(taskId: String): Boolean = false

    /** `listGroupedTaskViewStructure` — null = unavailable (plain workspace sections). */
    suspend fun listGroupedView(): List<com.zcode.android.domain.model.GroupedTaskNode>? = null

    suspend fun createTaskGroup(title: String, color: com.zcode.android.domain.model.TaskGroupColor): com.zcode.android.domain.model.TaskGroupInfo? = null
    suspend fun renameTaskGroup(groupId: String, title: String): Boolean = false
    suspend fun updateTaskGroupColor(groupId: String, color: com.zcode.android.domain.model.TaskGroupColor): Boolean = false
    suspend fun deleteTaskGroup(groupId: String): Boolean = false

    /**
     * Move one task into a group (null = out of every group) — a read-modify-write of
     * `applyGroupedTaskViewOrder` over the current structure (the host refuses pinned/
     * archived members; the port surfaces that as false).
     */
    suspend fun moveTaskToGroup(taskId: String, groupId: String?): Boolean = false
}

/** A `listTaskList` hit — the snippet is the desktop's searchable_text projection. */
data class TaskSearchHit(val taskId: String, val title: String, val snippet: String?)

/**
 * F-P43-A: the desktop-faithful search answer — {items ≤limit, total = COUNT over
 * the filter, hasMore = total > items.length} (zcodeTaskListTypes.ts; the AT.B
 * contract census). [hasMore] true means matches BEYOND [hits] are unreachable
 * through the pane until a raised-limit re-query.
 */
data class TaskSearchResult(
    val hits: List<TaskSearchHit>,
    val total: Int,
    val hasMore: Boolean,
)
