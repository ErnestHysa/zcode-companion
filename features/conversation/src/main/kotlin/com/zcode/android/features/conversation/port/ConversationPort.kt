package com.zcode.android.features.conversation.port

import com.zcode.android.core.common.error.AppError
import com.zcode.android.domain.model.ConversationRow
import com.zcode.android.domain.model.StreamingBuffer
import com.zcode.android.domain.model.Task
import com.zcode.android.domain.state.ConnectionPhase
import com.zcode.android.domain.state.TaskStateMachine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonObject

/**
 * Consumer-side port for the conversation surface (INV-2/INV-6: no transport types).
 * Phase 6 was READ/STREAM only; Phase 7 (§43.2) adds the SAFE WRITE PATH: composer
 * drafts, the outbox send path, interaction answers, stop/cancel, queue management.
 * Every command returns a typed outcome — no silent queuing, no guessed success
 * (§15.5/§17.6).
 */
interface ConversationPort {
    /** App-level connection phase (§14.4.1 UI mirror) for the status line. */
    val phase: StateFlow<ConnectionPhase>

    suspend fun task(taskId: String): Task?

    fun observeRows(taskId: String): Flow<List<ConversationRow>>

    fun observeEpoch(taskId: String): Flow<String?>

    /** §14.4.2 Disconnected overlay (labeled staleness). */
    fun observeStale(taskId: String): Flow<Boolean>

    fun observeTaskState(taskId: String): Flow<TaskStateMachine.State>

    /** Reducer-held in-memory streaming buffers; consumers MUST coalesce (§19.2). */
    fun observeStreaming(taskId: String): Flow<List<StreamingBuffer>>

    /** More history above the current tail window (drives "load earlier"). */
    fun observeHasMoreHistory(taskId: String): Flow<Boolean>

    /** Total rows in the session (window metadata; null when unknown). */
    fun observeTotalRows(taskId: String): Flow<Long?>

    /** Phase 7 A-side projection: control/queue/pendingInteractions/inputRouting. */
    fun observeSessionState(taskId: String): Flow<com.zcode.android.domain.model.SessionProjectionState>

    /**
     * Phase 2 (§11.2, GAP-12): the workspace slash-command catalog from the
     * `workspace-config/<workspaceKey>` topic — builtin + custom entries verbatim
     * (`source` null = legacy payload). Empty list = no catalog arrived (the menu
     * renders nothing — the desktop's EMPTY_SLASH_COMMANDS parity, no fallback).
     */
    fun observeSlashCommands(taskId: String): Flow<List<SlashCommandView>>

    data class SlashCommandView(
        val name: String,
        val description: String,
        val inputHint: String?,
        val source: String?,
    )

    /**
     * G92 (pass-0 Phase 10): the workspace config's `configOptions` row — the
     * desktop's config OPTION surface (select/boolean + the current value) that
     * was decoded in V4WorkspaceConfig with zero feature consumers. One adapter
     * renders it in the session-context sheet; [optionCount] is the select's
     * vocabulary size (0 = boolean).
     */
    data class ConfigOptionView(
        val id: String,
        val name: String,
        val description: String?,
        val category: String?,
        val type: String,
        val currentValue: String?,
        val optionCount: Int,
    )

    /** G92: the config options for the task's workspace (empty = none arrived).
     *  Default = honest-empty so the existing fakes stay source-compatible. */
    fun observeConfigOptions(taskId: String): Flow<List<ConfigOptionView>> =
        kotlinx.coroutines.flow.flowOf(emptyList())

    // ---------------------------------------------------------------- Phase 4C (C2): the other two slash sections

    data class SlashSkillView(val name: String, val description: String, val scope: String)
    data class SlashAgentView(val name: String, val description: String, val scope: String?)

