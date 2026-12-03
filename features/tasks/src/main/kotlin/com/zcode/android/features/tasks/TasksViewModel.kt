package com.zcode.android.features.tasks

import com.zcode.android.core.common.error.AppError
import com.zcode.android.domain.model.Task
import com.zcode.android.domain.model.TaskStatus
import com.zcode.android.domain.state.ConnectionPhase
import com.zcode.android.features.tasks.port.TasksPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * VC61-T01/T02/T12: typed notice emitted by [TasksViewModel] so the UI layer maps
 * each outcome to localized string resources and an explicit [isError] tone rather
 * than comparing hardcoded English strings.
 */
sealed class TasksNotice(val isError: Boolean, val fallbackText: String) {
    data object TaskCreated : TasksNotice(false, "Task created")
    data object TaskCreateFailed : TasksNotice(true, "Couldn't create the task — try again")
    data class WorkspaceCreateFailed(val name: String) :
        TasksNotice(true, "Couldn't create workspace \"$name\" — try again")
    data object TaskDeleted : TasksNotice(false, "Task deleted")
    data object TaskDeleteFailed : TasksNotice(true, "Couldn't delete the task — try again")
    data object TaskDeletedPermanently : TasksNotice(false, "Task deleted permanently")
    data object TaskRenamed : TasksNotice(false, "Task renamed")
    data object TaskRenameFailed : TasksNotice(true, "Couldn't rename the task — try again")
    data object TaskArchived : TasksNotice(false, "Task archived — view or restore it from Archived")
    data object TaskUnarchived : TasksNotice(false, "Task unarchived")
    data object TaskUpdateFailed : TasksNotice(true, "Couldn't update the task — try again")
    data object TaskPinned : TasksNotice(false, "Task pinned")
    data object TaskUnpinned : TasksNotice(false, "Task unpinned")
    data object TaskPinFailed : TasksNotice(true, "Couldn't update the pin — try again")
    data object MarkedUnread : TasksNotice(false, "Marked unread")
    data object MarkedRead : TasksNotice(false, "Marked read")
    data object TaskResumed : TasksNotice(false, "Task resumed")
    data object TaskResumeFailed : TasksNotice(true, "Couldn't resume the task — try again")
    data object GroupCreated : TasksNotice(false, "Group created")
    data object GroupCreateFailed : TasksNotice(true, "Couldn't create the group — try again")
    data object GroupRenameFailed : TasksNotice(true, "Couldn't rename the group — try again")
    data object GroupUpdateFailed : TasksNotice(true, "Couldn't update the group — try again")
    data object GroupDeleted : TasksNotice(false, "Group deleted — its tasks are back in the list")
    data object GroupDeleteFailed : TasksNotice(true, "Couldn't delete the group — try again")
    data object MovedToGroup : TasksNotice(false, "Moved to group")
    data object RemovedFromGroup : TasksNotice(false, "Removed from group")
    data object MoveTaskFailed : TasksNotice(true, "Couldn't move the task — try again")
}

/**
 * Task-list screen state (§18.3: loading skeletons / empty / ready / offline-stale;
 * INV-11: every state below is rendered by TaskListScreen — the state matrix test
 * pins each one).
 */
