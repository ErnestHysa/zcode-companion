package com.zcode.android.features.conversation

import androidx.annotation.VisibleForTesting
import com.zcode.android.core.common.error.AppError
import com.zcode.android.domain.model.ConversationRow
import com.zcode.android.domain.model.StartPlanQuotaBuckets
import com.zcode.android.domain.model.StreamingBuffer
import com.zcode.android.domain.model.Task
import com.zcode.android.domain.state.ConnectionPhase
import com.zcode.android.domain.state.TaskStateMachine
import com.zcode.android.features.conversation.port.ConversationPort
import com.zcode.android.features.conversation.stream.coalesceForUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Conversation screen state (§18.3 row: loading/streaming/offline/error/empty;
 * §19.2 render pipeline). Phase 7 adds the WRITE surface: composer draft, pending
 * sends (§14.2 overlay, reconciled against authoritative rows), the A-side session
 * state (approval cards / user-input / stop / queue / input routing), and the
 * offline/stale block copy (§17.6) — no silent queuing, no guessed success.
 */
data class ConversationUiState(
    val task: Task? = null,
    /**
     * N-BM-2 (pass-0 Phase 5): the UNSCRIPTED child's identity title — the session's
     * first user message head, else the session id. Null for scripted sessions (the
     * task title owns the header) and whenever a Task has materialized.
     */
    val unscriptedTitle: String? = null,
    val rows: List<ConversationRow> = emptyList(),
    /** rowId → streamed text so far (coalesced ≤ ~30 Hz; §19.2). */
    val streaming: Map<Long, String> = emptyMap(),
    val epoch: String? = null,
    val stale: Boolean = false,
    val taskState: TaskStateMachine.State = TaskStateMachine.State.UNKNOWN,
    val phase: ConnectionPhase = ConnectionPhase.UNPAIRED,
    val loading: Boolean = true,
    val hasMoreHistory: Boolean = false,
    /** Total rows in the session (window metadata; null when unknown) — shown in the load-earlier strip. */
    val totalRows: Long? = null,
    /**
     * F-P19-A (pass-0 Phase 6): the held-queue re-confirmation epoch — bumped on
     * every `guard.heldQueueConfirmationStale` ack (and when a gated sheet goal
     * awaits its choice). The composer observes it and re-arms its disposition
     * dialog (the desktop's confirmationRequired face: ids re-read at answer time,
     * no error settle). 0 = no request pending.
     */
    val heldQueueReconfirmation: Int = 0,
    val loadingOlder: Boolean = false,
    val loadOlderError: AppError? = null,
    val historyChanged: Boolean = false,
    // ---- Phase 7 write surface ----
    val draft: String = "",
    /** §9 A-side projection (null = never carried by any frame yet). */
    val sessionState: com.zcode.android.domain.model.SessionProjectionState? = null,
    /** §14.2 pending-send overlay, reconciled against authoritative userInput rows. */
    val pendingSends: List<ConversationPort.PendingSendView> = emptyList(),
    /** One-shot user copy for the last blocked/failed/stale send (§17.6/§33). */
    val sendNotice: SendNotice? = null,
    /** Interaction ids with an in-flight submit (double-tap safety at the UI layer). */
    val busyInteractions: Set<String> = emptySet(),
    // ---- Phase 9 (§43.2-9) ----
    /** §23.2 composer uploads (per task, port-held overlay). */
    val composerAttachments: List<ConversationPort.ComposerAttachment> = emptyList(),
    // ---- Phase 2 (§11.2, GAP-12) ----
    /** The workspace slash-command catalog (workspace-config topic; empty = none). */
    val slashCommands: List<ConversationPort.SlashCommandView> = emptyList(),    // ---- Phase 4C (C2): the other two slash sections ----
    /** Skills / custom+plugin commands / subagents extras (null = not loaded yet). */
    val slashExtras: ConversationPort.SlashExtras? = null,
) {
    val empty: Boolean get() = !loading && rows.isEmpty() && streaming.isEmpty()

    /** Open permission interactions of the authoritative projection (pinned cards). */
    val pendingPermissions: List<com.zcode.android.domain.model.PendingInteraction>
        get() = sessionState?.pendingInteractions
            ?.filter { it.kind == com.zcode.android.domain.model.PendingInteraction.Kind.PERMISSION && it.permission != null }
            ?: emptyList()

    /** Open user-input questions (§20.1 U9 plane). */
    val pendingUserInputs: List<com.zcode.android.domain.model.PendingInteraction>
        get() = sessionState?.pendingInteractions
            ?.filter { it.kind == com.zcode.android.domain.model.PendingInteraction.Kind.USER_INPUT && it.userInput != null }
            ?: emptyList()

    /** Open workspace hook-trust reviews (GAP-A1: ADR-024's card plane — the phone remedy). */
    val pendingHookReviews: List<com.zcode.android.domain.model.PendingInteraction>
        get() = sessionState?.pendingInteractions
            ?.filter { it.kind == com.zcode.android.domain.model.PendingInteraction.Kind.WORKSPACE_HOOK_REVIEW && it.hookReview != null }
            ?: emptyList()

    /** Send enabled: connected (or drafting allowed offline — send blocked at §17.6). */
    val connected: Boolean get() = phase == ConnectionPhase.CONNECTED
}

/** §33-mapped user copy for send-path outcomes (never raw exceptions). */
/**
 * A send-outcome notice. [text] is the English fallback; when [key] is set the UI
 * resolves it per locale (C5-i18n — view models hold no Android resources).
 */
data class SendNotice(
    val text: String,
    val kind: Kind,
    val key: Key? = null,
    val args: List<String> = emptyList(),
) {
    enum class Kind { INFO, WARNING, ERROR }

    enum class Key {
        SWITCH_OFFLINE, SESSION_CHANGED, SWITCH_REFUSED, MODEL_SWITCH_REFUSED, EFFORT_REFUSED,
        ATTACHMENT_TOO_LARGE, ATTACHMENT_OFFLINE, ATTACHMENT_FAILED, ATTACHMENT_RETRY_FAILED,
        // N-BS-1 (pass-0 Phase 7): the mixed-state send's per-send exclusion signal
        // (a ✓ ready chip rode the payload; the ✗ failed chip was silently dropped).
        ATTACHMENT_SENT_WITHOUT,
        // N-BT-1 (pass-0 Phase 7): the row-action stale carries its OWN key — the
        // shared SESSION_CHANGED key renders the switch copy BY KEY (the renderer
        // discards the per-path message), so a stale feedback/retry/fork/rewind
        // rendered "…— try the switch again.".
        ROW_ACTION_STALE,
        COMPACT_REFUSED, GOAL_REFUSED, GOAL_RESUME_REFUSED, GOAL_PAUSE_REFUSED,
        // Phase 4A row actions
        ROW_ACTION_OFFLINE, RETRY_REFUSED, FORK_REFUSED, REWIND_APPLIED, REWIND_REFUSED, FEEDBACK_REFUSED,
        // N-BD-3 (vc52 Phase 10): the LOCAL-gate verdicts (no wire was sent).
        ROW_ACTION_LOCAL_GATE, FORK_LOCAL_GATE,
        // Phase 5A (L6.4 + I1): saved workflows
        WORKFLOW_STARTED, WORKFLOW_REFUSED,
        // T2: the §20-3 resolved-elsewhere answer — typed, never a silent no-op
        ANSWER_ALREADY_RESOLVED,
        // GAP-A15 (pass 13): a SUCCESSFUL hook trust rode ROW_ACTION_OFFLINE, whose
        // renderer mapping is the fixed offline copy — success rendered as failure.
        HOOK_TRUST_APPLIED,
        // G52 (vc52 Phase 11): the desktop's registry-fallback model transition.
        MODEL_TRANSITION,
        // VC61-C06: every remaining ViewModel SendNotice path now carries a typed key.
        SLASH_EMPTY_GOAL, SLASH_UNSUPPORTED_GOAL, SLASH_PLAN_WITH_ATTACHMENTS, PLAN_SWITCH_FAILED,
        SEND_OFFLINE, SEND_STALE, SEND_REFUSED, SEND_UNKNOWN_KEPT, SEND_NOT_READY, SLASH_OFFLINE,
        EDIT_BLANK, EDIT_SENT, EDIT_OFFLINE, EDIT_STALE, EDIT_REFUSED,
        SHARED_CONTEXT_DISCARD_OFFLINE, SHARED_CONTEXT_DISCARD_REFUSED,
        RETRY_PENDING_OFFLINE, RETRY_PENDING_FAILED, STOP_OFFLINE,
        SNOOZE_OFFLINE, SNOOZE_REFUSED, QUEUE_STALE,
        ANSWER_REFINE_REQUIRES_TEXT, ANSWER_NOT_APPROVABLE, ANSWER_RETRYABLE_KEPT,
        ANSWER_DUPLICATE_NO_OP, ANSWERS_RETRYABLE_KEPT, QUESTION_NOT_APPROVABLE,
        REPLAY_OFFLINE, REPLAY_FAILED,
    }
}

