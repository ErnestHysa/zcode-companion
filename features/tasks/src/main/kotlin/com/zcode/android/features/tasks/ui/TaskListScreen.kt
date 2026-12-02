package com.zcode.android.features.tasks.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import com.zcode.android.core.ui.components.ZCodeModalBottomSheet
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.material3.Icon
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.zcode.android.core.ui.components.AttentionStrip
import com.zcode.android.core.ui.components.StatusTone
import com.zcode.android.core.ui.components.ConnectionStatusLine
import com.zcode.android.core.ui.components.SkeletonBar
import com.zcode.android.features.tasks.R
import com.zcode.android.core.ui.components.errorUserMessage
import com.zcode.android.core.ui.components.minTouchTarget
import com.zcode.android.core.ui.components.relativeTimeLabelLive
import com.zcode.android.core.ui.components.taskStatusGlyph
import com.zcode.android.core.ui.components.taskStatusLabel
import androidx.compose.ui.res.stringResource
import com.zcode.android.core.ui.components.taskStatusRail
import com.zcode.android.core.ui.components.taskStatusTone
import com.zcode.android.core.ui.components.toneColor
import com.zcode.android.domain.model.Task
import com.zcode.android.domain.model.TaskStatus
import com.zcode.android.domain.state.ConnectionPhase
import com.zcode.android.features.tasks.TasksUiState
import com.zcode.android.core.ui.components.ZCodeButton
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import com.zcode.android.core.ui.components.ZCodeMotion
import com.zcode.android.core.ui.components.rememberMotionSpec
import androidx.compose.material3.Scaffold
import com.zcode.android.core.ui.components.ZCodeTopBar
import com.zcode.android.core.ui.components.rememberZCodeTopBarScroll
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.traversalIndex
import com.zcode.android.core.ui.components.EmptyState
import androidx.compose.ui.semantics.Role
import com.zcode.android.core.ui.components.readerWidth

/**
 * GAP-A14: the automations/workflows/off-peak hub is capped at this share of the
 * body height and scrolls its overflow internally — unbounded, it consumed the
 * whole viewport and starved the task list (and the search FAB) to zero.
 */
private const val AUTOMATIONS_SECTION_MAX_FRACTION = 0.45f