data class TasksUiState(
    val phase: ConnectionPhase = ConnectionPhase.UNPAIRED,
    val loadState: Load = Load.LOADING,
    val groups: List<TaskGroup> = emptyList(),
    val taskCount: Int = 0,
    val error: AppError? = null,
    val refreshing: Boolean = false,
    val lastRefreshAtMs: Long? = null,
    val endpointName: String? = null,
    /** Round-4: show the Re-pair affordance (stale pairing, desktop-disconnected). */
    val suggestRepair: Boolean = false,
    /** Phase 7 field: workspaces offered by the desktop (new-task picker). */
    val workspaces: List<com.zcode.android.domain.model.WorkspaceOption> = emptyList(),
    /** G13 (vc51): sessionId → sessions-index entry (live cross-session row activity). */
    val sessionsIndex: Map<String, com.zcode.android.domain.model.SessionIndexEntry> = emptyMap(),
    /** Non-null while a create is in flight; result surfaces once via [createNotice]. */
    val creatingTask: Boolean = false,
    val createNotice: String? = null,
    /** VC61-T01/T02: typed create notice for localized rendering and explicit tone. */
    val createNoticeTyped: TasksNotice? = null,
    // ---- Phase 4D (L6.3+J4 / H1.1) ----
    /** H1.1: live task-search results (empty = no query / no matches). */
    val searchResults: List<com.zcode.android.features.tasks.port.TaskSearchHit> = emptyList(),
    /** F-P43-A: the wire's pagination answer — the pane's count face + show-more. */
    val searchTotal: Int = 0,
    val searchHasMore: Boolean = false,
    /** The active search query (drives the results surface). */
    val searchQuery: String = "",
    /** One-shot lifecycle-action notice (delete/archive/rename outcome). */
    val actionNotice: String? = null,
    /** VC61-T01/T12: typed lifecycle-action notice for localized rendering and explicit tone. */
    val actionNoticeTyped: TasksNotice? = null,
    // ---- Phase 5A (A3.8–A3.10) ----
    /** Pinned tasks across workspaces (wire `pinned`), rendered as the top "Pinned" section. */
    val pinned: List<Task> = emptyList(),
    /** Custom groups (desktop task_groups) + membership taskId → groupId. */
    val taskGroups: List<com.zcode.android.domain.model.TaskGroupInfo> = emptyList(),
    val groupMembership: Map<String, String> = emptyMap(),
    /** Archived viewer data: null = not loaded / unavailable. */
    val archived: List<com.zcode.android.domain.model.TaskMeta>? = null,
    val archivedLoading: Boolean = false,
    // ---- G69 (vc52 Phase 13): task-home organisation ----
    /** Organize by workspace (§7.11 groups) or a flat TIMELINE (most recent first). */
    val organizeBy: OrganizeBy = OrganizeBy.WORKSPACE,
    /** Within-group ordering: updated (historical) or created. */
    val sortBy: SortBy = SortBy.UPDATED,
) {
    enum class Load { LOADING, EMPTY, READY }

    enum class OrganizeBy { WORKSPACE, TIMELINE }
    enum class SortBy { CREATED, UPDATED }

    companion object {
        /** The TIMELINE organize's single flat group key (never a workspace path). */
        const val TIMELINE_GROUP_KEY = "timeline"

        /** F-P43-A: the initial search limit (the port's desktop-parity default 20). */
        const val SEARCH_LIMIT = 20
    }

    /** Unread rows (wire `unreadAt`) — the badge count the list header shows. */
    val unreadCount: Int get() = groups.sumOf { g -> g.tasks.count { it.isUnread } } + pinned.count { it.isUnread }

    /** Count of rows the user can unblock by looking (Phase 6 observes only). */
    val needsAttention: Int
        get() = groups.sumOf { g -> g.tasks.count { it.status == TaskStatus.WAITING || it.status == TaskStatus.ERROR } }

    /** §14.4.2 Disconnected overlay — cached rows stay visible, LABELED stale (§2.5-5).
     *  K-small-2 (pass-9 L.A3): the overlay also covers the MID-ACQUISITION wedge window
     *  (CONNECTING/AUTHENTICATING/RECOVERING) when the last sync FAILED — the F-P9-A
     *  wedge used to render NO strip at all while the transport sat silent mid-handshake
     *  with cached rows. */
    val stale: Boolean
        get() = when (phase) {
            ConnectionPhase.RECONNECTING,
            ConnectionPhase.DEGRADED,
            ConnectionPhase.FAILED,
            -> groups.isNotEmpty()
            ConnectionPhase.CONNECTING,
            ConnectionPhase.AUTHENTICATING,
            ConnectionPhase.RECOVERING,
            -> groups.isNotEmpty() && error != null
            else -> false
        }
}