    /**
     * The desktop slash panel's extra sections (slashCommandPanelSections.tsx): the
     * user's custom + plugin commands (`commands.list`), skills (the reference catalog)
     * and subagents (`subagents.list`). Each leg carries its OWN error so one failing
     * channel never blanks the others (desktop: per-section loading/error states).
     * null lists = not loaded; [loading] = fetch in flight.
     */
    data class SlashExtras(
        val userCommands: List<SlashCommandView>,
        val skills: List<SlashSkillView>?,
        val skillsError: String?,
        val agents: List<SlashAgentView>?,
        val agentsError: String?,
        val loading: Boolean,
    )

    /** Lazy (on first "/"): one fetch per session (desktop useSkills enabled-on-trigger). */
    suspend fun fetchSlashExtras(taskId: String): SlashExtras =
        SlashExtras(emptyList(), null, null, null, null, loading = false)

    /**
     * Phase 4C (C7): workspace file search for the composer @-mentions (the desktop's
     * mention panel uses the same service; the port has owned the file channel since
     * Phase 3C). Empty = no matches (or the channel refused — the menu just hides).
     */
    /** GAP-21-A: [refresh] mirrors the desktop's lastMissQuery REFRESH re-query (an
     *  empty result is re-queried ONCE before the miss is accepted). */
    suspend fun searchWorkspaceFiles(taskId: String, query: String, refresh: Boolean = false): List<String> = emptyList()

    /** Subscribe (Phase 5 coordinator path; journal restore included). */
    suspend fun open(task: Task): Boolean

    /**
     * GAP-A3/G14 (vc51): conversation teardown (task switch/exit) — releases the
     * session's subscription on the wire and detaches its projection. Fire-and-
     * forget by contract; implementations must survive a cancelled caller scope.
     */
    fun close(taskId: String) = Unit

    /**
     * §19.4 scroll-back: rowsRange → page cache. `epochRejected=true` = §15-S9
     * epoch move — the UI shows the "history changed" notice and re-anchors to tail.
     */
    suspend fun loadOlder(taskId: String, beforeRowId: Long): LoadOlderResult

    data class LoadOlderResult(
        val rowsAdded: Int,
        val hasMore: Boolean,
        val error: AppError?,
        val epochRejected: Boolean,
    )

    // ---------------------------------------------------------------- Phase 7 write path

    /** §17.4 drafts: per (endpoint, workspace, task), Room-backed, debounced by the caller. */
    fun observeDraft(taskId: String): Flow<String?>
    suspend fun saveDraft(taskId: String, text: String)
    suspend fun clearDraft(taskId: String)

    /** §17.5 send path (INV-4 idempotent, §17.6 offline-blocked). */
    /**
     * G49+G50 (vc52 Phase 13): the send trio — [heldQueueDisposition] (the CHOICE
     * routing's clear/keep), [requestedDelivery] (the ONE-SHOT desktop override
     * "startNow"|"queue"|"guide") and [expectedHeldQueueItemIds] (the CAS queue
     * ids beside the disposition choice). Nulls = the routing mode decides.
     */
    suspend fun sendPrompt(
        taskId: String,
        text: String,
        heldQueueDisposition: String? = null,
        requestedDelivery: String? = null,
        expectedHeldQueueItemIds: List<String>? = null,
    ): SendOutcome

    /**
     * G9 (vc51): discard the session's shared-context import
     * (`discardSharedContext {contextId}`). Default FAILED = modeled-never-sent.
     */
    suspend fun discardSharedContext(taskId: String, contextId: String): SendOutcome = SendOutcome.FAILED

    /**
     * G11 (vc51): the ADR-020 entitlement read for the conversation quota banner
     * (the desktop polls the same snapshot per sessionQuotaBannerState). Null =
     * the channel refused — the banner renders NOTHING (the section's own
     * channel-absence contract).
     */
    suspend fun fetchQuotaEntitlement(): com.zcode.android.domain.model.UsageEntitlement? = null