@OptIn(kotlinx.coroutines.FlowPreview::class)
class ConversationViewModel(
    private val port: ConversationPort,
    private val scope: CoroutineScope,
    /**
     * G61 (vc52 Phase 13): public for the workbench pane controller's swap check
     * (the pane holds exactly ONE live VM per task — same task = same VM).
     */
    val taskId: String,
) {

    private val _historyChanged = MutableStateFlow(false)
    private val _hasMore = MutableStateFlow(false)
    private val _totalRows = MutableStateFlow<Long?>(null)

    init {
        // FIELD (2026-09-30, vc11): seed §19.4 pagination from the authoritative window
        // metadata (the desktop truncates the initial snapshot — 60-row tail windows over
        // 60k+-seq sessions). Without this the scroll-up prefetch never armed.
        scope.launch {
            port.observeHasMoreHistory(taskId).collect { _hasMore.value = it }
        }
        scope.launch {
            port.observeTotalRows(taskId).collect { _totalRows.value = it }
        }
    }
    private val _loadingOlder = MutableStateFlow(false)
    private val _loadOlderError = MutableStateFlow<AppError?>(null)
    private val _task = MutableStateFlow<Task?>(null)

    /** Raw streaming snapshots, throttled to the render budget (§19.2). */
    @VisibleForTesting
    val streamingCoalesced: StateFlow<Map<Long, String>> = port.observeStreaming(taskId)
        .coalesceForUi(STREAM_FRAME_MS)
        .mapToTextMap()
        .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    private data class RowsEpoch(val rows: List<ConversationRow>, val epoch: String?)
    private data class StaleState(val stale: Boolean, val taskState: TaskStateMachine.State)
    private data class StreamPhase(val streaming: Map<Long, String>, val task: Task?, val phase: ConnectionPhase)
    private data class Flags(
        val hasMore: Boolean,
        val loadingOlder: Boolean,
        val error: AppError?,
        val historyChanged: Boolean,
        /** F-P3-B (pass-0 Phase 5): the unscripted child's readSessionMessages hydrate. */
        val unscripted: UnscriptedState,
    )

    /**
     * F-P3-B (pass-0 Phase 5): the UNSCRIPTED child plane — a session the task corpus
     * does not carry never opens/subscribes, so it rendered skeletons forever. The
     * hydrate's rows render under the timeline while (and only while) no Task has
     * materialized; `resolved` clears the skeleton loading state (an honest empty face
     * when the corpus is empty).
     */
    private data class UnscriptedState(
        val rows: List<ConversationRow> = emptyList(),
        val resolved: Boolean = false,
        /** N-BM-2: the session's identity title (first user message head, else the session id). */
        val title: String? = null,
    )

    private val _unscripted = MutableStateFlow(UnscriptedState())
    private data class WriteState(
        val sessionState: com.zcode.android.domain.model.SessionProjectionState?,
        val pendingSends: List<ConversationPort.PendingSendView>,
        val busy: Set<String>,
        /** FIELD (2026-10-01, vc21 device): the draft is a COMBINE SOURCE — the
         *  TextField is fully state-driven, so live-conversation recompositions can
         *  never re-render it with a stale value mid-typing. */
        val draft: String,
        val composerAttachments: List<ConversationPort.ComposerAttachment>,
    )

    // ---- Phase 7 write state (declared BEFORE the state combine that reads it) ----
    private val _draft = MutableStateFlow("")
    private val _sendNotice = MutableStateFlow<SendNotice?>(null)
    private val _busyInteractions = MutableStateFlow<Set<String>>(emptySet())
    private val _slashCommands = MutableStateFlow<List<ConversationPort.SlashCommandView>>(emptyList())
    private val _slashExtras = MutableStateFlow<ConversationPort.SlashExtras?>(null)
    /**
     * F-P19-A (pass-0 Phase 6): the held-queue re-confirmation epoch — the
     * confirmationRequired face. Bumped on a `guard.heldQueueConfirmationStale`
     * ack (the desktop re-opens its confirmation with re-read ids); the composer
     * observes the epoch and re-arms its disposition dialog.
     */
    private val _heldQueueReconfirmation = MutableStateFlow(0)
    private var slashExtrasLoaded = false
    private var draftLoaded = false
    private var draftSaveJob: kotlinx.coroutines.Job? = null

    val state: StateFlow<ConversationUiState> = combine(
        combine(port.observeRows(taskId), port.observeEpoch(taskId)) { rows, epoch -> RowsEpoch(rows, epoch) },
        combine(port.observeStale(taskId), port.observeTaskState(taskId)) { s, t -> StaleState(s, t) },
        combine(streamingCoalesced, _task, port.phase) { streaming, task, phase -> StreamPhase(streaming, task, phase) },
        combine(_hasMore, _loadingOlder, _loadOlderError, _historyChanged, _unscripted) { h, lo, err, hc, uns ->
            Flags(h, lo, err, hc, uns)
        },
        // GAP-A13: the notice is a COMBINE SOURCE (paired with WriteState) — a
        // `.value` read could not re-emit the state, so a refused slash verb looked
        // like a dead button until an unrelated source fired (the vc21 draft fix,
        // which the notice never got).
        combine(
            combine(
                port.observeSessionState(taskId),
                port.observePendingSends(taskId),
                _busyInteractions,
                _draft,
                port.observeComposerAttachments(taskId),
            ) { s, p, b, d, att -> WriteState(s, p, b, d, att) },
            _sendNotice,
            // F-P19-A: the re-confirmation epoch is a COMBINE SOURCE — a bump must
            // re-emit the state or the composer's dialog re-arm could wait on an
            // unrelated frame (the GAP-A13 notice precedent).
            _heldQueueReconfirmation,
        ) { write, notice, reconfirmation -> write to notice to reconfirmation },
    ) { rowsEpoch, staleState, streamPhase, flags, writeNotice ->
        val write = writeNotice.first.first
        // §14.2 overlay reconciliation: a pending send whose authoritative userInput
        // row has landed is DONE — drop it (max lifetime guard renders it degraded).
        val now = System.currentTimeMillis()
        val authoritativeTexts = rowsEpoch.rows.filterIsInstance<ConversationRow.UserInput>().map { it.text }.toSet()
        val livePending = write.pendingSends.filter { p ->
            p.text !in authoritativeTexts && now - p.atMs < PENDING_MAX_LIFETIME_MS
        }
        // F-P3-B: the unscripted rows render only while no Task has materialized — a
        // late-arriving task hands the surface back to the authoritative repo rows.
        val unscriptedRows = if (streamPhase.task == null) flags.unscripted.rows else emptyList()
        ConversationUiState(
            task = streamPhase.task,
            // N-BM-2: the unscripted child's identity title (task title always wins).
            unscriptedTitle = if (streamPhase.task == null) flags.unscripted.title else null,
            rows = unscriptedRows + rowsEpoch.rows,
            streaming = streamPhase.streaming,
            epoch = rowsEpoch.epoch,
            stale = staleState.stale,
            taskState = staleState.taskState,
            phase = streamPhase.phase,
            loading = unscriptedRows.isEmpty() && streamPhase.streaming.isEmpty() &&
                staleState.taskState == TaskStateMachine.State.UNKNOWN && rowsEpoch.epoch == null &&
                !(streamPhase.task == null && flags.unscripted.resolved),
            hasMoreHistory = flags.hasMore,
            totalRows = _totalRows.value,
            loadingOlder = flags.loadingOlder,
            loadOlderError = flags.error,
            historyChanged = flags.historyChanged,
            draft = write.draft,
            sessionState = write.sessionState,
            pendingSends = livePending,
            sendNotice = writeNotice.first.second,
            heldQueueReconfirmation = writeNotice.second,
            busyInteractions = write.busy,
            composerAttachments = write.composerAttachments,
            slashCommands = _slashCommands.value,
            slashExtras = _slashExtras.value,
        )
    }.stateIn(scope, SharingStarted.Eagerly, ConversationUiState())

    init {
        scope.launch {
            val task = port.task(taskId)
            _task.value = task
            if (task != null) {
                port.open(task)
            } else {
                // F-P3-B (pass-0 Phase 5): the UNSCRIPTED child — the task corpus does
                // not carry this session (the automation "Go to session" shape), so the
                // subscribe path never armed and the timeline starved on skeletons
                // forever. Hydrate via readSessionMessages; an empty corpus resolves the
                // loading state into the honest empty face. N-BM-2: the title carries the
                // session's identity — the first user message's head (the desktop's
                // untitled-session convention), else the raw session id.
                val hydration = port.hydrateUnscriptedSession(taskId)
                if (hydration != null) {
                    _unscripted.value = UnscriptedState(
                        rows = hydration.rows,
                        resolved = true,
                        title = hydration.title ?: taskId,
                    )
                }
            }
        }
        // Phase 2 (§11.2): the workspace catalog (totalRows precedent — read at
        // combine time; the catalog is conflated latest-wins, a stale read is
        // corrected by the next frame).
        scope.launch {
            port.observeSlashCommands(taskId).collect { _slashCommands.value = it }
        }
   
        // Phase 4C (C2): the extras load LAZILY on the first "/" (desktop useSkills
        // enabled-on-trigger), once per session.
        scope.launch {
            port.observeSlashCommands(taskId).collect { _slashCommands.value = it }
        }
    }

    /** Called by the screen when the slash menu becomes visible. */
    fun onSlashMenuOpen() {
        if (slashExtrasLoaded) return
        slashExtrasLoaded = true
        _slashExtras.value = ConversationPort.SlashExtras(emptyList(), null, null, null, null, loading = true)
        scope.launch {
            _slashExtras.value = port.fetchSlashExtras(taskId)
        }
    }

    /**
     * §19.2/§19.4 scroll-back: fired by the screen at the top page edge.
     * Prepending shifts indices, so the screen re-anchors by row key after a
     * successful page (the ViewModel returns rowsAdded for that).
     */
    fun loadOlder(beforeRowId: Long, onResult: (rowsAdded: Int) -> Unit = {}) {
        if (_loadingOlder.value) return
        scope.launch {
            _loadingOlder.value = true
            _loadOlderError.value = null
            try {
                val result = port.loadOlder(taskId, beforeRowId)
                if (result.epochRejected) {
                    // §15-S9: the desktop rewound history while we paged — the page was
                    // rejected with zero mutation; re-anchor to the authoritative tail.
                    _historyChanged.value = true
                    onResult(0) // defined contract: zero rows added, no scroll adjust
                } else {
                    _loadOlderError.value = result.error
                    onResult(result.rowsAdded)
                }
                // F-P36-A: `_hasMore` has ONE writer — the manager's authoritative flow
                // (this VM mirrors it). The page response's hasMore was honest only at
                // its instant; writing it here POISONED the mirror (a later bound trim
                // re-opens history above the cache and no snapshot ever re-emits — the
                // receipted stranded-strip: head rows unreachable for the session). The
                // port re-derives the manager's plane from the store after the page.
            } finally {
                _loadingOlder.value = false
            }
        }
    }

    // ---------------------------------------------------------------- Phase 9 (§43.2-9)

    /** §22 diff source — per-turn pre-parsed hunks for the diff viewer. */
    suspend fun turnFileChanges(rowId: Long, entityId: String): ConversationPort.TurnChangesResult =
        port.fetchTurnFileChanges(taskId, rowId, entityId)

    /** §28.6 echo-reconciled switches (the `config` projection is the truth).
     *  FIELD (2026-10-04, vc33): the outcome was fire-and-forgotten — a rejected/
     *  stale/no-op switch looked exactly like a successful one. Non-acceptance is
     *  now surfaced (§33 copy); acceptance reflects via the §14.2 port overlay. */
    fun switchMode(mode: String) {
        scope.launch {
            when (port.switchMode(taskId, mode)) {
                ConversationPort.SendOutcome.ACCEPTED -> Unit
                ConversationPort.SendOutcome.BLOCKED_OFFLINE ->
                    _sendNotice.value = SendNotice("Offline — the switch was not sent. Nothing changed.", SendNotice.Kind.WARNING, SendNotice.Key.SWITCH_OFFLINE)
                ConversationPort.SendOutcome.STALE ->
                    _sendNotice.value = SendNotice("The session changed on the desktop — try the switch again.", SendNotice.Kind.WARNING, SendNotice.Key.SESSION_CHANGED)
                else ->
                    _sendNotice.value = SendNotice("The desktop refused the switch — nothing changed.", SendNotice.Kind.ERROR, SendNotice.Key.SWITCH_REFUSED)
            }
        }
    }

    /** Phase 4C (A3.4): the wire-driven effort switch (setThoughtLevel; echo-reconciled). */
    fun setThoughtLevel(thought: String) {
        scope.launch {
            when (port.setThoughtLevel(taskId, thought)) {
                ConversationPort.SendOutcome.ACCEPTED -> Unit
                ConversationPort.SendOutcome.BLOCKED_OFFLINE ->
                    _sendNotice.value = SendNotice("Offline — the switch was not sent. Nothing changed.", SendNotice.Kind.WARNING, SendNotice.Key.SWITCH_OFFLINE)
                ConversationPort.SendOutcome.STALE ->
                    _sendNotice.value = SendNotice("The session changed on the desktop — try the switch again.", SendNotice.Kind.WARNING, SendNotice.Key.SESSION_CHANGED)
                else ->
                    _sendNotice.value = SendNotice("The desktop refused the effort switch — nothing changed.", SendNotice.Kind.ERROR, SendNotice.Key.EFFORT_REFUSED)
            }
        }
    }

    fun switchModel(provider: String, model: String, thought: String) {
        scope.launch {
            when (port.switchModel(taskId, provider, model, thought)) {
                ConversationPort.SendOutcome.ACCEPTED -> Unit
                ConversationPort.SendOutcome.BLOCKED_OFFLINE ->
                    _sendNotice.value = SendNotice("Offline — the switch was not sent. Nothing changed.", SendNotice.Kind.WARNING, SendNotice.Key.SWITCH_OFFLINE)
                ConversationPort.SendOutcome.STALE ->
                    _sendNotice.value = SendNotice("The session changed on the desktop — try the switch again.", SendNotice.Kind.WARNING, SendNotice.Key.SESSION_CHANGED)
                else ->
                    _sendNotice.value = SendNotice("The desktop refused the model switch — nothing changed.", SendNotice.Kind.ERROR, SendNotice.Key.MODEL_SWITCH_REFUSED)
            }
        }
    }

    /**
     * F-P31-A (pass-0 Phase 7): the in-flight upload coroutines per uploadId. The
     * transaction may run in ANY caller's scope (the composer's rememberCoroutineScope
     * for a picker arm, this VM's for a retry) — registering the RUNNING job under its
     * uploadId lets a mid-upload Remove cancel the live transaction (the desktop's
     * AbortController parity, pass-32 AI.D) instead of leaving a detached job that
     * resurrects the removed chip. The port's CancellationException branch fires the
     * server-side attachmentAbort on the way out.
     */
    private val uploadJobs = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    private fun trackUploadJob(uploadId: String, job: kotlinx.coroutines.Job) {
        uploadJobs[uploadId] = job
        job.invokeOnCompletion { uploadJobs.remove(uploadId, job) }
    }

    /** §23.2 upload (full transaction; progress surfaces via the port overlay).
     *  FIELD (2026-10-04, vc33): failures were returned but never SHOWN — an upload
     *  into a reconnect window "didn't go through at all". Honest notice now. */
    suspend fun uploadAttachment(fileName: String, mime: String, bytes: ByteArray): ConversationPort.UploadResult {
        val uploadId = "up-" + java.util.UUID.randomUUID().toString()
        // F-P31-A: the caller's coroutine (composer scope or VM scope) is tracked under
        // its uploadId — removeUpload cancels it mid-transaction.
        kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]?.let { trackUploadJob(uploadId, it) }
        val result = port.uploadAttachment(taskId, fileName, mime, bytes, uploadId) { _, _ -> }
        when (result) {
            is ConversationPort.UploadResult.Committed -> Unit
            is ConversationPort.UploadResult.TooLarge ->
                _sendNotice.value = SendNotice("Attachment is over the 20 MB desktop limit — not sent.", SendNotice.Kind.WARNING, SendNotice.Key.ATTACHMENT_TOO_LARGE)
            is ConversationPort.UploadResult.BlockedOffline ->
                _sendNotice.value = SendNotice("Offline — the attachment was not sent. Retry when connected.", SendNotice.Kind.WARNING, SendNotice.Key.ATTACHMENT_OFFLINE)
            is ConversationPort.UploadResult.Failed ->
                _sendNotice.value = SendNotice("Attachment failed to upload (${result.message?.take(60) ?: "connection lost"}) — not sent.", SendNotice.Kind.ERROR, SendNotice.Key.ATTACHMENT_FAILED, listOf(result.message?.take(60) ?: ""))
        }
        return result
    }

    fun removeUpload(uploadId: String) {
        // F-P31-A: cancel the live transaction FIRST (the port's cancellation branch
        // aborts server-side), then the port-side finality remove.
        uploadJobs.remove(uploadId)?.cancel()
        scope.launch {
            port.removeUpload(uploadId)
            // N-BR-1: the second lying window — the removed chip leaves no "not sent"
            // banner standing.
            clearAttachmentNotice()
        }
    }

    /** One-tap retry of a failed attachment chip (payload retained port-side). */
    fun retryUpload(uploadId: String) {
        val job = scope.launch {
            val result = port.retryUpload(taskId, uploadId)
            if (result is ConversationPort.UploadResult.Committed) {
                // N-BR-1 (pass-0 Phase 7): the retry COMMITTED — the "not sent" banner's
                // claim is false; the keyed attachment notice clears. This also closes the
                // CROSS-CHIP window: the banner is per-conversation, so chip B's committed
                // retry clears chip A's stale FAILED banner.
                clearAttachmentNotice()
            } else {
                _sendNotice.value = SendNotice("Attachment retry failed — not sent.", SendNotice.Kind.ERROR, SendNotice.Key.ATTACHMENT_RETRY_FAILED)
            }
        }
        trackUploadJob(uploadId, job)
    }

    /**
     * N-BR-1: clear only the ATTACHMENT-class keyed notices. The banner is
     * per-conversation, so a successful retry/remove clears the lying window (retry
     * committed / chip gone ⇒ "not sent" is false) WITHOUT swallowing an unrelated
     * switch/send notice that happens to be up.
     */
    private fun clearAttachmentNotice() {
        val key = _sendNotice.value?.key ?: return
        if (
            key == SendNotice.Key.ATTACHMENT_OFFLINE ||
            key == SendNotice.Key.ATTACHMENT_FAILED ||
            key == SendNotice.Key.ATTACHMENT_RETRY_FAILED
        ) {
            _sendNotice.value = null
        }
    }

    fun dismissHistoryNotice() {
        _historyChanged.value = false
    }

    fun retryOlder(beforeRowId: Long) = loadOlder(beforeRowId)

    // ---------------------------------------------------------------- Phase 7 write path

    init {
        // §17.4: the persisted draft restores once (process death included). E8 field
        // finding: the store emission can race the user's FIRST keystrokes — an
        // unconditional restore WIPED the just-typed draft (the composer was blank at
        // send: send() read an empty draft and silently no-op'd). The restore applies
        // only when the user has not typed; user content ALWAYS wins.
        scope.launch {
            port.observeDraft(taskId).collect { stored ->
                if (!draftLoaded) {
                    draftLoaded = true
                    if (!stored.isNullOrEmpty() && _draft.value.isEmpty()) {
                        _draft.value = stored
                    }
                }
            }
        }
    }

    /** Composer change: in-memory immediately, Room at the §17.4 300 ms debounce. */
    fun onDraftChange(text: String) {
        _draft.value = text
        draftSaveJob?.cancel()
        draftSaveJob = scope.launch {
            kotlinx.coroutines.delay(DRAFT_DEBOUNCE_MS)
            port.saveDraft(taskId, text)
        }
    }

    fun dismissSendNotice() {
        _sendNotice.value = null
    }

    /**
     * Send (§17.5/§17.6): the coordinator blocks offline (the draft is preserved —
     * E8); ACCEPTED clears the draft (the message is now the authoritative plane's
     * concern); STALE/FAILED/UNKNOWN surface truthful copy (§33) with the draft kept.
     */
    fun send(
        heldQueueDisposition: String? = null,
        /** G49 (vc52 Phase 13): the ONE-SHOT requestedDelivery override ("startNow"|"queue"|"guide"). */
        requestedDelivery: String? = null,
        /** G50 (vc52 Phase 13): the CAS queue ids beside the disposition choice. */
        expectedHeldQueueItemIds: List<String>? = null,
    ) {
        // F-P20-A (pass-0 Phase 6): the sheet's gated goal stashed while the
        // disposition dialog was pending routes the ANSWER to the goal, not the
        // unrelated composer draft. A non-null disposition only ever arrives from a
        // dialog answer (dispatchSend passes nulls otherwise), so a plain draft send
        // can never be misrouted into the stashed goal.
        pendingGoalObjective?.let { goal ->
            pendingGoalObjective = null
            scope.launch { sendGoalWithChoice(goal, heldQueueDisposition, expectedHeldQueueItemIds) }
            return
        }
        val text = _draft.value
        // N-BH-1 (vc52 Phase 9): a READY staged attachment is submittable on its own
        // (the GAP-A9 desktop contract — hasDraftToSubmit counts attachments; the wire
        // accepts an empty text with attachments). The blank gate refused the natural
        // sketch flow (sketch → Done → Send dead-ended until the user invented text).
        val readyAttachments = state.value.composerAttachments.any { it.state == "ready" && it.ref != null }
        if (text.isBlank() && !readyAttachments) return
        scope.launch {
            // Phase 2 (§11.3, GAP-12): the desktop's slash grammar gates the send —
            // ready composer attachments block the whole plane (desktop parity).
            val readyAttachments = state.value.composerAttachments.count { it.state == "ready" && it.ref != null }
            when (val dispatch = parseVisibleSlashCommand(text, readyAttachments)) {
                null -> routeSendPrompt(text, heldQueueDisposition, requestedDelivery, expectedHeldQueueItemIds)
                is SlashDispatch.Compact -> sendSlash(
                    { port.compact(taskId) },
                    text,
                    failureNotice = "Compact was refused by the desktop" +
                        " (it may already be running or an active turn blocks it).",
                    failureKey = SendNotice.Key.COMPACT_REFUSED,
                    acceptedClearsDraft = true,
                )
                is SlashDispatch.SendGoal -> sendSlash(
                    // F-P20-A (pass-0 Phase 6): the composer's G50 dialog already ran
                    // for slash sends (the pass-21 receipt) — its answer rides the
                    // goal wire now instead of being silently discarded (the host's
                    // sendGoalCommand admission consumes the same trio as sendText).
                    {
                        port.sendGoal(
                            taskId, dispatch.objective, dispatch.displayText,
                            heldQueueDisposition, expectedHeldQueueItemIds,
                        )
                    },
                    text,
                    failureNotice = "The goal update was refused by the desktop.",
                    failureKey = SendNotice.Key.GOAL_REFUSED,
                )
                is SlashDispatch.ResumeGoal -> sendSlash(
                    { port.resumeGoal(taskId) },
                    text,
                    failureNotice = "Goal resume was refused (the conversation may have moved — try again).",
                    failureKey = SendNotice.Key.GOAL_RESUME_REFUSED,
                )
                is SlashDispatch.PauseGoal -> sendSlash(
                    { port.pauseGoal(taskId) },
                    text,
                    failureNotice = "Goal pause was refused (the goal may not be pausable right now).",
                    failureKey = SendNotice.Key.GOAL_PAUSE_REFUSED,
                )
                is SlashDispatch.EmptyGoal -> refuseSlash(
                    "/goal needs a goal text — e.g. \"/goal finish the report\".",
                    SendNotice.Key.SLASH_EMPTY_GOAL,
                )
                is SlashDispatch.UnsupportedGoal -> refuseSlash(
                    "The desktop does not support \"/goal ${dispatch.action}\" here — manage it on the desktop.",
                    SendNotice.Key.SLASH_UNSUPPORTED_GOAL,
                    listOf(dispatch.action),
                )
                is SlashDispatch.UnsupportedPlanShortcut -> refuseSlash(
                    "Plan mode cannot start with attachments attached — remove them and retry.",
                    SendNotice.Key.SLASH_PLAN_WITH_ATTACHMENTS,
                )
                is SlashDispatch.PlanShortcut -> {
                    // Desktop: the command only CONFIGURES the shortcut (mode + this
                    // submission's planEnabled) — the task text then rides plain sendText.
                    when (port.switchMode(taskId, "plan")) {
                        ConversationPort.SendOutcome.ACCEPTED -> routeSendPrompt(
                            dispatch.task.ifBlank { "" },
                            heldQueueDisposition,
                            requestedDelivery,
                            expectedHeldQueueItemIds,
                            skipEmpty = true,
                        )
                        else -> _sendNotice.value = SendNotice(
                            "Could not switch to plan mode — the plan shortcut was not sent.",
                            SendNotice.Kind.WARNING,
                            SendNotice.Key.PLAN_SWITCH_FAILED,
                        )
                    }
                }
            }
        }
    }

    /** Plain sendText (null dispatch = ordinary prompt; custom slash text rides raw). */
    private suspend fun routeSendPrompt(
        text: String,
        heldQueueDisposition: String?,
        requestedDelivery: String? = null,
        expectedHeldQueueItemIds: List<String>? = null,
        skipEmpty: Boolean = false,
    ) {
        if (skipEmpty && text.isBlank()) {
            // Empty /plan only edits the mode (the desktop returns "sent" without a send).
            _sendNotice.value = null
            draftSaveJob?.cancel()
            _draft.value = ""
            port.clearDraft(taskId)
            return
        }
        // N-BS-1 (pass-0 Phase 7): the send payload carries ONLY ready chips — a
        // ✗ failed chip in the strip is silently EXCLUDED and the message goes out as
        // if complete. Snapshot the pre-send strip so an ACCEPTED send can surface the
        // exclusion (the user's only other trace was the lingering ✗ chip).
        val excludedChips = state.value.composerAttachments
            .filter { it.state == "failed" }
        when (port.sendPrompt(taskId, text, heldQueueDisposition, requestedDelivery, expectedHeldQueueItemIds)) {
            ConversationPort.SendOutcome.ACCEPTED -> {
                if (excludedChips.isNotEmpty()) {
                    // N-BS-1: the per-send signal — the message went out WITHOUT the
                    // failed chip. (Overwrites the empty ACCEPTED notice by design:
                    // the exclusion is the honest face of THIS send.)
                    _sendNotice.value = SendNotice(
                        "Sent without ${excludedChips.first().fileName} — the upload failed.",
                        SendNotice.Kind.WARNING,
                        SendNotice.Key.ATTACHMENT_SENT_WITHOUT,
                        listOf(excludedChips.first().fileName),
                    )
                } else {
                    _sendNotice.value = null
                }
                draftSaveJob?.cancel()
                _draft.value = ""
                port.clearDraft(taskId)
            }
            ConversationPort.SendOutcome.BLOCKED_OFFLINE ->
                _sendNotice.value = SendNotice(
                    "You're offline — the draft is saved on this phone. Reconnect to send.",
                    SendNotice.Kind.WARNING,
                    SendNotice.Key.SEND_OFFLINE,
                )
            ConversationPort.SendOutcome.STALE ->
                _sendNotice.value = SendNotice(
                    "Conversation changed on the desktop — please try again.",
                    SendNotice.Kind.WARNING,
                    SendNotice.Key.SEND_STALE,
                )
            ConversationPort.SendOutcome.CONFIRMATION_REQUIRED ->
                // F-P19-A (pass-0 Phase 6): the held-queue CAS mismatch — the
                // desktop's confirmationRequired face. NO notice renders (the
                // desktop records no fail settle); the disposition dialog
                // re-arms with ids re-read from the live projection at answer
                // time, and the preserved draft re-sends through it.
                requestHeldQueueReconfirmation()
            ConversationPort.SendOutcome.FAILED ->
                // FIELD (vc22): a FAILED outcome is now an authoritative DESKTOP
                // rejection (the command reached it) — never "connection lost".
                _sendNotice.value = SendNotice(
                    "The desktop refused the send — see diagnostics (fault reason recorded).",
                    SendNotice.Kind.ERROR,
                    SendNotice.Key.SEND_REFUSED,
                )
            ConversationPort.SendOutcome.UNKNOWN_KEPT ->
                _sendNotice.value = SendNotice(
                    "Send outcome unknown (connection lost). Retry from the pending list — it will not be duplicated.",
                    SendNotice.Kind.WARNING,
                    SendNotice.Key.SEND_UNKNOWN_KEPT,
                )
            // N-BD-3: the enum-wide exhaustiveness arm — sendText's coordinator path
            // never produces a local gate, but if one ever did, the honest copy is
            // "try again", never a desktop refusal.
            ConversationPort.SendOutcome.NOT_READY ->
                _sendNotice.value = SendNotice(
                    "Still syncing — the message wasn't sent. Try again in a moment.",
                    SendNotice.Kind.WARNING,
                    SendNotice.Key.SEND_NOT_READY,
                )
        }
    }

    /** Fire a slash command; an accepted dispatch clears the draft, failures preserve it. */
    private suspend fun sendSlash(
        fire: suspend () -> ConversationPort.SendOutcome,
        originalText: String,
        failureNotice: String,
        failureKey: SendNotice.Key,
        acceptedClearsDraft: Boolean = true,
    ) {
        when (fire()) {
            ConversationPort.SendOutcome.ACCEPTED -> {
                _sendNotice.value = null
                if (acceptedClearsDraft) {
                    draftSaveJob?.cancel()
                    _draft.value = ""
                    port.clearDraft(taskId)
                }
            }
            ConversationPort.SendOutcome.BLOCKED_OFFLINE ->
                _sendNotice.value = SendNotice(
                    "You're offline — the command was not sent and the draft is preserved.",
                    SendNotice.Kind.WARNING,
                    SendNotice.Key.SLASH_OFFLINE,
                )
            ConversationPort.SendOutcome.CONFIRMATION_REQUIRED ->
                // F-P19-A (pass-0 Phase 6): the desktop re-opens the confirmation on
                // the slash path too (V.B: both sendText and slash map the guard
                // reasonCode to confirmationRequired). The preserved slash draft
                // re-parses to the same dispatch when the re-armed dialog answers.
                requestHeldQueueReconfirmation()
            else -> _sendNotice.value = SendNotice(failureNotice, SendNotice.Kind.WARNING, failureKey)
        }
    }

    /** F-P19-A: bump the re-confirmation epoch — the composer re-arms its G50 dialog. */
    private fun requestHeldQueueReconfirmation() {
        _heldQueueReconfirmation.value += 1
    }

    // ---------------------------------------------------------------- F-P20-A (pass-0 Phase 6): the sheet's held-queue goal gate

    /**
     * The sheet goal awaiting its held-queue disposition choice (the sheet bypasses
     * [send], so its choice flows through the stash + the composer's re-armed
     * dialog). Non-null = the next dialog answer sends THE GOAL, never the draft.
     */
    private var pendingGoalObjective: String? = null

    /**
     * F-P20-A sheet half: the context sheet's Set-goal under a CHOICE routing — the
     * objective is stashed and the disposition dialog re-arms (the desktop
     * pre-gates its goal send through the confirmation dialog, W.B). The user's
     * answer rides [send] into [sendGoalWithChoice]; a dismissal drops the stash.
     */
    fun stageGoalForChoice(objective: String) {
        if (objective.isBlank()) return
        pendingGoalObjective = objective
        requestHeldQueueReconfirmation()
    }

    /** The dialog was dismissed without answering — the staged goal never sends. */
    fun cancelGoalForChoice() {
        pendingGoalObjective = null
    }

    /** Refusal path: NOTHING goes on the wire, the draft is preserved (desktop warn parity). */
    private fun refuseSlash(notice: String, key: SendNotice.Key, args: List<String> = emptyList()) {
        _sendNotice.value = SendNotice(notice, SendNotice.Kind.WARNING, key, args)
    }

    // ---------------------------------------------------------------- G26 (vc51): goal affordances

    /**
     * The sheet's "Set goal" affordance — the SAME wire path the /goal slash rides
     * (sendGoalCommand), so the refusal banners (A13's notices) fire identically.
     * F-P20-A: the sheet's choice gate hands the answered trio here; nulls keep the
     * legacy trio-less shape. The sheet UI itself gates BEFORE the wire
     * (SessionContextSheet's disposition dialog) — this signature only carries what
     * the user answered.
     */
    fun setGoal(
        objective: String,
        heldQueueDisposition: String? = null,
        expectedHeldQueueItemIds: List<String>? = null,
    ) {
        if (objective.isBlank()) return
        scope.launch {
            sendGoalWithChoice(objective, heldQueueDisposition, expectedHeldQueueItemIds)
        }
    }

    /** F-P20-A: the goal send with the (optional) answered trio + the typed faces. */
    private suspend fun sendGoalWithChoice(
        objective: String,
        heldQueueDisposition: String?,
        expectedHeldQueueItemIds: List<String>?,
    ) {
        when (port.sendGoal(taskId, objective, "/goal $objective", heldQueueDisposition, expectedHeldQueueItemIds)) {
            ConversationPort.SendOutcome.ACCEPTED -> Unit
            ConversationPort.SendOutcome.BLOCKED_OFFLINE ->
                _sendNotice.value = SendNotice("Offline — the goal was not sent.", SendNotice.Kind.WARNING, SendNotice.Key.GOAL_REFUSED)
            ConversationPort.SendOutcome.CONFIRMATION_REQUIRED ->
                // F-P19-A/F-P20-A: the goal's own CAS mismatch — re-stash and re-open
                // the confirmation (the desktop's slash-path re-open parity); the
                // answer re-sends THE GOAL with fresh ids.
                stageGoalForChoice(objective)
            else ->
                _sendNotice.value = SendNotice("The goal update was refused by the desktop.", SendNotice.Kind.ERROR, SendNotice.Key.GOAL_REFUSED)
        }
    }

    /** The sheet's pause icon — the /goal pause wire path (CAS-guarded in the port). */
    fun pauseGoalFromSheet() {
        scope.launch {
            when (port.pauseGoal(taskId)) {
                ConversationPort.SendOutcome.ACCEPTED -> Unit
                ConversationPort.SendOutcome.BLOCKED_OFFLINE ->
                    _sendNotice.value = SendNotice("Offline — the goal was not paused.", SendNotice.Kind.WARNING, SendNotice.Key.GOAL_PAUSE_REFUSED)
                else ->
                    _sendNotice.value = SendNotice("Goal pause was refused (the goal may not be pausable right now).", SendNotice.Kind.ERROR, SendNotice.Key.GOAL_PAUSE_REFUSED)
            }
        }
    }

    /** The sheet's resume icon — the /goal resume wire path. */
    fun resumeGoalFromSheet() {
        scope.launch {
            when (port.resumeGoal(taskId)) {
                ConversationPort.SendOutcome.ACCEPTED -> Unit
                ConversationPort.SendOutcome.BLOCKED_OFFLINE ->
                    _sendNotice.value = SendNotice("Offline — the goal was not resumed.", SendNotice.Kind.WARNING, SendNotice.Key.GOAL_RESUME_REFUSED)
                else ->
                    _sendNotice.value = SendNotice("Goal resume was refused (the conversation may have moved — try again).", SendNotice.Kind.ERROR, SendNotice.Key.GOAL_RESUME_REFUSED)
            }
        }
    }

    /**
     * GAP-10 (§11.4): the confirmed edit — the desktop re-asks the turn; the
     * replacement arrives as authoritative churn (row.removed + row.appended or
     * an epoch move). Blank replacements are refused client-side (desktop gate).
     */
    fun editUserQuery(rowId: Long, entityId: String, newText: String) {
        if (newText.isBlank()) {
            _sendNotice.value = SendNotice(
                "An edit needs new text — nothing was sent.",
                SendNotice.Kind.WARNING,
                SendNotice.Key.EDIT_BLANK,
            )
            return
        }
        scope.launch {
            when (port.editUserQuery(taskId, rowId, entityId, newText)) {
                ConversationPort.SendOutcome.ACCEPTED -> {
                    _sendNotice.value = SendNotice(
                        "Edit sent — the turn is being re-asked.",
                        SendNotice.Kind.INFO,
                        SendNotice.Key.EDIT_SENT,
                    )
                }
                ConversationPort.SendOutcome.BLOCKED_OFFLINE ->
                    _sendNotice.value = SendNotice(
                        "You're offline — the edit was not sent.",
                        SendNotice.Kind.WARNING,
                        SendNotice.Key.EDIT_OFFLINE,
                    )
                ConversationPort.SendOutcome.STALE ->
                    _sendNotice.value = SendNotice(
                        "The conversation moved on the desktop — the edit was not applied. Try again.",
                        SendNotice.Kind.WARNING,
                        SendNotice.Key.EDIT_STALE,
                    )
                else ->
                    _sendNotice.value = SendNotice(
                        "The edit was refused by the desktop (a conflicting change may exist — check on the desktop).",
                        SendNotice.Kind.ERROR,
                        SendNotice.Key.EDIT_REFUSED,
                    )
            }
        }
    }

    // ---------------------------------------------------------------- Phase 4A row actions (E3.2+I1+N5)

    private val _forkedSession = MutableStateFlow<String?>(null)

    /** One-shot: the CHILD session an accepted fork created — the screen navigates there, then consumes. */
    val forkedSession: StateFlow<String?> = _forkedSession.asStateFlow()

    fun consumeForkedSession() {
        _forkedSession.value = null
    }

    // ---------------------------------------------------------------- Phase 5A (A3.3 + L6.4): workflow runs

    private val _workflowRuns = MutableStateFlow<List<com.zcode.android.domain.model.WorkflowRunSummary>?>(null)

    /** The session's workflow runs (`conversationWorkflowRunsV4`); null = not loaded / unavailable → the panel hides. */
    val workflowRuns: StateFlow<List<com.zcode.android.domain.model.WorkflowRunSummary>?> = _workflowRuns.asStateFlow()

    /** The run detail sheet's data: the run + its event timeline (paged by afterSequence). */
    data class OpenWorkflowRun(
        val run: com.zcode.android.domain.model.WorkflowRunSummary,
        val events: List<com.zcode.android.domain.model.WorkflowRunEvent>,
        val hasMore: Boolean,
        val loading: Boolean,
        val unavailable: Boolean,
    )

    private val _openRun = MutableStateFlow<OpenWorkflowRun?>(null)
    val openWorkflowRun: StateFlow<OpenWorkflowRun?> = _openRun.asStateFlow()

    /** G51: the open run's delta-assembled step graph (null = no deltas seen for it). */
    private val _openRunGraph = MutableStateFlow<com.zcode.android.domain.model.WorkflowRunGraph?>(null)
    val openRunGraph: StateFlow<com.zcode.android.domain.model.WorkflowRunGraph?> = _openRunGraph.asStateFlow()

    private var workflowTicker: kotlinx.coroutines.Job? = null

    /**
     * G51 (vc52 Phase 11): true once the declared `workflowRunDeltas` stream has
     * delivered a run delta — the ~8s `conversationWorkflowRunsV4` poll ticker
     * STOPS (and never starts) while deltas flow (the desktop's push stream is
     * the fresher source; the pass-23 291-calls/40min polling observation is the
     * defect this closes).
     */
    private val _runDeltasFlowing = MutableStateFlow(false)
    val runDeltasFlowing: StateFlow<Boolean> = _runDeltasFlowing.asStateFlow()

    /** The last plane deltaCount folded into the run summaries (the fold cursor). */
    private var appliedRunDeltaCount = 0L

    init {
        // A3.3: the run list follows the projection — every revision change re-reads it
        // (debounced), and a ticker keeps LIVE runs fresh between frames (status, not events).
        scope.launch {
            // VC61-L5: the revision echo (config attach, control frames, queue edits)
            // used to refetch BOTH workflow/plans RPCs on EVERY bump — x33 in the field
            // census for 6 opens. Refetch only when the revision actually advanced past
            // the last fetch; explicit verbs and the delta plane still refresh.
            var lastFetchedRevision: Long? = null
            state.map { it.sessionState?.revision }.distinctUntilChanged().debounce(400).collect { revision ->
                if (revision != null && lastFetchedRevision != null && revision <= lastFetchedRevision!!) return@collect
                if (revision != null) lastFetchedRevision = revision
                refreshWorkflowRuns()
                refreshPlans()
            }
        }
        // G51: the delta consumer — fold the plane's unseen deltas into the run
        // summaries, expose the graphs to the sheet, and stop the poll ticker.
        scope.launch {
            port.observeWorkflowRunPlane(taskId).collect { plane ->
                _runDeltasFlowing.value = plane.deltasSeen
                _openRun.value?.let { open ->
                    plane.graphs[open.run.runId]?.let { graph -> _openRunGraph.value = graph }
                }
                if (plane.deltaCount > appliedRunDeltaCount) {
                    if (plane.deltaCount - appliedRunDeltaCount > com.zcode.android.domain.model.WorkflowRunPlane.RECENT_TAIL) {
                        // Attached late (or the tail overran the window): resync once
                        // from the poll plane, then fold forward from here.
                        appliedRunDeltaCount = plane.deltaCount
                        refreshWorkflowRuns()
                    } else {
                        for (delta in plane.recentDeltas.takeLast((plane.deltaCount - appliedRunDeltaCount).toInt())) {
                            val next = com.zcode.android.domain.model.applyWorkflowRunDeltaToSummaries(_workflowRuns.value, delta)
                            if (next != null) _workflowRuns.value = next
                        }
                        appliedRunDeltaCount = plane.deltaCount
                        _workflowRuns.value?.let { runs ->
                            _openRun.value?.let { open -> runs.firstOrNull { it.runId == open.run.runId }?.let { _openRun.value = open.copy(run = it) } }
                        }
                    }
                }
                // Deltas flowing: the poll ticker is no longer the freshness source.
                if (plane.deltasSeen) workflowTicker?.cancel()
            }
        }
        // G52: the registry-fallback model transition — a typed INFO notice once per
        // transition eventId (the desktop shows a toast; the phone never showed
        // anything for this silently-dropped state key).
        scope.launch {
            state.map { it.sessionState?.modelTransition }.distinctUntilChanged().collect { transition ->
                if (transition == null) return@collect
                if (transition.eventId == lastAnnouncedTransitionId) return@collect
                lastAnnouncedTransitionId = transition.eventId
                _sendNotice.value = SendNotice(
                    "The desktop switched the model from ${transition.fromModel} to ${transition.toModel} (registry fallback) — the session continues on the new model.",
                    SendNotice.Kind.INFO,
                    SendNotice.Key.MODEL_TRANSITION,
                    listOf(transition.fromModel, transition.toModel),
                )
            }
        }
    }

    /** G52: the last announced registry-fallback transition (one notice per eventId). */
    private var lastAnnouncedTransitionId: String? = null

    fun refreshWorkflowRuns() {
        scope.launch {
            val runs = port.fetchWorkflowRuns(taskId)
            _workflowRuns.value = runs
            // Keep the open sheet's run status in step with the list.
            _openRun.value?.let { open -> runs?.firstOrNull { it.runId == open.run.runId }?.let { _openRun.value = open.copy(run = it) } }
            val live = runs?.any { it.status.isLive } == true
            // G51: the poll ticker NEVER starts while the delta stream is flowing —
            // the desktop's pushes are the fresher source and the poll is the waste.
            if (live && !_runDeltasFlowing.value && workflowTicker?.isActive != true) {
                workflowTicker = scope.launch {
                    while (true) {
                        // F-P1-D: the ≥30 s floor — the old 8 s drum fired 48
                        // conversationWorkflowRunsV4 reads in one ~6.5-min session,
                        // continuously while idle/backgrounded. The delta plane (G51)
                        // replaces this poll entirely when it flows.
                        kotlinx.coroutines.delay(POLL_FLOOR_MS)
                        // G51: a delta arriving mid-window ends the ticker immediately.
                        if (_runDeltasFlowing.value) break
                        val latest = port.fetchWorkflowRuns(taskId) ?: break
                        _workflowRuns.value = latest
                        _openRun.value?.let { open -> latest.firstOrNull { it.runId == open.run.runId }?.let { _openRun.value = open.copy(run = it) } }
                        if (latest.none { it.status.isLive }) break
                    }
                }
            }
        }
    }

    /** Open a run: the first events page loads; `loadMoreRunEvents` pages forward. */
    fun openWorkflowRun(run: com.zcode.android.domain.model.WorkflowRunSummary) {
        _openRun.value = OpenWorkflowRun(run, emptyList(), hasMore = false, loading = true, unavailable = false)
        scope.launch {
            val page = port.fetchWorkflowRunEvents(taskId, run.runId, afterSequence = null)
            _openRun.value = _openRun.value?.takeIf { it.run.runId == run.runId }?.copy(
                events = page?.events ?: emptyList(),
                hasMore = page?.hasMore ?: false,
                loading = false,
                unavailable = page == null,
            )
        }
    }

    fun loadMoreRunEvents() {
        val open = _openRun.value ?: return
        if (open.loading || !open.hasMore) return
        _openRun.value = open.copy(loading = true)
        scope.launch {
            val after = open.events.maxOfOrNull { it.sequence }
            val page = port.fetchWorkflowRunEvents(taskId, open.run.runId, afterSequence = after)
            _openRun.value = _openRun.value?.takeIf { it.run.runId == open.run.runId }?.copy(
                events = open.events + (page?.events ?: emptyList()),
                hasMore = page?.hasMore ?: false,
                loading = false,
                unavailable = page == null && open.events.isEmpty(),
            )
        }
    }

    fun closeWorkflowRun() {
        _openRun.value = null
        _openRunGraph.value = null
    }

    // ---------------------------------------------------------------- G3 (vc51): run resume + settings amend

    /**
     * G3: the run sheet's Resume — `resumeWorkflowRun {workId}`. Acceptance refreshes the
     * runs list, which steps the open sheet's run in place (the sheet reflects the new
     * state); a refusal notices (the run may be superseded/not resumable on the desktop).
     */
    fun resumeWorkflowRun(run: com.zcode.android.domain.model.WorkflowRunSummary) {
        scope.launch {
            when (port.resumeWorkflowRun(taskId, run.runId)) {
                ConversationPort.SendOutcome.ACCEPTED -> {
                    refreshWorkflowRuns()
                    _sendNotice.value = SendNotice("Run resumed", SendNotice.Kind.INFO, SendNotice.Key.WORKFLOW_STARTED, listOf(run.label ?: run.runId))
                }
                ConversationPort.SendOutcome.BLOCKED_OFFLINE ->
                    _sendNotice.value = SendNotice("Not connected", SendNotice.Kind.WARNING, SendNotice.Key.ROW_ACTION_OFFLINE)
                else ->
                    _sendNotice.value = SendNotice("The desktop refused the resume.", SendNotice.Kind.ERROR, SendNotice.Key.WORKFLOW_REFUSED, listOf("resumeWorkflowRun"))
            }
        }
    }

    /** G3: the amend sheet — `amendWorkflowRunSettings {workId, subagentModel?, maxConcurrency?}`. */
    fun amendWorkflowRunSettings(run: com.zcode.android.domain.model.WorkflowRunSummary, subagentModel: String?, maxConcurrency: Int?) {
        scope.launch {
            when (port.amendWorkflowRunSettings(taskId, run.runId, subagentModel, maxConcurrency)) {
                ConversationPort.SendOutcome.ACCEPTED -> {
                    refreshWorkflowRuns()
                    _sendNotice.value = SendNotice("Run settings applied", SendNotice.Kind.INFO, SendNotice.Key.WORKFLOW_STARTED, listOf(run.label ?: run.runId))
                }
                ConversationPort.SendOutcome.BLOCKED_OFFLINE ->
                    _sendNotice.value = SendNotice("Not connected", SendNotice.Kind.WARNING, SendNotice.Key.ROW_ACTION_OFFLINE)
                else ->
                    _sendNotice.value = SendNotice("The desktop refused the settings change.", SendNotice.Kind.ERROR, SendNotice.Key.WORKFLOW_REFUSED, listOf("amendWorkflowRunSettings"))
            }
        }
    }

    // ---------------------------------------------------------------- ADR-024 (Phase 5D): hooks trust

    /** Trust the CHECKED hooks — the confirm sheet fires this (never a trust-all). */
    fun trustHooks(hook: com.zcode.android.domain.model.WorkspaceHookReview, reviewItemIds: List<String>) {
        scope.launch {
            val outcome = port.respondHookReview(taskId, hook, reviewItemIds)
            _sendNotice.value = when (outcome) {
                ConversationPort.SendOutcome.ACCEPTED -> SendNotice(
                    "Trusted ${reviewItemIds.size} hook(s) — the session continues.",
                    SendNotice.Kind.INFO,
                    // GAP-A15: NOT ROW_ACTION_OFFLINE — that key's renderer mapping is the
                    // fixed offline copy; a successful trust rendered as "the action was
                    // not sent" on the rig while `grantWorkspaceHookTrust ok` rode the wire.
                    SendNotice.Key.HOOK_TRUST_APPLIED,
                    listOf(reviewItemIds.size.toString()),
                )
                else -> SendNotice("The desktop refused the hook trust.", SendNotice.Kind.ERROR, SendNotice.Key.WORKFLOW_REFUSED, listOf("trust_selected"))
            }
        }
    }

    fun revokeHooks(hook: com.zcode.android.domain.model.WorkspaceHookReview, reviewItemIds: List<String>) {
        scope.launch { port.revokeHookTrust(taskId, hook, reviewItemIds) }
    }

    fun toggleHookItem(hook: com.zcode.android.domain.model.WorkspaceHookReview, reviewItemId: String, enabled: Boolean) {
        scope.launch { port.toggleHookReviewItem(taskId, hook, reviewItemId, enabled) }
    }

    /** The persistent grant — the card's confirmed path only (ADR-024 decision 4). */
    fun grantHookTrust(hook: com.zcode.android.domain.model.WorkspaceHookReview, hookDeclarationDigest: String) {
        scope.launch { port.grantHookTrust(hook, hookDeclarationDigest) }
    }

    // ---------------------------------------------------------------- Phase 5B (A3.12 + A3.13)

    private val _plans = MutableStateFlow<List<com.zcode.android.domain.model.ConversationPlan>?>(null)

    /** The plans projection (`conversationPlansV4`); null = unavailable → the panel hides. */
    val plans: StateFlow<List<com.zcode.android.domain.model.ConversationPlan>?> = _plans.asStateFlow()

    private val _trajectory = MutableStateFlow<com.zcode.android.domain.model.TrajectoryResult?>(null)

    /** The model-call timeline (`getModelTrajectory`); null = not loaded / unavailable. */
    val trajectory: StateFlow<com.zcode.android.domain.model.TrajectoryResult?> = _trajectory.asStateFlow()

    data class SessionSearchResult(val role: String, val head: String)

    private val _sessionSearch = MutableStateFlow<List<SessionSearchResult>?>(null)

    /** Matches of the current session-search query (null = no query / not run). */
    val sessionSearch: StateFlow<List<SessionSearchResult>?> = _sessionSearch.asStateFlow()

    fun refreshPlans() {
        scope.launch { _plans.value = port.fetchPlans(taskId) }
    }

    /**
     * N-CB-1: the trajectory fetch's EXPLICIT in-flight flag — the sheet's loading
     * face. The old caller derivation (`trajectory == null && showTrajectory`) was
     * true EXACTLY when trajectory was null, so every fetch fault (the typed fault
     * receipted spinning through a full relay swap) rendered an eternal loading bar
     * and the honest `trajectory_unavailable` face was structurally unreachable.
     */
    private val _trajectoryLoading = MutableStateFlow(false)
    val trajectoryLoading: StateFlow<Boolean> = _trajectoryLoading.asStateFlow()

    /** The trajectory loads when the sheet opens (A3.13); reopen re-fires (the retry). */
    fun loadTrajectory() {
        scope.launch {
            _trajectoryLoading.value = true
            try {
                _trajectory.value = port.fetchTrajectory(taskId)
            } finally {
                _trajectoryLoading.value = false
            }
        }
    }

    /** Client-side search over `readSessionMessages` (role + content contains, case-insensitive). */
    fun searchSession(query: String) {
        if (query.isBlank()) {
            _sessionSearch.value = null
            return
        }
        scope.launch {
            val needle = query.trim().lowercase()
            _sessionSearch.value = port.fetchSessionMessages(taskId)
                .mapNotNull { msg ->
                    val role = msg.str6("role") ?: return@mapNotNull null
                    val content = listOf("content", "text", "summary").firstNotNullOfOrNull { msg.str6(it) } ?: return@mapNotNull null
                    if (!content.lowercase().contains(needle)) return@mapNotNull null
                    SessionSearchResult(role, content.take(200))
                }
        }
    }

    private fun JsonObject.str6(key: String): String? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.content

    /** L6.4 + I1: `startSavedWorkflow` in THIS session; the ack's typed reason feeds the notice. */
    fun startSavedWorkflow(name: String, scope: String?, args: Map<String, String>) {
        this.scope.launch {
            val result = port.startSavedWorkflow(taskId, name, scope, args)
            _sendNotice.value = when (result.outcome) {
                ConversationPort.SendOutcome.ACCEPTED -> if (result.reasonCode == null) {
                    refreshWorkflowRuns()
                    SendNotice("Workflow started", SendNotice.Kind.INFO, SendNotice.Key.WORKFLOW_STARTED, listOf(name))
                } else {
                    SendNotice("The desktop refused the workflow (${result.reasonCode})", SendNotice.Kind.ERROR, SendNotice.Key.WORKFLOW_REFUSED, listOf(result.reasonCode))
                }
                ConversationPort.SendOutcome.BLOCKED_OFFLINE -> SendNotice("Not connected", SendNotice.Kind.WARNING, SendNotice.Key.ROW_ACTION_OFFLINE)
                else -> SendNotice("The desktop refused the workflow", SendNotice.Kind.ERROR, SendNotice.Key.WORKFLOW_REFUSED, listOf(result.reasonCode ?: "start_failed"))
            }
        }
    }

    /** retryTurn — accepted is silent (the re-asked turn is the feedback; desktop logs refusals only). */
    fun retryTurn(rowId: Long, entityId: String) {
        scope.launch {
            rowActionNotice(port.retryTurn(taskId, rowId, entityId), refusedText = "The desktop refused the retry — nothing changed.", refusedKey = SendNotice.Key.RETRY_REFUSED)
        }
    }

    /**
     * I2.4 (Phase 6A): the compaction notice's Retry affordance — the same `/compact`
     * path the slash command rides (desktop compactOperationLock surfaces as the typed
     * ack), so a failed marker re-arms compaction without touching the draft.
     */
    fun retryCompaction() {
        scope.launch {
            when (port.compact(taskId)) {
                ConversationPort.SendOutcome.ACCEPTED -> _sendNotice.value = null
                ConversationPort.SendOutcome.BLOCKED_OFFLINE -> _sendNotice.value =
                    SendNotice("You're offline — the command was not sent and the draft is preserved.", SendNotice.Kind.WARNING)
                else -> _sendNotice.value = SendNotice(
                    "Compact was refused by the desktop (it may already be running or an active turn blocks it).",
                    SendNotice.Kind.WARNING,
                    SendNotice.Key.COMPACT_REFUSED,
                )
            }
        }
    }

    /** forkAssistant — the desktop switches to the child session in place (SessionPane.tsx:3039). */
    fun forkAssistant(rowId: Long, entityId: String) {
        scope.launch {
            val result = port.forkAssistant(taskId, rowId, entityId)
            if (result.outcome == ConversationPort.SendOutcome.ACCEPTED) {
                _sendNotice.value = null
                _forkedSession.value = result.childSessionId
                return@launch
            }
            rowActionNotice(
                result.outcome,
                refusedText = "Could not fork the conversation — the desktop refused it.",
                refusedKey = SendNotice.Key.FORK_REFUSED,
                // N-BD-3: the recorded face — a locally-gated fork said "the desktop
                // refused it" although NO wire was sent (ConversationViewModel.kt:917).
                localGateText = "The conversation state isn't ready to fork yet — try again in a moment.",
                localGateKey = SendNotice.Key.FORK_LOCAL_GATE,
            )
        }
    }

    // ---------------------------------------------------------------- G11 (vc51): the quota banner

    /**
     * The in-conversation quota banner (the desktop's ConversationQuotaBanner):
     * the ADR-020 entitlement read classifies the active model's buckets; the
     * low verdict shows ONCE per reminder key (the desktop's reminder-dedup),
     * the exhausted verdict always shows. Null = nothing to show.
     */
    private val _quotaBanner = MutableStateFlow<StartPlanQuotaBuckets.Verdict?>(null)
    val quotaBanner: StateFlow<StartPlanQuotaBuckets.Verdict?> = _quotaBanner.asStateFlow()

    private var quotaReminderDismissed: String? = null

    init {
        scope.launch {
            val snapshot = port.fetchQuotaEntitlement() ?: return@launch
            val modelId = state.value.sessionState?.config?.model
            _quotaBanner.value = StartPlanQuotaBuckets.verdict(snapshot, modelId) { key -> key == quotaReminderDismissed }
        }
    }

    /** The banner's dismiss: the reminder key is SEEN — the same period never re-raises. */
    fun dismissQuotaBanner() {
        quotaReminderDismissed = _quotaBanner.value?.reminderKey ?: return
        _quotaBanner.value = null
    }

    // ---------------------------------------------------------------- G10 (vc51): suggested prompts

    /**
     * The rotation cursor: one pane per conversation open — the PROCESS-WIDE
     * counter advances per open (the desktop's panes do the same across tabs).
     */
    private val promptCursor: Int = promptCursorCounter.incrementAndGet()

    fun prefillDraft(text: String) {
        onDraftChange(text)
        draftSaveJob?.cancel()
    }

    /** Exposed for the screen (the rotation advances per pane open). */
    fun suggestedPromptCursor(): Int = promptCursor

    fun discardSharedContext() {
        val import = state.value.sessionState?.sharedContextImport ?: return
        val contextId = import.contextId ?: return
        scope.launch {
            when (port.discardSharedContext(taskId, contextId)) {
                ConversationPort.SendOutcome.ACCEPTED -> Unit
                ConversationPort.SendOutcome.BLOCKED_OFFLINE ->
                    _sendNotice.value = SendNotice(
                        "Offline — the context was not discarded.",
                        SendNotice.Kind.WARNING,
                        SendNotice.Key.SHARED_CONTEXT_DISCARD_OFFLINE,
                    )
                else ->
                    _sendNotice.value = SendNotice(
                        "The desktop refused the discard.",
                        SendNotice.Kind.ERROR,
                        SendNotice.Key.SHARED_CONTEXT_DISCARD_REFUSED,
                    )
            }
        }
    }

    /**
     * G7+G8: the selection side session (the row action sheet's "Ask in a side
     * session") — an accepted ack names the CHILD session; the screen navigates
     * there (the forkedSession channel, reused).
     */
    fun createSelectionSideSession(firstText: String?) {
        scope.launch {
            val result = port.createSelectionSideSession(taskId, firstText)
            if (result.outcome == ConversationPort.SendOutcome.ACCEPTED) {
                _sendNotice.value = null
                _forkedSession.value = result.childSessionId
                return@launch
            }
            rowActionNotice(
                result.outcome,
                refusedText = "Could not start the side session — the desktop refused it.",
                refusedKey = SendNotice.Key.FORK_REFUSED,
            )
        }
    }

    /** applyFileRewind on the turn — the confirm step lives in the UI (desktop rewindDialog parity). */
    fun applyFileRewind(rowId: Long, entityId: String) {
        scope.launch {
            when (val outcome = port.applyFileRewind(taskId, rowId, entityId)) {
                ConversationPort.SendOutcome.ACCEPTED ->
                    _sendNotice.value = SendNotice("File changes from that turn were undone.", SendNotice.Kind.INFO, SendNotice.Key.REWIND_APPLIED)
                else -> rowActionNotice(outcome, refusedText = "The file undo request failed — nothing was changed.", refusedKey = SendNotice.Key.REWIND_REFUSED)
            }
        }
    }

    /** setAssistantFeedback — accepted is silent; the row's `feedback` echo is the truth. */
    fun setAssistantFeedback(rowId: Long, entityId: String, feedback: String?) {
        scope.launch {
            rowActionNotice(port.setAssistantFeedback(taskId, rowId, entityId, feedback), refusedText = "The desktop refused the feedback — nothing changed.", refusedKey = SendNotice.Key.FEEDBACK_REFUSED)
        }
    }

    private fun rowActionNotice(
        outcome: ConversationPort.SendOutcome,
        refusedText: String,
        refusedKey: SendNotice.Key,
        localGateText: String = "Still syncing — the action wasn't sent. Try again in a moment.",
        localGateKey: SendNotice.Key = SendNotice.Key.ROW_ACTION_LOCAL_GATE,
    ) {
        when (outcome) {
            ConversationPort.SendOutcome.ACCEPTED -> Unit
            ConversationPort.SendOutcome.BLOCKED_OFFLINE ->
                _sendNotice.value = SendNotice("Offline — the action was not sent. Nothing changed.", SendNotice.Kind.WARNING, SendNotice.Key.ROW_ACTION_OFFLINE)
            // N-BD-3: a LOCAL gate (projection not ready) — no wire ever left, so the
            // honest copy is "try again", never "the desktop refused".
            ConversationPort.SendOutcome.NOT_READY ->
                _sendNotice.value = SendNotice(localGateText, SendNotice.Kind.WARNING, localGateKey)
            ConversationPort.SendOutcome.STALE ->
                // N-BT-1 (pass-0 Phase 7): the row-action stale carries its OWN key —
                // the shared SESSION_CHANGED key renders "…— try the SWITCH again."
                // BY KEY and discards this per-path message; the row-action copy
                // ("…— try again.") needs its own resource.
                _sendNotice.value = SendNotice("The session changed on the desktop — try again.", SendNotice.Kind.WARNING, SendNotice.Key.ROW_ACTION_STALE)
            else -> _sendNotice.value = SendNotice(refusedText, SendNotice.Kind.ERROR, refusedKey)
        }
    }

    /** User-gated retry of an UNKNOWN send — SAME commandId (INV-4, no duplicate). */
    fun retryPendingSend(commandId: String) {
        scope.launch {
            when (port.retrySend(commandId)) {
                ConversationPort.SendOutcome.ACCEPTED -> _sendNotice.value = null
                ConversationPort.SendOutcome.BLOCKED_OFFLINE ->
                    _sendNotice.value = SendNotice(
                        "Still offline — nothing was duplicated.",
                        SendNotice.Kind.WARNING,
                        SendNotice.Key.RETRY_PENDING_OFFLINE,
                    )
                else -> _sendNotice.value = SendNotice(
                    "Retry failed — the message is kept.",
                    SendNotice.Kind.ERROR,
                    SendNotice.Key.RETRY_PENDING_FAILED,
                )
            }
        }
    }

    fun stopGeneration() {
        scope.launch {
            val outcome = port.stopGeneration(taskId)
            if (outcome == ConversationPort.SendOutcome.BLOCKED_OFFLINE) {
                _sendNotice.value = SendNotice(
                    "Offline — reconnect to stop the agent.",
                    SendNotice.Kind.WARNING,
                    SendNotice.Key.STOP_OFFLINE,
                )
            }
        }
    }

    fun cancelBackgroundWork(workId: String) {
        scope.launch { port.cancelBackgroundWork(taskId, workId) }
    }

    /**
     * G6: snooze the interaction's auto-resolution (the card's "keep waiting"
     * affordance). Non-accepted outcomes surface the honest copy; the desktop's
     * idempotent noop lands as `noop` (accepted-class) on repeats.
     */
    fun snoozeInteraction(interactionId: String) {
        scope.launch {
            when (port.snoozeInteractionAutoResolution(taskId, interactionId)) {
                ConversationPort.SendOutcome.ACCEPTED -> Unit
                ConversationPort.SendOutcome.BLOCKED_OFFLINE ->
                    _sendNotice.value = SendNotice(
                        "Offline — the snooze was not sent.",
                        SendNotice.Kind.WARNING,
                        SendNotice.Key.SNOOZE_OFFLINE,
                    )
                else ->
                    _sendNotice.value = SendNotice(
                        "The desktop refused the snooze.",
                        SendNotice.Kind.ERROR,
                        SendNotice.Key.SNOOZE_REFUSED,
                    )
            }
        }
    }

    /** G15: the background-bash output read for the viewer sheet. */
    suspend fun fetchBackgroundWorkOutput(workId: String): Any? =
        port.fetchBackgroundWorkOutput(taskId, workId)

    fun sendQueuedNow(queueItemId: String) {
        scope.launch {
            if (port.sendQueuedNow(taskId, queueItemId) == ConversationPort.SendOutcome.STALE) {
                _sendNotice.value = SendNotice(
                    "Queue changed on the desktop — please try again.",
                    SendNotice.Kind.WARNING,
                    SendNotice.Key.QUEUE_STALE,
                )
            }
        }
    }

    fun editQueueItem(queueItemId: String, newText: String) {
        scope.launch {
            if (port.editQueueItem(taskId, queueItemId, newText) == ConversationPort.SendOutcome.STALE) {
                _sendNotice.value = SendNotice(
                    "Queue changed on the desktop — please try again.",
                    SendNotice.Kind.WARNING,
                    SendNotice.Key.QUEUE_STALE,
                )
            }
        }
    }

    // ---------------------------------------------------------------- I1 queue (Phase 5A): reorder · drain · follow-up

    private fun queueStaleNotice(outcome: ConversationPort.SendOutcome) {
        if (outcome == ConversationPort.SendOutcome.STALE) {
            _sendNotice.value = SendNotice(
                "Queue changed on the desktop — please try again.",
                SendNotice.Kind.WARNING,
                SendNotice.Key.QUEUE_STALE,
            )
        }
    }

    /** `reorderQueueItem` — the item moves before [beforeQueueItemId] (null = to the end). */
    fun reorderQueueItem(queueItemId: String, beforeQueueItemId: String?) {
        scope.launch { queueStaleNotice(port.reorderQueueItem(taskId, queueItemId, beforeQueueItemId)) }
    }

    /**
     * Move an item up/down one slot — computes the desktop's `beforeQueueItemId` from the
     * CURRENT projection order (the same shape a drag-drop produces): moving up targets the
     * item currently above; moving down targets the item two below (or null = end).
     */
    fun moveQueueItem(queueItemId: String, delta: Int) {
        val items = state.value.sessionState?.queue?.items?.map { it.queueItemId } ?: return
        val index = items.indexOf(queueItemId)
        if (index < 0) return
        val target = index + delta
        if (target < 0 || target >= items.size || delta == 0) return
        val before = when {
            delta < 0 -> items[target]
            target + 1 < items.size -> items[target + 1]
            else -> null
        }
        reorderQueueItem(queueItemId, before)
    }

    /** `setAutoDrain` — the queue's drain toggle (false pauses sending). */
    fun setAutoDrain(autoDrain: Boolean) {
        scope.launch { queueStaleNotice(port.setAutoDrain(taskId, autoDrain)) }
    }

    /** `setFollowupMode {queue|guide}` — the follow-up steering (I2.6). */
    fun setFollowupMode(mode: String) {
        scope.launch { queueStaleNotice(port.setFollowupMode(taskId, mode)) }
    }

    /** G4 (vc51): `deleteQueueItem` — remove a queued follow-up without dispatching it. */
    fun deleteQueueItem(queueItemId: String) {
        scope.launch { queueStaleNotice(port.deleteQueueItem(taskId, queueItemId)) }
    }

    /** §20 answer through the ONE fail-closed gate (double-tap-safe via busy set). */
    fun answerInteraction(interactionId: String, optionId: String, freeText: String?, userInput: Boolean) {
        if (interactionId in _busyInteractions.value) return
        _busyInteractions.value = _busyInteractions.value + interactionId
        scope.launch {
            try {
                when (port.answerInteraction(interactionId, optionId, freeText, userInput)) {
                    ConversationPort.AnswerOutcome.REFINE_REQUIRES_TEXT ->
                        _sendNotice.value = SendNotice(
                            "Add the refinement text first.",
                            SendNotice.Kind.WARNING,
                            SendNotice.Key.ANSWER_REFINE_REQUIRES_TEXT,
                        )
                    ConversationPort.AnswerOutcome.NOT_APPROVABLE ->
                        _sendNotice.value = SendNotice(
                            "This request can't be answered here — check the desktop.",
                            SendNotice.Kind.ERROR,
                            SendNotice.Key.ANSWER_NOT_APPROVABLE,
                        )
                    ConversationPort.AnswerOutcome.RETRYABLE_KEPT ->
                        _sendNotice.value = SendNotice(
                            "Answer not confirmed — retry when connected.",
                            SendNotice.Kind.WARNING,
                            SendNotice.Key.ANSWER_RETRYABLE_KEPT,
                        )
                    // T2: the resolved-elsewhere answer is SAYABLE — typed copy, not silence.
                    ConversationPort.AnswerOutcome.ALREADY_RESOLVED ->
                        _sendNotice.value = SendNotice(
                            "Already handled on the desktop.",
                            SendNotice.Kind.INFO,
                            SendNotice.Key.ANSWER_ALREADY_RESOLVED,
                        )
                    // F-27-A (vc52 Phase 7): the typed duplicate is SAYABLE too — the
                    // answer is already in flight (a live outbox entry holds it), so a
                    // tap is not lost silently. The coordinator's authoritative
                    // re-list reset handles the re-pended card; this is the residual
                    // honest notice, never a silent no-op.
                    ConversationPort.AnswerOutcome.DUPLICATE_NO_OP ->
                        _sendNotice.value = SendNotice(
                            "Answer already in flight — waiting for the desktop.",
                            SendNotice.Kind.INFO,
                            SendNotice.Key.ANSWER_DUPLICATE_NO_OP,
                        )
                    else -> Unit // SUBMITTED / INERT (button disabled) are silent
                }
            } finally {
                _busyInteractions.value = _busyInteractions.value - interactionId
            }
        }
    }

    /** Phase 7 field: AskUserQuestion answers through the ONE fail-closed gate. */
    /** A3.14: decline the elicitation (the agent continues on best judgment). */
    fun declineUserInput(interactionId: String) {
        if (interactionId in _busyInteractions.value) return
        _busyInteractions.value = _busyInteractions.value + interactionId
        scope.launch {
            try {
                port.declineUserInput(interactionId, "decline")
            } finally {
                _busyInteractions.value = _busyInteractions.value - interactionId
            }
        }
    }

    fun answerUserInputQuestions(interactionId: String, answers: Map<String, List<String>>) {
        if (interactionId in _busyInteractions.value) return
        _busyInteractions.value = _busyInteractions.value + interactionId
        scope.launch {
            try {
                when (port.answerUserInputQuestions(interactionId, answers)) {
                    ConversationPort.AnswerOutcome.RETRYABLE_KEPT ->
                        _sendNotice.value = SendNotice(
                            "Answers not confirmed — retry when connected.",
                            SendNotice.Kind.WARNING,
                            SendNotice.Key.ANSWERS_RETRYABLE_KEPT,
                        )
                    ConversationPort.AnswerOutcome.NOT_APPROVABLE ->
                        _sendNotice.value = SendNotice(
                            "This question can't be answered here — check the desktop.",
                            SendNotice.Kind.ERROR,
                            SendNotice.Key.QUESTION_NOT_APPROVABLE,
                        )
                    else -> Unit
                }
            } finally {
                _busyInteractions.value = _busyInteractions.value - interactionId
            }
        }
    }

    private fun kotlinx.coroutines.flow.Flow<List<StreamingBuffer>>.mapToTextMap(): kotlinx.coroutines.flow.Flow<Map<Long, String>> =
        this.map { buffers -> buffers.associate { it.rowId to it.text } }

    /**
     * GAP-A3/G14 (vc51): conversation teardown (the holder's onCleared on entry
     * pop) — the port releases the session's subscription on the wire. Must stay
     * usable from a cancelling scope: the port implementation launches on its own.
     */
    fun onTeardown() {
        runCatching { port.close(taskId) }
    }

    // ---------------------------------------------------------------- G12 (vc51): pending-command recovery

    /**
     * The session's persisted replayable commands (outbox UNKNOWN input-class
     * entries). The recovery banner renders this; [replayPendingCommands] resends
     * each with its SAME commandId (INV-4 — no duplicate). Failed replays surface
     * the typed sendNotice (honest copy, the entry is kept).
     */
    private val _pendingRecovery = MutableStateFlow<List<ConversationPort.RecoverableCommand>>(emptyList())
    val pendingRecovery: StateFlow<List<ConversationPort.RecoverableCommand>> = _pendingRecovery.asStateFlow()

    init {
        scope.launch {
            port.observePendingCommandRecovery(taskId).collect { _pendingRecovery.value = it }
        }
    }

    /** The banner's Replay: one user-gated retry per entry, then refresh the notice. */
    fun replayPendingCommands() {
        val commands = _pendingRecovery.value.toList()
        if (commands.isEmpty()) return
        scope.launch {
            var lastOutcome: ConversationPort.SendOutcome? = null
            for (command in commands) {
                lastOutcome = port.retrySend(command.commandId)
            }
            when (lastOutcome) {
                ConversationPort.SendOutcome.ACCEPTED -> _sendNotice.value = null
                ConversationPort.SendOutcome.BLOCKED_OFFLINE ->
                    _sendNotice.value = SendNotice(
                        "Still offline — nothing was duplicated. The messages are kept.",
                        SendNotice.Kind.WARNING,
                        SendNotice.Key.REPLAY_OFFLINE,
                    )
                else ->
                    _sendNotice.value = SendNotice(
                        "Replay failed — the message is kept (the desktop may have refused it).",
                        SendNotice.Kind.ERROR,
                        SendNotice.Key.REPLAY_FAILED,
                    )
            }
        }
    }

    companion object {
        /** ≈30 Hz coalescing budget (§19.2 frame-budget aligned). */
        const val STREAM_FRAME_MS = 33L

        /** G10: the process-wide pane-open rotation counter. */
        val promptCursorCounter = java.util.concurrent.atomic.AtomicInteger(0)

        /** §17.4 keystroke debounce. */
        const val DRAFT_DEBOUNCE_MS = 300L

        /** §14.3: a pending send older than this renders as degraded, never as progress. */
        const val PENDING_MAX_LIFETIME_MS = 60_000L

        /**
         * F-P1-D: the live-run poll ticker's cadence floor — the old 8 s drum fired
         * 48+ `conversationWorkflowRunsV4` reads per ~6.5-min session even fully idle.
         */
        const val POLL_FLOOR_MS = 30_000L
    }
}