data class TaskGroup(
    val workspaceKey: String,
    val label: String,
    val tasks: List<Task>,
    /**
     * G69 (vc52 Phase 13): the desktop's per-workspace KIND badge (Local /
     * Remote / Conversation — the bootstrap workspace row's `kind`); null = the
     * desktop declared none (no badge, never a guess — INV-1).
     */
    val workspaceKind: String? = null,
)

class TasksViewModel(private val port: TasksPort, private val scope: CoroutineScope) {

    // ---- G69: task-home organisation (view-local state, like the desktop companion) ----
    private val organizeBy = MutableStateFlow(TasksUiState.OrganizeBy.WORKSPACE)
    private val sortBy = MutableStateFlow(TasksUiState.SortBy.UPDATED)
    private val workspacesKind = MutableStateFlow<Map<String, String>>(emptyMap())

    /** Organize by workspace (§7.11) or a flat timeline (most recent first). */
    fun organizeBy(mode: TasksUiState.OrganizeBy) {
        organizeBy.value = mode
    }

    /** Within-group ordering: created or updated (the desktop companion's Sort by). */
    fun sortBy(sort: TasksUiState.SortBy) {
        sortBy.value = sort
    }

    /**
     * G69 mark-read-on-open: opening an unread task clears the desktop's unread
     * marker (markTaskReadOnOpen — only when `unreadAt` is set; the CAS-style
     * expectedUnreadAt rides as in the manual path). Read tasks: no wire, ever.
     */
    fun markReadOnOpen(task: Task) {
        if (!task.isUnread) return
        scope.launch {
            runCatching { port.setTaskUnread(task.taskId, false, task.unreadAt) }
        }
    }

    // ---- Phase 4D: task lifecycle + search ----
    /** F-P43-A: the search answer WHOLE — hits + the desktop's {total, hasMore}. */
    data class SearchPage(
        val hits: List<com.zcode.android.features.tasks.port.TaskSearchHit> = emptyList(),
        val total: Int = 0,
        val hasMore: Boolean = false,
    )

    private val searchPage = kotlinx.coroutines.flow.MutableStateFlow(SearchPage())
    private val searchLimit = kotlinx.coroutines.flow.MutableStateFlow(TasksUiState.SEARCH_LIMIT)
    private val searchQuery = kotlinx.coroutines.flow.MutableStateFlow("")
    private val actionNotice = kotlinx.coroutines.flow.MutableStateFlow<TasksNotice?>(null)
    // ---- Phase 5A: groups + archived viewer ----
    private val groupedView = MutableStateFlow<List<com.zcode.android.domain.model.GroupedTaskNode>>(emptyList())
    private val archived = MutableStateFlow<List<com.zcode.android.domain.model.TaskMeta>?>(null)
    private val archivedLoading = MutableStateFlow(false)
    private val organization = combine(workspacesKind, organizeBy, sortBy) { kinds, org, sort ->
        Triple(kinds, org, sort)
    }
    private val management = combine(
        groupedView, archived, archivedLoading, organization,
    ) { g, a, l, (kinds, org, sort) -> Sextuple(g, a, l, kinds, org, sort) }

    init {
        // G69: the workspace kind map (the desktop's per-workspace Local/Remote/
        // Conversation badges) — from the SAME observeWorkspaces flow the picker reads.
        scope.launch {
            port.observeWorkspaces().collect { ws ->
                workspacesKind.value = ws.mapNotNull { o -> o.kind?.let { o.key to it } }.toMap()
            }
        }
    }

    private data class Sextuple(
        val nodes: List<com.zcode.android.domain.model.GroupedTaskNode>,
        val archived: List<com.zcode.android.domain.model.TaskMeta>?,
        val archivedLoading: Boolean,
        val workspaceKinds: Map<String, String>,
        val organizeBy: TasksUiState.OrganizeBy,
        val sortBy: TasksUiState.SortBy,
    )


    private val refreshing = MutableStateFlow(false)