/**
 * Task list (§43.2-6.2; ui-ux screen-spec 03/04/14). Dense rows, left status rail,
 * hairline dividers, workspace section headers; pull-to-refresh; every §18.3 state
 * (loading/empty/ready/stale/error) rendered — INV-11.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TaskListScreen(
    state: TasksUiState,
    onTaskClick: (Task) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenConnection: () -> Unit,
    onRetry: () -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    onRepairPairing: () -> Unit = {},
    /** Phase 7 §18.3: approvals inbox entry with the open-request count. */
    openApprovals: Int = 0,
    onOpenApprovals: () -> Unit = {},
    /** Phase 7 field: create a task in an existing workspace (§6.1 parity). */
    onCreateTask: (String, String, String?, String?) -> Unit = { _, _, _, _ -> },
    /** FIELD (2026-10-12): the model picker the nav layer injects (app module owns
     * the model-selection transport; features:tasks stays transport-free). */
    modelPicker: @Composable (
        current: Pair<String, String>?,
        onPick: (provider: String, model: String) -> Unit,
        onDismiss: () -> Unit,
    ) -> Unit = { _, _, _ -> },
    workspaces: List<com.zcode.android.domain.model.WorkspaceOption> = emptyList(),
    creatingTask: Boolean = false,
    createNotice: String? = null,
    onConsumeCreateNotice: () -> Unit = {},
    onConsumeActionNotice: () -> Unit = {},
    /** GAP-14: per-workspace collapse persistence (null = in-memory for the session). */
    collapseStore: com.zcode.android.features.tasks.ui.WorkspaceCollapseStore? = null,
    collapseExecutor: java.util.concurrent.Executor = com.zcode.android.features.tasks.ui.WorkspaceCollapseStateBackgroundExecutor(),
    /** GAP-6: read-only automations + off-peak lists (null = section hidden). */
    automationsPort: com.zcode.android.features.tasks.port.AutomationsPort? = null,
    /** H2.2: a launcher shortcut asked for a new task — open the create dialog once. */
    requestCreate: Boolean = false,
    onCreateRequestConsumed: () -> Unit = {},
    /** Phase 4B (A3.2): open-session-from-run — the automation run's back-filled sessionId. */
    onOpenTaskId: (taskId: String) -> Unit = {},
    /** Phase 4C (C7): a scratch create — the caller resolves `{name}` → `{path}` then creates. */
    onCreateScratchTask: (name: String, firstText: String, provider: String?, model: String?) -> Unit = { _, _, _, _ -> },
    /** F-VC56-B/C: thought-level-aware create callbacks (null = fall back to legacy 4-arg callbacks). */
    onCreateTaskWithThought: ((workspaceKey: String, firstText: String, provider: String?, model: String?, thought: String?) -> Unit)? = null,
    onCreateScratchTaskWithThought: ((name: String, firstText: String, provider: String?, model: String?, thought: String?) -> Unit)? = null,
    modelPickerWithThought: (@Composable (
        current: Pair<String, String>?,
        currentThought: String?,
        onPick: (provider: String, model: String, thought: String?) -> Unit,
        onDismiss: () -> Unit,
    ) -> Unit)? = null,
    // ---- Phase 4D (L6.3+J4 / H1.1) ----
    onDeleteTask: (taskId: String) -> Unit = {},
    onRenameTask: (taskId: String, title: String) -> Unit = { _, _ -> },
    onSetTaskArchived: (taskId: String, archived: Boolean) -> Unit = { _, _ -> },
    onSearch: (query: String) -> Unit = {},
    /** F-P43-A: the show-more re-query at the raised limit (the expanded shape). */
    onSearchShowMore: () -> Unit = {},
    // ---- Phase 5A (A3.8–A3.10): pin / unread / resume / groups / archived viewer ----
    onSetTaskPinned: (taskId: String, pinned: Boolean) -> Unit = { _, _ -> },
    onSetTaskUnread: (task: Task, unread: Boolean) -> Unit = { _, _ -> },
    onResumeTask: (taskId: String) -> Unit = {},
    onMoveTaskToGroup: (taskId: String, groupId: String?) -> Unit = { _, _ -> },
    onCreateGroup: (title: String, color: com.zcode.android.domain.model.TaskGroupColor) -> Unit = { _, _ -> },
    /** F-P39-A: the move sheet's New-group path — create-then-move in ONE VM chain
     *  (the created id is known in the VM). Null = the legacy create-only behavior. */
    onCreateGroupAndMove: ((taskId: String, title: String, com.zcode.android.domain.model.TaskGroupColor) -> Unit)? = null,
    onRenameGroup: (groupId: String, title: String) -> Unit = { _, _ -> },
    onRecolorGroup: (groupId: String, color: com.zcode.android.domain.model.TaskGroupColor) -> Unit = { _, _ -> },
    onDeleteGroup: (groupId: String) -> Unit = {},
    onLoadArchived: () -> Unit = {},
    onUnarchive: (taskId: String) -> Unit = {},
    onDeleteArchived: (taskId: String) -> Unit = {},
    onLoadGroups: () -> Unit = {},
    /** L6.4 (Phase 5A): start a saved workflow in a task (null = hub hidden). */
    onStartWorkflow: ((taskId: String, name: String, scope: String?, args: Map<String, String>) -> Unit)? = null,
    // ---- G41 (vc51): the workspace management plane over RECEIVED workspaces ----
    /** The persisted selection (null = All); null callbacks hide the manager. */
    selectedWorkspaceKeyExternal: String? = null,
    onWorkspaceSelected: ((key: String?) -> Unit)? = null,
    onWorkspacesReordered: ((keysInOrder: List<String>) -> Unit)? = null,
    onWorkspaceRenamed: ((key: String, alias: String?) -> Unit)? = null,
    onWorkspaceRecolored: ((key: String, colorWire: String?) -> Unit)? = null,
    workspaceOrder: List<String> = emptyList(),
    workspaceAliases: Map<String, String> = emptyMap(),
    workspaceColors: Map<String, String> = emptyMap(),
    /**
     * F-34-E (vc52 Phase 8): an app-supplied banner pinned at the top of the list — the
     * "Notifications are off — Turn on" row while Android blocks the app's notifications
     * (on API 33+ every fresh install until the user grants it).
     */
    notificationsBanner: (@Composable () -> Unit)? = null,
    // ---- G69 (vc52 Phase 13): task-home organisation ----
    /** The desktop companion's organize-by / sort-by (view state; the VM owns it). */
    onOrganizeBy: (TasksUiState.OrganizeBy) -> Unit = {},
    onSortBy: (TasksUiState.SortBy) -> Unit = {},
) {
    val motion = rememberMotionSpec()
    var showCreate by remember { androidx.compose.runtime.mutableStateOf(false) }
    var searchOpen by remember { androidx.compose.runtime.mutableStateOf(false) }
    // Phase 5A: the management sheets + confirms.
    var showArchived by remember { androidx.compose.runtime.mutableStateOf(false) }
    var moveFor by remember { androidx.compose.runtime.mutableStateOf<com.zcode.android.domain.model.Task?>(null) }
    // F-P39-A: the move sheet's New-group handoff carries the pending move — the
    // pre-fix shape cleared moveFor BEFORE opening the editor and the editor wired
    // ONLY the create, so the flow ended with the task UNMOVED + the new group
    // INVISIBLE while a SUCCESS notice fired (the F-P10-A silent-no-op family).
    var moveAfterCreate by remember { androidx.compose.runtime.mutableStateOf<String?>(null) }
    var groupEditor by remember { androidx.compose.runtime.mutableStateOf<GroupEditorTarget?>(null) }
    var editingWorkspaceKey by remember { androidx.compose.runtime.mutableStateOf<String?>(null) }
    var confirmDeleteArchived by remember { androidx.compose.runtime.mutableStateOf<com.zcode.android.domain.model.TaskMeta?>(null) }
    var confirmDeleteGroup by remember { androidx.compose.runtime.mutableStateOf<com.zcode.android.domain.model.TaskGroupInfo?>(null) }
    // F-P38-B: the one-shot load raced the transport connect — the guarded null was
    // swallowed pre-connect (TasksViewModel `?: emptyList()`) and nothing re-triggered,
    // so the home rendered ZERO custom-group sections for the whole session (the
    // seeded group invisible; the intermittency receipted both ways in pass 39). The
    // fetch fires on the CONNECTED transition (and on a warm CONNECTED open — the key
    // starts true; pre-connect it waits for the connection instead of wasting a call).
    LaunchedEffect(state.phase == ConnectionPhase.CONNECTED) {
        if (state.phase == ConnectionPhase.CONNECTED) onLoadGroups()
    }
    // Phase 4D (L6.3+J4): the lifecycle dialog anchors.
    var confirmDelete by remember { androidx.compose.runtime.mutableStateOf<com.zcode.android.domain.model.Task?>(null) }
    var confirmArchive by remember { androidx.compose.runtime.mutableStateOf<com.zcode.android.domain.model.Task?>(null) }
    var renameFor by remember { androidx.compose.runtime.mutableStateOf<com.zcode.android.domain.model.Task?>(null) }
    var renameText by remember { androidx.compose.runtime.mutableStateOf("") }
    LaunchedEffect(requestCreate) {
        if (requestCreate) {
            showCreate = true
            onCreateRequestConsumed()
        }
    }
    val createdNotice = stringResource(R.string.tasks_created)
    // §18.2 workspace switcher selection — G41: PERSISTED through the preferences
    // when the callbacks are wired (in-memory fallback keeps old callers honest).
    var selectedWorkspaceKeyLocal by remember { androidx.compose.runtime.mutableStateOf<String?>(null) }
    // Local vals can't carry custom accessors — a local fun pair is the honest shape.
    fun selectedWorkspaceKey(): String? =
        if (onWorkspaceSelected != null) selectedWorkspaceKeyExternal else selectedWorkspaceKeyLocal
    fun selectWorkspace(key: String?) {
        if (onWorkspaceSelected != null) onWorkspaceSelected.invoke(key) else selectedWorkspaceKeyLocal = key
    }
    // G41: the manager sheet (switch/reorder/rename over the RECEIVED workspaces).
    var managerOpen by remember { androidx.compose.runtime.mutableStateOf(false) }
    // GAP-14: per-workspace collapse state, persisted through the store when supplied.
    val collapse = remember(collapseStore) { WorkspaceCollapseState(collapseStore, collapseExecutor) }
    val topBarScroll = rememberZCodeTopBarScroll()
    Scaffold(
        // §30.1 traversal order: M3 Scaffold subcomposes the BODY before the top bar,
        // so without grouping, TalkBack reads rows before the header actions. The
        // traversal group + indexes pin the header first, matching the visual order.
        modifier = modifier
            .fillMaxSize()
            .nestedScroll(topBarScroll.nestedScrollConnection)
            .semantics { isTraversalGroup = true },
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            ZCodeTopBar(
                title = stringResource(R.string.tasks_title),
                subtitle = state.endpointName,
                titleTestTag = "tasks-title",
                backTestTag = "tasks_back",
                scrollBehavior = topBarScroll,
                actions = {
                    // F-VC58-F: Search lives in the top bar (matching ConversationScreen & Material 3)
                    // instead of floating over lower-right workspace/task action buttons.
                    IconButton(
                        onClick = {
                            searchOpen = !searchOpen
                            if (!searchOpen) onSearch("")
                        },
                        modifier = Modifier.size(48.dp).testTag("tasks_search_fab"),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Search,
                            contentDescription = stringResource(R.string.tasks_search_hint),
                        )
                    }
                    ApprovalsBellAction(openApprovals, onOpenApprovals)
                    IconButton(onClick = onOpenSettings, modifier = Modifier.size(48.dp).testTag("tasks_settings")) {
                        Icon(
                            imageVector = Icons.Filled.Settings,
                            contentDescription = stringResource(R.string.tasks_settings_a11y),
                        )
                    }
                    // Phase 5A: the list-level management overflow (archived viewer, new group).
                    var moreOpen by remember { androidx.compose.runtime.mutableStateOf(false) }
                    androidx.compose.foundation.layout.Box {
                        IconButton(onClick = { moreOpen = true }, modifier = Modifier.size(48.dp).testTag("tasks_more")) {
                            Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.tasks_more_desc))
                        }
                        androidx.compose.material3.DropdownMenu(expanded = moreOpen, onDismissRequest = { moreOpen = false }) {
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text(stringResource(R.string.tasks_archived_action)) },
                                onClick = { moreOpen = false; showArchived = true; onLoadArchived() },
                                modifier = Modifier.testTag("tasks_menu_archived"),
                            )
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text(stringResource(R.string.tasks_new_group_action)) },
                                onClick = { moreOpen = false; groupEditor = GroupEditorTarget.Create },
                                modifier = Modifier.testTag("tasks_menu_new_group"),
                            )
                            // G69 (vc52 Phase 13): the desktop companion's organisation —
                            // organize by workspace/timeline, sort created/updated, collapse all.
                            androidx.compose.material3.HorizontalDivider()
                            androidx.compose.material3.DropdownMenuItem(
                                text = {
                                    Text(
                                        stringResource(R.string.tasks_organize_workspace),
                                        fontWeight = if (state.organizeBy == TasksUiState.OrganizeBy.WORKSPACE) FontWeight.Bold else FontWeight.Normal,
                                    )
                                },
                                leadingIcon = {
                                    if (state.organizeBy == TasksUiState.OrganizeBy.WORKSPACE) {
                                        Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                                    }
                                },
                                onClick = {
                                    moreOpen = false
                                    onOrganizeBy(TasksUiState.OrganizeBy.WORKSPACE)
                                },
                                modifier = Modifier.testTag("tasks_menu_organize_workspace"),
                            )
                            androidx.compose.material3.DropdownMenuItem(
                                text = {
                                    Text(
                                        stringResource(R.string.tasks_organize_timeline),
                                        fontWeight = if (state.organizeBy == TasksUiState.OrganizeBy.TIMELINE) FontWeight.Bold else FontWeight.Normal,
                                    )
                                },
                                leadingIcon = {
                                    if (state.organizeBy == TasksUiState.OrganizeBy.TIMELINE) {
                                        Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                                    }
                                },
                                onClick = {
                                    moreOpen = false
                                    onOrganizeBy(TasksUiState.OrganizeBy.TIMELINE)
                                },
                                modifier = Modifier.testTag("tasks_menu_organize_timeline"),
                            )
                            androidx.compose.material3.DropdownMenuItem(
                                text = {
                                    Text(
                                        stringResource(R.string.tasks_sort_created),
                                        fontWeight = if (state.sortBy == TasksUiState.SortBy.CREATED) FontWeight.Bold else FontWeight.Normal,
                                    )
                                },
                                leadingIcon = {
                                    if (state.sortBy == TasksUiState.SortBy.CREATED) {
                                        Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                                    }
                                },
                                onClick = {
                                    moreOpen = false
                                    onSortBy(TasksUiState.SortBy.CREATED)
                                },
                                modifier = Modifier.testTag("tasks_menu_sort_created"),
                            )
                            androidx.compose.material3.DropdownMenuItem(
                                text = {
                                    Text(
                                        stringResource(R.string.tasks_sort_updated),
                                        fontWeight = if (state.sortBy == TasksUiState.SortBy.UPDATED) FontWeight.Bold else FontWeight.Normal,
                                    )
                                },
                                leadingIcon = {
                                    if (state.sortBy == TasksUiState.SortBy.UPDATED) {
                                        Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                                    }
                                },
                                onClick = {
                                    moreOpen = false
                                    onSortBy(TasksUiState.SortBy.UPDATED)
                                },
                                modifier = Modifier.testTag("tasks_menu_sort_updated"),
                            )
                            androidx.compose.material3.HorizontalDivider()
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text(stringResource(R.string.tasks_collapse_all)) },
                                onClick = {
                                    moreOpen = false
                                    // N-BW-1: BOTH namespaces — organize is view-local and the
                                    // restart lands in WORKSPACE (by design), so the timeline
                                    // sentinel's persisted set matched nothing after relaunch.
                                    collapse.collapseAll(collapseAllKeys(state.groups, workspaces))
                                },
                                modifier = Modifier.testTag("tasks_menu_collapse_all"),
                            )
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text(stringResource(R.string.tasks_expand_all)) },
                                onClick = {
                                    moreOpen = false
                                    collapse.expandAll(collapseAllKeys(state.groups, workspaces))
                                },
                                modifier = Modifier.testTag("tasks_menu_expand_all"),
                            )
                        }
                    }
                },
            )
        },
    ) { inner ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(inner)
                .semantics { traversalIndex = 1f },
        ) {
            notificationsBanner?.let { banner ->
                androidx.compose.foundation.layout.Box(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) { banner() }
            }
            // N-BU-1 (pass 38/39) + VC61-T01/T02/T12: the one-shot notices live INSIDE the
            // inset-padded body, both rendered through AttentionStrip with localized copy
            // and explicit INFO/ERROR tone from TasksNotice.
            val resolvedActionNotice: Pair<String, StatusTone>? = state.actionNoticeTyped?.let { n ->
                resolveTasksNoticeText(n) to if (n.isError) StatusTone.ERROR else StatusTone.INFO
            } ?: state.actionNotice?.let { it to StatusTone.INFO }
            resolvedActionNotice?.let { (text, tone) ->
                AttentionStrip(
                    title = text,
                    tone = tone,
                    modifier = Modifier
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .testTag("tasks_action_notice"),
                )
            }
            val resolvedCreateNotice: Pair<String, StatusTone>? = state.createNoticeTyped?.let { n ->
                resolveTasksNoticeText(n) to if (n.isError) StatusTone.ERROR else StatusTone.INFO
            } ?: createNotice?.let { raw ->
                val tone = if (raw == createdNotice || raw == com.zcode.android.features.tasks.TasksNotice.TaskCreated.fallbackText) {
                    StatusTone.INFO
                } else {
                    StatusTone.ERROR
                }
                raw to tone
            }
            resolvedCreateNotice?.let { (text, tone) ->
                AttentionStrip(
                    title = text,
                    tone = tone,
                    modifier = Modifier
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .testTag("tasks_create_notice"),
                )
            }
            // ---- Phase 4D (H1.1) + GAP-A6/A7 (vc51): the search field lives INSIDE
            // the inset-padded body (the old bare siblings drew at window level — under
            // the system clock), and while a query is active the results REPLACE the
            // grouped list (the body composes only the search pane; restored on clear).
            // VC61-T13: system back closes an open search pane instead of popping Tasks.
            androidx.activity.compose.BackHandler(enabled = searchOpen || state.searchQuery.isNotBlank()) {
                searchOpen = false
                onSearch("")
            }
            if (searchOpen || state.searchQuery.isNotBlank()) {
                androidx.compose.material3.OutlinedTextField(
                    value = state.searchQuery,
                    onValueChange = onSearch,
                    placeholder = { Text(stringResource(R.string.tasks_search_hint)) },
                    singleLine = true,
                    trailingIcon = {
                        androidx.compose.material3.IconButton(
                            onClick = {
                                searchOpen = false
                                onSearch("")
                            },
                            modifier = Modifier.testTag("tasks_search_close"),
                        ) {
                            Icon(Icons.Filled.Close, contentDescription = stringResource(com.zcode.android.core.ui.R.string.action_cancel))
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .testTag("tasks_search_field"),
                )
            }
            if (state.searchQuery.isNotBlank()) {
                // H1.1: while a query is active the search results REPLACE the grouped
                // list (the desktop's taskSearch.* behaviour; snippets render under the
                // title). The pane scrolls and fills the body — hits are tappable.
                if (state.searchResults.isEmpty()) {
                    Text(
                        stringResource(R.string.tasks_search_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("tasks_search_empty"),
                    )
                } else {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .testTag("tasks_search_results"),
                    ) {
                        // F-P43-A: the count face — the desktop NEVER silently truncates
                        // (useGlobalTaskList keeps {items,total,hasMore} and renders
                        // taskList.showMore); the phone states the window honestly.
                        if (state.searchHasMore) {
                            Text(
                                stringResource(R.string.tasks_search_count, state.searchResults.size, state.searchTotal),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp).testTag("tasks_search_count"),
                            )
                        }
                        state.searchResults.forEach { hit ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable(role = androidx.compose.ui.semantics.Role.Button) {
                                        searchOpen = false
                                        onSearch("")
                                        // Open the hit (the run/session path — same as the automation run).
                                        onOpenTaskId(hit.taskId)
                                    }
                                    .padding(horizontal = 16.dp, vertical = 10.dp)
                                    .testTag("tasks_search_hit_${hit.taskId}"),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(hit.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    hit.snippet?.let { snippet ->
                                        Text(
                                            snippet,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                        }
                        // F-P43-A: the show-more affordance — the raised-limit re-query
                        // (the desktop's expanded shape: the remainder becomes reachable).
                        if (state.searchHasMore) {
                            androidx.compose.material3.ListItem(
                                headlineContent = {
                                    Text(
                                        stringResource(R.string.tasks_search_show_more, state.searchTotal),
                                        color = MaterialTheme.colorScheme.primary,
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                },
                                modifier = Modifier
                                    .clickable(role = Role.Button, onClick = onSearchShowMore)
                                    .testTag("tasks_search_show_more"),
                            )
                        }
                    }
                }
            } else {
                ConnectionStatusLine(
                phase = state.phase,
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .heightIn(min = 48.dp)
                    .testTag("tasks_connection_line")
                    .clickable(onClick = onOpenConnection),
            )
            // G41 + F-VC58-B: apply persisted display order + aliases once and reuse across
            // the chip switcher, WorkspaceManagerSheet, CreateTaskSheet, AutomationsSection,
            // and ReadyBody.
            val orderedWorkspaces = remember(workspaces, workspaceOrder, workspaceAliases) {
                val aliasOf = { ws: com.zcode.android.domain.model.WorkspaceOption ->
                    workspaceAliases[ws.key]?.takeIf { it.isNotBlank() } ?: ws.label
                }
                val listed = workspaceOrder.mapNotNull { key -> workspaces.firstOrNull { it.key == key } }
                val rest = workspaces.filter { ws -> workspaceOrder.none { it == ws.key } }
                (listed + rest).map { ws -> ws.copy(label = aliasOf(ws)) }
            }
            // F-VC58-B: map each workspace to its effective color — explicit user choice first,
            // falling back to any legacy Desktop `workspace-group-*` task group whose members
            // live in that workspace so previously colored legacy groups seamlessly migrate onto
            // their WorkspaceHeader dot.
            val effectiveWorkspaceColors = remember(workspaceColors, state.groups, state.taskGroups, state.groupMembership) {
                val out = LinkedHashMap<String, com.zcode.android.domain.model.TaskGroupColor>()
                for (group in state.groups) {
                    val explicit = workspaceColors[group.workspaceKey]?.takeIf { it.isNotBlank() }
                        ?.let { com.zcode.android.domain.model.TaskGroupColor.fromWire(it) }
                    if (explicit != null) {
                        out[group.workspaceKey] = explicit
                        continue
                    }
                    val groupIdsInWs = group.tasks.mapNotNull { state.groupMembership[it.taskId] }.toSet()
                    val legacyGroup = state.taskGroups.firstOrNull { g ->
                        g.id.startsWith("workspace-group-") &&
                            g.id in groupIdsInWs &&
                            g.title.equals(group.label, ignoreCase = true)
                    }
                    if (legacyGroup != null) {
                        out[group.workspaceKey] = legacyGroup.color
                    }
                }
                workspaceColors.forEach { (k, wire) ->
                    if (wire.isNotBlank() && !out.containsKey(k)) {
                        out[k] = com.zcode.android.domain.model.TaskGroupColor.fromWire(wire)
                    }
                }
                out
            }
            // §18.2 workspace switcher (endpoint-scoped): chips = All + one per
            // workspace; selecting one filters the grouped list (U22 switcher semantics).
            if (workspaces.isNotEmpty()) {
                androidx.compose.foundation.lazy.LazyRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                        .testTag("tasks_workspace_switcher"),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item {
                        FilterChip(
                            selected = selectedWorkspaceKey() == null,
                            onClick = { selectWorkspace(null) },
                            label = { Text(stringResource(R.string.tasks_ws_all)) },
                            modifier = Modifier.testTag("tasks_ws_all"),
                        )
                    }
                    for (ws in orderedWorkspaces) {
                        val wsColor = effectiveWorkspaceColors[ws.key]
                        item(key = ws.key) {
                            FilterChip(
                                selected = selectedWorkspaceKey() == ws.key,
                                onClick = { selectWorkspace(if (selectedWorkspaceKey() == ws.key) null else ws.key) },
                                label = { Text(ws.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                leadingIcon = wsColor?.let { c ->
                                    {
                                        androidx.compose.foundation.layout.Box(
                                            Modifier
                                                .size(8.dp)
                                                .background(groupColor(c), androidx.compose.foundation.shape.CircleShape),
                                        )
                                    }
                                },
                                modifier = Modifier.testTag("tasks_ws_${ws.key.hashCode()}"),
                            )
                        }
                    }
                    if (onWorkspacesReordered != null) {
                        item {
                            FilterChip(
                                selected = false,
                                onClick = { managerOpen = true },
                                label = { Text(stringResource(R.string.tasks_ws_manage)) },
                                modifier = Modifier.testTag("tasks_ws_manage"),
                            )
                        }
                    }
                }
                if (managerOpen && onWorkspacesReordered != null && onWorkspaceRenamed != null) {
                    WorkspaceManagerSheet(
                        workspaces = orderedWorkspaces,
                        aliases = workspaceAliases,
                        selectedKey = selectedWorkspaceKey(),
                        onSelect = { key -> selectWorkspace(key) },
                        onReorder = onWorkspacesReordered,
                        onRename = onWorkspaceRenamed,
                        onDismiss = { managerOpen = false },
                        colors = effectiveWorkspaceColors.mapValues { it.value.wire },
                        onRecolor = onWorkspaceRecolored,
                    )
                }
            }
            automationsPort?.let { port ->
                // GAP-A14 (pass 13): the management sections composed UNBOUNDED inside
                // this non-scrollable body Column — with content they consumed the whole
                // viewport and the tasks Box below received ~zero height (no task rows
                // composed, no scroll, the search FAB below the fold). Cap the hub at a
                // share of the body and scroll its overflow internally so the task list
                // keeps its space beside it, like the desktop's single Tasks page.
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val sectionCap = maxHeight * AUTOMATIONS_SECTION_MAX_FRACTION
                    AutomationsSection(
                        port = port,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = sectionCap)
                            .verticalScroll(rememberScrollState()),
                        modelPicker = modelPicker,
                        onOpenTask = onOpenTaskId,
                        workflowTasks = state.pinned + state.groups.flatMap { it.tasks },
                        onStartWorkflow = onStartWorkflow,
                        connected = state.phase == ConnectionPhase.CONNECTED,
                        workspaces = orderedWorkspaces,
                    )
                }
            }
            Spacer(Modifier.height(4.dp))

            // F-VC54-A (field 2026-11-29): the Re-pair affordance renders in EVERY load
            // state — the dead-credential wedge (relay AUTH_FAILED on a cold start)
            // lands FAILED with an EMPTY task list, and the strip used to live inside
            // ReadyBody only, so the state that needs it most never showed it.
            if (state.suggestRepair) {
                AttentionStrip(
                    title = stringResource(R.string.tasks_repair_title),
                    message = stringResource(R.string.tasks_repair_body),
                    tone = com.zcode.android.core.ui.components.StatusTone.WAITING,
                    actionLabel = stringResource(R.string.tasks_repair_action),
                    onAction = onRepairPairing,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                        .testTag("tasks_repair_strip"),
                )
            }

            Box(Modifier.fillMaxSize()) {
            PullToRefreshBox(
                isRefreshing = state.refreshing,
                onRefresh = onRefresh,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("tasks_pull_container"),
            ) {
                // B3-motion: the loading/empty/ready swap cross-fades (reduced motion → 0ms).
                Crossfade(
                    targetState = state.loadState,
                    animationSpec = tween(motion.ms(ZCodeMotion.CollapseMs)),
                    label = "tasksLoadState",
                ) { loadState ->
                    when (loadState) {
                        TasksUiState.Load.LOADING -> LoadingBody()
                        TasksUiState.Load.EMPTY -> EmptyBody(state, onRetry, onRefresh)
                        TasksUiState.Load.READY ->
                            ReadyBody(
                                state,
                                onTaskClick,
                                onRetry,
                                onRepairPairing,
                                selectedWorkspaceKeyParam = selectedWorkspaceKey(),
                                collapse = collapse,
                                onRowDelete = { confirmDelete = it },
                                onRowArchive = { confirmArchive = it },
                                onRowRename = {
                                    renameFor = it
                                    renameText = it.title
                                },
                                onRowPin = { t -> onSetTaskPinned(t.taskId, !t.pinned) },
                                onRowUnread = { t -> onSetTaskUnread(t, !t.isUnread) },
                                onRowResume = { t -> onResumeTask(t.taskId) },
                                onRowMove = { moveFor = it },
                                onEditGroup = { groupEditor = GroupEditorTarget.Edit(it) },
                                workspaceOrder = workspaceOrder,
                                workspaceAliases = workspaceAliases,
                                workspaceColors = effectiveWorkspaceColors,
                                onEditWorkspace = if (onWorkspaceRenamed != null || onWorkspaceRecolored != null) {
                                    { wsKey -> editingWorkspaceKey = wsKey }
                                } else {
                                    null
                                },
                            )
                    }
                }
            }
                // §6.1 parity: create tasks in existing workspaces — the "+ New task"
                // entry lives where the eye lands after scanning the list.
                androidx.compose.material3.ExtendedFloatingActionButton(
                    onClick = { showCreate = true },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(16.dp)
                        .testTag("tasks_create_fab"),
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ) {
                    Text(stringResource(if (creatingTask) R.string.tasks_creating else R.string.tasks_new_task))
                }
            }
            }
        }
    }

    if (showCreate) {
        val createWorkspaces = remember(workspaces, workspaceOrder, workspaceAliases) {
            val aliasOf = { ws: com.zcode.android.domain.model.WorkspaceOption ->
                workspaceAliases[ws.key]?.takeIf { it.isNotBlank() } ?: ws.label
            }
            val listed = workspaceOrder.mapNotNull { key -> workspaces.firstOrNull { it.key == key } }
            val rest = workspaces.filter { ws -> workspaceOrder.none { it == ws.key } }
            (listed + rest).map { ws -> ws.copy(label = aliasOf(ws)) }
        }
        CreateTaskSheet(
            workspaces = createWorkspaces,
            initialWorkspaceKey = selectedWorkspaceKey(),
            creating = creatingTask,
            onDismiss = { showCreate = false },
            onCreate = { key, text, provider, model ->
                showCreate = false
                if (key.startsWith("scratch:")) {
                    onCreateScratchTask(key.removePrefix("scratch:"), text, provider, model)
                } else {
                    onCreateTask(key, text, provider, model)
                }
            },
            modelPicker = modelPicker,
            onCreateWithThought = if (onCreateTaskWithThought != null || onCreateScratchTaskWithThought != null) {
                { key, text, provider, model, thought ->
                    showCreate = false
                    if (key.startsWith("scratch:")) {
                        val name = key.removePrefix("scratch:")
                        onCreateScratchTaskWithThought?.invoke(name, text, provider, model, thought)
                            ?: onCreateScratchTask(name, text, provider, model)
                    } else {
                        onCreateTaskWithThought?.invoke(key, text, provider, model, thought)
                            ?: onCreateTask(key, text, provider, model)
                    }
                }
            } else {
                null
            },
            modelPickerWithThought = modelPickerWithThought,
        )
    }
    editingWorkspaceKey?.let { wsKey ->
        val wsOpt = workspaces.firstOrNull { it.key == wsKey }
        val groupObj = state.groups.firstOrNull { it.workspaceKey == wsKey }
        val rawLabel = wsOpt?.label ?: groupObj?.label ?: wsKey.substringAfterLast('/')
        val currentLabel = workspaceAliases[wsKey]?.takeIf { it.isNotBlank() } ?: rawLabel
        val currentColor = workspaceColors[wsKey]?.takeIf { it.isNotBlank() }
            ?.let { com.zcode.android.domain.model.TaskGroupColor.fromWire(it) }
            ?: run {
                val idsInWs = groupObj?.tasks?.mapNotNull { state.groupMembership[it.taskId] }?.toSet().orEmpty()
                state.taskGroups.firstOrNull { g ->
                    g.id.startsWith("workspace-group-") && g.id in idsInWs && g.title.equals(rawLabel, ignoreCase = true)
                }?.color
            }
        WorkspaceEditorSheet(
            workspaceKey = wsKey,
            currentLabel = currentLabel,
            workspacePath = wsOpt?.path ?: wsKey.takeIf { it.startsWith("/") },
            currentColor = currentColor,
            onDismiss = { editingWorkspaceKey = null },
            onSave = { newName, newColor ->
                editingWorkspaceKey = null
                onWorkspaceRenamed?.invoke(wsKey, newName)
                onWorkspaceRecolored?.invoke(wsKey, newColor?.wire)
                // Keep any legacy Desktop `workspace-group-*` that mirrored this workspace
                // in sync so both views stay harmonious.
                val idsInWs = groupObj?.tasks?.mapNotNull { state.groupMembership[it.taskId] }?.toSet().orEmpty()
                val legacyGroup = state.taskGroups.firstOrNull { g ->
                    g.id.startsWith("workspace-group-") && g.id in idsInWs &&
                        (g.title.equals(rawLabel, ignoreCase = true) || g.title.equals(currentLabel, ignoreCase = true))
                }
                if (legacyGroup != null) {
                    if (!newName.isNullOrBlank() && newName != legacyGroup.title) {
                        onRenameGroup(legacyGroup.id, newName)
                    }
                    if (newColor != null && newColor != legacyGroup.color) {
                        onRecolorGroup(legacyGroup.id, newColor)
                    }
                }
            },
        )
    }
    // ---- Phase 4D (L6.3+J4): the lifecycle confirm dialogs ----
    confirmDelete?.let { doomed ->
        // Desktop confirmDialog.taskDelete*: "records cannot be recovered".
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text(stringResource(R.string.task_delete_title)) },
            text = { Text(stringResource(R.string.task_delete_body, doomed.title)) },
            confirmButton = {
                com.zcode.android.core.ui.components.ZCodeButton(
                    onClick = { val id = doomed.taskId; confirmDelete = null; onDeleteTask(id) },
                    modifier = Modifier.testTag("task_delete_confirm"),
                ) { Text(stringResource(R.string.task_delete_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = null }) {
                    Text(stringResource(com.zcode.android.core.ui.R.string.action_cancel))
                }
            },
        )
    }
    confirmArchive?.let { target ->
        // Desktop confirmDialog.taskArchive*: "can be restored later".
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmArchive = null },
            title = { Text(stringResource(if (target.archivedAtMs == null) R.string.task_archive_title else R.string.task_unarchive_title)) },
            text = { Text(stringResource(R.string.task_archive_body, target.title)) },
            confirmButton = {
                com.zcode.android.core.ui.components.ZCodeButton(
                    onClick = {
                        val id = target.taskId
                        val to = target.archivedAtMs == null
                        confirmArchive = null
                        onSetTaskArchived(id, to)
                    },
                    modifier = Modifier.testTag("task_archive_confirm"),
                ) { Text(stringResource(R.string.task_archive_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmArchive = null }) {
                    Text(stringResource(com.zcode.android.core.ui.R.string.action_cancel))
                }
            },
        )
    }
    renameFor?.let { target ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { renameFor = null },
            title = { Text(stringResource(R.string.task_rename_title)) },
            text = {
                androidx.compose.material3.OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("task_rename_field"),
                )
            },
            confirmButton = {
                com.zcode.android.core.ui.components.ZCodeButton(
                    onClick = {
                        val id = target.taskId
                        val t = renameText
                        renameFor = null
                        if (t.isNotBlank()) onRenameTask(id, t)
                    },
                    enabled = renameText.isNotBlank(),
                    modifier = Modifier.testTag("task_rename_confirm"),
                ) { Text(stringResource(R.string.task_rename_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { renameFor = null }) {
                    Text(stringResource(com.zcode.android.core.ui.R.string.action_cancel))
                }
            },
        )
    }
    // ---- Phase 5A: the archived viewer (A3.8) ----
    if (showArchived) {
        ZCodeModalBottomSheet(onDismissRequest = { showArchived = false }, modifier = Modifier.testTag("archived_sheet")) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
            Text(
                stringResource(R.string.archived_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            val archivedList = state.archived
            when {
                state.archivedLoading -> {
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp))
                }
                archivedList == null -> {
                    Text(
                        stringResource(R.string.archived_unavailable),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp).testTag("archived_unavailable"),
                    )
                }
                archivedList.isEmpty() -> {
                    Text(
                        stringResource(R.string.archived_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp).testTag("archived_empty"),
                    )
                }
                else -> {
                    archivedList.forEach { meta ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(meta.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    relativeTimeLabelLive(meta.updatedAtMs)
                                        ?: com.zcode.android.core.ui.components.messageTimeLabel(meta.updatedAtMs.toDouble(), System.currentTimeMillis())
                                        ?: "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            TextButton(onClick = { onUnarchive(meta.taskId) }, modifier = Modifier.testTag("archived_unarchive_${meta.taskId}")) {
                                Text(stringResource(R.string.archived_unarchive))
                            }
                            TextButton(onClick = { confirmDeleteArchived = meta }, modifier = Modifier.testTag("archived_delete_${meta.taskId}")) {
                                Text(stringResource(R.string.archived_delete), color = MaterialTheme.colorScheme.error)
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            }
        }
    }
    confirmDeleteArchived?.let { meta ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmDeleteArchived = null },
            title = { Text(stringResource(R.string.archived_delete)) },
            text = { Text(stringResource(R.string.archived_delete_body, meta.title)) },
            confirmButton = {
                com.zcode.android.core.ui.components.ZCodeButton(
                    onClick = { val id = meta.taskId; confirmDeleteArchived = null; onDeleteArchived(id) },
                    modifier = Modifier.testTag("archived_delete_confirm"),
                ) { Text(stringResource(R.string.archived_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteArchived = null }) {
                    Text(stringResource(com.zcode.android.core.ui.R.string.action_cancel))
                }
            },
        )
    }
    // ---- Phase 5A: move-to-group sheet (A3.9) ----
    moveFor?.let { task ->
        ZCodeModalBottomSheet(onDismissRequest = { moveFor = null }, modifier = Modifier.testTag("move_group_sheet")) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
            Text(
                stringResource(R.string.group_move_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            val current = state.groupMembership[task.taskId]
            androidx.compose.material3.ListItem(
                headlineContent = { Text(stringResource(R.string.group_none)) },
                modifier = Modifier
                    .clickable(role = Role.Button) { val id = task.taskId; moveFor = null; onMoveTaskToGroup(id, null) }
                    .testTag("move_group_none"),
            )
            state.taskGroups.forEach { g ->
                androidx.compose.material3.ListItem(
                    leadingContent = {
                        androidx.compose.foundation.layout.Box(
                            Modifier.size(12.dp).background(groupColor(g.color), androidx.compose.foundation.shape.CircleShape),
                        )
                    },
                    headlineContent = { Text(g.title) },
                    trailingContent = { if (current == g.id) Icon(Icons.Filled.Check, contentDescription = null) },
                    modifier = Modifier
                        .clickable(role = Role.Button) { val id = task.taskId; moveFor = null; onMoveTaskToGroup(id, g.id) }
                        .testTag("move_group_${g.id}"),
                )
            }
            androidx.compose.material3.ListItem(
                headlineContent = { Text(stringResource(R.string.group_new)) },
                modifier = Modifier
                    .clickable(role = Role.Button) {
                        moveAfterCreate = moveFor?.taskId
                        moveFor = null
                        groupEditor = GroupEditorTarget.Create
                    }
                    .testTag("move_group_new"),
            )
            Spacer(Modifier.height(12.dp))
            }
        }
    }
    // ---- Phase 5A: group editor sheet (create / rename+recolor / delete) ----
    groupEditor?.let { target ->
        GroupEditorSheet(
            target = target,
            onDismiss = { groupEditor = null },
            onCreate = { title, color ->
                groupEditor = null
                // F-P39-A: a carried move completes through the VM's create-then-move
                // chain (the created id is resolved there); plain creates keep the
                // legacy callback.
                val task = moveAfterCreate
                moveAfterCreate = null
                if (task != null && onCreateGroupAndMove != null) {
                    onCreateGroupAndMove.invoke(task, title, color)
                } else {
                    onCreateGroup(title, color)
                }
            },
            onSave = { id, title, color -> groupEditor = null; onRenameGroup(id, title); onRecolorGroup(id, color) },
            onDelete = { g -> confirmDeleteGroup = g },
        )
    }
    confirmDeleteGroup?.let { g ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmDeleteGroup = null },
            title = { Text(stringResource(R.string.group_delete)) },
            text = { Text(stringResource(R.string.group_delete_body, g.title)) },
            confirmButton = {
                com.zcode.android.core.ui.components.ZCodeButton(
                    onClick = { val id = g.id; confirmDeleteGroup = null; onDeleteGroup(id) },
                    modifier = Modifier.testTag("group_delete_confirm"),
                ) { Text(stringResource(R.string.group_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteGroup = null }) {
                    Text(stringResource(com.zcode.android.core.ui.R.string.action_cancel))
                }
            },
        )
    }
    LaunchedEffect(createNotice, state.createNoticeTyped, state.actionNotice, state.actionNoticeTyped) {
        if (createNotice != null || state.createNoticeTyped != null || state.actionNotice != null || state.actionNoticeTyped != null) {
            kotlinx.coroutines.delay(4000)
            onConsumeCreateNotice()
            onConsumeActionNotice()
        }
    }
}