/** Compact label for the app-bar trailing status ("Connected · Running"). */
fun taskStateLabel(state: TaskStateMachine.State): String? = when (state) {
    TaskStateMachine.State.IDLE -> "Idle"
    TaskStateMachine.State.RUNNING, TaskStateMachine.State.LOADING -> "Running"
    TaskStateMachine.State.WAITING_FOR_PERMISSION, TaskStateMachine.State.WAITING_FOR_USER -> "Waiting"
    TaskStateMachine.State.COMPLETED -> "Completed"
    TaskStateMachine.State.FAILED -> "Failed"
    TaskStateMachine.State.CANCELLED -> "Stopped"
    TaskStateMachine.State.UNKNOWN -> null
}

/** VC61-C02: localized string resource for [taskStateLabel]. */
@androidx.annotation.StringRes
fun taskStateLabelRes(state: TaskStateMachine.State): Int? = when (state) {
    TaskStateMachine.State.IDLE -> R.string.status_state_idle
    TaskStateMachine.State.RUNNING, TaskStateMachine.State.LOADING -> R.string.status_state_running
    TaskStateMachine.State.WAITING_FOR_PERMISSION, TaskStateMachine.State.WAITING_FOR_USER -> R.string.status_state_waiting
    TaskStateMachine.State.COMPLETED -> R.string.status_state_completed
    TaskStateMachine.State.FAILED -> R.string.status_state_failed
    TaskStateMachine.State.CANCELLED -> R.string.status_state_stopped
    TaskStateMachine.State.UNKNOWN -> null
}