    private val primary = combine(port.tasks, port.phase, port.taskLoadError) { tasks, phase, error ->
        Triple(tasks, phase, error)
    }
    private val creating = MutableStateFlow(false)
    private val createNotice = MutableStateFlow<TasksNotice?>(null)

    private val secondary = combine(
        refreshing, port.lastRefreshAtMs, port.endpointName, port.suggestRepair,
    ) { r, l, e, sr ->
        Quad(r, l, e, sr)
    }

    private data class Quad(
        val refreshing: Boolean,
        val lastRefresh: Long?,
        val endpointName: String?,
        val suggestRepair: Boolean,
    )

    @Suppress("UNCHECKED_CAST")
    private val quaternary = kotlinx.coroutines.flow.combine(
        port.observeWorkspaces(),
        creating,
        createNotice,
        searchPage,
        searchQuery,
        actionNotice,
        port.observeSessionsIndex(),
    ) { arr ->
        @kotlin.Suppress("UNCHECKED_CAST")
        Septet(
            arr[0] as List<com.zcode.android.domain.model.WorkspaceOption>,
            arr[1] as Boolean,
            arr[2] as TasksNotice?,
            arr[3] as SearchPage,
            arr[4] as String,
            arr[5] as TasksNotice?,
            @kotlin.Suppress("UNCHECKED_CAST") (arr[6] as Map<String, com.zcode.android.domain.model.SessionIndexEntry>),
        )
    }

    private data class Septet(
        val workspaces: List<com.zcode.android.domain.model.WorkspaceOption>,
        val creating: Boolean,
        val notice: TasksNotice?,
        val searchPage: SearchPage,
        val searchQuery: String,
        val actionNotice: TasksNotice?,
        val sessionsIndex: Map<String, com.zcode.android.domain.model.SessionIndexEntry>,
    )

    val state: StateFlow<TasksUiState> = combine(primary, secondary, quaternary, management) { (tasks, phase, error), extra, q, m ->
        val (nodes, archivedList, archivedBusy, kinds, organize, sort) = m
        val pinned = tasks.filter { it.pinned }.sortedByDescending { it.updatedAtMs }
        TasksUiState(
            searchResults = q.searchPage.hits,
            searchTotal = q.searchPage.total,
            searchHasMore = q.searchPage.hasMore,
            searchQuery = q.searchQuery,
            actionNotice = q.actionNotice?.fallbackText,
            actionNoticeTyped = q.actionNotice,
            pinned = pinned,
            taskGroups = nodes.filterIsInstance<com.zcode.android.domain.model.GroupedTaskNode.Group>().map { it.group },
            groupMembership = nodes.filterIsInstance<com.zcode.android.domain.model.GroupedTaskNode.Group>()
                .flatMap { g -> g.taskIds.map { it to g.group.id } }.toMap(),
            archived = archivedList,
            archivedLoading = archivedBusy,
            phase = phase,
            loadState = when {
                tasks.isNotEmpty() -> TasksUiState.Load.READY
                error != null -> TasksUiState.Load.EMPTY // cached-empty + error strip — never a dead end
                phase.inFlight() -> TasksUiState.Load.LOADING
                else -> TasksUiState.Load.EMPTY
            },
            groups = groupTasks(
                tasks.filterNot { it.pinned },
                organizeBy = organize,
                sortBy = sort,
                workspaceKinds = kinds,
            ),
            taskCount = tasks.size,
            error = error,
            workspaces = q.workspaces,
            sessionsIndex = q.sessionsIndex,
            creatingTask = q.creating,
            createNotice = q.notice?.fallbackText,
            createNoticeTyped = q.notice,
            refreshing = extra.refreshing,
            lastRefreshAtMs = extra.lastRefresh,
            endpointName = extra.endpointName,
            suggestRepair = extra.suggestRepair,
            // G69: the organisation view state rides the SAME state (the menu's
            // checkmarks and the groups derive from one emission).
            organizeBy = organize,
            sortBy = sort,
        )
    }.stateIn(
        // Eagerly: the VM is screen-scoped (activity-lifecycle scope in this app's
        // manual DI); the list must be live from construction, not first subscription.
        scope,
        SharingStarted.Eagerly,
        TasksUiState(),
    )

