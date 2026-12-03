package com.zcode.android.features.conversation.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FormatListNumbered
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import com.zcode.android.core.ui.components.rememberReducedMotion
import com.zcode.android.features.conversation.GeneratedArtifactPreview
import com.zcode.android.features.conversation.R
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.zcode.android.core.ui.components.AttentionStrip
import com.zcode.android.core.ui.components.connectionPhaseLabel
import com.zcode.android.core.ui.components.SkeletonBar
import com.zcode.android.core.ui.components.StatusTone
import com.zcode.android.domain.model.ConversationRow
import com.zcode.android.domain.model.GoalState
import com.zcode.android.domain.state.ConnectionPhase
import com.zcode.android.domain.state.TaskStateMachine
import com.zcode.android.features.conversation.ConversationUiState
import com.zcode.android.features.conversation.port.ConversationPort
import com.zcode.android.features.conversation.sessionBarStatusLabelRes
import com.zcode.android.features.conversation.turnKindLabelRes
import kotlinx.coroutines.launch
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import com.zcode.android.core.ui.components.ZCodeMotion
import com.zcode.android.core.ui.components.rememberArrivalTracker
import com.zcode.android.core.ui.components.rememberMotionSpec
import com.zcode.android.core.ui.components.streamIn
import com.zcode.android.core.ui.components.ZCodeTopBar
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import com.zcode.android.core.ui.components.errorUserMessage
import com.zcode.android.core.ui.components.readerWidth
import com.zcode.android.core.ui.components.ZCodeChip
import com.zcode.android.core.ui.components.SectionBoundary

/**
 * Conversation surface (§43.2-6.3/6.4 + Phase 7 write path; ui-ux 06/07/09/10/12).
 * Tail-first render, `rowsRange` scroll-back with page-edge prefetch, stream-follow
 * anchoring with jump-to-latest + unread count, mandatory state strips (INV-11),
 * and the Phase 7 write surface: pinned approval/user-input cards (G2a "approval
 * first"), queue strip, and the §17.4/§17.6 composer.
 */