    enum class SendOutcome {
        ACCEPTED, BLOCKED_OFFLINE, STALE, FAILED, UNKNOWN_KEPT,
        /**
         * N-BD-3 (vc52 Phase 10): a LOCAL gate stopped the action BEFORE any wire —
         * the projection state (revision/epoch) was not ready yet. Honest copy
         * contract: this must NEVER render as "the desktop refused" (no desktop
         * ever saw it). Maps CommandCoordinator.Outcome.MissingBaseRevision.
         */
        NOT_READY,
        /**
         * F-P19-A (pass-0 Phase 6): the held-queue CAS mismatch
         * (`guard.heldQueueConfirmationStale`) — the desktop's confirmationRequired
         * face: the confirmation dialog RE-OPENS with ids re-read from the live
         * projection and the send retries through it. Copy contract: NO refusal
         * notice renders on this outcome (the desktop records no fail settle); the
         * outbox row keeps its FAILED_TERMINAL host-refused verdict one layer down.
         */
        CONFIRMATION_REQUIRED,
    }

    /** Truthful pending state (§14.2 overlay; in-memory, reconciled by the ViewModel). */
    fun observePendingSends(taskId: String): Flow<List<PendingSendView>>

    data class PendingSendView(val commandId: String, val text: String, val state: String, val atMs: Long)

    /** User-gated retry of an UNKNOWN/failed send — SAME commandId (INV-4). */
    suspend fun retrySend(commandId: String): SendOutcome

    // ---- G12 (vc51): the pending-command recovery plane ----

    /**
     * The session's persisted replayable commands (outbox UNKNOWN input-class
     * entries — sendText/sendGoalCommand/compact/createSession, the desktop's
     * pendingCommandReplay.ts set). The in-memory pending overlay dies with the
     * process; these survive and are user-gated, so the recovery banner is their
     * only user-facing surface. Default empty = the modeled-not-wired shape.
     */
    fun observePendingCommandRecovery(taskId: String): Flow<List<RecoverableCommand>> =
        kotlinx.coroutines.flow.flowOf(emptyList())

    data class RecoverableCommand(
        val commandId: String,
        val type: String,
        val text: String,
        val atMs: Long,
    )

    /** §7.5 stop control (SAFE_AGGRESSIVE retry class, §28.6). */
    suspend fun stopGeneration(taskId: String): SendOutcome

    /** §7.5 cancelBackgroundWork (SAFE_AGGRESSIVE). */
    suspend fun cancelBackgroundWork(taskId: String, workId: String): SendOutcome

    /**
     * G6 (vc51): `snoozeInteractionAutoResolution {interactionId}` — pauses the
     * interaction's auto-resolution countdown (the desktop's soft gate; repeat
     * calls are idempotent noops server-side). Default FAILED = modeled-never-sent.
     */
    suspend fun snoozeInteractionAutoResolution(taskId: String, interactionId: String): SendOutcome = SendOutcome.FAILED

    /**
     * G15 (vc51): the background-bash output read for the viewer — the typed
     * [BackgroundBashOutput], the typed [BackgroundBashOutput.Unavailable], or
     * null (the channel refused — honest fault copy).
     */
    suspend fun fetchBackgroundWorkOutput(taskId: String, workId: String): Any? = null

    /** §7.5 queue edits — CAS-guarded (verified set; baseRevision from the projection). */
    suspend fun sendQueuedNow(taskId: String, queueItemId: String): SendOutcome
    suspend fun editQueueItem(taskId: String, queueItemId: String, newText: String): SendOutcome

    // ---- I1 queue (Phase 5A): the two decoded-unsent queue words + the follow-up mode (I2.6) ----

    /** `reorderQueueItem` — the item moves before `beforeQueueItemId` (null = to the end). */
    suspend fun reorderQueueItem(taskId: String, queueItemId: String, beforeQueueItemId: String?): SendOutcome = SendOutcome.FAILED

    /** `setAutoDrain` — the queue's drain toggle (false = paused). */
    suspend fun setAutoDrain(taskId: String, autoDrain: Boolean): SendOutcome = SendOutcome.FAILED

    /** `setFollowupMode {mode: queue|guide}` — turn steering for follow-ups. */
    suspend fun setFollowupMode(taskId: String, mode: String): SendOutcome = SendOutcome.FAILED