    private val _refreshInProgress get() = refreshing
    val isRefreshing: StateFlow<Boolean> = refreshing.asStateFlow()

    /**
     * Create a task in an existing workspace (§6.1 parity; verified createSession
     * wire shape). The desktop's workspace-list push (≤ 2 s) + the explicit
     * refresh surface the new row; the notice is one-shot user copy.
     */
    fun createTask(workspaceKey: String, firstText: String, provider: String? = null, model: String? = null, thought: String? = null) {
        if (firstText.isBlank() || workspaceKey.isBlank()) return
        scope.launch { createTaskAndWait(workspaceKey, firstText, provider, model, thought) }
    }

    /** Suspend core (the nav layer may drive it directly). Truthful one-shot notice. */
    suspend fun createTaskAndWait(
        workspaceKey: String,
        firstText: String,
        provider: String? = null,
        model: String? = null,
        thought: String? = null,
    ): Boolean = createTaskReturningId(workspaceKey, firstText, provider, model, thought) != null

    /** F-VC56-B/C: create task with optional thinking level, returning created sessionId (null = failed). */
    suspend fun createTaskReturningId(
        workspaceKey: String,
        firstText: String,
        provider: String? = null,
        model: String? = null,
        thought: String? = null,
    ): String? {
        if (firstText.isBlank() || workspaceKey.isBlank()) return null
        creating.value = true
        try {
            val sessionId = port.createTaskReturningId(workspaceKey, firstText, provider, model, thought)
            createNotice.value = if (sessionId != null) TasksNotice.TaskCreated else TasksNotice.TaskCreateFailed
            return sessionId
        } finally {
            creating.value = false
        }
    }

    /**
     * F-VC56-B: scratch-workspace + task create owned by the VM so a refused workspace
     * create ALWAYS surfaces an honest error notice (previously ZCodeApp logged and dropped
     * `path == null`, leaving the user staring at nothing happening).
     */
    suspend fun createScratchTaskReturningId(
        name: String,
        firstText: String,
        provider: String? = null,
        model: String? = null,
        thought: String? = null,
    ): String? {
        if (name.isBlank() || firstText.isBlank()) return null
        creating.value = true
        try {
            val path = port.createScratchWorkspace(name.trim())
            if (path.isNullOrBlank()) {
                createNotice.value = TasksNotice.WorkspaceCreateFailed(name.trim())
                return null
            }
            val sessionId = port.createTaskReturningId(path, firstText, provider, model, thought)
            createNotice.value = if (sessionId != null) TasksNotice.TaskCreated else TasksNotice.TaskCreateFailed
            return sessionId
        } finally {
            creating.value = false
        }
    }

    fun consumeCreateNotice() {
        createNotice.value = null
    }

    // ---------------------------------------------------------------- Phase 4D lifecycle + search

    /** Delete ("records cannot be recovered" — the UI confirms BEFORE this). */
    fun deleteTask(taskId: String) {
        scope.launch {
            val ok = port.deleteTask(taskId)
            actionNotice.value = if (ok) {
                refresh()
                TasksNotice.TaskDeleted
            } else {
                TasksNotice.TaskDeleteFailed
            }
        }
    }

    fun renameTask(taskId: String, title: String) {
        if (title.isBlank()) return
        scope.launch {
            val ok = port.renameTask(taskId, title)
            actionNotice.value = if (ok) {
                refresh()
                TasksNotice.TaskRenamed
            } else {
                TasksNotice.TaskRenameFailed
            }
        }
    }

    fun setTaskArchived(taskId: String, archived: Boolean) {
        scope.launch {
            val ok = port.setTaskArchived(taskId, archived)
            actionNotice.value = if (ok) {
                refresh()
                if (archived) TasksNotice.TaskArchived else TasksNotice.TaskUnarchived
            } else {
                TasksNotice.TaskUpdateFailed
            }
        }
    }