@Composable
fun ConversationScreen(
    state: ConversationUiState,
    phase: ConnectionPhase,
    onBack: () -> Unit,
    onLoadOlder: (Long, (Int) -> Unit) -> Unit,
    onDismissHistoryNotice: () -> Unit,
    onRetryOlder: (Long) -> Unit,
    onDraftChange: (String) -> Unit,
    /** G49+G50: the send trio — disposition, one-shot delivery override, CAS queue ids. */
    onSend: (heldQueueDisposition: String?, requestedDelivery: String?, expectedHeldQueueItemIds: List<String>?) -> Unit,
    /** F-P20-A: the disposition dialog was dismissed without answering (drop a staged sheet goal). */
    onHeldQueueDismissed: () -> Unit = {},
    onStop: () -> Unit,
    onRetrySend: (commandId: String) -> Unit,
    onDismissSendNotice: () -> Unit,
    onAnswer: (String, String, String?, Boolean) -> Unit,
    onSendQueuedNow: (queueItemId: String) -> Unit,
    onEditQueueItem: (queueItemId: String, newText: String) -> Unit,
    modifier: Modifier = Modifier,
    onAnswerQuestions: (String, Map<String, List<String>>) -> Unit = { _, _ -> },
    /** A3.14 (Phase 5B): decline the elicitation (resolveInteraction action=decline). */
    onDeclineQuestions: (String) -> Unit = {},
    // ---- GAP-A1 (vc51, ADR-024): the hook-trust review card — first UI callers of
    // trustHooks / revokeHooks / toggleHookItem / grantHookTrust.
    onHookTrust: (com.zcode.android.domain.model.WorkspaceHookReview, List<String>) -> Unit = { _, _ -> },
    onHookRevoke: (com.zcode.android.domain.model.WorkspaceHookReview, List<String>) -> Unit = { _, _ -> },
    onHookToggle: (com.zcode.android.domain.model.WorkspaceHookReview, String, Boolean) -> Unit = { _, _, _ -> },
    onHookGrant: (com.zcode.android.domain.model.WorkspaceHookReview) -> Unit = {},
    // ---- Phase 9 (§43.2-9): advanced read-only surfaces + model switch ----
    onOpenFiles: () -> Unit = {},
    onOpenGit: () -> Unit = {},
    onOpenTerminal: () -> Unit = {},
    onSwitchMode: (String) -> Unit = {},
    onSwitchModel: (provider: String, model: String, thought: String) -> Unit = { _, _, _ -> },
    /**
     * G66 (vc52 Phase 13): "Report issue" on the typed error card — the app layer
     * navigates to the feedback form and prefills it with the error. Null = the
     * affordance hides (never a dead button).
     */
    onReportIssue: ((String) -> Unit)? = null,
    modelOptionsProvider: suspend () -> List<com.zcode.android.domain.model.ModelProviderOption> = { emptyList() },
    turnChangesProvider: suspend (rowId: Long, entityId: String) -> ConversationPort.TurnChangesResult =
        { _, _ -> ConversationPort.TurnChangesResult(null, "unavailable") },
    onUploadAttachment: suspend (fileName: String, mime: String, bytes: ByteArray) -> ConversationPort.UploadResult =
        { _, _, _ -> ConversationPort.UploadResult.Failed("attachments unavailable") },
    onRemoveAttachment: (uploadId: String) -> Unit = {},
    onRetryAttachment: (uploadId: String) -> Unit = {},
    // ---- Phase 2 (§11.4, GAP-10): message edit ----
    onEditUserQuery: (rowId: Long, entityId: String, newText: String) -> Unit = { _, _, _ -> },
    // ---- Phase 3C/3D: tool-output slice, session strip, attachment previews ----
    toolOutputProvider: (suspend (ConversationRow.ToolCall) -> String?)? = null,
    sessionStatusProvider: suspend () -> com.zcode.android.domain.model.GitSummary? = { null },
    /**
     * F-VC59-A: the loader now RECEIVES the owning row's identity (rowId + wire entityId)
     * — Desktop 3.18.1's conversation-scoped attachment reads require the `target` +
     * `attachmentIndex` pair, which only the row can supply.
     */
    loadAttachment: (suspend (ConversationRow.UserInput.AttachmentMeta, rowId: Long, entityId: String?) -> ByteArray?)? = null,
    /** G28 (vc51 Phase 4D): tap-to-zoom on inbound image thumbnails. */
    onOpenAttachment: ((ConversationRow.UserInput.AttachmentMeta) -> Unit)? = null,
    /** G28: PDF/video chips hand off to an external viewer (row identity carried for the target pair). */
    onOpenAttachmentExternally: ((ConversationRow.UserInput.AttachmentMeta, rowId: Long, entityId: String?) -> Unit)? = null,
    // ---- Phase 4A (E3.2+I1+N5): flag-gated row actions over the proven wire ----
    onRetryTurn: (rowId: Long, entityId: String) -> Unit = { _, _ -> },
    onForkAssistant: (rowId: Long, entityId: String) -> Unit = { _, _ -> },
    onApplyFileRewind: (rowId: Long, entityId: String) -> Unit = { _, _ -> },
    onAssistantFeedback: (rowId: Long, entityId: String, feedback: String?) -> Unit = { _, _, _ -> },
    /** I2.4 (Phase 6A): retry a failed context compaction (`/compact` over the same path). */
    onRetryCompaction: () -> Unit = {},
    /** I2.8 (Phase 6A): open a generated artifact externally (ref + mime). */
    onOpenArtifact: (ref: String, mime: String) -> Unit = { _, _ -> },
    /** L7 (Phase 6C): a timeline-section crash reaches diagnostics (the boundary seam). */
    onSectionCrash: (Throwable) -> Unit = {},
    /** A3.11 (Phase 5B): the rewind preview loader (null = the copy-only confirm). */
    rewindPreviewProvider: (suspend (rowId: Long, entityId: String) -> com.zcode.android.domain.model.RewindPreview?)? = null,
    /** A3.16 (Phase 5C): share the transcript via the Android system sheet. */
    onShareTranscript: () -> Unit = {},
    /** Phase 4C (C2): the "/" menu opened — fetch the skills/agents/custom-command extras. */
    onSlashMenuOpen: () -> Unit = {},
    /** Phase 4C (A3.4): the effort switch (setThoughtLevel). */
    onSetThoughtLevel: (String) -> Unit = {},
    /** Phase 4C (C7): the @-mention workspace file search. */
    fileSearchProvider: suspend (query: String, refresh: Boolean) -> List<String> = { _, _ -> emptyList() },
    /** N-BK-1(a) (vc52 Phase 12): open the subagent's CHILD session (long-press a row). */
    onOpenSubagentChildSession: (String) -> Unit = {},
    /** G65 (vc52 Phase 12): the non-file mention categories (sessions/skills/plugins/agents). */
    mentionCategoriesProvider: (suspend (category: String, query: String) -> List<com.zcode.android.features.conversation.ui.MentionOption>)? = null,
    // ---- Phase 5A (A3.3): workflow runs panel + run sheet ----
    workflowRuns: List<com.zcode.android.domain.model.WorkflowRunSummary>? = null,
    openWorkflowRun: com.zcode.android.features.conversation.ConversationViewModel.OpenWorkflowRun? = null,
    /** G51 (vc52 Phase 11): the open run's delta-assembled step graph (null = no deltas). */
    openRunGraph: com.zcode.android.domain.model.WorkflowRunGraph? = null,
    onOpenWorkflowRun: (com.zcode.android.domain.model.WorkflowRunSummary) -> Unit = {},
    onCloseWorkflowRun: () -> Unit = {},
    onLoadMoreRunEvents: () -> Unit = {},
    // ---- G3 (vc51): the run sheet's Resume + amend actions ----
    onResumeWorkflowRun: (com.zcode.android.domain.model.WorkflowRunSummary) -> Unit = {},
    onAmendWorkflowRun: (com.zcode.android.domain.model.WorkflowRunSummary, String?, Int?) -> Unit = { _, _, _ -> },
    // ---- I1 queue (Phase 5A): reorder · auto-drain · follow-up mode ----
    onMoveQueueItem: ((queueItemId: String, delta: Int) -> Unit)? = null,
    onSetAutoDrain: ((Boolean) -> Unit)? = null,
    onSetFollowupMode: ((String) -> Unit)? = null,
    // ---- G4 (vc51): queue delete + the default interaction-behavior seed ----
    onDeleteQueueItem: ((queueItemId: String) -> Unit)? = null,
    /** G4/AC6: the local default (settings.zcodeInteractionBehavior) — seeds the chips while the wire's followupMode is unset. */
    defaultFollowupMode: String? = null,
    /** G60 (vc52 Phase 12): the per-task token usage read for the context sheet. */
    taskUsageProvider: (suspend () -> com.zcode.android.domain.model.TaskTokenUsage?)? = null,
    /** G92 (pass-0 Phase 10): the workspace config options for the context sheet. */
    configOptions: List<com.zcode.android.features.conversation.port.ConversationPort.ConfigOptionView> = emptyList(),
    // ---- Phase 5B (A3.12 + A3.13): plans viewer + trajectory/search ----
    plans: List<com.zcode.android.domain.model.ConversationPlan>? = null,
    showTrajectory: Boolean = false,
    trajectory: com.zcode.android.domain.model.TrajectoryResult? = null,
    trajectoryLoading: Boolean = false,
    trajectorySearchResults: List<com.zcode.android.features.conversation.ConversationViewModel.SessionSearchResult>? = null,
    trajectoryQuery: String = "",
    onTrajectoryQueryChange: (String) -> Unit = {},
    onOpenTrajectory: () -> Unit = {},
    onCloseTrajectory: () -> Unit = {},
    // ---- G12 (vc51): the pending-command recovery banner ----
    pendingRecovery: List<ConversationPort.RecoverableCommand> = emptyList(),
    onReplayPendingCommands: () -> Unit = {},
    // ---- G15 (vc51): the background-work indicator + read-only output viewer ----
    backgroundOutputProvider: (suspend (workId: String) -> Any?)? = null,
    onCancelBackgroundWork: (workId: String) -> Unit = {},
    // ---- G26 (vc51): the goal affordances on the context sheet ----
    /** F-P20-A: the sheet's gated goal send — the answered held-queue trio rides. */
    onSetGoal: (objective: String, heldQueueDisposition: String?, expectedHeldQueueItemIds: List<String>?) -> Unit = { _, _, _ -> },
    onPauseGoal: () -> Unit = {},
    onResumeGoal: () -> Unit = {},
    // ---- G6 (vc51): the interaction snooze (null = the card hides the affordance) ----
    onSnoozeInteraction: ((interactionId: String) -> Unit)? = null,
    // ---- G7+G8 (vc51): the row-selection actions ----
    onSideSessionRow: ((text: String) -> Unit)? = null,
    onShareSelectionRow: ((text: String) -> Unit)? = null,
    // ---- G9 (vc51): the shared-context chip's discard ----
    onDiscardSharedContext: () -> Unit = {},
    // ---- G10 (vc51): the suggested-prompt rotation (advances per pane open) ----
    promptCursor: Int = 0,
    onPrefillDraft: (String) -> Unit = {},
    // ---- G11 (vc51): the in-conversation quota banner ----
    quotaBanner: com.zcode.android.domain.model.StartPlanQuotaBuckets.Verdict? = null,
    onOpenQuotaScreen: () -> Unit = {},
    onDismissQuotaBanner: () -> Unit = {},
    // ---- G36 (vc51): the presentation mode (office gates tool-detail rendering) ----
    officeMode: Boolean = false,
) {
    val rowActions = remember(onRetryTurn, onForkAssistant, onApplyFileRewind, onAssistantFeedback, onRetryCompaction, onOpenArtifact) {
        RowActionCallbacks(onRetryTurn, onForkAssistant, onApplyFileRewind, onAssistantFeedback, onRetryCompaction, onOpenArtifact)
    }
    // G66 (vc52 Phase 13): the error card's Switch-model raises a request the
    // Header consumes (expanding the config chips — the picker lives behind the
    // model chip). A counter (not a boolean): a second request re-expands.
    var switchModelRequests by androidx.compose.runtime.saveable.rememberSaveable {
        androidx.compose.runtime.mutableStateOf(0)
    }
    // C6-BackHandler: back with an unsent draft raises a confirm (the promised
    // Phase-7 draft guard). The draft is Room-backed — the guard is the CONFIRMATION
    // UX only; "Leave" just proceeds. Empty draft passes straight through.
    var confirmLeave by remember { mutableStateOf(false) }
    val attemptBack = {
        if (state.draft.isNotBlank()) confirmLeave = true else onBack()
        Unit
    }
    androidx.activity.compose.BackHandler(enabled = state.draft.isNotBlank()) { confirmLeave = true }
    if (confirmLeave) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmLeave = false },
            modifier = Modifier.testTag("conversation_leave_confirm"),
            title = { Text(stringResource(R.string.conv_leave_title)) },
            text = { Text(stringResource(R.string.conv_leave_body)) },
            confirmButton = {
                TextButton(
                    onClick = { confirmLeave = false; onBack() },
                    modifier = Modifier.testTag("conversation_leave_discard"),
                ) { Text(stringResource(R.string.conv_leave_discard)) }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmLeave = false },
                    modifier = Modifier.testTag("conversation_leave_keep"),
                ) { Text(stringResource(R.string.conv_leave_keep)) }
            },
        )
    }
    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        // U2 (verification pass 2, 2026-10-21): the ONE header lives in the topBar slot —
        // its contract (the M3 TopAppBar insets own the status bar). Hosted inside the
        // content column it sat UNDER `padding(inner)`, which already carries the
        // status-bar inset: the header floated a whole status bar (~53dp on a cutout
        // device) below where every other screen's title sits.
        topBar = {
            // F-VC59-B (vc59 field round — "it says 'con…'"): the connection/task status
            // moved INTO the top bar's subtitle where it owns the full title width — the
            // old slot split the row against the config chip (≤200dp) + Context + Find,
            // leaving the status ~20dp ("Connected" → "con…"). The grammar (dot/spinner
            // + label) is preserved via `subtitleProgress`; the session bar below is now
            // chips-only (~44dp — the timeline gains the difference).
            ZCodeTopBar(
                // N-BM-2 (pass-0 Phase 5): the unscripted child carries its session's
                // identity — the task title wins when the session has one.
                title = state.task?.title
                    ?: state.unscriptedTitle
                    ?: stringResource(R.string.conv_default_title),
                subtitle = listOfNotNull(
                    connectionPhaseLabel(phase),
                    sessionBarStatusLabelRes(
                        state.taskState,
                        state.sessionState?.control?.phase,
                    )?.let { stringResource(it) },
                    turnKindLabelRes(
                        state.sessionState?.control?.activeWorks?.firstOrNull()?.kind,
                    )?.let { stringResource(it) },
                ).joinToString(" · "),
                subtitleTestTag = "conversation_status_line",
                subtitleProgress = phase == ConnectionPhase.RECOVERING ||
                    phase == ConnectionPhase.RECONNECTING ||
                    phase == ConnectionPhase.CONNECTING ||
                    phase == ConnectionPhase.AUTHENTICATING ||
                    phase == ConnectionPhase.PAIRING,
                onBack = attemptBack,
                backTestTag = "conversation_back",
                titleTestTag = "conversation_title",
            )
        },
    ) { inner ->
        // U1/U8: the budgets below derive from the REAL available height (inside the
        // IME padding, so they shrink while typing) — never from the window size.
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .padding(inner)
                // F-33-D (pass 33): CONSUME the insets `.padding(inner)` just applied —
                // without this the nav-bar inset is applied TWICE once the IME is up
                // (imePadding re-applies the un-consumed nav bottom on top of the IME:
                // the measured 145px/60px dead band that pushed the Send button out of
                // paint under the armed pinned stack).
                .consumeWindowInsets(inner)
                // FIELD (2026-10-01, vc21 device): edge-to-edge draws the IME as an
                // overlay — without imePadding the keyboard covered the pinned
                // composer entirely ("typing but nothing shows up": the field was
                // UNDER the keyboard).
                .imePadding(),
        ) {
        val available = maxHeight
        Column(Modifier.fillMaxSize()) {
            // GAP-A1: a pending hook-trust review blocks the session exactly like an
            // approval/question — the pinned plane must open for it (the card lives there).
            val blocked = state.pendingPermissions.isNotEmpty() || state.pendingUserInputs.isNotEmpty() ||
                state.pendingHookReviews.isNotEmpty()
            // G5 (vc51): find-in-conversation — the desktop's useConversationTimelineFind plane.
            var findOpen by remember { mutableStateOf(false) }
            var findQuery by remember { mutableStateOf("") }
            var findActive by remember { mutableIntStateOf(0) }
            val findMatches = remember(state.rows, findQuery) { buildConversationFindIndex(state.rows, findQuery) }
            val findActiveRowId = findMatches.getOrNull(findActive.coerceIn(0, (findMatches.size - 1).coerceAtLeast(0)))?.rowId
            Header(
                state = state,
                blocked = blocked,
                findOpen = findOpen,
                onToggleFind = { findOpen = !findOpen; if (!findOpen) { findQuery = ""; findActive = 0 } },
                available = available,
                onOpenFiles = onOpenFiles,
                onOpenGit = onOpenGit,
                onOpenTerminal = onOpenTerminal,
                onSwitchMode = onSwitchMode,
                onSwitchModel = onSwitchModel,
                // G66: the error card's switch-model request count (a rise expands the chips).
                switchModelRequests = switchModelRequests,
                modelOptionsProvider = modelOptionsProvider,
                sessionStatusProvider = sessionStatusProvider,
                onSetThoughtLevel = onSetThoughtLevel,
                workflowRuns = workflowRuns,
                plans = plans,
                onOpenTrajectory = onOpenTrajectory,
                onOpenWorkflowRun = onOpenWorkflowRun,
                onShareTranscript = onShareTranscript,
                onSetGoal = onSetGoal,
                onPauseGoal = onPauseGoal,
                onResumeGoal = onResumeGoal,
                defaultFollowupMode = defaultFollowupMode,
                onSetFollowupMode = onSetFollowupMode,
                taskUsageProvider = taskUsageProvider,
                configOptions = configOptions,
                onOpenSubagentChildSession = onOpenSubagentChildSession,
            )
            // G5: the find bar — query + match count + prev/next jump + close.
            if (findOpen) {
                FindBar(
                    query = findQuery,
                    count = findMatches.size,
                    active = if (findMatches.isEmpty()) 0 else findActive.coerceIn(0, findMatches.size - 1),
                    onQueryChange = { findQuery = it; findActive = 0 },
                    onPrevious = { if (findMatches.isNotEmpty()) findActive = (findActive - 1 + findMatches.size) % findMatches.size },
                    onNext = { if (findMatches.isNotEmpty()) findActive = (findActive + 1) % findMatches.size },
                    onClose = { findOpen = false; findQuery = ""; findActive = 0 },
                )
            }
            // A3.3: the run detail sheet (an overlay — position in the tree is immaterial).
            openWorkflowRun?.let { open ->
                WorkflowRunSheet(
                    open,
                    onDismiss = onCloseWorkflowRun,
                    onLoadMore = onLoadMoreRunEvents,
                    onResume = onResumeWorkflowRun,
                    onAmendSettings = onAmendWorkflowRun,
                    onOpenArtifact = onOpenArtifact,
                    graph = openRunGraph,
                )
            }
            // A3.13: the trajectory sheet (search field + the model-call timeline).
            if (showTrajectory) {
                TrajectorySheet(
                    trajectory = trajectory,
                    loading = trajectoryLoading,
                    searchResults = trajectorySearchResults,
                    query = trajectoryQuery,
                    onQueryChange = onTrajectoryQueryChange,
                    onDismiss = onCloseTrajectory,
                )
            }
            // Phase 9.1: the per-turn diff viewer (opened from a turnHeader's summary).
            var diffTurn by remember { mutableStateOf<ConversationRow.TurnHeader?>(null) }
            // Phase 2 (§11.4, GAP-10): the message-edit sheet (long-press → Edit).
            var editingRow by remember { mutableStateOf<ConversationRow.UserInput?>(null) }
            editingRow?.let { row ->
                EditUserQueryDialog(
                    initialText = row.text,
                    onConfirm = { newText ->
                        onEditUserQuery(row.rowId, row.base.entityId ?: row.turnId, newText)
                        editingRow = null
                    },
                    onDismiss = { editingRow = null },
                )
            }
            diffTurn?.let { turn ->
                TurnDiffDialog(
                    turnLabel = stringResource(R.string.conv_turn_label, turn.rowId),
                    rowId = turn.rowId,
                    entityId = turn.base.entityId ?: turn.turnId,
                    provider = turnChangesProvider,
                    onDismiss = { diffTurn = null },
                )
            }
            // §20.2 "approval first": the open interaction cards are PINNED above the
            // timeline (the agent is blocked until answered — G2a ≤ 3 interactions).
            // B2.12: they are NEVER inside the strip budget.
            // U8 (verification pass 2, 2026-10-21): the pinned stack is BUDGETED too — a
            // multi-question card is taller than half a phone; unbounded it pushed its own
            // Submit/Decline, the timeline and the composer off-screen (unanswerable). Up
            // to PINNED_BUDGET_FRACTION of the window, scrolling inside; the header's
            // context panels yield their room while a card is open (approval first).
            // T3 (verification pass 4): SHORT-HEIGHT windows (landscape phones
            // ≈ 250-350dp of content) invert the priority. There the FIXED chrome
            // (header intrinsics + intrinsic composer) alone can consume the window:
            // the budgeted card still starved the weighted timeline to ZERO and the
            // composer clipped. Short-height mode yields the card's minimum FIRST —
            // it keeps a scrollable sliver (answer controls stay reachable inside its
            // own scroll) while the composer keeps its intrinsic size and the
            // timeline keeps a real 48dp floor (the measured-geometry maximum).
            // (A16: declared above the `blocked` branch — the strip stack's own cap
            // subtracts what the pinned plane is already taking.)
            val pinnedBudget =
                if (available < SHORT_HEIGHT_THRESHOLD) {
                    (available - SHORT_HEIGHT_RESERVE).coerceAtLeast(SHORT_HEIGHT_CARD_MIN)
                } else {
                    maxOf(available * PINNED_BUDGET_FRACTION, available - PINNED_RESERVE)
                }
            if (blocked) {
                // Everything the chrome, the composer and the timeline floor do not need,
                // and never less than a screen share — Allow/Submit stay on screen on a
                // phone; a taller card scrolls inside.
                // N-BG-1/D4 (vc52 Phase 9): the pinned plane is a BOUNDED LAZY column —
                // each card is measured with the full budget as its own cap, so the
                // question/hook cards scroll THEIR OWN answer body with the submit row
                // pinned at the card's bottom edge (the first swipes over the card used
                // to scroll the whole pinned STACK instead — the gesture boundary was
                // invisible and usually wrong; N-BF-3's submit sat three inner scrolls
                // deep). Multiple cards overflow between items (a Lazy item is always
                // measured with the viewport cap — no zero-share starvation).
                androidx.compose.foundation.lazy.LazyColumn(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = pinnedBudget)
                        .testTag("conv_pinned_budget"),
                ) {
                    // F-P3-A (pass-0 Phase 2; 12+ ledger stamps): a LazyColumn measures
                    // its items with UNBOUNDED main-axis constraints EVEN WHEN the lazy
                    // column itself is capped — so a card's internal
                    // weight(1f, fill=false) body (the question/answer body, the hook
                    // item list) resolved to ZERO height whenever the CARD was not
                    // itself bounded (the pass-44 live face: "summary → disabled trust
                    // area", the answer leg gated). The WEIGHTED-BODY cards get the
                    // per-card cap: the card's root Column gains real constraints, the
                    // body resolves and scrolls ITS OWN viewport, and the answer row
                    // stays at the card's bottom edge (the N-BG-1/D4 contract, true at
                    // every pinned-child count; multiple cards still overflow between
                    // items). The APPROVAL card carries NO weighted body — its option
                    // rows are its content (the pass-12 variance receipt: "the
                    // approval card rendered FULL body on re-entry") — and capping it
                    // CLIPS those rows below the fold (the injected deny tap dies on
                    // clipped coordinates, ConversationWriteUiTest). The pinned
                    // LazyColumn's own heightIn still bounds the whole stack.
                    fun boundedCardModifier() = Modifier
                        .fillMaxWidth()
                        .heightIn(max = pinnedBudget)
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                    fun cardModifier() = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                    items(state.pendingPermissions, key = { "perm-" + it.interactionId }) { interaction ->
                        ApprovalCard(
                            interaction = interaction,
                            busy = interaction.interactionId in state.busyInteractions,
                            onAnswer = { optionId, freeText ->
                                onAnswer(interaction.interactionId, optionId, freeText, false)
                            },
                            modifier = cardModifier(),
                            onSnooze = onSnoozeInteraction?.let { cb -> { cb(interaction.interactionId) } },
                        )
                    }
                    items(state.pendingUserInputs, key = { "ui-" + it.interactionId }) { interaction ->
                        UserInputCard(
                            interaction = interaction,
                            busy = interaction.interactionId in state.busyInteractions,
                            onAnswer = { optionId, freeText ->
                                onAnswer(interaction.interactionId, optionId, freeText, true)
                            },
                            onAnswerQuestions = { answers ->
                                onAnswerQuestions(interaction.interactionId, answers)
                            },
                            onDecline = { onDeclineQuestions(interaction.interactionId) },
                            modifier = boundedCardModifier(),
                            onSnooze = onSnoozeInteraction?.let { cb -> { cb(interaction.interactionId) } },
                        )
                    }
                    // GAP-A1 (vc51, ADR-024): hook-trust reviews render in the pinned
                    // card plane — a session blocking on hook trust has a phone remedy.
                    items(state.pendingHookReviews, key = { "hook-" + it.interactionId }) { interaction ->
                        val hook = interaction.hookReview ?: return@items
                        HookTrustReviewCard(
                            hook = hook,
                            busy = interaction.interactionId in state.busyInteractions,
                            onTrustSelected = { ids -> onHookTrust(hook, ids) },
                            onRevoke = { ids -> onHookRevoke(hook, ids) },
                            onToggleItem = { id, enabled -> onHookToggle(hook, id, enabled) },
                            onGrantPersistent = { onHookGrant(hook) },
                            modifier = boundedCardModifier(),
                        )
                    }
                }
            }
            // B2.12: the status-strip stack is BUDGETED (§15-S1/S9 mockups) — an
            // unbounded stack in this non-scrollable column squeezed the timeline.
            // GAP-A16 (pass 13): the stack's HEIGHT is budgeted too — a multi-row
            // queue strip alone consumed the window, starved the weighted timeline
            // to zero and pushed the composer behind the IME (typing blind). The
            // cap reserves the measured fixed chrome (the T3 SHORT_HEIGHT_RESERVE:
            // one-row session bar + intrinsic composer + 48dp timeline floor)
            // minus what the pinned plane is already taking; the overflow scrolls
            // inside the stack instead of eating the composer. F-P6-B: the cap also
            // reserves the EXPLICIT timeline floor — the strip otherwise keeps the
            // entire remainder and the armed stack renders zero conversation rows.
            val stripMaxHeight =
                (available - (if (blocked) pinnedBudget else 0.dp) - SHORT_HEIGHT_RESERVE - TIMELINE_FLOOR)
                    .coerceAtLeast(CONVERSATION_STRIP_FLOOR)
            StripBudget(
                strips = buildList {
                    if (state.stale) {
                        add {
                            AttentionStrip(
                                title = stringResource(R.string.conv_stale_title),
                                tone = StatusTone.WAITING,
                                modifier = Modifier.testTag("conversation_stale_strip"),
                            )
                        }
                    }
                    // U8: the attention strip is for a WAITING task whose card could not be
                    // pinned — under a pinned card it only repeats the card and steals its room.
                    if (!blocked && (
                            state.taskState == TaskStateMachine.State.WAITING_FOR_PERMISSION ||
                                state.taskState == TaskStateMachine.State.WAITING_FOR_USER
                            )
                    ) {
                        add {
                            AttentionStrip(
                                title = stringResource(R.string.conv_attention_title),
                                message = stringResource(R.string.conv_attention_body),
                                tone = StatusTone.WAITING,
                                modifier = Modifier.testTag("conversation_attention_strip"),
                            )
                        }
                    }
                    // §7.5 queue display + edit (sendQueuedNow / editQueueItem, CAS upstream).
                    state.sessionState?.queue?.let { queue ->
                        add {
                            QueueStrip(
                                queue = queue,
                                busy = false,
                                onSendNow = onSendQueuedNow,
                                onEdit = onEditQueueItem,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                                onMove = onMoveQueueItem,
                                onSetAutoDrain = onSetAutoDrain,
                                // G4/AC6: the wire's followupMode is the truth; the local default
                                // seeds the chips while the desktop hasn't declared one.
                                followupMode = state.sessionState?.config?.followupMode ?: defaultFollowupMode,
                                onSetFollowupMode = onSetFollowupMode,
                                onDelete = onDeleteQueueItem,
                            )
                        }
                    }
                    // §19.4 FIELD (2026-09-30, vc11): the desktop truncates the initial
                    // snapshot to a tail window — make the remaining history DISCOVERABLE
                    // and tappable (pages of PAGE_MAX_ROWS; no hardcoded total).
                    // F-P35-A: the affordance's FACES live here too — the tap affordance is
                    // tail-anchored in spirit (the user taps it wherever they are), so a
                    // fault face that rendered as a lazy-list item at index 0/1 gave the
                    // user at the tail ZERO visible feedback (receipted: the screen
                    // unchanged at the tap point until ~60 gap-drags reached the top).
                    // Loading + fault + affordance share the pinned strip geometry.
                    if (state.loadOlderError != null && state.rows.isNotEmpty()) {
                        add {
                            AttentionStrip(
                                title = stringResource(R.string.conv_load_older_error),
                                message = errorUserMessage(state.loadOlderError),
                                tone = StatusTone.ERROR,
                                actionLabel = stringResource(com.zcode.android.core.ui.R.string.action_retry),
                                onAction = { state.rows.firstOrNull()?.let { onRetryOlder(it.rowId) } },
                                modifier = Modifier.testTag("conversation_older_error_strip"),
                            )
                        }
                    } else if (state.loadingOlder && state.rows.isNotEmpty()) {
                        add {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("conversation_older_loading_strip"),
                            ) {
                                Text(
                                    text = stringResource(R.string.conv_loading_older),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                )
                            }
                        }
                    } else if (state.hasMoreHistory && state.rows.isNotEmpty()) {
                        add {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("conversation_load_older_strip")
                                    .clickable { onLoadOlder(state.rows.first().rowId) { /* page fetched; list updates via the store */ } },
                            ) {
                                Text(
                                    text = stringResource(R.string.conv_load_earlier) +
                                        (state.totalRows?.let { total -> stringResource(R.string.conv_showing_latest_of, state.rows.size, total) } ?: ""),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                )
                            }
                        }
                    }
                    if (state.historyChanged) {
                        add {
                            AttentionStrip(
                                title = stringResource(R.string.conv_history_changed),
                                tone = StatusTone.INFO,
                                actionLabel = stringResource(R.string.action_dismiss),
                                onAction = onDismissHistoryNotice,
                                modifier = Modifier.testTag("conversation_history_strip"),
                            )
                        }
                    }
                },
                modifier = Modifier.padding(horizontal = 0.dp),
                maxHeight = stripMaxHeight,
            )
            when {
                state.loading && state.rows.isEmpty() -> LoadingBody()
                state.empty -> EmptyBody(
                    onPrefill = onPrefillDraft,
                    promptCursor = promptCursor,
                )
                else -> TimelineBody(
                    state = state,
                    onLoadOlder = onLoadOlder,
                    onRetryOlder = onRetryOlder,
                    onOpenTurnChanges = { diffTurn = it },
                    onEditRow = { row -> editingRow = row },
                    onSideSession = onSideSessionRow,
                    onShareSelection = onShareSelectionRow,
                    officeMode = officeMode,
                    findQuery = findQuery.takeIf { findOpen && it.isNotBlank() },
                    findActiveRowId = findActiveRowId.takeIf { findOpen },
                    toolOutputProvider = toolOutputProvider,
                    rowActions = rowActions,
                    rewindPreviewProvider = rewindPreviewProvider,
                    // F3-LOAD root cause (Phase 4A discovery): the loader was accepted by the
                    // screen but never reached the timeline — previews could never load.
                    loadAttachment = loadAttachment,
                    // F-27-B (pass 31): the defaulted callbacks were DROPPED here — the
                    // G28 zoom/external handoff stayed dead at the timeline and the L7
                    // diagnostics seam was structurally null. Forward everything (the
                    // TimelineCallbackWiringTest sweep fails on any new dropped param).
                    onOpenAttachment = onOpenAttachment,
                    onOpenAttachmentExternally = onOpenAttachmentExternally,
                    onSectionCrash = onSectionCrash,
                    onOpenSubagentChildSession = onOpenSubagentChildSession,
                    // G66: the error card's switch-model expands the config chips
                    // (the SAME §10.3 picker the header chips host); report-issue
                    // rides the app-layer callback (feedback form, error attached).
                    errorActions = ToolErrorActions(
                        onSwitchModel = { switchModelRequests++ },
                        onReportIssue = onReportIssue,
                    ),
                )
            }
            // §17.4/§17.6 composer (pinned bottom; drafting allowed offline, send
            // blocked with explicit copy — never a silent queue).
            // G11 (vc51): the in-conversation quota banner — the desktop's
            // ConversationQuotaBanner: low bucket reminds ONCE per period, exhausted
            // always shows; the chip links to the quota screen.
            if (quotaBanner != null) {
                QuotaBannerBar(
                    banner = quotaBanner,
                    onOpenQuotaScreen = onOpenQuotaScreen,
                    onDismiss = onDismissQuotaBanner,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            // G15 (vc51): the background-work indicator — the desktop composer's
            // ConversationBackgroundWorkTrigger: count pill, tap → the viewer.
            val runningBackground = state.sessionState?.backgroundWorks?.count { it.status == "running" } ?: 0
            if (runningBackground > 0 && backgroundOutputProvider != null) {
                BackgroundWorkIndicator(
                    running = runningBackground,
                    works = state.sessionState?.backgroundWorks.orEmpty(),
                    outputProvider = backgroundOutputProvider,
                    onCancel = onCancelBackgroundWork,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            // G12 (vc51): the pending-command recovery banner sits directly above the
            // composer — the persisted replayable set (outbox UNKNOWN input-class)
            // is the user-facing surface the in-memory overlay can never be.
            if (pendingRecovery.isNotEmpty()) {
                PendingCommandRecoveryBanner(
                    pending = pendingRecovery,
                    onReplay = onReplayPendingCommands,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            ComposerBar(
                state = state,
                onDraftChange = onDraftChange,
                onSend = onSend,
                onHeldQueueDismissed = onHeldQueueDismissed,
                onStop = onStop,
                onRetrySend = onRetrySend,
                onDismissNotice = onDismissSendNotice,
                onUploadAttachment = onUploadAttachment,
                onRemoveAttachment = onRemoveAttachment,
                onRetryAttachment = onRetryAttachment,
                onSlashMenuOpen = onSlashMenuOpen,
                fileSearchProvider = fileSearchProvider,
                mentionCategoriesProvider = mentionCategoriesProvider,
                onDiscardSharedContext = onDiscardSharedContext,
            )
        }
        }
    }
}

@Composable
private fun Header(
    state: ConversationUiState,
    /** U8: a blocking card is open — the context panels yield their room (approval first). */
    @Suppress("UNUSED_PARAMETER") blocked: Boolean = false,
    /** G5 (vc51): find-in-conversation — the open affordance + two-way toggle. */
    findOpen: Boolean = false,
    onToggleFind: () -> Unit = {},
    /** U1: the content height the budgets derive from (BoxWithConstraints, inside the IME padding). */
    @Suppress("UNUSED_PARAMETER") available: androidx.compose.ui.unit.Dp = 0.dp,
    onOpenFiles: () -> Unit = {},
    onOpenGit: () -> Unit = {},
    onOpenTerminal: () -> Unit = {},
    onSwitchMode: (String) -> Unit = {},
    onSwitchModel: (provider: String, model: String, thought: String) -> Unit = { _, _, _ -> },
    modelOptionsProvider: suspend () -> List<com.zcode.android.domain.model.ModelProviderOption> = { emptyList() },
    sessionStatusProvider: suspend () -> com.zcode.android.domain.model.GitSummary? = { null },
    /** Phase 4C (A3.4): the effort switch (setThoughtLevel). */
    onSetThoughtLevel: (String) -> Unit = {},
    /** Phase 5A (A3.3): the session's workflow runs (null/empty → no panel). */
    workflowRuns: List<com.zcode.android.domain.model.WorkflowRunSummary>? = null,
    onOpenWorkflowRun: (com.zcode.android.domain.model.WorkflowRunSummary) -> Unit = {},
    /** Phase 5B (A3.12): the plans projection (null/empty → no panel). */
    plans: List<com.zcode.android.domain.model.ConversationPlan>? = null,
    /** Phase 5B (A3.13): open the trajectory sheet. */
    onOpenTrajectory: () -> Unit = {},
    /** Phase 5C (A3.16): share the transcript via the Android system sheet. */
    onShareTranscript: () -> Unit = {},
    // ---- G26 (vc51): the goal affordances on the context sheet ----
    /** F-P20-A: the sheet's gated goal send — the answered held-queue trio rides. */
    onSetGoal: (objective: String, heldQueueDisposition: String?, expectedHeldQueueItemIds: List<String>?) -> Unit = { _, _, _ -> },
    onPauseGoal: () -> Unit = {},
    onResumeGoal: () -> Unit = {},
    // ---- G66 (vc52 Phase 13): the error card's switch-model request (a rise expands the chips) ----
    switchModelRequests: Int = 0,
    // ---- G59 (vc52 Phase 12): the compact followup switcher ----
    defaultFollowupMode: String? = null,
    onSetFollowupMode: ((String) -> Unit)? = null,
    /** G60 (vc52 Phase 12): the per-task token usage read for the context sheet. */
    taskUsageProvider: (suspend () -> com.zcode.android.domain.model.TaskTokenUsage?)? = null,
    /** N-BK-1(a) (vc52 Phase 12): open the subagent's CHILD session. */
    onOpenSubagentChildSession: (String) -> Unit = {},
    /** G92 (pass-0 Phase 10): the workspace config options for the context sheet. */
    configOptions: List<com.zcode.android.features.conversation.port.ConversationPort.ConfigOptionView> = emptyList(),
) {
    // F-CHAT-FOCUS v2 (field 2026-10-27, Ernest on vc48): six stacked one-liner cards +
    // a five-chip rail — even ALL collapsed they stood ~245dp between the user and the
    // chat ("still only 50%, with full clutter"). The shippable shape is ONE bar:
    //
    //   ● Connected · Running     [build · glm-5.3-flash · max] [Context]
    //
    // The config chip toggles the interactive mode/effort/model chips IN PLACE (a true
    // two-way toggle); the Context chip opens [SessionContextSheet] — the context
    // meter, session summary, goal, todos, workflow runs, plans, git status and the
    // Files/Git/Terminal/Model calls/Share entries, all expanded and freely
    // collapsible. NOTHING else lives above the timeline.
    //
    // FIELD vc50 (2026-10-27, Ernest S23 on vc49): the bar EXPLODED vertically — the
    // config chip had NO width bound, its one-line label measured at full intrinsic
    // width, and the REAL desktop config (provider `account:zai-individual-coding-plan`,
    // model `GLM-5.3-Flash`, thought `max`) is enormous — the chips consumed the whole
    // row, the status line got ~0px and wrapped ONE CHARACTER PER LINE down the screen
    // ("C-o-n-n-e-c-t-e-d"), the bar ate ~48% of it. Fixes, all three required:
    //  (a) the echo DROPS the provider id (the model id is the glanceable part; the
    //      full provider/model chip lives in the expanded row),
    //  (b) the chip is width-BOUNDED (weight on the status line reserves the left
    //      share and fill=true gives the status its whole remainder back),
    //  (c) the bar is height-capped as a hard safety net — a layout fault can never
    //      again turn a one-row bar into half the screen.
    //
    // F-VC59-B (vc59 field round — "it says 'con…'"): the status moved to the TOP BAR
    // subtitle (full title width — never truncated) and this bar is now CHIPS-ONLY
    // (~44dp): the config chip absorbs squeeze with its own ellipsis and the timeline
    // gains the status row's height back.
    val config = state.sessionState?.config
    var configExpanded by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
    // G66: the error card's Switch-model request expands the chip row in place.
    androidx.compose.runtime.LaunchedEffect(switchModelRequests) {
        if (switchModelRequests > 0) configExpanded = true
    }
    var contextSheet by remember { mutableStateOf(false) }
    // F-27-C/D5: the sheet's scroll state is HOISTED and keyed to the sheet's
    // visibility — every open starts a FRESH ScrollState(0), so the sheet can never
    // reopen scrolled below the chip row.
    val contextSheetScroll = remember(contextSheet) { androidx.compose.foundation.ScrollState(0) }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(max = 56.dp)
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .testTag("conv_session_bar"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (config != null) {
            ZCodeChip(
                onClick = { configExpanded = !configExpanded },
                // G59: the live MODE and FOLLOWUP show on the chip row (the accept).
                label = listOfNotNull(
                    config.mode,
                    config.model,
                    config.thought.takeIf { config.thoughtLevels.isNotEmpty() },
                    (state.sessionState?.config?.followupMode ?: defaultFollowupMode)?.let { f ->
                        // VC61-C12: one prefix source (the resource the queue chip uses).
                        "${stringResource(R.string.followup_chip_prefix)}$f"
                    },
                ).joinToString(" · "),
                testTag = "conv_session_config",
                contentDescription = stringResource(com.zcode.android.features.conversation.R.string.mode_a11y, config.mode),
                modifier = Modifier
                    .weight(1f, fill = true)
                    .widthIn(max = 240.dp),
            )
        } else {
            Spacer(Modifier.weight(1f))
        }
        ZCodeChip(
            onClick = { contextSheet = true },
            label = stringResource(com.zcode.android.features.conversation.R.string.context_sheet_open),
            testTag = "conv_session_context",
        )
        androidx.compose.material3.IconButton(
            onClick = onToggleFind,
            modifier = Modifier.testTag("conv_find_open"),
        ) {
            Icon(
                imageVector = Icons.Outlined.Search,
                contentDescription = stringResource(R.string.conv_find_open),
                tint = if (findOpen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    // The interactive config chips, expanded IN PLACE below the bar (two-way toggle).
    if (configExpanded) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SessionModeChips(
                config = state.sessionState?.config,
                onSwitchMode = onSwitchMode,
                onSwitchModel = onSwitchModel,
                modelOptionsProvider = modelOptionsProvider,
                onSetThoughtLevel = onSetThoughtLevel,
                modifier = Modifier.weight(1f, fill = true),
                // G59: the compact followup switcher rides the chip row — the wire's
                // followupMode is the truth; the local default seeds while unset.
                followupMode = state.sessionState?.config?.followupMode ?: defaultFollowupMode,
                onSetFollowupMode = onSetFollowupMode,
            )
        }
    }
    if (contextSheet) {
        SessionContextSheet(
            sessionState = state.sessionState,
            taskUsageProvider = taskUsageProvider,
            configOptions = configOptions,
            rows = state.rows,
            workflowRuns = workflowRuns,
            plans = plans,
            sessionStatusProvider = sessionStatusProvider,
            onDismiss = { contextSheet = false },
            onOpenWorkflowRun = onOpenWorkflowRun,
            onOpenFiles = onOpenFiles,
            onOpenGit = onOpenGit,
            onOpenTerminal = onOpenTerminal,
            onOpenTrajectory = onOpenTrajectory,
            onShareTranscript = onShareTranscript,
            // G26 (vc51): the goal affordances ride the VM's existing wire verbs.
            onSetGoal = onSetGoal,
            onPauseGoal = onPauseGoal,
            onResumeGoal = onResumeGoal,
            scrollState = contextSheetScroll,
        )
    }
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.LoadingBody() {
    // weight(1f), not fillMaxSize — the composer (Phase 7) stays pinned below.
    Column(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 16.dp, vertical = 16.dp)) {
        repeat(4) {
            SkeletonBar(Modifier.fillMaxWidth(if (it % 2 == 0) 0.85f else 0.6f).testTag("conversation_skeleton"))
            Spacer(Modifier.height(18.dp))
        }
    }
}

/**
 * G10 (vc51): the empty draft screen carries the desktop's suggested-prompt
 * chips (featureSuggestedPrompts.ts) — a ROTATING window over the pool
 * ([promptCursor] advances per pane open); tapping a chip prefills the
 * composer with the full prompt body.
 */
@Composable
internal fun androidx.compose.foundation.layout.ColumnScope.EmptyBody(
    onPrefill: (String) -> Unit = {},
    promptCursor: Int = 0,
) {
    Column(
        // weight(1f), not fillMaxSize — the composer (Phase 7) stays pinned below.
        Modifier.fillMaxWidth().weight(1f).padding(horizontal = 32.dp).testTag("conversation_empty"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(stringResource(R.string.conv_empty_title), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onBackground)
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.conv_empty_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        val prompts = remember(promptCursor) {
            com.zcode.android.features.conversation.SuggestedPrompts.selectForPane(
                com.zcode.android.features.conversation.SuggestedPrompts.POOL,
                promptCursor,
            )
        }
        prompts.forEachIndexed { index, suggestion ->
            androidx.compose.material3.Surface(
                onClick = { onPrefill(suggestion.prompt) },
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .testTag("suggested_prompt_$index"),
            ) {
                Text(
                    suggestion.label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                )
            }
        }
    }
}

/** §19.2: render window + anchoring + pagination trigger + unread FAB. */
@Composable
private fun androidx.compose.foundation.layout.ColumnScope.TimelineBody(
    state: ConversationUiState,
    onLoadOlder: (Long, (Int) -> Unit) -> Unit,
    onRetryOlder: (Long) -> Unit,
    onOpenTurnChanges: (ConversationRow.TurnHeader) -> Unit = {},
    onEditRow: ((ConversationRow.UserInput) -> Unit)? = null,
    toolOutputProvider: (suspend (ConversationRow.ToolCall) -> String?)? = null,
    /**
     * F-VC59-A: the loader now RECEIVES the owning row's identity (rowId + wire entityId)
     * — Desktop 3.18.1's conversation-scoped attachment reads require the `target` +
     * `attachmentIndex` pair, which only the row can supply.
     */
    loadAttachment: (suspend (ConversationRow.UserInput.AttachmentMeta, rowId: Long, entityId: String?) -> ByteArray?)? = null,
    /** G28 (vc51 Phase 4D): tap-to-zoom on inbound image thumbnails. */
    onOpenAttachment: ((ConversationRow.UserInput.AttachmentMeta) -> Unit)? = null,
    /** G28: PDF/video chips hand off to an external viewer (row identity carried for the target pair). */
    onOpenAttachmentExternally: ((ConversationRow.UserInput.AttachmentMeta, rowId: Long, entityId: String?) -> Unit)? = null,
    rowActions: RowActionCallbacks = RowActionCallbacks(),
    /** A3.11 (Phase 5B): the rewind preview loader threaded to the turn card. */
    rewindPreviewProvider: (suspend (rowId: Long, entityId: String) -> com.zcode.android.domain.model.RewindPreview?)? = null,
    /** L7 (Phase 6C): the section boundary's diagnostics seam. */
    onSectionCrash: (Throwable) -> Unit = {},
    // G5 (vc51): the active find match — the jump scrolls to its entry; rows highlight it.
    findQuery: String? = null,
    findActiveRowId: Long? = null,
    // G7+G8 (vc51): the selection actions.
    onSideSession: ((text: String) -> Unit)? = null,
    onShareSelection: ((text: String) -> Unit)? = null,
    // G36 (vc51): the presentation mode.
    officeMode: Boolean = false,
    /** N-BK-1(a) (vc52 Phase 12): open a subagent's CHILD session. */
    onOpenSubagentChildSession: (String) -> Unit = {},
    // G66 (vc52 Phase 13): the typed error card's actions (forwarded to every tool card).
    errorActions: ToolErrorActions? = null,
) {
    val listState = rememberLazyListState()
    // B3-motion + K2: rows that have already arrived (scroll-back never re-animates).
    val arrivedRows = rememberArrivalTracker()
    val motion = rememberMotionSpec()
    val scope = rememberCoroutineScope()
    var unread by remember { mutableIntStateOf(0) }
    var lastKnownCount by remember { mutableIntStateOf(0) }

    // "At bottom" = the END of the LAST item is inside the viewport. A growing
    // assistant message is TALLER than the viewport, so its top-anchored position
    // never satisfies a naive check — the END is what "caught up" means (§19.2).
    val atBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull() ?: return@derivedStateOf true
            // VC61-C08: a viewport-taller last item IS at bottom once its bottom edge
            // (last.offset + last.size) is inside the viewport (last.offset is negative).
            last.index >= info.totalItemsCount - 1 &&
                (last.offset + last.size) <= info.viewportEndOffset + 80
        }
    }
    var followBottom by remember { mutableStateOf(true) }
    // §30.5: the system "remove animations" switch picks instant snap-scrolls.
    val reducedMotion = rememberReducedMotion()

    // FIELD (vc24 device): the follow flag is driven by USER GESTURE DIRECTION, not
    // by the derived atBottom (which flips during programmatic scrolls and content
    // growth). Scroll up → release; scroll back down to the tail → re-follow.
    var lastFirstVisible by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        snapshotFlow {
            Triple(listState.isScrollInProgress, listState.firstVisibleItemIndex, atBottom)
        }.collect { (scrolling, firstVisible, bottom) ->
            if (scrolling) {
                if (firstVisible < lastFirstVisible) followBottom = false // user dragged up
                else if (bottom) followBottom = true // user dragged down to the tail
            }
            lastFirstVisible = firstVisible
        }
    }

    // FIELD-KILLER #10 (2026-09-30, vc14 field + repro'd on the emulator): the FIRST
    // non-empty layout must anchor to the tail UNCONDITIONALLY. The old
    // `followBottom && atBottom` guard skipped the scroll on RE-ENTRY with cached rows:
    // the list lays out at index 0 first, `atBottom` reads false, and the conversation
    // opened at the TOP of the window — firing the prefetch spuriously ("loading
    // earlier messages" flash) and showing "jump to newest". Cold opens worked (rows
    // arrived while the list was empty), which is why it was intermittent.
    var anchoredToTail by remember { mutableStateOf(false) }
    // L7 (Phase 6C): the timeline's render-preparation (the row→entry grouping) is
    // section-scoped — a crash there degrades THIS section to the error card with a
    // Retry while the header and composer stay alive; the stack reaches diagnostics.
    val nonBlankStreamingKeys = state.streaming.filterValues { it.isNotBlank() }.keys
    val todayLabel = stringResource(R.string.day_today)
    val yesterdayLabel = stringResource(R.string.day_yesterday)
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    val locale = remember(configuration) {
        configuration.locales.let { if (!it.isEmpty) it[0] else java.util.Locale.getDefault() }
    }
    androidx.compose.runtime.key(state.rows.size) {
        SectionBoundary(
            key = listOf(state.rows, nonBlankStreamingKeys, todayLabel, yesterdayLabel, locale),
            prepare = {
                groupTimeline(
                    rows = state.rows,
                    streaming = state.streaming,
                    todayLabel = todayLabel,
                    yesterdayLabel = yesterdayLabel,
                    locale = locale,
                )
            },
            onCrash = onSectionCrash,
        ) { entries ->
    // I2.5: the turn navigator's query map — user inputs in timeline order, with the
    // entry index the jump scrolls to (the sheet adds the header-item offset itself).
    data class NavigatorQuery(val entryIndex: Int, val rowId: Long, val preview: String)
    val navigatorQueries = remember(entries) {
        entries.mapIndexedNotNull { idx, entry ->
            val row = (entry as? TimelineEntry.Single)?.row ?: return@mapIndexedNotNull null
            val text = (row as? ConversationRow.UserInput)?.text ?: return@mapIndexedNotNull null
            NavigatorQuery(idx, row.rowId, text.trim())
        }
    }
    var navigatorOpen by remember { mutableStateOf(false) }

    // G5: find-jump — the active match's row scrolls to the viewport top (the query-map
    // jump contract), and releases tail-follow so the jump STICKS.
    LaunchedEffect(findActiveRowId) {
        val target = findActiveRowId ?: return@LaunchedEffect
        val entryIndex = entries.indexOfFirst { (it as? TimelineEntry.Single)?.row?.rowId == target }
        if (entryIndex >= 0) {
            followBottom = false
            // F-P35-A: the strip faces left the lazy list — items start at index 0.
            listState.scrollToItem(entryIndex)
        }
    }

    // Stick-to-bottom (§19.2, macOS parity): while following, ANY content growth —
    // new rows OR streaming text into the last row — clamps the viewport to the true
    // bottom (huge scrollOffset clamps to max scroll, which shows the tail of a
    // viewport-taller growing message; plain scrollToItem(index) shows its top and
    // was why the view kept falling behind during long generations).
    val isRunActive = state.taskState == TaskStateMachine.State.RUNNING ||
        state.sessionState?.control?.phase == "running"
    val hasActiveTailOutput = state.streaming.isNotEmpty() || state.rows.lastOrNull()?.let { tail ->
        (tail is ConversationRow.AssistantText && tail.state == ConversationRow.TextState.STREAMING) ||
            (tail is ConversationRow.Reasoning && tail.state == ConversationRow.TextState.STREAMING) ||
            (tail is ConversationRow.ToolCall && (tail.status == ConversationRow.ToolCallStatus.RUNNING || tail.status == ConversationRow.ToolCallStatus.INPUT_STREAMING))
    } == true
    val showLiveThinkingSlot = isRunActive && !hasActiveTailOutput

    val followKey = Triple(
        state.rows.size to state.rows.lastOrNull()?.rowId,
        state.streaming.values.sumOf { it.length },
        showLiveThinkingSlot,
    )
    LaunchedEffect(followKey) {
        val totalItems = entries.size + (if (showLiveThinkingSlot) 1 else 0)
        if (!anchoredToTail && totalItems > 0) {
            // F-P35-A: the strip faces left the lazy list — the tail is the last item.
            listState.scrollToItem(totalItems - 1)
            anchoredToTail = true
            lastKnownCount = state.rows.size
            return@LaunchedEffect
        }
        if (followBottom && totalItems > 0) {
            listState.scrollToItem(totalItems - 1, Int.MAX_VALUE / 2)
        }
        val grew = state.rows.size > lastKnownCount
        if (grew && !followBottom && lastKnownCount > 0) {
            unread += state.rows.size - lastKnownCount
        }
        lastKnownCount = state.rows.size
    }
    // Streaming growth also counts when released from the tail.
    LaunchedEffect(state.streaming.values.sumOf { it.length }) {
        if (!followBottom) {
            // coarse: any stream delta while scrolled up marks unread
            unread += 1
        }
    }
    LaunchedEffect(Unit) {
        snapshotFlow { atBottom }.collect { at ->
            if (at) {
                unread = 0
            }
        }
    }

    // §19.2 prefetch: near the top edge with more history → fetch the previous page.
    LaunchedEffect(state.hasMoreHistory) {
        snapshotFlow { listState.firstVisibleItemIndex }.collect { index ->
            if (anchoredToTail && state.hasMoreHistory && !state.loadingOlder && index <= PAGE_EDGE && state.rows.isNotEmpty()) {
                onLoadOlder(state.rows.first().rowId) { rowsAdded ->
                    if (rowsAdded > 0) {
                        // Preserve the reader's position across the prepend (§19.4).
                        scope.launch { listState.scrollToItem(index + rowsAdded) }
                    }
                }
            }
        }
    }

    // weight(1f), NOT fillMaxSize — the pinned composer (§17.4) lives BELOW this
    // box in the Column; fillMaxSize consumed the entire column and pushed the
    // composer off-screen the moment rows loaded (field: 2026-10-01, vc20).
    Box(Modifier.fillMaxWidth().weight(1f)) {
        // M2: reader width discipline — prose caps at the reading ceiling and centers.
        val reader = Modifier.readerWidth()
        LazyColumn(
            state = listState,
            modifier = reader
                .fillMaxSize()
                .align(Alignment.TopCenter)
                .testTag("conversation_list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // F-P35-A: the older-loading / older-error faces MOVED to the pinned strip —
            // the timeline starts at index 0 (no header items to offset jumps/anchors by).
            items(
                count = entries.size,
                key = { entries[it].key },
                contentType = {
                    when (val e = entries[it]) {
                        is TimelineEntry.Single -> e.row.kind
                        is TimelineEntry.ToolGroup -> "toolGroup"
                        is TimelineEntry.DayHeader -> "dayHeader"
                    }
                },
            ) { index ->
                // B3-motion + K2: rows ARRIVE (900ms stream-in, staggered from the
                // viewport top) and reflow with animateItem; each row arrives once.
                when (val entry = entries[index]) {
                    // N-BK-1(d) (vc52 Phase 12): the day grouping header.
                    is TimelineEntry.DayHeader -> Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp)
                            .testTag("timeline_day_${entry.epochDay}"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.width(20.dp).height(1.dp).background(MaterialTheme.colorScheme.outlineVariant))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            entry.label,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    is TimelineEntry.Single -> TimelineRow(
                        row = entry.row,
                        state = state,
                        findQuery = findQuery,
                        findActive = findActiveRowId != null && entry.row.rowId == findActiveRowId,
                        modifier = Modifier
                            .animateItem()
                            .streamIn(
                                key = entry.row.rowId,
                                index = (index - listState.firstVisibleItemIndex).coerceIn(0, 10),
                                tracker = arrivedRows,
                            )
                            .testTag("conv-row-${entry.row.rowId}"),
                        onOpenTurnChanges = onOpenTurnChanges,
                        onEditRow = onEditRow,
                        toolOutputProvider = toolOutputProvider,
                        loadAttachment = loadAttachment,
                        rowActions = rowActions,
                        onSideSession = onSideSession,
                        onShareSelection = onShareSelection,
                        officeMode = officeMode,
                        // F-27-B (pass 31): these were dropped — the rewind preview plane
                        // (A3.11) never reached TurnSeparator (zero wire receipts through
                        // pass 31) and the G28 attachment taps stayed dead at the row.
                        onOpenAttachment = onOpenAttachment,
                        onOpenAttachmentExternally = onOpenAttachmentExternally,
                        rewindPreviewProvider = rewindPreviewProvider,
                        onOpenSubagentChildSession = onOpenSubagentChildSession,
                        // G66: forwarded — the sweep pin fails if this line is dropped.
                        errorActions = errorActions,
                    )
                    is TimelineEntry.ToolGroup -> ToolGroupBlock(
                        group = entry,
                        modifier = Modifier
                            .animateItem()
                            .streamIn(
                                key = entry.rows.first().rowId,
                                index = (index - listState.firstVisibleItemIndex).coerceIn(0, 10),
                                tracker = arrivedRows,
                            )
                            .testTag("conv-row-${entry.rows.first().rowId}"),
                        fullOutputProvider = toolOutputProvider,
                        // G66: forwarded — the member cards carry the typed error actions.
                        errorActions = errorActions,
                    )
                }
            }
            if (showLiveThinkingSlot) {
                item(key = "__live_thinking_slot__", contentType = "liveThinking") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp)
                            .testTag("conversation_live_thinking"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        androidx.compose.material3.CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 1.75.dp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = stringResource(R.string.row_thinking_live),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        // I2.5: the turn navigator (desktop chat.turnNavigator.*) — a query map over
        // the session's user inputs; two or more queries earn the affordance. It is
        // ALWAYS visible (not gated on being scrolled up): discoverability is the
        // finding's whole point.
        // F-36-A (vc52 Phase 9): the two floating buttons STACK in one column — both
        // used to anchor BottomEnd in the same Box, jump-to-latest composed LATER and
        // covered the navigator whenever the timeline was scrolled up (a 13px sliver;
        // four taps all went to jump-to-latest). AnimatedVisibility keeps each entry
        // out of the column's layout when hidden, so a hidden jump returns the
        // navigator to the bottom.
        Column(
            Modifier.align(Alignment.BottomEnd),
            horizontalAlignment = Alignment.End,
        ) {
        androidx.compose.animation.AnimatedVisibility(
            visible = navigatorQueries.size >= 2,
            enter = fadeIn(tween(motion.ms(ZCodeMotion.WaterfallMs))),
            exit = fadeOut(tween(motion.ms(ZCodeMotion.WaterfallMs))),
        ) {
            SmallFloatingActionButton(
                onClick = { navigatorOpen = true },
                modifier = Modifier.padding(end = 16.dp, bottom = 10.dp).testTag("turnnav_open"),
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ) {
                Icon(
                    imageVector = Icons.Outlined.FormatListNumbered,
                    contentDescription = stringResource(R.string.turnnav_label),
                )
            }
        }
        androidx.compose.animation.AnimatedVisibility(
            visible = !followBottom || !atBottom,
            enter = fadeIn(tween(motion.ms(ZCodeMotion.WaterfallMs))),
            exit = fadeOut(tween(motion.ms(ZCodeMotion.WaterfallMs))),
        ) {
            FloatingActionButton(
                onClick = {
                    followBottom = true
                    unread = 0
                    scope.launch {
                        val totalItems = entries.size + (if (showLiveThinkingSlot) 1 else 0)
                        if (totalItems > 0) {
                            // §30.5: honor the system reduced-motion switch.
                            // VC61-C08: clamp to the tail of a viewport-taller last item
                            // (matching followBottom), so tapping jump-to-latest settles atBottom.
                            if (reducedMotion) listState.scrollToItem(totalItems - 1, Int.MAX_VALUE / 2)
                            else listState.animateScrollToItem(totalItems - 1, Int.MAX_VALUE / 2)
                        }
                    }
                },
                modifier = Modifier
                    .padding(16.dp)
                    .testTag("conversation_jump_latest"),
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ) {
                Box {
                    // B2.9: a NUMBERED badge (the bare 16dp dot had no count/semantics).
                    androidx.compose.foundation.layout.Box(Modifier) {
                        Icon(imageVector = Icons.Filled.ArrowDownward, contentDescription = stringResource(R.string.conv_jump_latest))
                        UnreadBadge(unread = unread, modifier = Modifier.align(Alignment.TopEnd))
                    }
                }
            }
        }
        }
    }
    if (navigatorOpen) {
        com.zcode.android.core.ui.components.ZCodeModalBottomSheet(onDismissRequest = { navigatorOpen = false }) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState())
                    .testTag("turnnav_sheet")
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Text(
                    stringResource(R.string.turnnav_label),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(6.dp))
                navigatorQueries.forEachIndexed { i, query ->
                    TextButton(
                        onClick = {
                            navigatorOpen = false
                            followBottom = false
                            scope.launch {
                                // F-P35-A / F-VC58-F: loadingOlder/loadOlderError live in the
                                // pinned strip above the LazyColumn — timeline items start at 0.
                                listState.scrollToItem(query.entryIndex)
                            }
                        },
                        modifier = Modifier.fillMaxWidth().testTag("turnnav_item_${i + 1}"),
                    ) {
                        Text(
                            stringResource(R.string.turnnav_jump, i + 1),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            query.preview,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
        }
    }
}

/**
 * G5 (vc51): the find bar — query field + "n/m" match count + previous/next jump + close
 * (the desktop's conversationFind* plane; the trajectory search covers model calls only).
 */
@Composable
private fun FindBar(
    query: String,
    count: Int,
    active: Int,
    onQueryChange: (String) -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
) {
    // N-BF-1 (vc52 Phase 9): the bar TAKES FOCUS when it opens — with the composer
    // holding the keyboard, the query was typed into the composer (it became a draft
    // and triggered the leave-guard dialog).
    val focusRequester = androidx.compose.runtime.remember { androidx.compose.ui.focus.FocusRequester() }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .testTag("conv_find_bar"),
        shape = MaterialTheme.shapes.small,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                placeholder = { Text(stringResource(R.string.conv_find_hint), style = MaterialTheme.typography.bodySmall) },
                singleLine = true,
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(focusRequester)
                    .testTag("conv_find_query"),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                if (query.isBlank() || count == 0) stringResource(R.string.conv_find_none) else stringResource(R.string.conv_find_count, active + 1, count),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("conv_find_count"),
            )
            androidx.compose.material3.IconButton(onClick = onPrevious, enabled = count > 0, modifier = Modifier.testTag("conv_find_prev")) {
                Icon(imageVector = Icons.Filled.KeyboardArrowUp, contentDescription = stringResource(R.string.conv_find_prev))
            }
            androidx.compose.material3.IconButton(onClick = onNext, enabled = count > 0, modifier = Modifier.testTag("conv_find_next")) {
                Icon(imageVector = Icons.Filled.KeyboardArrowDown, contentDescription = stringResource(R.string.conv_find_next))
            }
            androidx.compose.material3.IconButton(onClick = onClose, modifier = Modifier.testTag("conv_find_close")) {
                Icon(imageVector = Icons.Filled.Close, contentDescription = stringResource(R.string.conv_find_close))
            }
        }
    }
}

/** Phase 4A (E3.2+I1+N5): the four flag-gated row actions, bundled for the timeline pass-through. */
data class RowActionCallbacks(
    val onRetryTurn: (rowId: Long, entityId: String) -> Unit = { _, _ -> },
    val onForkAssistant: (rowId: Long, entityId: String) -> Unit = { _, _ -> },
    val onApplyFileRewind: (rowId: Long, entityId: String) -> Unit = { _, _ -> },
    val onAssistantFeedback: (rowId: Long, entityId: String, feedback: String?) -> Unit = { _, _, _ -> },
    /** I2.4 (Phase 6A): re-run a failed context compaction. */
    val onRetryCompaction: () -> Unit = {},
    /** I2.8 (Phase 6A): open a generated artifact externally (ref + mime). */
    val onOpenArtifact: (ref: String, mime: String) -> Unit = { _, _ -> },
)

@Composable
private fun TimelineRow(
    row: ConversationRow,
    state: ConversationUiState,
    modifier: Modifier = Modifier,
    findQuery: String? = null,
    findActive: Boolean = false,
    onOpenTurnChanges: (ConversationRow.TurnHeader) -> Unit = {},
    onEditRow: ((ConversationRow.UserInput) -> Unit)? = null,
    toolOutputProvider: (suspend (ConversationRow.ToolCall) -> String?)? = null,
    /**
     * F-VC59-A: the loader now RECEIVES the owning row's identity (rowId + wire entityId)
     * — Desktop 3.18.1's conversation-scoped attachment reads require the `target` +
     * `attachmentIndex` pair, which only the row can supply.
     */
    loadAttachment: (suspend (ConversationRow.UserInput.AttachmentMeta, rowId: Long, entityId: String?) -> ByteArray?)? = null,
    /** G28 (vc51 Phase 4D): tap-to-zoom on inbound image thumbnails. */
    onOpenAttachment: ((ConversationRow.UserInput.AttachmentMeta) -> Unit)? = null,
    /** G28: PDF/video chips hand off to an external viewer (row identity carried for the target pair). */
    onOpenAttachmentExternally: ((ConversationRow.UserInput.AttachmentMeta, rowId: Long, entityId: String?) -> Unit)? = null,
    rowActions: RowActionCallbacks = RowActionCallbacks(),
    /** A3.11 (Phase 5B): the rewind preview loader threaded to the turn card. */
    rewindPreviewProvider: (suspend (rowId: Long, entityId: String) -> com.zcode.android.domain.model.RewindPreview?)? = null,
    /** G7+G8 (vc51): the selection actions (the row's own text is the selection). */
    onSideSession: ((text: String) -> Unit)? = null,
    onShareSelection: ((text: String) -> Unit)? = null,
    /** G36 (vc51): the presentation mode. */
    officeMode: Boolean = false,
    /** N-BK-1(a) (vc52 Phase 12): open a subagent's CHILD session (the decoded id). */
    onOpenSubagentChildSession: (String) -> Unit = {},
    // G66 (vc52 Phase 13): the typed error card's actions (forwarded to ToolCard).
    errorActions: ToolErrorActions? = null,
) {
    Box(modifier = modifier) {
    when (row) {
        is ConversationRow.UserInput -> YouBlock(
            text = row.text,
            attachments = row.attachments,
            // F-VC59-A: bind the OWNING row's identity into the loader/external handoff —
            // the conversation-scoped attachment reads need `target` + `attachmentIndex`.
            loadAttachment = loadAttachment?.let { cb ->
                { att: ConversationRow.UserInput.AttachmentMeta -> cb(att, row.rowId, row.base.entityId) }
            },
            onOpenAttachment = onOpenAttachment,
            onOpenAttachmentExternally = onOpenAttachmentExternally?.let { cb ->
                { att: ConversationRow.UserInput.AttachmentMeta -> cb(att, row.rowId, row.base.entityId) }
            },
            findQuery = findQuery,
            findActive = findActive,
            createdAtMs = row.base.createdAt,
            onSideSession = onSideSession?.let { cb -> { cb(row.text) } },
            onShareSelection = onShareSelection?.let { cb -> { cb(row.text) } },
            // E3.1: the sheet gates Edit on the WIRE'S OWN capability flag
            // (actions.canEdit — ConversationRowView.tsx:1295 class), not on
            // entityId presence: rows the desktop forbids lose Edit, allowed rows
            // without an entityId keep it.
            editable = row.base.actions?.canEdit == true && onEditRow != null,
            onEdit = onEditRow?.let { cb -> { cb(row) } },
        )
        is ConversationRow.AssistantText -> {
            // §19.2 merge: the store row accumulates appends IMMEDIATELY (authoritative),
            // while the coalesced streaming buffer may LEAD it between delta and flush.
            // If the persisted text already ends with the buffered suffix, the store is
            // flushed — display it; otherwise append the suffix to the persisted base.
            // FIELD (vc23): the doubled-tail bug was fixed at the SOURCE — an
            // authoritative row upsert now DISCARDS the row's streaming buffer in the
            // reducer (§15.5c), so a surviving buffer always means the row has not
            // been authoritatively replaced and the merge is correct.
            val streamed = state.streaming[row.rowId]
            val text = when {
                streamed == null -> row.text
                row.text.endsWith(streamed) -> row.text
                else -> row.text + streamed
            }
            // Phase 4A: the row target the commands need — entityId is the wire's own
            // (conversationRowTargetSchema requires a non-empty entityId; a row without
            // one cannot be targeted, so its actions stay withheld).
            val entityId = row.base.entityId
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                AgentProse(
                    text = text,
                    streaming = row.state == ConversationRow.TextState.STREAMING || streamed != null,
                    createdAtMs = row.base.createdAt,
                    canFork = row.base.actions?.canFork == true && entityId != null,
                    canRetry = row.base.actions?.canRetry == true && entityId != null,
                    feedback = row.feedback,
                    onFork = entityId?.let { e -> { rowActions.onForkAssistant(row.rowId, e) } },
                    onRetry = entityId?.let { e -> { rowActions.onRetryTurn(row.rowId, e) } },
                    onFeedback = entityId?.let { e -> { f: String? -> rowActions.onAssistantFeedback(row.rowId, e, f) } },
                )
                // I2.8: settled assistant text that mentions generated documents surfaces
                // the same preview cards the artifact rows get (desktop gZe text detection).
                if (row.state == ConversationRow.TextState.COMPLETE && streamed == null) {
                    val cards = remember(row.text) { GeneratedArtifactPreview.detectCards(text) }
                    cards.forEachIndexed { i, card ->
                        val suffix = if (i == 0) "" else "_$i"
                        val mime = GeneratedArtifactPreview.mimeFor(card.kind)
                        ArtifactPreviewCard(
                            rowId = row.rowId,
                            name = card.path.substringAfterLast('/'),
                            kind = card.kind,
                            ref = card.path,
                            mime = mime,
                            tagSuffix = suffix,
                            onOpen = { rowActions.onOpenArtifact(card.path, mime) },
                        )
                    }
                }
            }
        }
        is ConversationRow.ToolCall -> {
            // G66: the recovery actions target the row through its wire entityId —
            // canRetry is the row's OWN capability flag (the AgentProse gate), and
            // Report issue carries the raw error (the feedback form's prefill).
            val entityId = row.base.entityId
            val canRetry = row.base.actions?.canRetry == true && entityId != null
            ToolCard(
                row,
                fullOutputProvider = toolOutputProvider,
                // G36: office mode gates tool-detail rendering to summaries.
                showDetails = !officeMode,
                errorActions = row.error?.let {
                    val wired = errorActions ?: ToolErrorActions()
                    ToolErrorActions(
                        canRetry = canRetry,
                        onRetry = entityId?.let { e -> { rowActions.onRetryTurn(row.rowId, e) } } ?: {},
                        onSwitchModel = wired.onSwitchModel,
                        // The card itself carries code+message — Report issue passes the raw error.
                        onReportIssue = wired.onReportIssue,
                    )
                },
            )
        }
        is ConversationRow.Reasoning -> {
            val streamed = state.streaming[row.rowId]
            val text = when {
                streamed == null -> row.text
                row.text.endsWith(streamed) -> row.text
                else -> row.text + streamed
            }
            ReasoningRow(
                row = row,
                displayText = text,
                streaming = row.state == ConversationRow.TextState.STREAMING || streamed != null,
            )
        }
        is ConversationRow.TurnHeader -> TurnSeparator(
            row,
            onOpenChanges = { onOpenTurnChanges(row) },
            onRewindFiles = row.base.entityId?.let { e -> { rowActions.onApplyFileRewind(row.rowId, e) } },
            rewindPreviewProvider = rewindPreviewProvider,
        )
        is ConversationRow.Artifact -> {
            // I2.8: an artifact row renders as the preview card (kind by extension);
            // an unrecognized extension keeps the quiet fallback (INV-8).
            val kind = GeneratedArtifactPreview.forArtifactRow(row)
            if (kind != null) {
                val ref = row.ref.ifBlank { row.displayName }
                val mime = row.mimeType.ifBlank { GeneratedArtifactPreview.mimeFor(kind) }
                ArtifactPreviewCard(
                    rowId = row.rowId,
                    name = row.displayName.ifBlank { row.logicalArtifactKey },
                    kind = kind,
                    ref = ref,
                    mime = mime,
                    onOpen = { rowActions.onOpenArtifact(ref, mime) },
                )
            } else {
                QuietMetaRow(
                    label = row.displayName.ifBlank { stringResource(R.string.artifact_fallback) }, // VC61-C24
                    detail = formatBytes(row.sizeBytes),
                )
            }
        }
        is ConversationRow.Subagent -> {
            // N-BK-1(a) (vc52 Phase 12): the decoded-but-unused childSessionId is now
            // the LIVE affordance — a row with a child session OPENS it; without one
            // the quiet fallback stays.
            if (row.childSessionId.isNullOrBlank()) {
                QuietMetaRow(label = stringResource(R.string.row_subagent, row.subagentType), detail = row.summaryText.take(80))
            } else {
                SubagentRow(row = row, onOpenChild = onOpenSubagentChildSession)
            }
        }
        is ConversationRow.HookInvocation -> HookInvocationRow(row)
        is ConversationRow.TimelineMarker -> {
            // I2.4 (Phase 6A): a `compact` marker renders the context-compaction
            // lifecycle notice; every other marker keeps the generic quiet row.
            val compaction = remember(row.raw) { com.zcode.android.domain.model.CompactionNotice.from(row) }
            if (compaction != null) {
                CompactionNoticeRow(notice = compaction, onRetry = rowActions.onRetryCompaction)
            } else {
                QuietMetaRow(label = row.markerType, detail = null)
            }
        }
        is ConversationRow.Unknown -> UnknownKindRow(row)
    }
    }
}

internal fun formatBytes(bytes: Long): String = when {
    bytes >= 1_048_576 -> "%.1f MB".format(bytes / 1_048_576.0)
    bytes >= 1_024 -> "%.1f KB".format(bytes / 1_024.0)
    bytes > 0 -> "$bytes B"
    else -> ""
}

private const val PAGE_EDGE = 12

/**
 * U1: the context-panel stack (goal · todos · runs · plans) may take at most this share
 * of the screen. F-CHAT-FOCUS (2026-10-27): the panels are collapsed one-liners by
 * default now, so the budget only binds when the user deliberately expands them —
 * 0.25 keeps even the expanded stack from crossing a quarter of the window.
 */
private const val CONTEXT_PANEL_BUDGET_FRACTION = 0.25f

/** U8: the pinned approval/question stack may take at most this share of the window. */
private const val PINNED_BUDGET_FRACTION = 0.30f

/** U8: the pinned stack keeps everything above this reserve (chrome ≈ 190dp + composer ≈ 140dp + the 120dp timeline floor). */
private val PINNED_RESERVE = 450.dp

/**
 * F-P6-B (pass-0 Phase 2): the strip stack's cap reserves this much for the
 * timeline BEFORE the floor coercion — the conversation's rows never vanish
 * behind the pinned cards + the expanded queue. The same 120dp the
 * PINNED_RESERVE accounting has budgeted all along; enforcing it here makes the
 * strip's share honest (48dp remains the absolute floor for the strips
 * themselves when the window cannot honor both).
 */
private val TIMELINE_FLOOR = 120.dp

/** T3: below this content height (landscape phones ≈ 250-350dp) the pinned budget switches to short-height mode. */
private val SHORT_HEIGHT_THRESHOLD = 480.dp

/**
 * T3 short-height reserve — RECALIBRATED for A11 (vc51, pass-12 AI2): the pinned card
 * collapsed to a ~53px sliver in landscape because the old 323dp reserve carried the
 * PRE-vc49 chrome (a 135dp header) while the vc49 header is ONE ≤56dp session bar. On a
 * device-shaped landscape window (~323dp of content under the top bar) the stale reserve
 * ate the whole window and the card fell to its 24dp floor. The recalibrated reserve is
 * the measured fixed chrome (~190dp: the one-row session bar + the intrinsic composer at
 * their observed maximums) + the 48dp timeline floor — the card keeps a usable band
 * (title + prompt + an option row, controls reachable in its own scroll; 3.5× the
 * recorded sliver) while the composer and the 48dp floor hold at every short window.
 */
private val SHORT_HEIGHT_RESERVE = 238.dp

/** T3: the card never disappears — a scrollable sliver keeps its answer controls reachable. */
private val SHORT_HEIGHT_CARD_MIN = 24.dp

/**
 * GAP-A16 (pass 13): the strip stack never collapses below this — a taller cap than
 * the arithmetic allows would hide the strips entirely; the floor costs at most a
 * few dp of timeline when the window is at its shortest.
 */
private val CONVERSATION_STRIP_FLOOR = 48.dp