    /** G4 (vc51): `deleteQueueItem {queueItemId}` — CAS-guarded (verified set). */
    suspend fun deleteQueueItem(taskId: String, queueItemId: String): SendOutcome = SendOutcome.FAILED

    /** Phase 2 (§11.3): the slash command plane — /compact, /goal send + resume + pause. */
    suspend fun compact(taskId: String): SendOutcome

    /**
     * F-P20-A (pass-0 Phase 6): the goal send carries the OPTIONAL held-queue trio
     * — the host's sendGoalCommand handler rides the same `choice` admission gate
     * as sendText, so a goal answered through the disposition dialog forwards
     * [heldQueueDisposition] + [expectedHeldQueueItemIds] (null = the legacy
     * trio-less shape, byte-identical on the wire).
     */
    suspend fun sendGoal(
        taskId: String,
        objective: String,
        displayText: String,
        heldQueueDisposition: String? = null,
        expectedHeldQueueItemIds: List<String>? = null,
    ): SendOutcome
    suspend fun resumeGoal(taskId: String): SendOutcome

    /**
     * I1-goal (Phase 6A): `pauseGoal {}` — CAS-guarded like resumeGoal (verified
     * desktop set); non-accepted outcomes surface as the typed pause-refused notice.
     */
    suspend fun pauseGoal(taskId: String): SendOutcome = SendOutcome.FAILED

    /**
     * Phase 2 (§11.4, GAP-10): editUserQuery — row-targeted + CAS-guarded (both
     * currencies come from the projection/epoch); the turn replacement arrives as
     * authoritative churn, never an optimistic local edit.
     */
    suspend fun editUserQuery(taskId: String, rowId: Long, entityId: String, newText: String): SendOutcome

    // ---------------------------------------------------------------- Phase 4A row actions (E3.2+I1+N5)

    /**
     * The four row commands the protocol layer modeled with zero senders — all
     * row-targeted + CAS-guarded (both currencies from the projection/epoch, the
     * editUserQuery pattern). Visibility is gated by the ROW'S OWN flags
     * (`actions.canRetry/canFork/canRewindFiles`) — the wire decides, never the phone.
     */
    suspend fun retryTurn(taskId: String, rowId: Long, entityId: String): SendOutcome = SendOutcome.FAILED

    /** forkAssistant: an accepted ack names the CHILD session (the desktop navigates to it). */
    suspend fun forkAssistant(taskId: String, rowId: Long, entityId: String): ForkOutcome = ForkOutcome(SendOutcome.FAILED, null)

    /**
     * G7+G8 (vc51): `createSelectionSideSession` — the selection side session (the
     * selection comes from the row's own text on the phone's action sheet). An
     * accepted ack names the CHILD session; the screen navigates there.
     */
    suspend fun createSelectionSideSession(taskId: String, firstText: String?): ForkOutcome = ForkOutcome(SendOutcome.FAILED, null)

    data class ForkOutcome(val outcome: SendOutcome, val childSessionId: String?)

    /** applyFileRewind on a turnHeader target — workspace-only undo of that turn's files. */
    suspend fun applyFileRewind(taskId: String, rowId: Long, entityId: String): SendOutcome = SendOutcome.FAILED

    /** setAssistantFeedback: `like` | `dislike` | null (clear). The row's `feedback` echo renders the result. */
    suspend fun setAssistantFeedback(taskId: String, rowId: Long, entityId: String, feedback: String?): SendOutcome = SendOutcome.FAILED

    // ---------------------------------------------------------------- Phase 5A (A3.3 + L6.4): workflow runs

    /** `conversationWorkflowRunsV4` — the session's runs; null = unavailable (the panel hides). */
    suspend fun fetchWorkflowRuns(taskId: String): List<com.zcode.android.domain.model.WorkflowRunSummary>? = null

    /**
     * G51 (vc52 Phase 11): the session's workflow-run DELTA plane — the step graphs
     * assembled from the declared `workflowRunDeltas` stream plus the deltas-flowing
     * face (the run list stops polling once deltas flow). Empty plane = no deltas.
     */
    fun observeWorkflowRunPlane(taskId: String): kotlinx.coroutines.flow.Flow<com.zcode.android.domain.model.WorkflowRunPlane> =
        kotlinx.coroutines.flow.flowOf(com.zcode.android.domain.model.WorkflowRunPlane.EMPTY)