    fun consumeActionNotice() {
        actionNotice.value = null
    }

    // ---------------------------------------------------------------- Phase 5A (A3.8–A3.10)

    /** Pin/unpin: the pinned section follows the wire echo on the next refresh. */
    fun setTaskPinned(taskId: String, pinned: Boolean) {
        scope.launch {
            val ok = port.setTaskPinned(taskId, pinned)
            actionNotice.value = if (ok) {
                refresh()
                if (pinned) TasksNotice.TaskPinned else TasksNotice.TaskUnpinned
            } else {
                TasksNotice.TaskPinFailed
            }
        }
    }

    /** Mark unread/read; mark-read carries the row's current `unreadAt` (CAS-style). */
    fun setTaskUnread(task: Task, unread: Boolean) {
        scope.launch {
            val ok = port.setTaskUnread(task.taskId, unread, if (unread) null else task.unreadAt)
            actionNotice.value = if (ok) {
                refresh()
                if (unread) TasksNotice.MarkedUnread else TasksNotice.MarkedRead
            } else {
                TasksNotice.TaskUpdateFailed
            }
        }
    }

    /** Resume a finished task's session (the desktop's "continue"). */
    fun resumeTask(taskId: String) {
        scope.launch {
            val ok = port.resumeTask(taskId)
            actionNotice.value = if (ok) {
                refresh()
                TasksNotice.TaskResumed
            } else {
                TasksNotice.TaskResumeFailed
            }
        }
    }

    /** The archived viewer's load (null result = unavailable face). */
    fun loadArchived() {
        if (archivedLoading.value) return
        scope.launch {
            archivedLoading.value = true
            try {
                archived.value = port.listArchivedTasks()
            } finally {
                archivedLoading.value = false
            }
        }
    }

    fun deleteArchivedTask(taskId: String) {
        scope.launch {
            val ok = port.deleteArchivedTask(taskId)
            actionNotice.value = if (ok) TasksNotice.TaskDeletedPermanently else TasksNotice.TaskDeleteFailed
            if (ok) archived.value = archived.value?.filterNot { it.taskId == taskId }
        }
    }

    /** Unarchive from the viewer: the shared archive word with archived=false. */
    fun unarchiveFromViewer(taskId: String) {
        scope.launch {
            val ok = port.setTaskArchived(taskId, false)
            actionNotice.value = if (ok) {
                archived.value = archived.value?.filterNot { it.taskId == taskId }
                refresh()
                TasksNotice.TaskUnarchived
            } else {
                TasksNotice.TaskUpdateFailed
            }
        }
    }

    /** Refresh the custom-group structure (null = plain workspace sections). */
    fun loadGroups() {
        scope.launch {
            AppScopeReads.resetFor(port)
            // VC61-L5: instant paint from the process cache; a fresh-enough cache also
            // skips the wire (mutations and explicit refreshes always re-fetch). The
            // grouped view spans the whole endpoint (no workspace key in its shape).
            AppScopeReads.groups?.let { cached ->
                groupedView.value = cached
                if (System.currentTimeMillis() - AppScopeReads.groupsAtMs < AppScopeReads.FRESH_MS) return@launch
            }
            val fresh = port.listGroupedView() ?: emptyList()
            groupedView.value = fresh
            AppScopeReads.groups = fresh
            AppScopeReads.groupsAtMs = System.currentTimeMillis()
        }
    }

    fun createGroup(title: String, color: com.zcode.android.domain.model.TaskGroupColor) {
        scope.launch {
            val created = port.createTaskGroup(title.ifBlank { "New Group" }, color)
            actionNotice.value = if (created != null) {
                loadGroups()
                TasksNotice.GroupCreated
            } else {
                TasksNotice.GroupCreateFailed
            }
        }
    }