@Composable
private fun resolveTasksNoticeText(notice: com.zcode.android.features.tasks.TasksNotice): String = when (notice) {
    com.zcode.android.features.tasks.TasksNotice.TaskCreated -> stringResource(R.string.tasks_created)
    com.zcode.android.features.tasks.TasksNotice.TaskCreateFailed -> stringResource(R.string.notice_task_create_failed)
    is com.zcode.android.features.tasks.TasksNotice.WorkspaceCreateFailed ->
        stringResource(R.string.notice_workspace_create_failed, notice.name)
    com.zcode.android.features.tasks.TasksNotice.TaskDeleted -> stringResource(R.string.notice_task_deleted)
    com.zcode.android.features.tasks.TasksNotice.TaskDeleteFailed -> stringResource(R.string.notice_task_delete_failed)
    com.zcode.android.features.tasks.TasksNotice.TaskDeletedPermanently -> stringResource(R.string.notice_task_deleted_permanently)
    com.zcode.android.features.tasks.TasksNotice.TaskRenamed -> stringResource(R.string.notice_task_renamed)
    com.zcode.android.features.tasks.TasksNotice.TaskRenameFailed -> stringResource(R.string.notice_task_rename_failed)
    com.zcode.android.features.tasks.TasksNotice.TaskArchived -> stringResource(R.string.notice_task_archived)
    com.zcode.android.features.tasks.TasksNotice.TaskUnarchived -> stringResource(R.string.notice_task_unarchived)
    com.zcode.android.features.tasks.TasksNotice.TaskUpdateFailed -> stringResource(R.string.notice_task_update_failed)
    com.zcode.android.features.tasks.TasksNotice.TaskPinned -> stringResource(R.string.notice_task_pinned)
    com.zcode.android.features.tasks.TasksNotice.TaskUnpinned -> stringResource(R.string.notice_task_unpinned)
    com.zcode.android.features.tasks.TasksNotice.TaskPinFailed -> stringResource(R.string.notice_task_pin_failed)
    com.zcode.android.features.tasks.TasksNotice.MarkedUnread -> stringResource(R.string.notice_marked_unread)
    com.zcode.android.features.tasks.TasksNotice.MarkedRead -> stringResource(R.string.notice_marked_read)
    com.zcode.android.features.tasks.TasksNotice.TaskResumed -> stringResource(R.string.notice_task_resumed)
    com.zcode.android.features.tasks.TasksNotice.TaskResumeFailed -> stringResource(R.string.notice_task_resume_failed)
    com.zcode.android.features.tasks.TasksNotice.GroupCreated -> stringResource(R.string.notice_group_created)
    com.zcode.android.features.tasks.TasksNotice.GroupCreateFailed -> stringResource(R.string.notice_group_create_failed)
    com.zcode.android.features.tasks.TasksNotice.GroupRenameFailed -> stringResource(R.string.notice_group_rename_failed)
    com.zcode.android.features.tasks.TasksNotice.GroupUpdateFailed -> stringResource(R.string.notice_group_update_failed)
    com.zcode.android.features.tasks.TasksNotice.GroupDeleted -> stringResource(R.string.notice_group_deleted)
    com.zcode.android.features.tasks.TasksNotice.GroupDeleteFailed -> stringResource(R.string.notice_group_delete_failed)
    com.zcode.android.features.tasks.TasksNotice.MovedToGroup -> stringResource(R.string.notice_moved_to_group)
    com.zcode.android.features.tasks.TasksNotice.RemovedFromGroup -> stringResource(R.string.notice_removed_from_group)
    com.zcode.android.features.tasks.TasksNotice.MoveTaskFailed -> stringResource(R.string.notice_move_task_failed)
}