    /** `conversationWorkflowRunEventsV4` page (afterSequence paging); null = unavailable. */
    suspend fun fetchWorkflowRunEvents(taskId: String, runId: String, afterSequence: Long?): com.zcode.android.domain.model.WorkflowRunEventsPage? = null

    /** `startSavedWorkflow {name, scope?, args?}` (I1: decoded-unsent until now). */
    suspend fun startSavedWorkflow(taskId: String, name: String, scope: String?, args: Map<String, String>): StartWorkflowOutcome =
        StartWorkflowOutcome(SendOutcome.FAILED, null)

    /**
     * G3 (vc51): `resumeWorkflowRun {workId, name?}` — the desktop's resume gate
     * (`workflowResumeGate.ts`). NOT CAS-guarded (the workflowRuns plane is revision-free,
     * workflow-run-settings-command.ts). Default FAILED = the modeled-never-sent shape.
     */
    suspend fun resumeWorkflowRun(taskId: String, runId: String): SendOutcome = SendOutcome.FAILED

    /**
     * G3: `amendWorkflowRunSettings {workId, subagentModel?, maxConcurrency?}` — omitted
     * field (null here) = keep the current value. NOT CAS-guarded (same plane).
     */
    suspend fun amendWorkflowRunSettings(taskId: String, runId: String, subagentModel: String?, maxConcurrency: Int?): SendOutcome = SendOutcome.FAILED

    // ---- Phase 5B: plans (A3.12) + trajectory/session search (A3.13) ----

    /** `conversationPlansV4 {sessionId}` — the session's plans; null = unavailable. */
    suspend fun fetchPlans(taskId: String): List<com.zcode.android.domain.model.ConversationPlan>? = null

    /** `getModelTrajectory {taskId, limit?}` — the model-call timeline; null = unavailable. */
    suspend fun fetchTrajectory(taskId: String): com.zcode.android.domain.model.TrajectoryResult? = null

    /** `readSessionMessages {sessionId, limit}` — the full message list for client-side search. */
    suspend fun fetchSessionMessages(taskId: String, limit: Int = 200): List<JsonObject> = emptyList()

    /**
     * F-P3-B / N-BM-2 (pass-0 Phase 5): the UNSCRIPTED child's hydrate outcome — the
     * readSessionMessages transcript as local timeline rows + the session's identity
     * title (first user message head; null = none derivable).
     */
    data class UnscriptedHydration(val rows: List<ConversationRow>, val title: String?)

    /**
     * F-P3-B (pass-0 Phase 5): a session the task corpus does NOT carry (`task() ==
     * null` — the automation "Go to session" child shape) never arms the subscribe
     * path, so its timeline starved on skeletons forever. The default composes the
     * already-consumed `readSessionMessages` read ([fetchSessionMessages]) into local
     * timeline rows the ViewModel renders directly. Null = scripted session (the
     * subscribe path owns it — never hydrate over it).
     */
    suspend fun hydrateUnscriptedSession(taskId: String): UnscriptedHydration? {
        if (task(taskId) != null) return null
        val messages = fetchSessionMessages(taskId)
        val rows = UnscriptedTranscript.rowsFor(messages)
        return UnscriptedHydration(rows, UnscriptedTranscript.titleFor(messages, fallback = null))
    }

    /**
     * A3.11: `conversationFileRewindPreviewV4 {sessionId, target, baseRevision, baseLogEpoch}` —
     * what undoing this turn's files WOULD do (safe/unsafe/ignored + the desktop's canApply).
     * Null = unavailable (the confirm falls back to the copy-only sheet).
     */
    suspend fun fetchRewindPreview(taskId: String, rowId: Long, entityId: String): com.zcode.android.domain.model.RewindPreview? = null