    /**
     * F-P39-A: the move sheet's "New group…" path — the create-then-admit shape (the
     * desktop companion's; G102's move channel carries it). Pre-fix the sheet dropped
     * the pending move at the editor handoff: the flow ended with the task UNMOVED
     * and the new group INVISIBLE while a SUCCESS notice fired. The created id is
     * known HERE (the screen's callback cannot see it), so the chain lives in the VM:
     * create → move → refresh. A create refusal keeps the move-pending state honest
     * (the notice names the create); a move refusal after a successful create still
     * refreshes (the group exists — visible for a re-move).
     */
    fun createGroupAndMove(taskId: String, title: String, color: com.zcode.android.domain.model.TaskGroupColor) {
        scope.launch {
            val created = port.createTaskGroup(title.ifBlank { "New Group" }, color)
            if (created == null) {
                actionNotice.value = TasksNotice.GroupCreateFailed
                return@launch
            }
            val moved = port.moveTaskToGroup(taskId, created.id)
            actionNotice.value = if (moved) {
                loadGroups()
                TasksNotice.MovedToGroup
            } else {
                loadGroups()
                TasksNotice.MoveTaskFailed
            }
        }
    }

    fun renameGroup(groupId: String, title: String) {
        if (title.isBlank()) return
        scope.launch { if (port.renameTaskGroup(groupId, title)) loadGroups() else actionNotice.value = TasksNotice.GroupRenameFailed }
    }

    fun recolorGroup(groupId: String, color: com.zcode.android.domain.model.TaskGroupColor) {
        scope.launch { if (port.updateTaskGroupColor(groupId, color)) loadGroups() else actionNotice.value = TasksNotice.GroupUpdateFailed }
    }

    fun deleteGroup(groupId: String) {
        scope.launch {
            val ok = port.deleteTaskGroup(groupId)
            actionNotice.value = if (ok) {
                loadGroups()
                TasksNotice.GroupDeleted
            } else {
                TasksNotice.GroupDeleteFailed
            }
        }
    }

    /** Move a task into a group (null = out of every group). G102: the task-groups
     *  move channel validates availability host-side; the failure copy is accurate
     *  (the legacy "unpin it first" wording was misleading for ANY failure). */
    fun moveTaskToGroup(taskId: String, groupId: String?) {
        scope.launch {
            val ok = port.moveTaskToGroup(taskId, groupId)
            actionNotice.value = if (ok) {
                loadGroups()
                if (groupId == null) TasksNotice.RemovedFromGroup else TasksNotice.MovedToGroup
            } else {
                TasksNotice.MoveTaskFailed
            }
        }
    }

    private var searchJob: kotlinx.coroutines.Job? = null

    /** The pane's initial limit (the port's desktop-parity default; F-P43-A). */
    private fun searchAt(query: String, limit: Int, debounceMs: Long = 0L) {
        searchJob?.cancel()
        searchJob = scope.launch {
            if (debounceMs > 0L) kotlinx.coroutines.delay(debounceMs)
            val result = port.searchTasks(query, limit)
            searchPage.value = TasksViewModel.SearchPage(result.hits, result.total, result.hasMore)
            searchLimit.value = limit
        }
    }

    /** H1.1 + VC61-T07: a blank query clears; non-blank queries debounce 250ms and cancel stale in-flight RPCs. */
    fun search(query: String) {
        searchQuery.value = query
        if (query.isBlank()) {
            searchJob?.cancel()
            searchPage.value = TasksViewModel.SearchPage()
            return
        }
        searchAt(query, TasksUiState.SEARCH_LIMIT, debounceMs = 250L)
    }

    /**
     * F-P43-A: the show-more re-query at the RAISED limit — the desktop's expanded
     * shape (limit: undefined = everything; the AT.B contract: total is known, so
     * the phone fetches ALL remaining matches).
     */
    fun searchShowMore() {
        val query = searchQuery.value
        if (query.isBlank()) return
        val page = searchPage.value
        if (!page.hasMore) return
        searchAt(query, maxOf(searchLimit.value, page.total))
    }