/**
 * N-BF-2 (vc52 Phase 7) — CONTRACT, decided 2026-11-09 from the desktop: the
 * session bar's running label derives from `control.phase` when the LIVE control
 * plane disagrees with the TASK projection. Grounding: the composer already
 * morphs on `control.canStop`/`stopState` (WriteComponents) and Stop → the idle
 * control patch restores Send — the header now follows the SAME plane, so the
 * pass-36 face ("Connected · Completed" above a running Stop morph) is gone.
 * When `control.phase` is null/idle/anything-but-running, the task label stands
 * unchanged (the completed-task header never regresses). The task projection is
 * a static index echo; control is the session's live truth.
 */
fun sessionBarStatusLabel(taskState: TaskStateMachine.State, controlPhase: String?): String? {
    if (controlPhase == "running") {
        return when (taskState) {
            TaskStateMachine.State.RUNNING, TaskStateMachine.State.LOADING,
            TaskStateMachine.State.WAITING_FOR_PERMISSION, TaskStateMachine.State.WAITING_FOR_USER,
            -> taskStateLabel(taskState) // already running/waiting: the finer label stands
            else -> "Running" // COMPLETED/FAILED/CANCELLED/IDLE/UNKNOWN + a live running turn → Running
        }
    }
    return taskStateLabel(taskState)
}

/** VC61-C02: localized string resource for [sessionBarStatusLabel]. */
@androidx.annotation.StringRes
fun sessionBarStatusLabelRes(taskState: TaskStateMachine.State, controlPhase: String?): Int? {
    if (controlPhase == "running") {
        return when (taskState) {
            TaskStateMachine.State.RUNNING, TaskStateMachine.State.LOADING,
            TaskStateMachine.State.WAITING_FOR_PERMISSION, TaskStateMachine.State.WAITING_FOR_USER,
            -> taskStateLabelRes(taskState)
            else -> R.string.status_state_running
        }
    }
    return taskStateLabelRes(taskState)
}

/** VC61-C02: localized string resource mirroring [com.zcode.android.domain.model.GoalState.turnKindLabel]. */
@androidx.annotation.StringRes
fun turnKindLabelRes(kind: String?): Int? = when (kind) {
    "primaryTurn" -> R.string.work_kind_generating
    "foregroundSubagent" -> R.string.work_kind_running_subagents
    "compact" -> R.string.work_kind_compacting
    "goalVerifier" -> R.string.work_kind_verifying_goal
    "goalContinuation" -> R.string.work_kind_continuing_goal
    "turnSteer" -> R.string.work_kind_steering
    else -> null
}