    /** The ack's typed reasonCode rides along (StartSavedWorkflowErrors vocabulary). */
    data class StartWorkflowOutcome(val outcome: SendOutcome, val reasonCode: String?)

    /** §20 interaction answer (permission or user-input) through the ONE fail-closed gate. */
    suspend fun answerInteraction(
        interactionId: String,
        optionId: String,
        freeText: String?,
        userInput: Boolean,
    ): AnswerOutcome

    enum class AnswerOutcome { SUBMITTED, RETRYABLE_KEPT, INERT_OPTION, REFINE_REQUIRES_TEXT, NOT_APPROVABLE, DUPLICATE_NO_OP, ALREADY_RESOLVED, UNKNOWN_INTERACTION }

    /** Approvals inbox source (§18.3): open interactions across tasks. */
    fun observeOpenInteractions(): Flow<List<InteractionSummary>>

    data class InteractionSummary(
        val interactionId: String,
        val sessionId: String?,
        val kind: String,
        val lifecycle: String,
        val toolName: String?,
        val createdAtMs: Long,
        /** K4: the task's title resolved from the task store by sessionId; null = unresolved. */
        val taskTitle: String? = null,
        /** L3: one bounded, redacted preview line from the retained payload; null = none. */
        val preview: String? = null,
    )

    /** One-tap approve from the inbox (hydrates the card from the store — §18.3). */
    suspend fun answerFromInbox(interactionId: String, optionId: String, freeText: String?): AnswerOutcome

    /**
     * Phase 7 field: answer a question-type user-input interaction (AskUserQuestion).
     * answers: question text → the selected option values (+ optional custom answer).
     */
    suspend fun answerUserInputQuestions(
        interactionId: String,
        answers: Map<String, List<String>>,
    ): AnswerOutcome

    /**
     * A3.14: DECLINE an elicitation (`resolveInteraction answer {action: decline|cancel}`) —
     * the agent continues on best judgment; the card closes.
     */
    suspend fun declineUserInput(interactionId: String, action: String = "decline"): AnswerOutcome =
        AnswerOutcome.UNKNOWN_INTERACTION

    // ---- ADR-024 (Phase 5D, A3.20): the hooks-trust review ----

    /** `respondWorkspaceHookReview {decision:{action:"trust_selected", reviewItemIds}}`. */
    suspend fun respondHookReview(
        taskId: String,
        hook: com.zcode.android.domain.model.WorkspaceHookReview,
        reviewItemIds: List<String>,
    ): SendOutcome = SendOutcome.FAILED

    /** `toggleWorkspaceHookReviewItem {reviewItemId, enabled}` (editable items only). */
    suspend fun toggleHookReviewItem(taskId: String, hook: com.zcode.android.domain.model.WorkspaceHookReview, reviewItemId: String, enabled: Boolean): SendOutcome = SendOutcome.FAILED

    /** `revokeWorkspaceHookTrust {reviewItemIds}` — the safe direction, still confirmed. */
    suspend fun revokeHookTrust(taskId: String, hook: com.zcode.android.domain.model.WorkspaceHookReview, reviewItemIds: List<String>): SendOutcome = SendOutcome.FAILED

    /** The Settings-side persistent grant — ONLY from the review card's confirmed path. */
    suspend fun grantHookTrust(hook: com.zcode.android.domain.model.WorkspaceHookReview, hookDeclarationDigest: String): Boolean = false

    // ---------------------------------------------------------------- Phase 9 (§43.2-9)

    /**
     * §22 diff source: per-turn pre-parsed hunks (`conversationFileChangesV4`)
     * for the diff viewer. Fails closed as [TurnChangesResult] with a typed error
     * — the viewer renders the failure state (INV-11), never a guessed empty diff.
     */
    suspend fun fetchTurnFileChanges(taskId: String, rowId: Long, entityId: String): TurnChangesResult

    /**
     * Phase 3C (C7): lazy FULL tool output — the desktop's tool-calls slice when the
     * facade has a body; null means "no slice" and the caller renders the row's own
     * retained payload (3.14.5.7961 ships the slice as a `return null` stub).
     */
    suspend fun fetchToolCallOutput(taskId: String, toolCallId: String): String? = null