    fun refresh() {
        if (_refreshInProgress.value) return
        scope.launch {
            _refreshInProgress.value = true
            try {
                port.refresh()
                applyAutoArchivePolicy()
                groupedView.value = port.listGroupedView() ?: emptyList()
        AppScopeReads.groups = groupedView.value
        AppScopeReads.groupsAtMs = System.currentTimeMillis()
            } finally {
                _refreshInProgress.value = false
            }
        }
    }

    /**
     * G39 (vc51): the task AGING POLICY over the archive verb — idle (updatedAtMs) rows
     * older than the policy archive ONCE on refresh (archived rows leave the list, so
     * re-firing is naturally idempotent); 0 = off (the manual-only default, and the
     * policy is fed from the persisted pref via [setAutoArchiveDays]).
     */
    @Volatile
    var autoArchiveDays: Int = 0
        set(days) {
            field = days
            if (days > 0) scope.launch { refresh() }
        }

    private suspend fun applyAutoArchivePolicy() {
        if (autoArchiveDays <= 0) return
        val cutoff = System.currentTimeMillis() - autoArchiveDays * 24L * 3600_000L
        val current = port.tasks.first()
        // archivedAtMs non-null = already archived (never re-archived); RUNNING rows are
        // live work, not idle — the desktop's aging policy targets settled rows.
        val stale = current.filter {
            it.archivedAtMs == null && it.status != TaskStatus.RUNNING && it.updatedAtMs < cutoff
        }
        for (task in stale) {
            // best-effort per row: one refusal doesn't stop the sweep (the UI toasts on
            // the manual path only — the policy is silent)
            runCatching { port.setTaskArchived(task.taskId, true) }
        }
    }

    fun retryConnection() = port.retryConnection()

    fun repairPairing() = port.repairPairing()

    private fun ConnectionPhase.inFlight(): Boolean = this == ConnectionPhase.CONNECTING ||
        this == ConnectionPhase.AUTHENTICATING ||
        this == ConnectionPhase.RECOVERING ||
        this == ConnectionPhase.RECONNECTING

    /**
     * §7.11/INV-12: group by the workspace IDENTITY key; the display label is derived
     * conservatively from the key's last segment (paths are display-only metadata).
     * Within a group: waiting tasks first, then live ordering (G69: updated or
     * created — the desktop companion's Sort by). G69 organize TIMELINE: ONE flat
     * group, most recent first. The workspace kind badge rides the desktop's own
     * workspace row (`kind`) — never a guess.
     */
    private fun groupTasks(
        tasks: List<Task>,
        organizeBy: TasksUiState.OrganizeBy,
        sortBy: TasksUiState.SortBy,
        workspaceKinds: Map<String, String>,
    ): List<TaskGroup> {
        val order: (Task) -> Long = when (sortBy) {
            TasksUiState.SortBy.CREATED -> { t -> t.createdAtMs }
            TasksUiState.SortBy.UPDATED -> { t -> t.updatedAtMs }
        }
        return when (organizeBy) {
            TasksUiState.OrganizeBy.WORKSPACE ->
                tasks.groupBy { it.workspace }
                    .map { (workspace, groupTasks) ->
                        TaskGroup(
                            workspaceKey = workspace.raw,
                            label = groupTasks.firstNotNullOfOrNull { it.workspaceLabel }
                                ?: workspace.raw.substringAfterLast('/').ifBlank { workspace.raw },
                            tasks = groupTasks.sortedWith(
                                compareByDescending<Task> { it.status == TaskStatus.WAITING }
                                    .thenByDescending(order),
                            ),
                            workspaceKind = workspaceKinds[workspace.raw],
                        )
                    }
                    // Group order follows the SAME sort key as the rows (the historical
                    // updatedAt-newest-first, or created under Sort by Created).
                    .sortedByDescending { g -> g.tasks.maxOfOrNull(order) ?: 0L }
            TasksUiState.OrganizeBy.TIMELINE ->
                listOf(
                    TaskGroup(
                        workspaceKey = TasksUiState.TIMELINE_GROUP_KEY,
                        label = "Timeline",
                        tasks = tasks.sortedByDescending(order),
                        workspaceKind = null,
                    ),
                )
        }
    }
}