/**
 * §6.1 parity sheet: pick an existing workspace, write the first message — the
 * verified `createSession {workspaceId, firstInput{text}}` command does the rest.
 *
 * B1 (Phase 3A): create-task is ONE bottom sheet with TWO pages. The composer's model
 * chip used to open the picker ON TOP of this AlertDialog — two overlays, double scrim,
 * the live "grey skeleton" (E2/F3). Now the chip swaps this sheet's content to the
 * shared picker BODY ([modelPicker] is injected as a body, not a sheet) and a pick — or
 * Back — swaps the form back in. Nothing ever stacks on this sheet.
 */
@Composable
internal fun CreateTaskSheet(
    workspaces: List<com.zcode.android.domain.model.WorkspaceOption>,
    creating: Boolean,
    onDismiss: () -> Unit,
    onCreate: (workspaceKey: String, firstText: String, provider: String?, model: String?) -> Unit,
    modelPicker: @Composable (
        current: Pair<String, String>?,
        onPick: (provider: String, model: String) -> Unit,
        onDismiss: () -> Unit,
    ) -> Unit = { _, _, _ -> },
    onCreateWithThought: ((workspaceKey: String, firstText: String, provider: String?, model: String?, thought: String?) -> Unit)? = null,
    modelPickerWithThought: (@Composable (
        current: Pair<String, String>?,
        currentThought: String?,
        onPick: (provider: String, model: String, thought: String?) -> Unit,
        onDismiss: () -> Unit,
    ) -> Unit)? = null,
    initialWorkspaceKey: String? = null,
) {
    var text by remember { androidx.compose.runtime.mutableStateOf("") }
    var expanded by remember { androidx.compose.runtime.mutableStateOf(false) }
    var selected by remember {
        androidx.compose.runtime.mutableStateOf(
            initialWorkspaceKey?.let { k -> workspaces.firstOrNull { it.key == k } } ?: workspaces.firstOrNull(),
        )
    }
    // Keep selection valid if workspaces hydrate after the sheet opened.
    LaunchedEffect(workspaces) {
        if (selected == null && workspaces.isNotEmpty()) {
            selected = workspaces.first()
        }
    }
    // Phase 4C (C7): the desktop's scratch workspace — "New scratch workspace" in the
    // picker reveals a name field; creating flows the "scratch:<name>" sentinel key
    // through the SAME create callback (the caller resolves the path first).
    var scratchName by remember { androidx.compose.runtime.mutableStateOf("") }
    var scratchSelected by remember { androidx.compose.runtime.mutableStateOf(false) }
    // FIELD (2026-10-12) + F-VC56-C: model + thinking/reasoning level picker on creation.
    var pickedModel by remember { androidx.compose.runtime.mutableStateOf<Pair<String, String>?>(null) }
    var pickedThought by remember { androidx.compose.runtime.mutableStateOf<String?>(null) }
    var pickingModel by remember { androidx.compose.runtime.mutableStateOf(false) }
    androidx.activity.compose.BackHandler(enabled = pickingModel) { pickingModel = false }
    com.zcode.android.core.ui.components.ZCodeModalBottomSheet(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("create_task_sheet"),
    ) {
        if (pickingModel) {
            // Page 2 — the shared picker body INLINE (B1: no second overlay).
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = { pickingModel = false },
                    modifier = Modifier.testTag("create_picker_back"),
                ) { Text(stringResource(com.zcode.android.core.ui.R.string.action_back)) }
            }
            if (modelPickerWithThought != null) {
                modelPickerWithThought(
                    pickedModel,
                    pickedThought,
                    { p, m, thought ->
                        pickedModel = p to m
                        pickedThought = thought
                        pickingModel = false
                    },
                    { pickingModel = false },
                )
            } else {
                modelPicker(
                    pickedModel,
                    { p, m ->
                        pickedModel = p to m
                        pickedThought = null
                        pickingModel = false
                    },
                    { pickingModel = false },
                )
            }
        } else {
            // C7: scrollable — the scratch name field + confirm stay reachable when the
            // sheet grows past a small viewport (the ATD test device's fold).
            Column(
                Modifier
                    .padding(horizontal = 16.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    stringResource(R.string.create_task_title),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier
                        .padding(vertical = 8.dp)
                        .testTag("create_task_title"),
                )
                if (workspaces.isEmpty()) {
                    Text(
                        stringResource(R.string.create_no_workspaces),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(6.dp))
                }
                com.zcode.android.core.ui.components.ZCodeOutlinedButton(
                    onClick = { expanded = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("create_workspace_picker"),
                ) {
                    Text(
                        when {
                            scratchSelected -> stringResource(R.string.create_scratch_entry)
                            selected != null -> selected!!.label
                            else -> stringResource(R.string.create_pick_workspace)
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                androidx.compose.material3.DropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false },
                    modifier = Modifier.testTag("create_workspace_menu"),
                ) {
                    for (ws in workspaces) {
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text(ws.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            onClick = {
                                selected = ws
                                scratchSelected = false
                                expanded = false
                            },
                            modifier = Modifier.testTag("create_workspace_${ws.key.take(20)}"),
                        )
                    }
                    if (workspaces.isNotEmpty()) {
                        androidx.compose.material3.HorizontalDivider()
                    }
                    // C7: the desktop's scratch-workspace entry.
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(stringResource(R.string.create_scratch_entry)) },
                        onClick = {
                            scratchSelected = true
                            selected = null
                            expanded = false
                        },
                        modifier = Modifier.testTag("create_workspace_scratch"),
                    )
                }
                Spacer(Modifier.height(10.dp))
                androidx.compose.material3.OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    placeholder = { Text(stringResource(R.string.create_hint)) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("create_task_text"),
                    maxLines = 4,
                )
                Spacer(Modifier.height(8.dp))
                // Model + thinking-level chip — tap swaps in the shared picker page.
                com.zcode.android.core.ui.components.ZCodeOutlinedButton(
                    onClick = { pickingModel = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("create_model_chip"),
                ) {
                    Text(
                        pickedModel?.let { (p, m) ->
                            val base = "$p/$m"
                            pickedThought?.takeIf { it.isNotBlank() }?.let { "$base · $it" } ?: base
                        } ?: stringResource(R.string.create_model_default),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (scratchSelected) {
                    Spacer(Modifier.height(8.dp))
                    androidx.compose.material3.OutlinedTextField(
                        value = scratchName,
                        onValueChange = { scratchName = it },
                        label = { Text(stringResource(R.string.create_scratch_name)) },
                        modifier = Modifier.fillMaxWidth().testTag("create_scratch_name"),
                        maxLines = 1,
                    )
                }
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onDismiss, modifier = Modifier.testTag("create_task_cancel")) {
                        Text(stringResource(com.zcode.android.core.ui.R.string.action_cancel))
                    }
                    Spacer(Modifier.width(8.dp))
                    ZCodeButton(
                        onClick = {
                            val targetKey = if (scratchSelected) "scratch:$scratchName" else selected?.key
                            if (targetKey != null) {
                                if (onCreateWithThought != null) {
                                    onCreateWithThought(targetKey, text, pickedModel?.first, pickedModel?.second, pickedThought)
                                } else {
                                    onCreate(targetKey, text, pickedModel?.first, pickedModel?.second)
                                }
                            }
                        },
                        enabled = !creating && text.isNotBlank() &&
                            (if (scratchSelected) scratchName.isNotBlank() else selected != null),
                        modifier = Modifier.testTag("create_task_confirm"),
                    ) { Text(stringResource(R.string.create_confirm)) }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

/** "Approval first" (§18.3): the inbox entry with a live "needs you" count badge. */
@Composable
internal fun ApprovalsBellAction(
    openApprovals: Int,
    onOpenApprovals: () -> Unit,
) {
    IconButton(onClick = onOpenApprovals, modifier = Modifier.size(48.dp).testTag("tasks_approvals")) {
        androidx.compose.material3.BadgedBox(
            badge = {
                if (openApprovals > 0) {
                    androidx.compose.material3.Badge(modifier = Modifier.testTag("tasks_approvals_badge")) {
                        // B2.9: the TRUE count — 12 pending approvals never read as "9".
                        Text(openApprovals.toString())
                    }
                }
            },
        ) {
            Icon(
                imageVector = Icons.Filled.Notifications,
                contentDescription = stringResource(R.string.tasks_approvals_a11y),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun LoadingBody() {
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp)) {
        // Workspace header skeleton + 5 row skeletons (§18.3: skeletons over spinners).
        SkeletonBar(Modifier.width(120.dp).testTag("tasks_skeleton"))
        Spacer(Modifier.height(16.dp))
        repeat(5) {
            Row(Modifier.fillMaxWidth().padding(vertical = 14.dp)) {
                Box(Modifier.width(3.dp).height(40.dp).background(MaterialTheme.colorScheme.surfaceVariant))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SkeletonBar(Modifier.fillMaxWidth(0.7f))
                    SkeletonBar(Modifier.fillMaxWidth(0.4f))
                }
            }
        }
    }
}

@Composable
private fun EmptyBody(state: TasksUiState, onRetry: () -> Unit, onRefresh: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        if (state.error != null) {
            // E4 (Phase 4G): a failure with NO successful refresh yet IS the
            // post-pairing first sync — the strip is annotated as such ("first sync
            // failed") instead of rendering a bare "Connection failed" beside "No
            // tasks yet" with no link to the just-finished pairing.
            val firstSync = state.lastRefreshAtMs == null
            AttentionStrip(
                title = if (firstSync) stringResource(R.string.tasks_first_sync_title) else stringResource(R.string.tasks_error_title),
                message = if (firstSync) stringResource(R.string.tasks_first_sync_body) else errorUserMessage(state.error),
                tone = com.zcode.android.core.ui.components.StatusTone.ERROR,
                actionLabel = stringResource(com.zcode.android.core.ui.R.string.action_retry),
                onAction = onRetry,
                modifier = Modifier.testTag(
                    if (firstSync) "tasks_first_sync_strip" else "tasks_error_strip",
                )
            )
        }
        EmptyTasksContent(modifier = Modifier.weight(1f), onRefresh = onRefresh)
    }
}

@Composable
private fun ReadyBody(
    state: TasksUiState,
    onTaskClick: (Task) -> Unit,
    onRetry: () -> Unit,
    onRepairPairing: () -> Unit,
    selectedWorkspaceKeyParam: String? = null,
    collapse: WorkspaceCollapseState = remember { WorkspaceCollapseState(null) },
    onRowDelete: ((com.zcode.android.domain.model.Task) -> Unit)? = null,
    onRowArchive: ((com.zcode.android.domain.model.Task) -> Unit)? = null,
    onRowRename: ((com.zcode.android.domain.model.Task) -> Unit)? = null,
    // Phase 5A (A3.8–A3.10)
    onRowPin: ((com.zcode.android.domain.model.Task) -> Unit)? = null,
    onRowUnread: ((com.zcode.android.domain.model.Task) -> Unit)? = null,
    onRowResume: ((com.zcode.android.domain.model.Task) -> Unit)? = null,
    onRowMove: ((com.zcode.android.domain.model.Task) -> Unit)? = null,
    onEditGroup: ((com.zcode.android.domain.model.TaskGroupInfo) -> Unit)? = null,
    workspaceOrder: List<String> = emptyList(),
    workspaceAliases: Map<String, String> = emptyMap(),
    workspaceColors: Map<String, com.zcode.android.domain.model.TaskGroupColor> = emptyMap(),
    onEditWorkspace: ((workspaceKey: String) -> Unit)? = null,
) {
    Column(Modifier.fillMaxSize()) {
        // G62 (vc52 Phase 13): the desktop's keep-awake toggle is invisible to the
        // phone (keepAwakeWhileRunning defaults OFF; a sleeping Mac is
        // indistinguishable from a network fault — the desktop's powerMonitor never
        // reaches the relay). In the offline/degraded state the hint names the OTHER
        // possibility; a connected session never shows it.
        if (keepAwakeHintVisibleFor(state.phase)) {
            Text(
                text = stringResource(R.string.tasks_keep_awake_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .testTag("tasks_keep_awake_hint"),
            )
        }
        // §14.4.2 stale overlay — cached rows visible + LABELED (never silent stale).
        if (state.stale) {
            AttentionStrip(
                title = stringResource(R.string.tasks_stale_title),
                message = stringResource(
                    R.string.tasks_reconnecting_to,
                    state.endpointName ?: stringResource(R.string.tasks_your_desktop),
                ),
                tone = com.zcode.android.core.ui.components.StatusTone.WAITING,
                actionLabel = stringResource(com.zcode.android.core.ui.R.string.action_retry),
                onAction = onRetry,
                modifier = Modifier.testTag("tasks_stale_strip"),
            )
        }
        if (state.error != null && !state.stale) {
            // K-small-2 (pass-9 L.A3): with CACHED rows the "First sync failed" wording
            // is a lie (the device is paired and has data) — the honest face here is
            // the plain error strip, and it is suppressed entirely while the stale
            // overlay already carries the reconnecting face + Retry (never
            // contradictory, never doubled). The EMPTY body keeps the first-sync
            // annotation: no rows IS the post-pairing first sync (E4, Phase 4G).
            AttentionStrip(
                title = stringResource(R.string.tasks_error_title),
                message = errorUserMessage(state.error),
                tone = com.zcode.android.core.ui.components.StatusTone.ERROR,
                actionLabel = stringResource(com.zcode.android.core.ui.R.string.action_retry),
                onAction = onRetry,
                modifier = Modifier.testTag("tasks_error_strip")
            )
        }
        // F-VC54-A: the repair strip moved to the SHARED body column above the load
        // Crossfade — the dead-credential state is FAILED + EMPTY (no rows), and a
        // ReadyBody-only strip never rendered exactly when it was needed most.
        val filteredGroups = selectedWorkspaceKeyParam
            ?.let { key -> state.groups.filter { it.workspaceKey == key } }
            ?: state.groups
        // F-VC58-B: honor persisted workspace order inside the list too (unlisted keep wire order).
        val shownGroups = if (workspaceOrder.isEmpty()) {
            filteredGroups
        } else {
            val rank = workspaceOrder.withIndex().associate { (i, k) -> k to i }
            filteredGroups.sortedBy { rank[it.workspaceKey] ?: Int.MAX_VALUE }
        }
        // M2: reader width discipline — the task list caps at the reading ceiling and
        // centers on wide windows (the two-pane split is Phase 4D's redesign cluster).
        val reader = Modifier.readerWidth()
        // Phase 5A: the row helper carries every lifecycle + management entry point.
        // G13: the sessions-index entry feeds the row's live activity tag.
        val liveLabel = stringResource(R.string.task_live_activity)
        val liveWaiting = stringResource(R.string.task_live_waiting)
        val liveEnded = stringResource(R.string.task_live_ended)
        val rowFor: @Composable (Task, Modifier, Boolean) -> Unit = { task, rowModifier, showWorkspaceInMeta ->
            val aliasLabel = workspaceAliases[task.workspace.raw]?.takeIf { it.isNotBlank() }
            TaskRow(
                task,
                onClick = { onTaskClick(task) },
                modifier = rowModifier,
                displayWorkspaceLabel = aliasLabel,
                showWorkspaceInMeta = showWorkspaceInMeta,
                liveActivity = state.sessionsIndex[task.taskId]?.let { entry ->
                    when (entry.rowActivity) {
                        com.zcode.android.domain.model.SessionIndexEntry.RowActivity.RUNNING -> liveLabel
                        com.zcode.android.domain.model.SessionIndexEntry.RowActivity.WAITING -> liveWaiting
                        com.zcode.android.domain.model.SessionIndexEntry.RowActivity.ENDED -> liveEnded
                        com.zcode.android.domain.model.SessionIndexEntry.RowActivity.IDLE -> null
                    }
                },
                onDelete = onRowDelete?.let { cb -> { cb(task) } },
                onArchive = onRowArchive?.let { cb -> { cb(task) } },
                onRename = onRowRename?.let { cb -> { cb(task) } },
                onPin = onRowPin?.let { cb -> { cb(task) } },
                onUnread = onRowUnread?.let { cb -> { cb(task) } },
                onResume = onRowResume?.let { cb -> { cb(task) } },
                onMove = onRowMove?.let { cb -> { cb(task) } },
            )
        }
        LazyColumn(
            modifier = reader.fillMaxSize().align(Alignment.CenterHorizontally).testTag("tasks_list"),
            contentPadding = PaddingValues(bottom = 96.dp),
        ) {
            // A3.8: the pinned section — a wire fact (`pinned`), cross-workspace, first.
            val pinnedShown = selectedWorkspaceKeyParam?.let { key -> state.pinned.filter { it.workspace.raw == key } } ?: state.pinned
            if (pinnedShown.isNotEmpty()) {
                item(key = "header-pinned") {
                    SectionLabel(
                        text = stringResource(R.string.tasks_pinned_section),
                        count = pinnedShown.size,
                        modifier = Modifier.animateItem().testTag("tasks_pinned_header"),
                    )
                }
                items(pinnedShown, key = { "pinned-${it.workspace.raw.hashCode()}-${it.taskId}" }) { task ->
                    rowFor(task, Modifier.animateItem(), true)
                    HorizontalHairline()
                }
            }
            shownGroups.forEach { group ->
                val isTimeline = group.workspaceKey == TasksUiState.TIMELINE_GROUP_KEY
                val displayLabel = if (isTimeline) {
                    group.label
                } else {
                    workspaceAliases[group.workspaceKey]?.takeIf { it.isNotBlank() } ?: group.label
                }
                // GAP-14 (desktop WorkspaceGroupedTasksSection collapsedGroupIds): the
                // header toggles the group; a collapsed group hides its tasks but the
                // count badge still shows the total.
                val collapsed = collapse.isCollapsed(group.workspaceKey)
                item(key = "header-${group.workspaceKey}") {
                    WorkspaceHeader(
                        modifier = Modifier.animateItem(),
                        workspaceKey = group.workspaceKey,
                        label = displayLabel,
                        taskCount = group.tasks.size,
                        collapsed = collapsed,
                        onToggle = { collapse.toggle(group.workspaceKey) },
                        // G69: the desktop's per-workspace kind badge (Local/Remote/Conversation).
                        workspaceKind = group.workspaceKind,
                        color = if (isTimeline) null else workspaceColors[group.workspaceKey],
                        showKicker = !isTimeline,
                        onEdit = if (!isTimeline && onEditWorkspace != null) {
                            { onEditWorkspace(group.workspaceKey) }
                        } else {
                            null
                        },
                    )
                }
                if (!collapsed) {
                    // A3.9: custom groups render as colored sub-sections inside the
                    // workspace; members are the host's membership (groupMembership).
                    val byGroup = group.tasks.groupBy { state.groupMembership[it.taskId] }
                    state.taskGroups.forEach { g ->
                        val members = byGroup[g.id] ?: return@forEach
                        // F-VC58-B: legacy Desktop auto-bootstrapped `workspace-group-*` groups
                        // share the exact name of their parent workspace — their color + edit
                        // pencil now live directly on `WorkspaceHeader` for ALL workspaces, so
                        // skip the redundant duplicate sub-header. User-created custom groups
                        // always render their own `GroupHeader`.
                        val isDuplicateWorkspaceGroup = !isTimeline &&
                            onEditWorkspace != null &&
                            g.id.startsWith("workspace-group-") &&
                            (g.title.equals(group.label, ignoreCase = true) || g.title.equals(displayLabel, ignoreCase = true))
                        if (!isDuplicateWorkspaceGroup) {
                            item(key = "group-${group.workspaceKey.hashCode()}-${g.id}") {
                                GroupHeader(
                                    group = g,
                                    count = members.size,
                                    modifier = Modifier.animateItem(),
                                    onEdit = onEditGroup?.let { cb -> { cb(g) } },
                                )
                            }
                        }
                        items(members, key = { "task-${group.workspaceKey.hashCode()}-${g.id}-${it.taskId}" }) { task ->
                            rowFor(task, Modifier.animateItem(), isTimeline)
                            HorizontalHairline()
                        }
                    }
                    // FIELD (2026-09-30, vc13 crash log): the SAME taskId can appear under MORE than one
                    // workspace group (desktop cross-listing) — a bare taskId key collided and
                    // crashed LazyColumn on fast scroll ("Key was already used").
                    items(byGroup[null] ?: emptyList(), key = { "task-${group.workspaceKey.hashCode()}-${it.taskId}" }) { task ->
                        rowFor(task, Modifier.animateItem(), isTimeline)
                        HorizontalHairline()
                    }
                }
            }
            // N-BV-1: ZERO-member groups render ONCE with the full header affordance —
            // the pre-fix skip (`?: return@forEach`) left the ONLY Edit/Delete entry
            // point unreachable, so an orphan group stayed in every move sheet forever
            // (receipted live: the created "shgrp" rendered NO header).
            state.taskGroups
                .filter { g -> state.groupMembership.values.none { it == g.id } }
                .forEach { g ->
                    item(key = "group-empty-${g.id}") {
                        GroupHeader(
                            group = g,
                            count = 0,
                            modifier = Modifier.animateItem(),
                            onEdit = onEditGroup?.let { cb -> { cb(g) } },
                        )
                    }
                }
        }
    }
}

/**
 * N-BW-1: collapse/expand-all covers BOTH key namespaces — the current view's
 * group keys (including the TIMELINE sentinel, whose persisted set matched
 * NOTHING after the by-design workspace-organize restart) AND the received
 * workspace keys (the keys the restart's sections actually render under).
 */
internal fun collapseAllKeys(
    groups: List<com.zcode.android.features.tasks.TaskGroup>,
    workspaces: List<com.zcode.android.domain.model.WorkspaceOption>,
): List<String> = (groups.map { it.workspaceKey } + workspaces.map { it.key }).distinct()

/** A3.8: the pinned section label (count badge like the workspace header). */
@Composable
private fun SectionLabel(text: String, count: Int, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Filled.PushPin,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.width(8.dp))
        Text("$count", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** A3.9: a custom task group's sub-header — colored dot + title + count (desktop taskGroup.*). */
@Composable
private fun GroupHeader(
    group: com.zcode.android.domain.model.TaskGroupInfo,
    count: Int,
    modifier: Modifier = Modifier,
    onEdit: (() -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 24.dp, end = 4.dp, top = 4.dp, bottom = 2.dp)
            .testTag("task_group_header_${group.id}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.foundation.layout.Box(
            Modifier
                .size(10.dp)
                .background(groupColor(group.color), androidx.compose.foundation.shape.CircleShape),
        )
        Spacer(Modifier.width(8.dp))
        Text(group.title, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("$count", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        onEdit?.let { cb ->
            IconButton(onClick = cb, modifier = Modifier.minTouchTarget().testTag("task_group_edit_${group.id}")) {
                Icon(Icons.Filled.Edit, contentDescription = stringResource(R.string.group_edit_desc), modifier = Modifier.size(16.dp))
            }
        }
    }
}

/**
 * VC61-T16: feature-local light/dark token pairs for the three wire-semantic group
 * swatches that have no Material theme role. Each pair meets >= 3:1 contrast against
 * its theme surface.
 */
internal object GroupSwatchColors {
    val orangeLight = Color(0xFFB55D00)
    val orangeDark = Color(0xFFFFA94D)
    val yellowLight = Color(0xFF8C6D00)
    val yellowDark = Color(0xFFF5D547)
    val greenLight = Color(0xFF237A35)
    val greenDark = Color(0xFF63C975)

    fun orange(isDark: Boolean): Color = if (isDark) orangeDark else orangeLight
    fun yellow(isDark: Boolean): Color = if (isDark) yellowDark else yellowLight
    fun green(isDark: Boolean): Color = if (isDark) greenDark else greenLight
}

/** The desktop's seven group colors as theme-stable swatches (hue-only is never the sole cue — the title labels it). */
@Composable
internal fun groupColor(color: com.zcode.android.domain.model.TaskGroupColor): Color {
    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    return when (color) {
        com.zcode.android.domain.model.TaskGroupColor.GRAY -> MaterialTheme.colorScheme.outline
        com.zcode.android.domain.model.TaskGroupColor.RED -> MaterialTheme.colorScheme.error
        com.zcode.android.domain.model.TaskGroupColor.ORANGE -> GroupSwatchColors.orange(isDark)
        com.zcode.android.domain.model.TaskGroupColor.YELLOW -> GroupSwatchColors.yellow(isDark)
        com.zcode.android.domain.model.TaskGroupColor.GREEN -> GroupSwatchColors.green(isDark)
        com.zcode.android.domain.model.TaskGroupColor.BLUE -> MaterialTheme.colorScheme.primary
        com.zcode.android.domain.model.TaskGroupColor.PURPLE -> MaterialTheme.colorScheme.tertiary
    }
}

@Composable
internal fun groupColorLabel(color: com.zcode.android.domain.model.TaskGroupColor): String = stringResource(
    when (color) {
        com.zcode.android.domain.model.TaskGroupColor.GRAY -> R.string.group_color_gray
        com.zcode.android.domain.model.TaskGroupColor.RED -> R.string.group_color_red
        com.zcode.android.domain.model.TaskGroupColor.ORANGE -> R.string.group_color_orange
        com.zcode.android.domain.model.TaskGroupColor.YELLOW -> R.string.group_color_yellow
        com.zcode.android.domain.model.TaskGroupColor.GREEN -> R.string.group_color_green
        com.zcode.android.domain.model.TaskGroupColor.BLUE -> R.string.group_color_blue
        com.zcode.android.domain.model.TaskGroupColor.PURPLE -> R.string.group_color_purple
    },
)

/** Phase 5A: what the group editor sheet is for. */
internal sealed class GroupEditorTarget {
    data object Create : GroupEditorTarget()
    data class Edit(val group: com.zcode.android.domain.model.TaskGroupInfo) : GroupEditorTarget()
}

/**
 * A3.9: the custom-group editor — name + one of the desktop's seven colors
 * (fixed rows-of-N chips, the F4-RIG dialog rule), with delete for existing groups.
 */
@Composable
private fun GroupEditorSheet(
    target: GroupEditorTarget,
    onDismiss: () -> Unit,
    onCreate: (String, com.zcode.android.domain.model.TaskGroupColor) -> Unit,
    onSave: (String, String, com.zcode.android.domain.model.TaskGroupColor) -> Unit,
    onDelete: (com.zcode.android.domain.model.TaskGroupInfo) -> Unit,
) {
    val existing = (target as? GroupEditorTarget.Edit)?.group
    var title by remember(existing) { androidx.compose.runtime.mutableStateOf(existing?.title ?: "") }
    var color by remember(existing) { androidx.compose.runtime.mutableStateOf(existing?.color ?: com.zcode.android.domain.model.TaskGroupColor.GRAY) }
    ZCodeModalBottomSheet(onDismissRequest = onDismiss, modifier = Modifier.testTag("group_editor_sheet")) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
        Text(
            stringResource(if (existing == null) R.string.group_create_title else R.string.group_edit_title),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        androidx.compose.material3.OutlinedTextField(
            value = title,
            onValueChange = { title = it },
            label = { Text(stringResource(R.string.group_title_hint)) },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .testTag("group_title_field"),
        )
        Text(
            stringResource(R.string.group_color),
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        // Fixed rows-of-4 chip grids (F4-RIG: FlowRow never idles inside dialogs).
        val palette = com.zcode.android.domain.model.TaskGroupColor.PALETTE
        palette.chunked(4).forEachIndexed { rowIndex, row ->
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                row.forEach { c ->
                    androidx.compose.material3.FilterChip(
                        selected = color == c,
                        onClick = { color = c },
                        label = { Text(groupColorLabel(c), style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        leadingIcon = {
                            androidx.compose.foundation.layout.Box(
                                Modifier.size(10.dp).background(groupColor(c), androidx.compose.foundation.shape.CircleShape),
                            )
                        },
                        modifier = Modifier.testTag("group_color_${c.wire}_$rowIndex"),
                    )
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (existing != null) {
                TextButton(onClick = { onDelete(existing) }, modifier = Modifier.testTag("group_edit_delete")) {
                    Text(stringResource(R.string.group_delete), color = MaterialTheme.colorScheme.error)
                }
            }
            Spacer(Modifier.weight(1f))
            com.zcode.android.core.ui.components.ZCodeButton(
                onClick = {
                    if (existing == null) onCreate(title, color)
                    else onSave(existing.id, title, color)
                },
                enabled = title.isNotBlank(),
                modifier = Modifier.testTag(if (existing == null) "group_create_confirm" else "group_save_confirm"),
            ) {
                Text(stringResource(if (existing == null) R.string.group_create else R.string.group_save))
            }
        }
        Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun WorkspaceHeader(
    workspaceKey: String,
    label: String,
    taskCount: Int,
    collapsed: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    /** G69: the desktop's workspace kind (Local / Remote / Conversation); null = none. */
    workspaceKind: String? = null,
    color: com.zcode.android.domain.model.TaskGroupColor? = null,
    showKicker: Boolean = true,
    onEdit: (() -> Unit)? = null,
) {
    val actionWord = stringResource(if (collapsed) R.string.tasks_a11y_expand else R.string.tasks_a11y_collapse)
    val a11y = stringResource(R.string.tasks_group_a11y, label, taskCount, actionWord)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .padding(start = 16.dp, end = if (onEdit != null) 4.dp else 16.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .clickable(onClick = onToggle)
                .padding(vertical = 6.dp)
                .testTag("tasks_group_collapse_${workspaceKey.hashCode()}")
                .semantics(mergeDescendants = true) { contentDescription = a11y },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (color != null) {
                androidx.compose.foundation.layout.Box(
                    Modifier
                        .size(10.dp)
                        .background(groupColor(color), androidx.compose.foundation.shape.CircleShape)
                        .testTag("tasks_group_color_${workspaceKey.hashCode()}"),
                )
                Spacer(Modifier.width(8.dp))
            } else if (showKicker) {
                Text(
                    text = stringResource(R.string.tasks_workspace_kicker),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(10.dp))
            }
            Text(
                text = label,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Spacer(Modifier.width(8.dp))
            // G69: the desktop's per-workspace kind badge — the RAW wire value, uppercased
            // for the chip face (INV-1: display-only, never an identity; unknown kinds
            // render as-is rather than being guessed into a closed set).
            workspaceKind?.takeIf { it.isNotBlank() }?.let { kind ->
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = MaterialTheme.shapes.large,
                    modifier = Modifier.testTag("tasks_group_kind_${workspaceKey.hashCode()}"),
                ) {
                    Text(
                        text = kind.uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                    )
                }
                Spacer(Modifier.width(8.dp))
            }
            // GAP-14: the count badge survives collapsing — totals stay visible.
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = MaterialTheme.shapes.large,
                modifier = Modifier.testTag("tasks_group_count_${workspaceKey.hashCode()}"),
            ) {
                Text(
                    text = taskCount.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                )
            }
            Spacer(Modifier.weight(1f))
            Icon(
                imageVector = if (collapsed) Icons.Filled.ExpandMore else Icons.Filled.ExpandLess,
                contentDescription = null, // the merged header description carries the state
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        onEdit?.let { cb ->
            IconButton(
                onClick = cb,
                modifier = Modifier
                    .minTouchTarget()
                    .testTag("workspace_edit_${workspaceKey.hashCode()}"),
            ) {
                Icon(
                    Icons.Filled.Edit,
                    contentDescription = stringResource(R.string.workspace_edit_desc),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
fun TaskRow(
    task: Task,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * G13 (vc51): the sessions-index live activity ("Live" / "Needs you" / "Ended")
     * — the cross-session fact the wire pushes; null = no index fact for this task.
     */
    liveActivity: String? = null,
    /** Phase 4D (L6.3+J4): the lifecycle entry points (null = read-only context). */
    onDelete: (() -> Unit)? = null,
    onArchive: (() -> Unit)? = null,
    onRename: (() -> Unit)? = null,
    /** Phase 5A (A3.8–A3.10): pin / unread / resume / move-to-group (null = hidden). */
    onPin: (() -> Unit)? = null,
    onUnread: (() -> Unit)? = null,
    onResume: (() -> Unit)? = null,
    onMove: (() -> Unit)? = null,
    /** F-VC58-B: alias-resolved workspace name override (null = fall back to task.workspaceLabel). */
    displayWorkspaceLabel: String? = null,
    /** F-VC58-B: hide redundant workspace name when row sits inside a workspace section. */
    showWorkspaceInMeta: Boolean = true,
) {
    val rail = taskStatusRail(task.status)
    val label = taskStatusLabel(task.status)
    val glyph = taskStatusGlyph(task.status)
    val tone = taskStatusTone(task.status)
    val time = relativeTimeLabelLive(task.updatedAtMs)
    val wsLabel = if (showWorkspaceInMeta) {
        displayWorkspaceLabel ?: task.workspaceLabel ?: task.workspace.raw.substringAfterLast('/').ifBlank { null }
    } else {
        null
    }
    val meta = listOfNotNull(wsLabel, time).joinToString(" · ")
    // N-BD-5 (vc52 Phase 13): the bootstrap row's provider — the desktop's per-task
    // model chip. The RAW wire value (INV-1: display-only); null = no chip.
    val providerBadge = task.provider?.takeIf { it.isNotBlank() }
    val unreadA11y = stringResource(R.string.task_unread_a11y)
    val pinnedA11y = stringResource(R.string.task_pinned_a11y)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .clickable(role = Role.Button, onClick = onClick)
            .drawBehind { drawRect(rail, size = size.copy(width = railWidthPx())) }
            .padding(start = 16.dp + 3.dp, end = 16.dp, top = 12.dp, bottom = 12.dp)
            .testTag("task_row_${task.taskId}")
            .semantics(mergeDescendants = true) {
                // A3.8: unread/pinned are part of the merged description (never hue-only).
                val flags = listOfNotNull(if (task.isUnread) unreadA11y else null, if (task.pinned) pinnedA11y else null)
                contentDescription = "${task.title}, $label${if (meta.isBlank()) "" else ", $meta"}" +
                    (if (flags.isEmpty()) "" else ", " + flags.joinToString(", "))
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // A3.8: the unread dot (wire `unreadAt`) + the pin glyph — both also in the a11y text.
                if (task.isUnread) {
                    androidx.compose.foundation.layout.Box(
                        Modifier
                            .size(8.dp)
                            .background(MaterialTheme.colorScheme.primary, androidx.compose.foundation.shape.CircleShape)
                            .testTag("task_unread_${task.taskId}"),
                    )
                    Spacer(Modifier.width(6.dp))
                }
                if (task.pinned) {
                    Icon(
                        imageVector = Icons.Filled.PushPin,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(14.dp).testTag("task_pinned_${task.taskId}"),
                    )
                    Spacer(Modifier.width(4.dp))
                }
                if (liveActivity != null) {
                    Text(
                        text = liveActivity,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .testTag("task_live_${task.taskId}"),
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    text = task.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = if (task.isUnread) FontWeight.Bold else null,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                // N-BD-5: the provider chip rides the title row (the desktop's per-task
                // model chip); the raw value, weight-decorated so it never squeezes the
                // title (the G29 lesson).
                if (providerBadge != null) {
                    Spacer(Modifier.width(8.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = MaterialTheme.shapes.large,
                        modifier = Modifier.testTag("task_provider_${task.taskId}"),
                    ) {
                        Text(
                            text = providerBadge,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                        )
                    }
                }
            }
            // J4: the per-task change stats the wire always carried (+N −N on the row,
            // desktop taskList.changeStats) — decoded since Phase 2, never rendered.
            task.summary?.let { sum ->
                if (sum.files > 0) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "+${sum.additions} −${sum.deletions}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag("task_changes_${task.taskId}"),
                    )
                }
            }
            Spacer(Modifier.height(3.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = glyph,
                    contentDescription = null, // decorative; the merged row description carries the status
                    tint = toneColor(tone),
                    modifier = Modifier.size(14.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    color = toneColor(tone),
                )
                if (meta.isNotBlank()) {
                    Text(
                        text = "  ·  $meta",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        // Phase 4D (L6.3+J4) + VC61-T08: trailing lifecycle overflow ("⋯") — Delete /
        // Archive / Rename; the confirms live in the screen (desktop confirmDialog.* copy).
        if (onDelete != null || onArchive != null || onRename != null || onPin != null || onUnread != null || onResume != null || onMove != null) {
            var menuOpen by remember { androidx.compose.runtime.mutableStateOf(false) }
            androidx.compose.foundation.layout.Box {
                androidx.compose.material3.IconButton(
                    onClick = { menuOpen = true },
                    modifier = Modifier
                        .minTouchTarget()
                        .testTag("task_actions_${task.taskId}"),
                ) {
                    androidx.compose.material3.Icon(
                        imageVector = Icons.Filled.MoreVert,
                        contentDescription = stringResource(R.string.task_actions_desc),
                    )
                }
                androidx.compose.material3.DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    // Phase 5A (A3.8): pin / unread first — the two most-used management verbs.
                    onPin?.let { cb ->
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text(stringResource(if (task.pinned) R.string.task_unpin else R.string.task_pin)) },
                            onClick = { menuOpen = false; cb() },
                            modifier = Modifier.testTag("task_menu_pin_${task.taskId}"),
                        )
                    }
                    onUnread?.let { cb ->
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text(stringResource(if (task.isUnread) R.string.task_mark_read else R.string.task_mark_unread)) },
                            onClick = { menuOpen = false; cb() },
                            modifier = Modifier.testTag("task_menu_unread_${task.taskId}"),
                        )
                    }
                    // A3.10: resume a FINISHED task's session (idle/completed/error — never a running one).
                    if (onResume != null && task.status != com.zcode.android.domain.model.TaskStatus.RUNNING && task.status != com.zcode.android.domain.model.TaskStatus.WAITING) {
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text(stringResource(R.string.task_resume)) },
                            onClick = { menuOpen = false; onResume() },
                            modifier = Modifier.testTag("task_menu_resume_${task.taskId}"),
                        )
                    }
                    // A3.9: move-to-group (pinned tasks are refused by the host — hidden here).
                    if (onMove != null && !task.pinned) {
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text(stringResource(R.string.task_move_to_group)) },
                            onClick = { menuOpen = false; onMove() },
                            modifier = Modifier.testTag("task_menu_move_${task.taskId}"),
                        )
                    }
                    onRename?.let { cb ->
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text(stringResource(R.string.task_rename_confirm)) },
                            onClick = { menuOpen = false; cb() },
                            modifier = Modifier.testTag("task_menu_rename_${task.taskId}"),
                        )
                    }
                    onArchive?.let { cb ->
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text(stringResource(R.string.task_archive_confirm)) },
                            onClick = { menuOpen = false; cb() },
                            modifier = Modifier.testTag("task_menu_archive_${task.taskId}"),
                        )
                    }
                    onDelete?.let { cb ->
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text(stringResource(R.string.task_delete_confirm)) },
                            onClick = { menuOpen = false; cb() },
                            modifier = Modifier.testTag("task_menu_delete_${task.taskId}"),
                        )
                    }
                }
            }
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.railWidthPx(): Float = 3.dp.toPx()

/**
 * G62 (vc52 Phase 13): the keep-awake hint shows in the offline/degraded family
 * (RECONNECTING / DEGRADED / FAILED — the §14.4.2 stale phases) and NOWHERE else:
 * a connected session has a live desktop (not asleep); UNPAIRED/PAIRING have no
 * desktop relationship yet; CONNECTING/AUTHENTICATING are in flight, not lost.
 */
fun keepAwakeHintVisibleFor(phase: com.zcode.android.domain.state.ConnectionPhase): Boolean =
    phase == com.zcode.android.domain.state.ConnectionPhase.RECONNECTING ||
        phase == com.zcode.android.domain.state.ConnectionPhase.DEGRADED ||
        phase == com.zcode.android.domain.state.ConnectionPhase.FAILED

@Composable
private fun HorizontalHairline() {
    Box(
        Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(MaterialTheme.colorScheme.outlineVariant),
    )
}

/** Empty state per ui-ux 04: short copy, next step, no fake create-task FAB (§2.2 N7). */
@Composable
fun EmptyTasksContent(modifier: Modifier = Modifier, onRefresh: () -> Unit = {}) {
    EmptyState(
        title = stringResource(R.string.tasks_empty_title),
        message = stringResource(R.string.tasks_empty_body),
        modifier = modifier.testTag("tasks_empty"),
        action = {
            TextButton(onClick = onRefresh) {
                Text(stringResource(com.zcode.android.core.ui.R.string.action_refresh))
            }
        },
    )
}