    /**
     * Phase 3D (A3.1): a bounded preview read of the row's own attachment (thumbnails
     * render in-conversation; the phone sent images it could never see again). Null =
     * refused/unavailable (INV-11: the chip still renders).
     *
     * F-VC59-A: [targetRowId]/[targetEntityId]/[attachmentIndex] are the OWNING row's
     * identity — Desktop 3.18.1's conversation-scoped attachment reads require the
     * `target` + `attachmentIndex` pair on the wire; without them every preview
     * answered the strict-schema fault and rendered "couldn't load, retry" forever.
     */
    suspend fun fetchAttachmentPreview(
        taskId: String,
        ref: String,
        targetRowId: Long,
        targetEntityId: String?,
        attachmentIndex: Int,
    ): ByteArray? = null

    data class TurnChangesResult(
        val changes: com.zcode.android.domain.model.TurnFileChanges?,
        val error: String?,
    )

    /** §28.6 CAS-guarded model switch (echo-reconciled via the `config` projection). */
    suspend fun switchModel(taskId: String, provider: String, model: String, thought: String): SendOutcome

    /** §28.6 CAS-guarded collaboration-mode switch (build|edit|plan|yolo only). */
    suspend fun switchMode(taskId: String, mode: String): SendOutcome

    /**
     * Phase 4C (A3.4): the reasoning-effort switch — `setThoughtLevel` on the shipped
     * facade; the offered levels come from the wire's `config.thoughtLevels` and the
     * result reconciles through the §10.3 `config` echo.
     */
    suspend fun setThoughtLevel(taskId: String, thought: String): SendOutcome = SendOutcome.FAILED

    /**
     * §23.2 composer attachment upload — full transaction (begin→chunks→commit)
     * with per-chunk progress. Cancel = abort (removeUpload). Client-side gates:
     * 20 MiB cap + MIME grammar (fail closed pre-wire).
     */
    suspend fun uploadAttachment(
        taskId: String,
        fileName: String,
        mime: String,
        bytes: ByteArray,
        uploadId: String,
        onProgress: (sent: Int, total: Int) -> Unit,
    ): UploadResult

    /** One-tap retry of a FAILED upload (same uploadId, retained payload). */
    suspend fun retryUpload(taskId: String, uploadId: String): UploadResult

    sealed class UploadResult {
        /** Committed — [ref] rides the sendText payload's `attachments` array. */
        data class Committed(val ref: String, val bytes: Long) : UploadResult()
        data object TooLarge : UploadResult()
        data object BlockedOffline : UploadResult()
        data class Failed(val message: String?) : UploadResult()
    }

    /** Cancel/remove a pending upload (abort transaction + forget its bytes). */
    suspend fun removeUpload(uploadId: String)

    /**
     * §23.3 chunked attachment read (image/video/pdf) → local cache file.
     * Returns the file + media type; null error = success.
     */
    suspend fun fetchAttachment(
        taskId: String,
        ref: String,
        targetRowId: Long?,
        targetEntityId: String?,
        attachmentIndex: Int?,
    ): AttachmentFetchResult

    data class AttachmentFetchResult(
        val file: java.io.File?,
        val mediaType: String?,
        val totalBytes: Long,
        val error: String?,
    )

    /** Pending composer attachments (per task, in-memory — §14.2 Android-owned). */
    fun observeComposerAttachments(taskId: String): Flow<List<ComposerAttachment>>

    data class ComposerAttachment(
        val uploadId: String,
        val fileName: String,
        val mime: String,
        val bytes: Long,
        val state: String,
        val progress: Float,
        val ref: String?,
        /** FIELD (2026-10-04, vc33): retained ONLY while uploading/failed so a
         *  failed chip can RETRY one-tap; nulled on commit/remove (INV-5 bound:
         *  strip is small-count × ≤20 MiB desktop cap). */
        val payload: ByteArray? = null,
    )
}
