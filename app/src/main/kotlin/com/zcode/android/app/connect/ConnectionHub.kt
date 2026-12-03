package com.zcode.android.app.connect

import com.zcode.android.app.pairing.wsUrlForOrigin
import com.zcode.android.core.common.error.AppError
import com.zcode.android.core.common.log.ZLog
import com.zcode.android.core.security.vault.CredentialVault
import com.zcode.android.core.transport.ConnectionStateMachine
import com.zcode.android.core.transport.EndpointDescriptor
import com.zcode.android.core.transport.EndpointKind
import com.zcode.android.core.transport.ErrorMapping
import com.zcode.android.core.transport.AppTransport
import com.zcode.android.core.transport.DirectTransport
import com.zcode.android.core.transport.RelayTransport
import com.zcode.android.core.transport.ServerInfo
import com.zcode.android.core.transport.TransportFailure
import com.zcode.android.data.session.ConversationGateway
import com.zcode.android.data.session.RecoveryCoordinator
import com.zcode.android.data.session.RelayConversationGateway
import com.zcode.android.domain.ids.EndpointId
import com.zcode.android.domain.ids.SessionId
import com.zcode.android.domain.ids.WorkspaceIdentityKey
import com.zcode.android.domain.model.Endpoint
import com.zcode.android.domain.model.Task
import com.zcode.android.domain.model.TaskStatus
import com.zcode.android.domain.repo.ConversationRepository
import com.zcode.android.domain.repo.EndpointRepository
import com.zcode.android.domain.repo.InteractionRepository
import com.zcode.android.domain.repo.JournalRepository
import com.zcode.android.domain.repo.TaskRepository
import com.zcode.android.domain.state.ConnectionPhase
import com.zcode.android.domain.state.TaskStateMachine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject

/**
 * App-level connection lifecycle owner (Phase 6 §43.2-6.1/6.5): after pairing, this
 * is what keeps the phone honestly connected —
 *
 *  cold start (paired) → connect+auth (RelayTransport owns the §14.4.1 machine and
 *  its reconnect loop) → bootstrap/workspace-list → task projection persistence
 *  (§17.3) → live `workspace-list-updated` pushes refresh the list (≤ 2 s of event,
 *  §48 U2).
 *
 * Conversation sessions are attached through the Phase 5 [RecoveryCoordinator]
 * (journal restore + subscribe + escalation). INV-2/INV-6: this is the ONLY app
 * component that touches the transport; features see state through ports only.
 */
class ConnectionHub(
    /** The RELAY transport (§11.4 Option A). The relay pairing/credential flows bind here. */
    private val transport: RelayTransport,
    /** The DIRECT transport (§11.4 Option B, Phase 10) — token capability from the vault. */
    private val directTransport: DirectTransport,
    private val vault: CredentialVault,
    private val taskRepo: TaskRepository,
    private val conversationRepo: ConversationRepository,
    private val journalRepo: JournalRepository,
    private val interactions: InteractionRepository,
    private val endpointRepo: EndpointRepository,
    private val preferences: com.zcode.android.domain.repo.PreferencesRepository,
    /** Phase 7: the REAL outbox + drafts (the Phase 6 OutboxStub is retired). */
    private val outbox: com.zcode.android.domain.repo.OutboxRepository,
    private val drafts: com.zcode.android.domain.repo.DraftRepository,
    private val scope: CoroutineScope,
    internal val log: ZLog,
    /**
     * F-37-A: where the add-endpoint probe's blocking HTTP call runs — never the caller's
     * dispatcher (the Settings dialog calls [addDirectEndpoint] from Main).
     */
    private val probeDispatcher: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.IO,
    /** F-VC55-B: Relay V2 HTTP client for cold-start WS2 tokens + automatic device re-bind. */
    private val v2Client: com.zcode.android.core.transport.RelayV2Client =
        com.zcode.android.core.transport.RelayV2Client(log = log),
) {

    /**
     * Phase 8: the §15-S12 notification reconciliation port (the §24 broker). Set by
     * the composition root right after construction — the recovery coordinator is
     * created LAZILY (ensureCoordinator), so the port is always bound before use.
     */
    var notificationRecords: RecoveryCoordinator.NotificationRecordPort? = null

    /**
     * Phase 10: per-transport gateway cache (INV-6 — the gateway binds to the ACTIVE
     * transport; switching endpoints swaps it; §8.3.1 both share the v4 plane).
     */
    private val gateways = java.util.concurrent.ConcurrentHashMap<AppTransport, ConversationGateway>()

    private fun gatewayFor(t: AppTransport = activeTransport()): ConversationGateway =
        gateways.getOrPut(t) { RelayConversationGateway(t, clientIdFor(), log) }

    /** Port-facing gateway of the ACTIVE transport (INV-6: one transport downstream). */
    fun gateway(): ConversationGateway = gatewayFor()

    private fun clientIdFor(): String =
        "zcode-android-" + activeEndpointIdRaw().let { it ?: vault.loadMetadata()?.endpointId ?: "unpaired" }

    private val _phase = MutableStateFlow(ConnectionPhase.UNPAIRED)
    val phase: StateFlow<ConnectionPhase> = _phase.asStateFlow()

    private val _endpoint = MutableStateFlow<Endpoint?>(null)
    val endpoint: StateFlow<Endpoint?> = _endpoint.asStateFlow()

    // ------------------------------------------------------------------ Phase 10 registry
    //
    // §11.6: multiple paired endpoints (1 relay + N direct), ONE active connection at
    // a time (the relay slot is single-terminal anyway). Active selection persists in
    // preferences (selectedEndpointId); the registry lives in endpointRepo.

    private val _endpoints = MutableStateFlow<List<Endpoint>>(emptyList())

    /**
     * C6 (gate-before-first-frame): false until §11.6's active-endpoint selection has
     * run (the sync seed covers relay pairings; a DIRECT-only device's endpoint arrives
     * in the async refinement). MainActivity holds the splash screen while this is
     * false — no pairing flash on cold start with an existing pairing.
     */
    private val _gateResolved = MutableStateFlow(false)
    val gateResolved: StateFlow<Boolean> = _gateResolved.asStateFlow()
    /** The endpoint registry (§11.3) — every saved endpoint across both kinds. */
    val endpoints: StateFlow<List<Endpoint>> = _endpoints.asStateFlow()

    private val _directServerInfo = MutableStateFlow<ServerInfo?>(null)
    /** server-info of the ACTIVE direct endpoint (null on relay / before first connect). */
    val directServerInfo: StateFlow<ServerInfo?> = _directServerInfo.asStateFlow()

    private val _switching = MutableStateFlow(false)
    /** True while an endpoint switch tears down + reconnects (UI shows the hub state honestly). */
    val switching: StateFlow<Boolean> = _switching.asStateFlow()

    private fun activeKind(): EndpointKind = when (_endpoint.value?.kind) {
        com.zcode.android.domain.model.EndpointKind.DIRECT_SERVER -> EndpointKind.DIRECT_SERVER
        else -> EndpointKind.RELAY_ZAI
    }

    private fun activeEndpointIdRaw(): String? = _endpoint.value?.endpointId?.raw

    /** The transport the ACTIVE endpoint is bound to (INV-6: downstream sees ONE transport). */
    fun activeTransport(): AppTransport =
        if (activeKind() == EndpointKind.DIRECT_SERVER) directTransport else transport

    private suspend fun refreshRegistry() {
        _endpoints.value = endpointRepo.endpoints()
    }

    private val _taskLoadError = MutableStateFlow<AppError?>(null)
    val taskLoadError: StateFlow<AppError?> = _taskLoadError.asStateFlow()

    /** Workspaces offered by the desktop (bootstrap) — the new-task picker's source. */
    private val _workspaces = MutableStateFlow<List<com.zcode.android.domain.model.WorkspaceOption>>(emptyList())
    val workspaces: StateFlow<List<com.zcode.android.domain.model.WorkspaceOption>> = _workspaces.asStateFlow()

    /**
     * Phase 2 (§11.2, GAP-12): the workspace-level config catalog per §7.11
     * identity key — slash commands + config options, WHOLE replacement per
     * workspace-config frame (conflated latest-wins). Cleared only on endpoint/
     * workspace lifecycle (the desktop's preserve-for-replay rule: session
     * re-attach never backfills it to empty).
     */
    private val _workspaceCatalogs =
        MutableStateFlow<Map<String, com.zcode.android.core.protocol.v4.WorkspaceConfigState>>(emptyMap())
    private var configCollectorJob: kotlinx.coroutines.Job? = null

    private val _lastRefreshAtMs = MutableStateFlow<Long?>(null)
    val lastRefreshAtMs: StateFlow<Long?> = _lastRefreshAtMs.asStateFlow()

    private val _endpointName = MutableStateFlow<String?>(null)
    val endpointName: StateFlow<String?> = _endpointName.asStateFlow()

    /** Connection-center surface: latest transport-class error (takeover UX §15.3). */
    private val _lastError = MutableStateFlow<AppError?>(null)
    val lastError: StateFlow<AppError?> = _lastError.asStateFlow()

    /**
     * Round-4 field finding: the relay keeps accepting our auth while answering
     * every bridge-open with desktop-disconnected — the classic STALE PAIRING shape
     * (the desktop re-registered on QR refresh; the old sid/mid still authenticate
     * but point at a dead desktop session). When Degraded for exactly that reason
     * AND the sealed credential is older than the §12.2 QR staleness window, the UI
     * offers a direct Re-pair action instead of a pointless Retry.
     *
     * F-VC54-A (field 2026-11-29, S918B on vc54): the desktop re-registering its
     * relay session ALSO invalidates the credential at the RELAY itself — the cold
     * start then lands FAILED with relay AUTH_FAILED (before the desktop is ever
     * contacted; nothing desktop-side logs it), and the old DEGRADED+desktop-
     * disconnected+old-seal gate NEVER matched. The relay's own re-pair verdict
     * ([RecoveryAction.RE_PAIR], minus the desktop-approval TIMEOUT whose link was
     * accepted) now suggests repair at ANY phase and ANY seal age.
     */
    // F-VC55-H: read sealedAtMs dynamically from the vault (a fresh pairing after cold
    // start used to see the startup-frozen null forever).
    val suggestRepair: StateFlow<Boolean> = kotlinx.coroutines.flow.combine(
        _phase,
        _lastError,
    ) { phase, error ->
        repairSuggested(phase, error, vault.loadMetadata()?.sealedAtMs, System.currentTimeMillis())
    }.stateIn(scope, kotlinx.coroutines.flow.SharingStarted.Eagerly, false)

    fun dismissError() {
        _lastError.value = null
    }

    /** Round-7c diagnostics: structured snapshot for the export report. */
    data class SessionDiag(
        val sessionId: String,
        val taskState: String,
        val stale: Boolean,
        val cachedRows: Int,
    )

    data class HubDiagnostics(
        val connectionId: String?,
        val capabilities: String?,
        val journalSubscriptions: List<String>,
        val sessions: List<SessionDiag>,
        val taskCount: Int,
        val desktopAppVersion: String?,
        val desktopAboveTested: Boolean,
    )

    suspend fun diagnosticsSnapshot(): HubDiagnostics {
        val endpointId = vault.loadMetadata()?.endpointId
        val caps = activeTransport().capabilities.value
        val capsLine = caps?.let {
            "conn=${it.connectionId.take(12)}… binary=${it.host.binaryFrames} compression=${it.host.compression} desktop=${it.desktopAppVersion}"
        }
        val journal = endpointId?.let { journalRepo.load(EndpointId(it)) }
        val subs = journal?.subscriptions?.map { "session=${it.sessionId.take(16)} afterSeq=${it.afterSeq} epoch=${it.logEpoch.take(12)}" } ?: emptyList()
        val sessions = coordinatorOrNull()?.managedSessions().orEmpty().map { id ->
            val m = coordinatorOrNull()?.manager(id)
            SessionDiag(
                sessionId = id,
                taskState = m?.taskState?.value?.name ?: "?",
                stale = m?.stale?.value ?: false,
                cachedRows = runCatching {
                    kotlinx.coroutines.withTimeout(2_000) { conversationRepo.cachedRowCount(SessionId(id)) }
                }.getOrDefault(-1),
            )
        }
        val count = endpointId?.let {
            runCatching { kotlinx.coroutines.withTimeout(2_000) { taskRepo.observeAllTasks(EndpointId(it)).first().size } }.getOrDefault(-1)
        } ?: -1
        val desktopVersion = caps?.desktopAppVersion
        val aboveTested = desktopVersion?.let {
            com.zcode.android.core.security.pairing.CompatibilityGate.check(it) is com.zcode.android.core.security.pairing.CompatibilityGate.Verdict.AboveTested
        } ?: false
        return HubDiagnostics(caps?.connectionId, capsLine, subs, sessions, count, desktopVersion, aboveTested)
    }

    /** Round-7 diagnostics: cached task count without a suspend call. */
    fun cachedTaskCountForDiagnostics(): Int = runCatching {
        kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeout(2_000) { currentTasks().size }
        }
    }.getOrDefault(-1)

    companion object {
        /** §12.2 QR staleness window ("not older than 10 min by default"). */
        const val PAIRING_STALE_MS = 10L * 60 * 1000

        /** G12: the replayable input class (pendingCommandReplay.ts's input kinds). */
        val REPLAYABLE_COMMAND_TYPES = setOf("sendText", "sendGoalCommand", "compact", "createSession")

        /**
         * The add-endpoint dialog's copy per failed probe (§33). F-37-A: a cleartext refusal
         * carries its own key ("Plain ws:// isn't allowed — use wss:// or a tunnel URL") —
         * it used to fall into the LNP class and blame an OS setting that does not exist.
         */
        internal fun addDirectRejection(probe: com.zcode.android.core.transport.ProbeResult, url: String): AppError =
            when (probe) {
                is com.zcode.android.core.transport.ProbeResult.TokenRejected ->
                    com.zcode.android.core.transport.ErrorMapping.directTokenRejected(probe.status)
                is com.zcode.android.core.transport.ProbeResult.LocalNetworkBlocked ->
                    com.zcode.android.core.transport.ErrorMapping.localNetworkBlocked(probe.reason)
                is com.zcode.android.core.transport.ProbeResult.CleartextRefused ->
                    com.zcode.android.core.transport.ErrorMapping.cleartextRefused(url)
                is com.zcode.android.core.transport.ProbeResult.Unreachable ->
                    AppError(
                        category = com.zcode.android.core.common.error.ErrorCategory.NETWORK,
                        userMessage = "Server unreachable — check the URL and network",
                        developerDiagnostic = "direct add probe unreachable: ${probe.reason.take(120)}",
                        retryable = AppError.Retryable.USER,
                        recoverable = true,
                        autoRecovery = com.zcode.android.core.common.error.RecoveryAction.NONE,
                    )
                is com.zcode.android.core.transport.ProbeResult.Ok ->
                    error("an accepted probe is not a rejection")
            }
    }

    /** Port accessors (features never see the coordinator itself). */

    /**
     * Bumped whenever a session manager attaches: the per-session observation flows
     * below re-bind to the REAL manager flows through flatMapLatest — an observer
     * that attached BEFORE [openConversation] (the normal first-composition order)
     * must never be stranded on a throwaway empty flow.
     */
    private val managersVersion = kotlinx.coroutines.flow.MutableStateFlow(0)

    /**
     * G68 (vc52 Phase 12): the OPT-IN self-report — the DataStore pref is the single
     * gate (default OFF); every sender re-reads it at send time. Fire-and-forget; a
     * self-report must never disturb the connection machine.
     */

    fun coordinatorOrNull(): RecoveryCoordinator? = coordinator

    suspend fun currentTasks(): List<Task> {
        val endpointId = activeEndpointIdRaw() ?: vault.loadMetadata()?.endpointId ?: return emptyList()
        return taskRepo.observeAllTasks(EndpointId(endpointId)).first()
    }

    private fun <T> sessionFlow(
        taskId: String,
        pick: (com.zcode.android.data.session.ConversationSessionManager) -> StateFlow<T>,
        fallback: T,
    ): kotlinx.coroutines.flow.Flow<T> =
        managersVersion.flatMapLatest {
            val m = coordinatorOrNull()?.manager(taskId)
            if (m != null) pick(m) else kotlinx.coroutines.flow.flowOf(fallback)
        }

    fun sessionStale(taskId: String): kotlinx.coroutines.flow.Flow<Boolean> =
        sessionFlow(taskId, { m -> m.stale }, false)

    /**
     * G71 (vc52 Phase 12): the task's LAST workspace hook review (retained by the
     * manager after the trust card resolves — Settings → Hooks reads it; null = no
     * review seen for this session yet).
     */
    fun sessionHookReview(taskId: String): kotlinx.coroutines.flow.Flow<com.zcode.android.domain.model.WorkspaceHookReview?> =
        sessionFlow(taskId, { m -> m.lastHookReview }, null)

    /**
     * G71: the PROCESS hook-review ledger — captured by the live managers, KEPT after
     * conversation close (the exit-gate rig leg caught the empty-after-close face:
     * the Settings viewer is exactly where you check hooks WITHOUT the conversation
     * open). Memory-only; Refresh re-requests from the desktop.
     */
    private val hookReviewLedger =
        java.util.concurrent.ConcurrentHashMap<String, com.zcode.android.domain.model.WorkspaceHookReview>()

    /** G71: every retained review (live managers + the detached-session ledger). */
    fun hookReviewsSnapshot(): List<Pair<String, com.zcode.android.domain.model.WorkspaceHookReview>> {
        val out = LinkedHashMap<String, com.zcode.android.domain.model.WorkspaceHookReview>()
        // F-P45-B: the managers' captures are keyed by the PAYLOAD's own taskId —
        // a multi-workspace snapshot yields one group per task, never a hybrid.
        coordinatorOrNull()?.managers()?.forEach { (_, m) ->
            m.lastHookReviews.value.forEach { (taskId, review) -> out[taskId] = review }
        }
        hookReviewLedger.forEach { (taskId, review) -> out.putIfAbsent(taskId, review) }
        return out.toList()
    }

    /**
     * G71: ask the desktop to re-issue the workspace hook review for [taskId]
     * (the conversation's trust card re-surfaces; the ledger updates when the fresh
     * interaction arrives). False when there is no live session to ask.
     */
    suspend fun requestHookReview(taskId: String): Boolean? {
        // The LEDGER first: after conversation close the manager is detached, but the
        // retained review carries everything the verb needs (the exit-gate leg caught
        // the false-"refused" note on a detached session). Null = genuinely offline.
        val review = coordinatorOrNull()?.manager(taskId)?.lastHookReviews?.value?.get(taskId)
            ?: hookReviewLedger[taskId]
            ?: return null
        val outcome = commandCoordinatorOrNull()?.requestWorkspaceHookReview(
            taskId,
            review.workspaceIdentity,
            review.bundleDigest,
        )
        return mapHookReviewRefresh(outcome)
    }

    /** §19.4 backward pagination: more history above the current tail window (vc11). */
    fun sessionHasMoreHistory(taskId: String): kotlinx.coroutines.flow.Flow<Boolean> =
        sessionFlow(taskId, { m -> m.hasMoreHistory }, false)

    /** Total rows in the session (window metadata; null when unknown). */
    fun sessionTotalRows(taskId: String): kotlinx.coroutines.flow.Flow<Long?> =
        sessionFlow(taskId, { m -> m.totalRows }, null)

    fun sessionTaskState(taskId: String): kotlinx.coroutines.flow.Flow<TaskStateMachine.State> =
        sessionFlow(taskId, { m -> m.taskState }, TaskStateMachine.State.UNKNOWN)

    fun sessionStreaming(taskId: String): kotlinx.coroutines.flow.Flow<List<com.zcode.android.domain.model.StreamingBuffer>> =
        sessionFlow(taskId, { m -> m.streaming }, emptyList())

    /** Phase 7 A-side projection (control/queue/pendingInteractions/inputRouting). */
    fun sessionProjectionState(taskId: String): kotlinx.coroutines.flow.Flow<com.zcode.android.domain.model.SessionProjectionState> =
        sessionFlow(taskId, { m -> m.sessionState }, com.zcode.android.domain.model.SessionProjectionState())

    /**
     * G67 (vc52 Phase 11): the reconnect request key — transport-discovered target
     * first; on a cold process (no bridge yet) the cached task's workspace identity
     * (the bootstrap's key — persisted in the Room task cache).
     */
    suspend fun reconnectKey(): String? {
        activeTransport().activeWorkspaceTarget?.let { (path, identity) ->
            // A cold process serves Pair(null, null) (the pairing descriptor carries no
            // workspace; the bridge discovery writes it back in-memory per session) —
            // fall through to the persisted task cache instead of returning null.
            val discovered = identity?.trim()?.takeIf { it.isNotEmpty() } ?: path
            if (!discovered.isNullOrBlank()) return discovered
        }
        val endpointId = activeEndpointIdRaw()
        if (endpointId == null) {
            log.warn("hub.reconnectKey", "endpointId null (endpoint flow not resolved)")
            return null
        }
        val task = runCatching { taskRepo.observeAllTasks(EndpointId(endpointId)).first() }
            .onFailure { log.warn("hub.reconnectKey", "${it.javaClass.simpleName}: ${it.message?.take(100)}") }
            .getOrNull()
        val key = task?.firstOrNull()?.workspace?.raw
        log.info("hub.reconnectKey", "endpoint=${endpointId.take(8)} tasks=${task?.size} key=${key?.take(24)}")
        return key
    }

    /** G67 (vc52 Phase 11): the Reconnect card's wire face — request + result (logged for the rig receipt). */
    suspend fun reconnectWorkspace(workspaceKey: String): Boolean {
        val t = runCatching { activeTransport() }.getOrNull() as? RelayTransport ?: run {
            log.warn("hub.reconnectWorkspace", "the active transport is not the relay — remote reconnect is a relay-plane verb")
            return false
        }
        return try {
            val result = t.requestWorkspaceReconnect(workspaceKey)
            log.info("hub.reconnectWorkspace", "key=${workspaceKey.take(24)} success=${result.success} error=${result.error?.take(60)}")
            result.success
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            log.warn("hub.reconnectWorkspace", "${e.javaClass.simpleName}: ${e.message?.take(80)}")
            false
        }
    }

    /** G51 (vc52 Phase 11): the session's workflow-run delta plane (step graphs + deltas-flowing). */
    fun sessionWorkflowRunPlane(taskId: String): kotlinx.coroutines.flow.Flow<com.zcode.android.domain.model.WorkflowRunPlane> =
        sessionFlow(taskId, { m -> m.workflowRunPlane }, com.zcode.android.domain.model.WorkflowRunPlane.EMPTY)

    /** G64 (vc52 Phase 11): the CUA permission-observation alerts (one-shot per event). */
    private val _cuaAlerts =
        kotlinx.coroutines.flow.MutableSharedFlow<com.zcode.android.core.protocol.v4.CuaPermissionObservation>(
            replay = 0, extraBufferCapacity = 16,
        )
    val cuaAlerts: kotlinx.coroutines.flow.Flow<com.zcode.android.core.protocol.v4.CuaPermissionObservation> = _cuaAlerts

    /** G64: the latest observation (the foreground face reads it on screen-entry). */
    private val _latestCuaObservation =
        kotlinx.coroutines.flow.MutableStateFlow<com.zcode.android.core.protocol.v4.CuaPermissionObservation?>(null)
    val latestCuaObservation: kotlinx.coroutines.flow.StateFlow<com.zcode.android.core.protocol.v4.CuaPermissionObservation?> =
        _latestCuaObservation.asStateFlow()

    private var connectJob: Job? = null
    private var coordinator: RecoveryCoordinator? = null
    private var controlPlaneJob: Job? = null
    private var started = false

    /**
     * Invoked on EVERY transport CONNECTED transition. The composition root wires
     * this to the pairing port: a background self-heal success (e.g. the QR flow's
     * connect failed retryably, the recovery loop connected later) must flip the
     * port's paired state so the nav gate moves the user out of the pairing screen.
     */
    var onConnected: (() -> Unit)? = null

    /**
     * Round-7e: invoked when the machine ENTERS Degraded (not on repeats) — the
     * composition root persists a structured auto-report at the moment of failure,
     * so the state that caused the Degraded is captured even if the app is killed
     * before the user exports.
     */
    var onDegradedReport: ((String) -> Unit)? = null
    @Volatile private var lastReportedPhase: ConnectionPhase? = null

    /** Idempotent app-start entry: wire state mapping; connect the ACTIVE endpoint when paired. */
    fun start() {
        if (started) return
        started = true
        // SYNCHRONOUS seed (first-frame correctness): the nav gate reads the paired
        // state during the first composition — a relay pairing must be visible
        // IMMEDIATELY (DefaultPairingPort's initializer had the same property; the
        // Phase-10 async-only seed flashed the pairing screen and raced the nav on
        // recreate — device-caught 2026-10-03). The §11.6 selection below refines
        // this to a direct endpoint when one is persisted (second nav flip only on
        // that rare path).
        val seededMeta = vault.loadMetadata()
        _endpoint.value = seededMeta?.let(::relayEndpointFromMeta)
        _endpointName.value = seededMeta?.desktopName
        _phase.value = if (seededMeta == null) ConnectionPhase.UNPAIRED else phaseOf(activeTransport().states.value)
        scope.launch {
            try {
                resolveActiveEndpoint()
            } finally {
                _gateResolved.value = true
            }
        }
        // Dual collectors gated by the ACTIVE kind: only the active transport drives
        // the phase (the inactive one is quiet — it was closed on switch, §11.6).
        scope.launch {
            transport.states.collect { state -> onRelayState(state) }
        }
        scope.launch {
            directTransport.states.collect { state -> onDirectState(state) }
        }
        // G13: the sessions-index frame collector (single, per process).
        startSessionsIndexCollector()
        scope.launch {
            transport.appErrors.collect { err ->
                if (activeKind() != EndpointKind.RELAY_ZAI) return@collect
                // F-P9-B (pass-9 Part L.A2): the typed disconnected-REMOTE card must
                // SURVIVE the ladder's budget exhaustion — recoverLocked emits the
                // GENERIC degraded-budget error ("Still offline — showing cached
                // state") after the typed ones, and the overwrite is what the live
                // receipt caught (the Connection Center showed the generic face while
                // every bridge-open failed with the typed error, the recovery verb
                // UI-unreachable). The generic face never clobbers a still-live typed
                // one; Dismiss and the next CONNECTED clear it honestly.
                if (err.messageKey == com.zcode.android.core.common.error.UserMessageKey.STILL_OFFLINE_CACHED &&
                    _lastError.value?.messageKey == com.zcode.android.core.common.error.UserMessageKey.REMOTE_WORKSPACE_DISCONNECTED
                ) {
                    return@collect
                }
                _lastError.value = err
            }
        }
        scope.launch {
            directTransport.appErrors.collect { if (activeKind() == EndpointKind.DIRECT_SERVER) _lastError.value = it }
        }
        // G64 (vc52 Phase 11): the CUA permission observations — BOTH transports feed
        // one shared flow; the notification wiring posts the typed card (background)
        // and the latest-observation state backs the foreground face.
        scope.launch {
            transport.cuaPermissionObservations.collect {
                _latestCuaObservation.value = it
                _cuaAlerts.emit(it)
            }
        }
        scope.launch {
            directTransport.cuaPermissionObservations.collect {
                _latestCuaObservation.value = it
                _cuaAlerts.emit(it)
            }
        }
        observeControlPlanePushes()

        // The per-observation foreground face lives on the flows below; the wiring owns
        // the notification card. The scoped LISTEN itself is attached at connect time
        // (helloAndInitialize — ensureCuaListen rides the conversation listen's scope).
    }

    /** §11.6 active-endpoint selection (the async half of [start]'s seed). */
    private suspend fun resolveActiveEndpoint() {
        refreshRegistry()
        // §11.6 active-endpoint selection: prefs.selectedEndpointId → registry;
        // fall back to the paired relay endpoint (legacy single-endpoint behavior).
        val selectedId = runCatching { preferences.current().selectedEndpointId }.getOrNull()
        val meta = vault.loadMetadata()
        // §12.6 fail-closed: a selection whose credential no longer decrypts
        // (vault wiped/rotated) is DEAD — ignore it and fall back to the relay
        // pairing. Otherwise a stale selection hijacks cold start (found by the
        // HistoryPagination instrumented suite: a wiped direct token left the
        // persisted id pointing at a dead endpoint, 2026-10-03).
        val selected = selectedId?.let { id ->
            _endpoints.value.firstOrNull { it.endpointId.raw == id }?.takeUnless { ep ->
                ep.kind == com.zcode.android.domain.model.EndpointKind.DIRECT_SERVER &&
                    !vault.hasDirectToken(ep.endpointId.raw)
            }
        }
        _endpoint.value = when {
            selected?.kind == com.zcode.android.domain.model.EndpointKind.DIRECT_SERVER -> selected
            meta != null -> relayEndpointFromMeta(meta)
            else -> selected
        }
        _endpointName.value = _endpoint.value?.displayName
        _phase.value = if (_endpoint.value == null) ConnectionPhase.UNPAIRED else phaseOf(activeTransport().states.value)
        val active = _endpoint.value
        if (active != null && activeTransport().states.value != ConnectionStateMachine.ConnectionState.CONNECTED) {
            connect()
        }
    }

    private fun relayEndpointFromMeta(meta: com.zcode.android.core.security.vault.CredentialMetadata): Endpoint =
        Endpoint(
            endpointId = EndpointId(meta.endpointId),
            kind = com.zcode.android.domain.model.EndpointKind.RELAY_ZAI,
            displayName = meta.desktopName,
            wsUrl = wsUrlForOrigin(meta.endpointOrigin, meta.relayVersion),
            pairedAtMs = meta.sealedAtMs,
            deviceSid = meta.deviceSid,
            deviceMid = meta.deviceMid,
            desktopAppVersion = meta.desktopAppVersion,
        )

    private suspend fun onRelayState(state: ConnectionStateMachine.ConnectionState) {
        onActiveState(EndpointKind.RELAY_ZAI, state, transport.statsSnapshot())
    }

    private suspend fun onDirectState(state: ConnectionStateMachine.ConnectionState) {
        onActiveState(EndpointKind.DIRECT_SERVER, state, directTransport.statsSnapshot())
    }

    private suspend fun onActiveState(
        sourceKind: EndpointKind,
        state: ConnectionStateMachine.ConnectionState,
        stats: Map<String, Long>,
    ) {
        if (sourceKind != activeKind()) return // inactive transport: quiet (closed on switch)
        log.info("hub.phase", "transport ($sourceKind) → $state")
        // G68 (vc52 Phase 12): the opt-in socket-close diagnostic — every DISCONNECTED
        // entry carries the desktop's closed vocabulary event + the state transition.
        // The socket-death family: RECONNECTING is the first post-drop state; DEGRADED
        // and FAILED are the ladder's terminal faces. One diagnostic per entry.
        val socketDead = state == ConnectionStateMachine.ConnectionState.RECONNECTING ||
            state == ConnectionStateMachine.ConnectionState.DEGRADED ||
            state == ConnectionStateMachine.ConnectionState.FAILED
        if (socketDead && preferences.current().mobileSelfReport) {
            runCatching {
                activeTransport().sendMobileSelfReport(
                    com.zcode.android.core.protocol.relay.MobileSelfReport.diagnostic(
                        event = "socket-close",
                        timestampMs = System.currentTimeMillis(),
                        state = state.name,
                        previousState = _phase.value.name,
                        online = true,
                    ),
                )
            }
        }
        val paired = _endpoint.value != null || vault.loadMetadata() != null
        val phase = if (!paired) ConnectionPhase.UNPAIRED else phaseOf(state)
        _phase.value = phase
        // Round-7e: auto-report exactly once per Degraded ENTRY — the failure state is
        // captured at the moment it happens, even if the app dies before the user exports.
        if (phase == ConnectionPhase.DEGRADED && lastReportedPhase != ConnectionPhase.DEGRADED) {
            val report = runCatching {
                val desktopGone = stats["desktopDisconnectedConsecutive"] ?: 0L
                "=== AUTO REPORT: DEGRADED (" + java.time.Instant.now() + ") ===\n" +
                    "transport: $sourceKind\n" +
                    ("desktopDisconnectedConsecutive: " + desktopGone) +
                    // FIELD (2026-10-26): the lastError line is fed by an ASYNC
                    // appErrors collector and can still be empty at report time —
                    // when the desktop-gone counter already names the cause, the
                    // report must carry it regardless of the race.
                    (if (desktopGone >= com.zcode.android.core.transport.RelayTransport.DESKTOP_DISCONNECTED_DEGRADED_THRESHOLD)
                        " (stale pairing / desktop off — consecutive desktop-disconnected)" else "") + "\n" +
                    "bridgeErrors: " + (stats["bridgeErrors"] ?: 0L) + "\n" +
                    "lastError: " + (_lastError.value?.let { it.category.toString() + " :: " + it.developerDiagnostic.take(160) } ?: "none") + "\n" +
                    diagnosticsSnapshot().let { d ->
                        "capabilities: " + (d.capabilities ?: "none") + "\n" +
                            "journal: " + d.journalSubscriptions.joinToString(" | ") + "\n" +
                            "sessions: " + d.sessions.joinToString(" | ") { s ->
                                s.sessionId.take(20) + " state=" + s.taskState + " stale=" + s.stale + " rows=" + s.cachedRows
                            }
                    }
            }.getOrDefault("auto-report generation failed")
            onDegradedReport?.invoke(report)
            log.info("hub.degradedAutoReport", "written len=${report.length}")
        }
        lastReportedPhase = phase
        onTransportState(state)
    }

    /**
     * Pairing completed → adopt the RELAY endpoint. §11.6-aware: when the ACTIVE
     * endpoint is ALREADY this relay endpoint (the pairing flow connects its own
     * transport), the live connection is KEPT (Phase-9 semantics — a teardown here
     * killed the just-established pairing, found by the HistoryPagination suite);
     * a DIFFERENT active endpoint (a direct one) does a real switch.
     */
    /**
     * VC61-L6 (D-01): [adoptOnlyIfNone] guards the cold-restore edge of a RECREATED
     * activity — the double-create cold start (launcher re-tap / PendingIntent intent
     * hitting the singleTask root mid-launch) re-ran this adoption and flipped a
     * persisted direct-endpoint selection back to relay (the documented F-P2-A wedge),
     * plus doubled the foreground edges. When an endpoint is already resolved the
     * identity is bound; there is nothing to adopt.
     */
    fun onPairingCompleted(adoptOnlyIfNone: Boolean = false) {
        started = true
        val meta = vault.loadMetadata() ?: return
        val current = _endpoint.value
        if (adoptOnlyIfNone && current != null) return
        if (current != null && current.endpointId.raw != meta.endpointId) {
            scope.launch { switchTo(meta.endpointId) }
            return
        }
        _endpoint.value = relayEndpointFromMeta(meta)
        _endpointName.value = meta.desktopName
        _phase.value = phaseOf(transport.states.value)
        if (meta.relayVersion == com.zcode.android.core.common.RelayProtocolVersion.V2) {
            bindV2TransportCapabilities(meta.endpointOrigin)
        }
        scope.launch {
            refreshRegistry()
            persistEndpoint(
                EndpointDescriptor(
                    id = meta.endpointId,
                    kind = EndpointKind.RELAY_ZAI,
                    displayName = meta.desktopName,
                    wsUrl = wsUrlForOrigin(meta.endpointOrigin, meta.relayVersion),
                    deviceSid = meta.deviceSid,
                    deviceMid = meta.deviceMid,
                    desktopAppVersion = meta.desktopAppVersion,
                    relayProtocolVersion = meta.relayVersion,
                ),
            )
        }
        observeControlPlanePushes()
    }

    /** User "Retry" from Degraded/Failed (§14.4.1 manual retry edges). */
    fun retry() {
        log.info("hub.retry", "user retry from phase=${transport.states.value} (single-flight → reconnectNow)")
        // Round-6 field fix (the DESKTOP-FREEZE culprit): user Retry while the
        // transport is mid-recovery (RECONNECTING/CONNECTING/AUTHENTICATING) used to
        // call connect() DIRECTLY — a SECOND concurrent full handshake racing the
        // transport's own recovery loop (field log: 3 hub.connectFailed
        // IllegalStateException in 1.4 s + the #328-class desktop freeze). ALL user
        // retries route through reconnectNow(), which is single-flight-aware:
        // it arms the immediate flag on the RUNNING loop, or starts one from
        // Degraded/FAILED (the F2 arm — an AUTH-failed state recovers via the
        // transport's own user-retry path with a fresh budget; connect() here used
        // to throw "connect() is the first-connection path"). connect() itself
        // remains only for the cold-start path (no live machine).
        when (activeTransport().states.value) {
            ConnectionStateMachine.ConnectionState.DEGRADED,
            ConnectionStateMachine.ConnectionState.FAILED,
            ConnectionStateMachine.ConnectionState.RECONNECTING,
            ConnectionStateMachine.ConnectionState.CONNECTING,
            ConnectionStateMachine.ConnectionState.AUTHENTICATING,
            ConnectionStateMachine.ConnectionState.RECOVERING,
            ConnectionStateMachine.ConnectionState.CONNECTED,
            -> activeTransport().reconnectNow()
            else -> if (connectJob?.isActive != true) connect()
        }
    }

    /** §15-S3 foreground wake → immediate reconnect, skip backoff. */
    fun foregroundTrigger() {
        coordinator?.foregroundTrigger() ?: activeTransport().reconnectNow()
    }

    /** §15-S4 network restored → probe. */
    fun networkAvailable() {
        coordinator?.notifyNetworkAvailable() ?: activeTransport().notifyNetworkAvailable()
    }

    // ------------------------------------------------------------------ task plane

    /**
     * bootstrap → workspace list + tasks → task projection (§17.3). Called on every
     * CONNECTED entry (fresh + re-connect) and by pull-to-refresh.
     */
    private val bootstrapInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    suspend fun refreshTasks(): Boolean {
        val activeId = activeEndpointIdRaw() ?: vault.loadMetadata()?.endpointId ?: return false
        // F-VC57-I: never send bootstrap-request or project.readTree while the transport
        // is disconnected/degraded/recovering (field: relay-9 DEGRADED ran applyBootstrap
        // ×3 against a closed channel, silently failing project.readTree and writing tasks=0).
        if (activeTransport().states.value != ConnectionStateMachine.ConnectionState.CONNECTED) {
            log.debug("hub.bootstrapSkipped", "not connected (state=${activeTransport().states.value})")
            return false
        }
        // FIELD (2026-10-01, vc21 device log): connect() and the CONNECTED
        // transition both refreshed — TWO ~150 KB bootstrap round trips + two
        // 510-task Room rewrites per connect (log: bootstrapApplied ×2). The
        // in-flight guard keeps one.
        if (!bootstrapInFlight.compareAndSet(false, true)) {
            log.info("hub.bootstrapSkipped", "already in flight")
            return true
        }
        // F-BOOTSTRAP-RETRY (field 2026-10-26, S918B on the real relay): the bootstrap
        // control request TIMED OUT client-side (10 s) while the 183 KB response was
        // still in flight — it landed 3 s after the timeout fired and nobody applied
        // it. The projection stayed EMPTY (tasksCached=0, "nothing is loaded") until a
        // manual refresh. A slow relay window is a transport stall, not a missing
        // desktop: retry twice with backoff before surfacing the error.
        var lastError: com.zcode.android.core.common.error.AppError? = null
        var ok = false
        // F-VC54-D: the release moved to a FINALLY on this try — a cancellation
        // rethrowing out of the attempt loop (the loop-head catches rethrow
        // CancellationException by design) used to skip the set(false) that trailed
        // the try/catch and strand the guard TRUE for the rest of the process: every
        // later refresh silently returned "already in flight" — cached tasks forever.
        try {
            for (attempt in 0..2) {
                try {
                    if (activeKind() == EndpointKind.DIRECT_SERVER) {
                        refreshDirectTasks()
                    } else if (attempt == 0) {
                        // F-BOOTSTRAP-REPLAY (field 2026-10-26, vc46 S918B): establish()'s
                        // bridge discovery ALREADY fetched the full desktop view on this
                        // connection (the field captured both responses at an identical
                        // 183,755 bytes). Apply it instead of re-paying the desktop's
                        // slowest round trip — the re-fetch is precisely the request that
                        // timed out at 10 s, discarded the late 183 KB answer, and left
                        // the task list EMPTY on a CONNECTED transport. Take-and-clear:
                        // later refreshes (pull-to-refresh) always hit the wire.
                        val replayed = (activeTransport() as? RelayTransport)?.takeInConnectBootstrap()
                        if (replayed != null) {
                            applyBootstrap(replayed)
                            log.info("hub.bootstrapReplayed", "in-connect payload applied (no re-fetch)")
                        } else {
                            applyBootstrap(transport.bootstrap())
                        }
                    } else {
                        applyBootstrap(transport.bootstrap())
                    }
                    ok = true
                    lastError = null
                    break
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: TransportFailure) {
                    lastError = e.error
                    log.warn("hub.bootstrapRetry", "attempt=$attempt diag=${e.error.developerDiagnostic.take(80)}")
                }
                if (attempt < 2) kotlinx.coroutines.delay(2_000L * (attempt + 1))
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            bootstrapInFlight.set(false) // F-VC54-D: release BEFORE the rethrow
            throw e
        } catch (e: Exception) {
            lastError = ErrorMapping.networkUnreachable("task refresh failed: ${e.javaClass.simpleName}")
            if (!ok) {
                val error = lastError
                    ?: ErrorMapping.networkUnreachable("task refresh failed")
                _taskLoadError.value = error
                log.warn("hub.bootstrapFailed", "${error.category} ${error.developerDiagnostic.take(80)}")
            }
            bootstrapInFlight.set(false)
            return false
        }
        if (!ok) {
            val error = lastError
                ?: ErrorMapping.networkUnreachable("task refresh failed")
            _taskLoadError.value = error
            log.warn("hub.bootstrapFailed", "${error.category} ${error.developerDiagnostic.take(80)}")
        }
        bootstrapInFlight.set(false)
        return ok
    }

    /**
     * Direct task plane (phase10-direct.md §6): server-info workspaces → per-workspace
     * `zcode-task.listTasks` → the SAME Room projection the relay bootstrap feeds
     * (INV-12 identity keys via §7.11 derivation). No relay control plane is used.
     */
    private suspend fun refreshDirectTasks() {
        val activeId = activeEndpointIdRaw() ?: return
        val info = directTransport.serverInfo ?: directTransport.refreshServerInfo() ?: return
        _directServerInfo.value = info
        val endpointId = EndpointId(activeId)
        val now = System.currentTimeMillis()
        val options = ArrayList<com.zcode.android.domain.model.WorkspaceOption>()
        val servedKeys = LinkedHashSet<String>()
        var total = 0
        for (wsInfo in info.workspaces) {
            val path = wsInfo.path ?: continue
            val metas = runCatching { directTransport.listTasks(path) }
                .onFailure { log.warn("hub.directListTasks", "${it.javaClass.simpleName} for ${path.take(24)}") }
                .getOrDefault(emptyList())
            val identityKey = com.zcode.android.domain.ids.WorkspaceIdentityKey
                .of(null, path).raw // server-info carries no workspaceIdentity (§7.11: path fallback)
            options += com.zcode.android.domain.model.WorkspaceOption(
                key = identityKey,
                label = wsInfo.label ?: path.substringAfterLast('/'),
                path = path,
            )
            val tasks = metas
                .sortedByDescending { it.updatedAtMs }
                .distinctBy { it.taskId }
                .map { m ->
                    Task(
                        taskId = m.taskId,
                        title = m.title,
                        status = TaskStatus.fromWire(m.statusWire),
                        workspace = WorkspaceIdentityKey(
                            com.zcode.android.domain.ids.WorkspaceIdentityKey
                                .of(m.workspaceIdentity, m.workspacePath ?: path).raw
                        ),
                        createdAtMs = m.createdAtMs,
                        updatedAtMs = if (m.updatedAtMs > 0) m.updatedAtMs else m.createdAtMs,
                        workspaceLabel = wsInfo.label,
                    )
                }
            total += tasks.size
            taskRepo.replaceAll(endpointId, WorkspaceIdentityKey(identityKey), tasks, etag = null, atMs = now)
            servedKeys.add(identityKey)
        }
        // F-P38-A: the direct plane prunes the same way (the served workspaces are
        // the keep set; an empty projection prunes nothing — the defensive rule).
        if (servedKeys.isNotEmpty()) {
            val pruned = taskRepo.pruneWorkspacesExcept(endpointId, servedKeys)
            if (pruned > 0) log.info("hub.ghostKeysPruned", "pruned=$pruned keep=${servedKeys.size}")
        }
        _workspaces.value = options
        _taskLoadError.value = null
        _lastRefreshAtMs.value = now
        info.version?.let { v -> _endpoint.value = _endpoint.value?.copy(desktopAppVersion = v) }
        log.info("hub.directTasksApplied", "tasks=$total workspaces=${options.size}")
    }

    private suspend fun applyBootstrap(payload: JsonObject?) {
        val bootstrap = BootstrapParser.parseBootstrap(payload)
        var source = "bootstrap"
        // F-VC56-A (Desktop 3.18.1): `bootstrap-response` no longer includes `tasks[]` and
        // only carries open window tabs with raw path basenames (e.g. UUID dirs like
        // `55fce75f-...`). Query `project.readTree` for the authoritative project names,
        // `projectId`s, and all active tasks across the desktop, falling back gracefully
        // to `zcode-task.listTasks` + `listPinnedTasks` on older hosts without `project`.
        val parsed = try {
            val treeRaw = activeTransport().projectReadTree(includeDeleted = false, includeDeletedTasks = false)
            val tree = BootstrapParser.parseProjectTree(treeRaw)
            if (tree.tasks.isNotEmpty() || tree.workspaces.isNotEmpty()) {
                source = "projectTree"
                BootstrapParser.mergeBootstrapAndProjectTree(bootstrap, tree)
            } else {
                bootstrap
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            log.debug("hub.projectTreeFallback", formatHubException(e))
            if (bootstrap.tasks.isEmpty() && bootstrap.workspaces.isNotEmpty()) {
                val fallbackTasks = fetchFallbackTasksFromTaskService(bootstrap.workspaces)
                if (fallbackTasks.isNotEmpty()) {
                    source = "zcodeTask"
                    bootstrap.copy(tasks = fallbackTasks)
                } else {
                    // F-VC57-I: on Desktop 3.18.1, bootstrap-response omits `tasks[]`
                    // completely. If `project.readTree` failed due to a TRANSPORT/TIMEOUT
                    // loss (NOT a server-spoke "Method not found" / TASK rejection) and
                    // the fallback also got nothing, rethrow so refreshTasks() retries
                    // instead of silently returning ok=true with tasks=0!
                    val tf = e as? TransportFailure
                    val isTransientWireFailure = tf != null && (
                        tf.error.category == com.zcode.android.core.common.error.ErrorCategory.TRANSPORT ||
                            tf.error.category == com.zcode.android.core.common.error.ErrorCategory.TIMEOUT ||
                            tf.error.category == com.zcode.android.core.common.error.ErrorCategory.NETWORK
                        )
                    if (isTransientWireFailure) throw tf
                    bootstrap
                }
            } else {
                bootstrap
            }
        }
        val activeId = activeEndpointIdRaw() ?: vault.loadMetadata()?.endpointId ?: return
        // Round-6 field fix: a RESTARTING desktop answers bootstrap with EMPTY view
        // (tasks=0 workspaces=0 — observed live between DEVICE_OFFLINE and the
        // desktop finishing its reload). Applying it would wipe the cached 482-task
        // projection and flash an empty list; keep the cache instead (the stale
        // label stays honest — the connection state is not Connected then).
        if (parsed.tasks.isEmpty() && parsed.workspaces.isEmpty()) {
            val cached = taskRepo.observeAllTasks(EndpointId(activeId)).first().isNotEmpty()
            if (cached) {
                log.warn("hub.bootstrapEmptySkipped", "desktop view empty (restarting?) — cached projection kept")
                return
            }
        }
        val endpointId = EndpointId(activeId)
        val now = System.currentTimeMillis()
        // Group tasks by §7.11 identity key; each group is one workspace projection.
        val byWorkspace = parsed.tasks.groupBy { it.workspaceIdentityKey }
        // FIELD (2026-09-30, vc13 crash): the desktop cross-lists a session under more
        // than one workspace — dedupe by taskId GLOBALLY (keep the most-recent updatedAt)
        // so the projection shows each task once.
        // FIELD (2026-10-01, vc20 crash on device): the vc13 filter
        // (`seenTaskIds[taskId] == updatedAtMs`) kept BOTH copies when the duplicates
        // carried EQUAL updatedAtMs — two rows with one LazyColumn key →
        // IllegalArgumentException "Key was already used" (device crash log). The dedupe
        // now pins the EXACT kept copy (newest first) and filters each group by identity.
        val keptByTask = LinkedHashMap<String, BootstrapParser.ParsedTask>()
        for (t in parsed.tasks.sortedByDescending { it.updatedAtMs }) {
            keptByTask.putIfAbsent(t.taskId, t)
        }
        // Phase 7 field + F-VC56-A: keep the workspace menu fresh (real project names + projectIds + §7.11 keys).
        if (parsed.workspaces.isNotEmpty()) {
            _workspaces.value = parsed.workspaces.map { ws ->
                com.zcode.android.domain.model.WorkspaceOption(
                    key = ws.identityKey,
                    label = ws.label,
                    path = ws.path,
                    kind = ws.kind,
                    projectId = ws.projectId,
                )
            }
        }
        // G13 (vc51) + F-VC56-A: subscribe sessions-index for open bootstrap tabs plus the
        // most recently active workspaces (capped at 8 so large project trees don't flood).
        val bootstrapKeys = bootstrap.workspaces.mapTo(LinkedHashSet()) { it.identityKey }
        val recentTaskKeys = byWorkspace.entries
            .sortedByDescending { (_, group) -> group.maxOfOrNull { it.updatedAtMs } ?: 0L }
            .take(8)
            .map { it.key }
        val subscribeKeys = LinkedHashSet<String>().apply {
            addAll(bootstrapKeys)
            addAll(recentTaskKeys)
        }
        for (ws in _workspaces.value) {
            if (ws.key in subscribeKeys || _workspaces.value.size <= 8) {
                ensureSessionsIndexSubscribed(ws.path, ws.key)
            }
        }
        for ((key, group) in byWorkspace) {
            if (key.isBlank()) continue
            val tasks = group.filter { keptByTask[it.taskId] === it }
                .map { t ->
                Task(
                    taskId = t.taskId,
                    title = t.title,
                    status = TaskStatus.fromWire(t.statusWire),
                    workspace = WorkspaceIdentityKey(key),
                    createdAtMs = t.createdAtMs,
                    updatedAtMs = if (t.updatedAtMs > 0) t.updatedAtMs else t.createdAtMs,
                    workspaceLabel = t.workspaceLabel,
                    pinned = t.pinned,
                    unreadAt = t.unreadAtMs,
                    provider = t.provider,
                )
            }
            taskRepo.replaceAll(endpointId, WorkspaceIdentityKey(key), tasks, etag = null, atMs = now)
        }
        // F-P38-A: keys the snapshot no longer serves age out WHOLE — the ghost
        // sections (renamed/moved/spelling-drifted keys) used to render their
        // last-synced rows as live across restarts and reboots. The keep set is the
        // served menu ∪ the served task keys (a task-less workspace contributes no
        // task group but IS served).
        val servedKeys = buildSet {
            parsed.workspaces.forEach { if (it.identityKey.isNotBlank()) add(it.identityKey) }
            byWorkspace.keys.forEach { if (it.isNotBlank()) add(it) }
        }
        if (servedKeys.isNotEmpty()) {
            val pruned = taskRepo.pruneWorkspacesExcept(endpointId, servedKeys)
            if (pruned > 0) log.info("hub.ghostKeysPruned", "pruned=$pruned keep=${servedKeys.size}")
        }
        // Workspaces that lost every task still deserve a section? No — the list is
        // task-driven in Phase 6 (workspace headers derive from task grouping).
        _taskLoadError.value = null
        _lastRefreshAtMs.value = now
        parsed.desktopAppVersion?.let { version ->
            _endpoint.value = _endpoint.value?.copy(desktopAppVersion = version)
        }
        log.info(
            "hub.bootstrapApplied",
            "tasks=${parsed.tasks.size} workspaces=${_workspaces.value.size} taskGroups=${byWorkspace.size} dropped=${parsed.droppedEntries} source=$source",
        )
    }

    /**
     * F-VC56-A fallback: when a host omits `tasks[]` from bootstrap AND does not expose
     * `project.readTree`, query `zcode-task.listTasks` + `listPinnedTasks` per workspace.
     */
    private suspend fun fetchFallbackTasksFromTaskService(
        workspaces: List<BootstrapParser.ParsedWorkspace>,
    ): List<BootstrapParser.ParsedTask> {
        val service = taskService()
        val out = ArrayList<BootstrapParser.ParsedTask>()
        for (ws in workspaces.take(12)) {
            val path = ws.path?.takeIf { it.isNotBlank() } ?: continue
            val identity = ws.identityKey.takeIf { it != path }
            val active = runCatching { service.listTasks(path, identity) }.getOrDefault(emptyList())
            val pinned = runCatching { service.listPinnedTasks(path, identity) }.getOrDefault(emptyList())
            for ((raw, isPinned) in active.map { it to false } + pinned.map { it to true }) {
                val id = (raw["taskId"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
                    ?: continue
                val title = (raw["title"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf { it.isNotBlank() } ?: id
                val status = (raw["displayStatus"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                    ?: (raw["status"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                val created = (raw["createdAt"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull()?.toLong() ?: 0L
                val updated = (raw["updatedAt"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull()?.toLong() ?: created
                val unread = (raw["unreadAt"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.content?.toDoubleOrNull()?.toLong()
                val provider = (raw["provider"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.content
                out += BootstrapParser.ParsedTask(
                    taskId = id,
                    title = title,
                    statusWire = status,
                    workspaceIdentityKey = ws.identityKey,
                    workspaceLabel = ws.label,
                    workspacePath = path,
                    createdAtMs = created,
                    updatedAtMs = updated,
                    workspaceIdentityRaw = identity ?: "",
                    pinned = isPinned || ((raw["pinned"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toBooleanStrictOrNull() == true),
                    unreadAtMs = unread,
                    provider = provider,
                )
            }
        }
        return out
    }

    /**
     * §48 U2 live status: the desktop pushes `workspace-list-updated` (verified
     * control-plane vocabulary); refresh the projection from it (≤ 2 s of event).
     */
    private fun observeControlPlanePushes() {
        if (controlPlaneJob != null) return
        controlPlaneJob = scope.launch {
            transport.inbound.collect { frame ->
                if (frame is com.zcode.android.core.transport.InboundFrame.ControlPayload &&
                    frame.zcodeType == "workspace-list-updated"
                ) {
                    runCatching { applyBootstrap(frame.payload) }
                        .onFailure { e ->
                            log.warn("hub.workspaceListUpdatedFault", e.javaClass.simpleName)
                        }
                }
            }
        }
    }

    // ------------------------------------------------------------------ conversation plane

    /**
     * Per-session open dedupe with a REFERENCE COUNT (F-34-A, vc52 Phase 8): a session
     * is attached EXACTLY once, and only the LAST holder's close unsubscribes. The old
     * set-based dedupe meant a notification tap onto the ALREADY-OPEN conversation (a
     * second nav entry for the same task) stacked a duplicate; popping the duplicate ran
     * its VM's teardown → closeConversation — and the entry still on screen lost its
     * subscription (frames dropped, "no subscription record", a silently dead screen).
     */
    private val openedSessions = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val openMutex = kotlinx.coroutines.sync.Mutex()

    /**
     * Attach a conversation session (Phase 5 coordinator; Phase 6 consumer). The
     * task's own workspace targets the v4 subscribe (workspace is carried per call).
     *
     * SINGLE-FLIGHT per session (§28.5): a destination recomposition can construct a
     * second ViewModel whose [open] races the first — without this mutex both calls
     * create a coordinator, both subscribe (double snapshot), and the surviving
     * manager misses every delta frame published before it attached (the gateway
     * SharedFlow has no replay). First open wins; later opens observe the SAME
     * manager through the [managersVersion]-rebinding flows.
     */
    suspend fun openConversation(task: Task): RecoveryCoordinator? {
        val endpointKnown = activeEndpointIdRaw() ?: vault.loadMetadata()?.endpointId ?: return null
        return openMutex.withLock {
            val coordinator = ensureCoordinator()
            val firstOpen = openedSessions.merge(task.taskId, 1) { old, one -> old + one } == 1
            if (firstOpen) {
                // FIELD (2026-10-06, vc34 device — TASK DUPLICATION round 2): the
                // subscribe carries `workspacePath` and the desktop COLD-RESUMES the
                // session into the given workspace when the pair doesn't match its own
                // tasks-index (transport.ts: "cold resume 优先使用它恢复身份"). We were
                // sending the §7.11 IDENTITY KEY where a PATH belongs — unresolvable
                // for workspaces whose key isn't a path (e.g. the "default"/"Tasks"
                // workspace) → the desktop re-homed the task into the BRIDGE's
                // workspace (the observed default→android-native duplicates) and
                // routed the original session's frames to nobody (the freeze/watchdog
                // loops). Resolve the key to the desktop-reported PATH and send BOTH.
                val ws = _workspaces.value.firstOrNull { it.key == task.workspace.raw }
                val wsPath = ws?.path?.takeIf { it.isNotBlank() } ?: taskWorkspacePath(task)
                coordinator.startTargets(
                    listOf(
                        RecoveryCoordinator.SessionTarget(
                            sessionId = task.taskId,
                            workspacePath = wsPath,
                            workspaceIdentity = task.workspace.raw,
                        ),
                    ),
                )
                // FIELD-KILLER #10 (2026-09-30, vc14/vc15): managers are created HERE —
                // the managersVersion bump at coordinator creation ran BEFORE the session
                // managers existed, so sessionFlow's flatMapLatest held flowOf(fallback)
                // forever: hasMoreHistory/taskState/stale/streaming never reached the UI
                // for freshly-attached sessions. Re-bump after the attach.
                managersVersion.value++
            }
            // Phase 2 (§11.2, GAP-12): the workspace catalog rides the session attach —
            // the scoped listen is up (startTargets) and the desktop routes config
            // frames per workspace. Best-effort: a refusal leaves the catalog absent.
            ensureWorkspaceConfigCollector()
            val cfgPath = _workspaces.value.firstOrNull { it.key == task.workspace.raw }?.path
                ?.takeIf { it.isNotBlank() } ?: taskWorkspacePath(task)
            // F-VC56-A: track the opened conversation's workspace so Files/Git/Terminal
            // opened from this conversation target THAT project instead of the initial bridge tab.
            if (!cfgPath.isNullOrBlank()) {
                val cfgIdentity = task.workspace.raw.takeIf { it != cfgPath }
                focusedWorkspaceTarget = cfgPath to cfgIdentity
            }
            launchWorkspaceConfigSubscribe(cfgPath, task.workspace.raw)
            log.info("hub.conversationOpen", "session=${task.taskId}")
            coordinator
        }
    }

    /** Best-effort workspace path for a task (identity key may BE the path). */
    private fun taskWorkspacePath(task: Task): String? = task.workspace.raw

    /**
     * GAP-A3/G14 (vc51): conversation teardown on task switch/exit — unsubscribe the
     * session's topic, detach its manager, and release the open-count so a re-entry
     * re-subscribes fresh. F-34-A: only the LAST holder's close detaches — an earlier
     * holder's teardown (a stacked duplicate entry popping) must leave the subscription
     * of the entry still on screen untouched. The unsubscribe rides the HUB scope (the
     * caller's VM scope is cancelled by the time onCleared fires).
     */
    fun closeConversation(taskId: String) {
        val had = openedSessions[taskId]
        if (had == null) return
        if (had > 1) {
            openedSessions[taskId] = had - 1
            log.info("hub.conversationClose", "session=$taskId (holder released, ${had - 1} remain)")
            return
        }
        openedSessions.remove(taskId)
        managersVersion.value++
        scope.launch {
            val coordinator = coordinator
            if (coordinator != null) {
                runCatching { coordinator.detach(taskId) }
                    .onFailure { log.warn("hub.conversationClose", "${it.javaClass.simpleName}") }
            }
            log.info("hub.conversationClose", "session=$taskId")
        }
    }

    /**
     * Create a task in an existing workspace (parity with the web remote, §6.1):
     * verified `createSession` command — first message starts the turn; the new
     * session surfaces via the desktop's `workspace-list-updated` push, with an
     * explicit refresh as the immediate-path backstop.
     */
    suspend fun createTask(
        workspaceKey: String,
        firstText: String,
        provider: String? = null,
        model: String? = null,
        thought: String? = null,
    ): Boolean = createTaskReturningId(workspaceKey, firstText, provider, model, thought) != null

    /**
     * F-VC56-B/C: create task returning the desktop-assigned sessionId (or "" if accepted
     * without an id; null on refusal). Threads `thought` (modelSelection.options.reasoningLevel)
     * and the workspace's `projectId` so Desktop 3.18.1 binds the task under the right project.
     */
    suspend fun createTaskReturningId(
        workspaceKey: String,
        firstText: String,
        provider: String? = null,
        model: String? = null,
        thought: String? = null,
    ): String? {
        val ws = _workspaces.value.firstOrNull { it.key == workspaceKey || it.path == workspaceKey }
        val wsPath = ws?.path ?: workspaceKey
        val coordinator = commandCoordinatorOrNull() ?: return null
        // F-CHAT-FOCUS4 (field 2026-10-27, vc50 S23): the workspace IDENTITY must ride
        // the create wire. With identity=null the desktop stored the created task's
        // address with workspaceIdentity=undefined, and every later list mutation
        // (delete/archive — strict equality on taskId+workspacePath+workspaceIdentity)
        // refused with "matches=0": the task could be created but never removed.
        val outcome = coordinator.createSession(
            workspacePath = wsPath,
            workspaceIdentity = ws?.key ?: workspaceKey,
            firstText = firstText,
            provider = provider,
            model = model,
            thought = thought,
            projectId = ws?.projectId,
        )
        val created = outcome as? com.zcode.android.data.session.CommandCoordinator.Outcome.Accepted
        val failed = outcome as? com.zcode.android.data.session.CommandCoordinator.Outcome.Failed
        log.info(
            "hub.createTask",
            "workspace=${workspaceKey.take(24)} projectId=${ws?.projectId?.take(12) ?: "none"} " +
                "thought=${thought ?: "default"} outcome=${outcome.javaClass.simpleName}" +
                (failed?.ack?.let { " reason=${it.reasonCode ?: it.status} msg=${it.message?.take(80)}" } ?: ""),
        )
        if (created == null) return null
        val sessionId = com.zcode.android.data.session.CommandCoordinator.createdSessionId(created.ack)
        refreshTasks()
        return sessionId ?: ""
    }

    /**
     * F-VC56-B: create a scratch workspace directory via `file.createScratchWorkspace`
     * and register it as a named desktop project via `project.saveProject` (mirroring
     * Desktop 3.18.1's `Ljt` helper) so it shows up with its real name on Mac & phone.
     */
    suspend fun createScratchWorkspace(name: String): String? {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) return null
        val path = try {
            viewerTools().createScratchWorkspace(cleanName)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("hub.scratchCreate", "${e.javaClass.simpleName}: ${e.message?.take(120)}")
            return null
        } ?: return null
        val savedProjectId = try {
            val saved = viewerTools().projectSave(cleanName, listOf(path), path)
            (saved["id"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // Older hosts (<3.18) have no `project` channel — the directory itself still works.
            log.debug("hub.scratchSaveProject", "${e.javaClass.simpleName}: ${e.message?.take(100)}")
            null
        }
        val option = com.zcode.android.domain.model.WorkspaceOption(
            key = path,
            label = cleanName,
            path = path,
            kind = "local",
            projectId = savedProjectId,
        )
        if (_workspaces.value.none { it.key == path || it.path == path }) {
            _workspaces.value = listOf(option) + _workspaces.value
        }
        return path
    }

    /**
     * Phase 7 field finding (write-path E2E): ensureCoordinator raced ITSELF — the
     * CONNECTED hook's `commandCoordinatorOrNull()?.onConnected()` ran concurrently
     * with `openConversation`'s ensureCoordinator, BOTH created a RecoveryCoordinator,
     * and the field kept the EMPTY one while the session managers lived in the orphaned
     * one (every session projection flow read the empty coordinator: state/queue/
     * interaction surfaces dead). Single-flight under a mutex — §28.5 discipline.
     */
    private val coordinatorMutex = kotlinx.coroutines.sync.Mutex()

    private suspend fun ensureCoordinator(): RecoveryCoordinator = coordinatorMutex.withLock {
        coordinator?.let { return it }
        val endpointId = EndpointId(activeEndpointIdRaw() ?: vault.loadMetadata()?.endpointId ?: "unpaired")
        val caps = activeTransport().capabilities.value
        val created = RecoveryCoordinator(
            endpointId = endpointId,
            gateway = gatewayFor(),
            store = conversationRepo,
            journalRepo = journalRepo,
            interactions = InteractionCoordinatorFor(endpointId),
            transport = activeTransport(),
            notificationRecords = notificationRecords,
            scope = scope,
            log = log,
            config = RecoveryCoordinator.Config(
                helloServerTimeMs = caps?.serverTimeMs,
                capabilitiesJson = null,
            ),
            hookReviewSink = { sessionId, review -> hookReviewLedger[sessionId] = review },
        )
        coordinator = created
        managersVersion.value++
        return created
    }


    /**
     * Phase 7 write path (§43.2): the endpoint-scoped coordinators. Created lazily
     * WITH the recovery coordinator (one instance per endpoint per process) and
     * exposed to the ports — features never see the hub's internals (INV-2/6).
     */
    private var interactionCoordinator: com.zcode.android.data.session.InteractionCoordinator? = null
    private var commandCoordinator: com.zcode.android.data.session.CommandCoordinator? = null

    private fun InteractionCoordinatorFor(endpointId: EndpointId): com.zcode.android.data.session.InteractionCoordinator {
        interactionCoordinator?.let { return it }
        val created = com.zcode.android.data.session.InteractionCoordinator(
            endpointId = endpointId,
            interactions = interactions,
            outbox = outbox,
            commands = gatewayFor(),
            // F-P7-A (pass-0 Phase 2): inbox answers ride the INTERACTION's own
            // workspace (the recovery map) with the conversation scope established
            // before the send — on DIRECT a foreign-workspace approval otherwise
            // answers into the active screen's scope and the resolve never reaches
            // the wire (the pass-7 Approvals-screen receipt).
            workspaceForSession = { sid -> coordinator?.sessionWorkspaceFor(sid.orEmpty()) },
            ensureScope = { wp, wi ->
                runCatching { activeTransport().ensureConversationListen(wp, wi) }
                    .onFailure {
                        log.warn("interaction.scope", "${it.javaClass.simpleName}: ${it.message?.take(80)}")
                    }
            },
            // F-P3-C: the inbox ACK's resolution echo drops for an UNSUBSCRIBED
            // conversation (`gateway.drop … no subscription record`) — the accepted
            // ack's local resolve completes without it: the notification records for
            // the answered interaction dismiss NOW, not at the next snapshot.
            onResolvedLocally = { _, iid, status ->
                val port = notificationRecords
                if (port != null && status in setOf("accepted", "duplicate", "noop")) {
                    val dismissals = com.zcode.android.domain.recovery.NotificationReconciler
                        .dismissals(port.visible(), emptySet(), setOf(iid.raw))
                    if (dismissals.isNotEmpty()) {
                        port.dismiss(dismissals)
                        log.info("interaction.resolvedLocally", "interaction=${iid.raw.take(24)} dismissed=${dismissals.size}")
                    }
                }
            },
            log = log,
        )
        interactionCoordinator = created
        return created
    }

    /** Approvals-inbox / composer submission gate (fail-closed; §20.4). */
    suspend fun interactionCoordinatorOrNull(): com.zcode.android.data.session.InteractionCoordinator? {
        ensureCoordinator()
        return interactionCoordinator
    }

    /** Send-path gate (§17.5): one instance per endpoint, wired to the REAL outbox. */
    suspend fun commandCoordinatorOrNull(): com.zcode.android.data.session.CommandCoordinator? {
        ensureCoordinator()
        if (commandCoordinator == null) {
            commandCoordinator = com.zcode.android.data.session.CommandCoordinator(
                endpointId = EndpointId(activeEndpointIdRaw() ?: vault.loadMetadata()?.endpointId ?: "unpaired"),
                outbox = outbox,
                commands = gatewayFor(),
                connectionState = { activeTransport().states.value },
                ensureConversationListen = { wp, wi -> activeTransport().ensureConversationListen(wp, wi) },
                log = log,
            )
        }
        return commandCoordinator
    }

    fun draftRepository(): com.zcode.android.domain.repo.DraftRepository = drafts

    /**
     * G68: the opt-in VIEW-STATE update — fired when the user opens a conversation
     * (the desktop persists it in the bootstrap's mobileViewState, restoring the
     * phone's last task). Fire-and-forget; the OFF gate is the caller's.
     */
    suspend fun reportMobileViewState(activeWorkspaceKey: String?, activeTaskId: String?, appVersion: String) {
        if (!preferences.current().mobileSelfReport) return
        runCatching {
            activeTransport().sendMobileSelfReport(
                com.zcode.android.core.protocol.relay.MobileSelfReport.viewStateUpdate(
                    activeWorkspaceKey = activeWorkspaceKey,
                    activeTaskId = activeTaskId,
                    updatedAtMs = System.currentTimeMillis(),
                    deviceInfo = com.zcode.android.core.protocol.relay.MobileSelfReport.deviceInfo(
                        platform = "android",
                        version = appVersion,
                        name = android.os.Build.MODEL ?: "android-device",
                    ),
                ),
            )
        }
    }

    /**
     * Phase 9 tool plane (§21–§23 + model switch): diff fetch, attachments, git,
     * files, model options. Lazily built over the hub's transport; the ports in
     * this package are its only consumers (INV-2: features never see this).
     */
    private val phase9Tools = java.util.concurrent.ConcurrentHashMap<AppTransport, com.zcode.android.data.session.Phase9Tools>()

    fun phase9(): com.zcode.android.data.session.Phase9Tools =
        phase9Tools.getOrPut(activeTransport()) { com.zcode.android.data.session.Phase9Tools(activeTransport()) }

    /** Phase 3 read-only viewer plane (usage/automations/plugins/skills/mcp; v4-wire.md §12). */
    private val viewerTools = java.util.concurrent.ConcurrentHashMap<AppTransport, com.zcode.android.data.session.ViewerTools>()
    private val taskServices = java.util.concurrent.ConcurrentHashMap<Any, com.zcode.android.data.session.TaskServiceClient>()
    private val agentFacades = java.util.concurrent.ConcurrentHashMap<Any, com.zcode.android.data.session.AgentFacadeClient>()
    private val checkpointClients = java.util.concurrent.ConcurrentHashMap<Any, com.zcode.android.data.session.GitCheckpointClient>()

    fun viewerTools(): com.zcode.android.data.session.ViewerTools =
        viewerTools.getOrPut(activeTransport()) { com.zcode.android.data.session.ViewerTools(activeTransport()) }

    /** Phase 4D (L6.3+J4/H1.1): the `zcode-task` lifecycle + search client. */
    fun taskService(): com.zcode.android.data.session.TaskServiceClient =
        taskServices.getOrPut(activeTransport()) { com.zcode.android.data.session.TaskServiceClient(activeTransport()) }

    /** Phase 5 (A3.3/A3.11/A3.12/A3.13/L6.4): the zcode-agent facade READ words the phone never called. */
    fun agentFacade(): com.zcode.android.data.session.AgentFacadeClient =
        agentFacades.getOrPut(activeTransport()) { com.zcode.android.data.session.AgentFacadeClient(activeTransport()) }

    /** Phase 5B (A3.11): the git-checkpoint channel trio (create/diff/restoreBetween). */
    fun checkpoints(): com.zcode.android.data.session.GitCheckpointClient =
        checkpointClients.getOrPut(activeTransport()) { com.zcode.android.data.session.GitCheckpointClient(activeTransport()) }

    /** F-VC56-A: workspace of the most recently opened conversation or selected filter (null → bridge default). */
    @Volatile private var focusedWorkspaceTarget: Pair<String?, String?>? = null

    /**
     * F-VC58-C: sync the user's selected workspace (from Tasks workspace switcher or
     * WorkspaceManagerSheet) into `focusedWorkspaceTarget` so Files/Git/Terminal/Settings
     * viewers target the workspace the user is actually looking at.
     */
    fun focusWorkspace(workspaceKey: String?) {
        if (workspaceKey.isNullOrBlank()) return
        val ws = _workspaces.value.firstOrNull { it.key == workspaceKey }
        val path = ws?.path?.takeIf { it.isNotBlank() } ?: workspaceKey
        val identity = workspaceKey.takeIf { it != path }
        focusedWorkspaceTarget = path to identity
    }

    /** Resolve an explicit [workspaceKey] to `(workspacePath, workspaceIdentity)`, falling back to active focus. */
    fun workspaceTargetForKey(workspaceKey: String?): Pair<String, String?>? {
        if (!workspaceKey.isNullOrBlank()) {
            val ws = _workspaces.value.firstOrNull { it.key == workspaceKey }
            val path = ws?.path?.takeIf { it.isNotBlank() } ?: workspaceKey
            val identity = workspaceKey.takeIf { it != path }
            return path to identity
        }
        val active = activeWorkspaceTarget() ?: return null
        val path = active.first?.takeIf { it.isNotBlank() } ?: return null
        return path to active.second
    }

    /**
     * F-VC58-B: rename a Desktop 3.18.1 project via `project.saveProject({ id, name })`
     * when the workspace has a known `projectId` and the connection is live. Updates the
     * local `_workspaces` projection immediately on success so every screen echoes the name.
     */
    suspend fun renameWorkspaceProject(workspaceKey: String, newName: String): Boolean {
        val trimmed = newName.trim()
        if (trimmed.isEmpty() || phase.value != ConnectionPhase.CONNECTED) return false
        val ws = _workspaces.value.firstOrNull { it.key == workspaceKey } ?: return false
        val projectId = ws.projectId?.takeIf { it.isNotBlank() } ?: return false
        return try {
            viewerTools().projectRename(projectId, trimmed)
            _workspaces.value = _workspaces.value.map { opt ->
                if (opt.key == workspaceKey) opt.copy(label = trimmed) else opt
            }
            log.info("hub.projectRename", "projectId=${projectId.take(12)} name=$trimmed")
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("hub.projectRename", formatHubException(e))
            false
        }
    }

    /** The connected workspace target for git/files (§7.11); null when disconnected. */
    fun activeWorkspaceTarget(): Pair<String?, String?>? =
        focusedWorkspaceTarget ?: activeTransport().activeWorkspaceTarget

    /**
     * F-VC56-A: resolve the exact `(workspacePath, workspaceIdentity)` for a specific task
     * (so multi-project mutations like delete/rename/archive/pin/unread/resume/move target
     * THAT task's own project instead of the initial bridge tab).
     */
    suspend fun workspaceTargetForTask(taskId: String): Pair<String, String?>? {
        val task = currentTasks().firstOrNull { it.taskId == taskId }
        if (task != null) {
            val ws = _workspaces.value.firstOrNull { it.key == task.workspace.raw }
            val path = ws?.path?.takeIf { it.isNotBlank() } ?: task.workspace.raw
            val identity = task.workspace.raw.takeIf { it != path }
            return path to identity
        }
        val active = activeWorkspaceTarget() ?: return null
        val path = active.first?.takeIf { it.isNotBlank() } ?: return null
        return path to active.second
    }

    /** F-VC56-A: all known `(workspacePath, workspaceIdentity)` scopes across desktop projects. */
    fun allWorkspaceScopes(): List<Pair<String, String?>> {
        val seen = LinkedHashSet<String>()
        val out = ArrayList<Pair<String, String?>>()
        fun add(path: String?, identity: String?) {
            val cleanPath = path?.takeIf { it.isNotBlank() } ?: return
            val cleanIdentity = identity?.trim()?.takeIf { it.isNotEmpty() && it != cleanPath }
            val key = cleanIdentity ?: cleanPath
            if (seen.add(key)) out += cleanPath to cleanIdentity
        }
        for (ws in _workspaces.value) {
            add(ws.path, ws.key)
        }
        activeWorkspaceTarget()?.let { (p, i) -> add(p, i) }
        return out
    }

    /** Approvals-inbox observation source (open interactions across tasks). */
    fun interactionsStore(): com.zcode.android.domain.repo.InteractionRepository = interactions

    /** K4: the task projection cache — the inbox resolves task TITLES from it by sessionId. */
    fun taskStore(): TaskRepository = taskRepo

    // ------------------------------------------------------------------ internals

    private fun connect() {
        if (connectJob?.isActive == true) return
        log.info("hub.connect", "cold-start connect begin (kind=${activeKind()})")
        connectJob = scope.launch {
            if (activeKind() == EndpointKind.DIRECT_SERVER) {
                connectDirect()
                return@launch
            }
            val meta = vault.loadMetadata() ?: return@launch
            val isV2 = meta.relayVersion == com.zcode.android.core.common.RelayProtocolVersion.V2
            val signer = if (isV2) {
                if (vault.loadAccountJwtSource() == null) {
                    _phase.value = ConnectionPhase.FAILED
                    _lastError.value = com.zcode.android.core.transport.ErrorMapping.accountSignInRequired(
                        "cold-start V2: no readable account JWT",
                    )
                    log.warn("hub.v2AccountMissing", "V2 pairing without readable account JWT — sign-in required")
                    return@launch
                }
                bindV2TransportCapabilities(meta.endpointOrigin)
                null
            } else {
                vault.loadSigner() ?: run {
                    // F-VC54-C: the metadata exists but the secret is unreadable (a wiped
                    // keystore) — pre-fix this set FAILED with NO error recorded: a bare
                    // "Connection failed" forever, with the repair suggestion starved.
                    _phase.value = ConnectionPhase.FAILED
                    _lastError.value = com.zcode.android.core.transport.ErrorMapping.credentialUnreadable()
                    log.warn("hub.credentialUnreadable", "sealed metadata without a readable secret — re-pair required")
                    return@launch
                }
            }
            val descriptor = EndpointDescriptor(
                id = meta.endpointId,
                kind = EndpointKind.RELAY_ZAI,
                displayName = meta.desktopName,
                wsUrl = wsUrlForOrigin(meta.endpointOrigin, meta.relayVersion),
                deviceSid = meta.deviceSid,
                deviceMid = meta.deviceMid,
                desktopAppVersion = meta.desktopAppVersion,
                relayProtocolVersion = meta.relayVersion,
            )
            try {
                transport.connect(descriptor) { nonce, role, sid -> signer?.proof(nonce, role, sid) ?: "" }
                refreshTasks()
                val updatedMeta = vault.loadMetadata() ?: meta
                persistEndpoint(
                    descriptor.copy(
                        deviceSid = updatedMeta.deviceSid,
                        displayName = updatedMeta.desktopName,
                        desktopAppVersion = updatedMeta.desktopAppVersion,
                    ),
                )
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                val err = (e as? TransportFailure)?.error
                // F-VC54-A (field 2026-11-29): EVERY connect failure is RECORDED — the
                // relay-rejected credential class (relay AUTH_FAILED after the desktop
                // re-registered its relay session) used to land FAILED with
                // lastError == null: a bare "Connection failed" line, no face, and the
                // Re-pair suggestion starved of its input. The same still-live-typed
                // guard as the appErrors collector applies (a generic degraded-budget
                // error never clobbers a typed disconnected-REMOTE one).
                if (err != null &&
                    !(
                        err.messageKey == com.zcode.android.core.common.error.UserMessageKey.STILL_OFFLINE_CACHED &&
                            _lastError.value?.messageKey == com.zcode.android.core.common.error.UserMessageKey.REMOTE_WORKSPACE_DISCONNECTED
                    )
                ) {
                    _lastError.value = err
                }
                // F-P9-B (pass-9 Part L.A2): the typed disconnected-REMOTE error must
                // reach the Connection Center's G67 card (render condition
                // lastError.messageKey == REMOTE_WORKSPACE_DISCONNECTED) — the live
                // receipt caught `hub.connectFailed :: SESSION workspace-bridge-error:
                // remote-disconnected` in the log while hub.lastError stayed null, so
                // the card never rendered and the recovery verb
                // (workspace-reconnect-request) was UI-unreachable. The hub owns the
                // surface: assign here, exactly what the appErrors collectors do.
                // (F-VC54-A: the general assignment above subsumes this class.)
                if (err != null &&
                    err.messageKey == com.zcode.android.core.common.error.UserMessageKey.REMOTE_WORKSPACE_DISCONNECTED &&
                    activeKind() == EndpointKind.RELAY_ZAI
                ) {
                    _lastError.value = err
                }
                // Log the CATEGORY + DIAGNOSTIC (the field-visible reason — never just
                // the category again). §14.4.1 self-heal: the transport's recovery loop
                // already launched itself on retryable failures and owns the EXPONENTIAL
                // BACKOFF (budget → Degraded → Retry). The hub must NOT poke
                // reconnectNow() here: requestImmediate collapses the next delay to 0,
                // and a 0 ms retry storm against the relay is the observed cause of
                // desktop-disconnected flapping (feedback #328 class).
                log.warn(
                    "hub.connectFailed",
                    err?.let { "${it.category} ${it.developerDiagnostic.take(140)}" }
                        // Diagnosability (field: bare "IllegalStateException" ×3 said
                        // nothing): non-Failure exceptions MUST carry their message.
                        ?: "${e.javaClass.simpleName}: ${e.message?.take(120)}",
                )
            }
        }
    }

    private fun bindV2TransportCapabilities(origin: String) {
        transport.v2TokenProvider = com.zcode.android.core.transport.RelayTokenProvider {
            val jwt = vault.loadAccountJwtSource()
                ?: throw TransportFailure(ErrorMapping.accountSignInRequired("V2 cold-start token fetch: not signed in"))
            v2Client.fetchTerminalToken(origin, jwt()).token
        }
        transport.v2DeviceRebinder = com.zcode.android.core.transport.RelayDeviceRebinder { currentSid, deviceMid ->
            val jwt = vault.loadAccountJwtSource() ?: return@RelayDeviceRebinder null
            val devices = v2Client.listDevices(origin, jwt())
            val repl = com.zcode.android.core.transport.RelayV2Client.findReplacementDevice(devices, currentSid, deviceMid)
                ?: return@RelayDeviceRebinder null
            com.zcode.android.core.transport.ReboundDevice(repl.deviceSid, repl.name, repl.version)
        }
        transport.onDeviceRebound = { rebound ->
            vault.updateDeviceSid(rebound.deviceSid, rebound.desktopName, rebound.desktopAppVersion)?.let { updated ->
                _endpoint.value = relayEndpointFromMeta(updated)
                _endpointName.value = updated.desktopName
            }
        }
    }

    /**
     * Direct-endpoint connect (§11.4): descriptor from the registry row + candidates;
     * the token rides the vault capability (§12.4) — the hub never sees it.
     */
    private suspend fun connectDirect() {
        val active = _endpoint.value ?: return
        val tokenSource = vault.loadDirectTokenSource(active.endpointId.raw) ?: run {
            _phase.value = ConnectionPhase.FAILED
            _lastError.value = com.zcode.android.core.transport.ErrorMapping.directTokenRejected(null)
            return
        }
        // The direct transport owns its own tokenProvider (capability custody, §26.3);
        // reconnects re-answer it — a token rotation propagates on the next connect.
        directTransport.rebindTokenProvider { tokenSource() }
        val descriptor = EndpointDescriptor(
            id = active.endpointId.raw,
            kind = EndpointKind.DIRECT_SERVER,
            displayName = active.displayName,
            wsUrl = active.wsUrl,
            candidates = active.candidates,
            desktopAppVersion = active.desktopAppVersion,
        )
        // F-P8-B (pass-8 Part K.A2): switching to an endpoint whose transport ALREADY
        // holds a connection (the adopted-connection switch — the live receipt: the
        // direct transport kept its recovery connection while the hub's active pointer
        // said otherwise) threw ISE `connect() is the first-connection path` — the state
        // machine treated the adopted-connection switch as a cold start. recover()
        // re-enters the LIVE connection honestly (no-op when CONNECTED) and the switch
        // completes its refresh; the connection holds.
        if (directTransport.states.value == ConnectionStateMachine.ConnectionState.CONNECTED) {
            directTransport.recover()
            refreshTasks()
            markHealthy(active.endpointId)
            return
        }
        try {
            directTransport.connect(descriptor) { _, _, _ -> "" }
            refreshTasks()
            markHealthy(active.endpointId)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            val err = (e as? TransportFailure)?.error
            log.warn(
                "hub.directConnectFailed",
                err?.let { "${it.category} ${it.developerDiagnostic.take(140)}" }
                    ?: "${e.javaClass.simpleName}: ${e.message?.take(120)}",
            )
        }
    }

    private suspend fun markHealthy(endpointId: EndpointId) {
        runCatching {
            endpointRepo.endpoints().firstOrNull { it.endpointId == endpointId }?.let {
                endpointRepo.save(it.copy(lastHealthyAtMs = System.currentTimeMillis()))
            }
            refreshRegistry()
        }
    }

    // ------------------------------------------------------------------ §11.6 switcher

    /**
     * Switch the ACTIVE endpoint (§11.6/U22): closes the current connection, resets
     * the per-endpoint coordinators (§28.5 single-owner state), selects the new
     * endpoint, persists the selection, connects. One connection at a time.
     */
    suspend fun switchTo(endpointId: String): Boolean {
        val target = endpointRepo.endpoints().firstOrNull { it.endpointId.raw == endpointId }
        // Relay ids live in the vault metadata, not always the registry row (the relay
        // row is written lazily at first connect — tolerate that pre-persist gap).
        val isRelayTarget = vault.loadMetadata()?.endpointId == endpointId
        if (target == null && !isRelayTarget) return false
        if (_endpoint.value?.endpointId?.raw == endpointId && started) return true
        _switching.value = true
        try {
            runCatching { activeTransport().resetForEndpointSwitch() }
            resetEndpointScopedState()
            val meta = vault.loadMetadata()
            _endpoint.value = when {
                target != null && target.kind == com.zcode.android.domain.model.EndpointKind.DIRECT_SERVER -> target
                meta != null && meta.endpointId == endpointId -> relayEndpointFromMeta(meta)
                target != null -> target
                else -> return false
            }
            _endpointName.value = _endpoint.value?.displayName
            _workspaces.value = emptyList()
            _lastRefreshAtMs.value = null
            _taskLoadError.value = null
            _lastError.value = null
            _directServerInfo.value = null
            preferences.update { it.copy(selectedEndpointId = endpointId) }
            _phase.value = phaseOf(activeTransport().states.value)
            connect()
            refreshRegistry()
            log.info("hub.switched", "endpoint=${endpointId.take(8)}… kind=${activeKind()}")
            return true
        } finally {
            _switching.value = false
        }
    }

    /**
     * Full-unpair bookkeeping (§12.7): the vault wipe destroyed EVERY credential
     * (relay + all direct tokens share the sealed store) — the active endpoint, the
     * registry view and the persisted selection must go with it, or the nav gate
     * would still see a "paired" surrogate after the wipe.
     */
    suspend fun onUnpaired() {
        // F-PAIR: wipe SYNCHRONOUSLY (close + machine → CLOSED) inside the caller's
        // coroutine — the async close left the machine in its pre-unpair state, and
        // the post-rescan connect() raced/refused against it.
        runCatching { activeTransport().wipe() }
        resetEndpointScopedState()
        _endpoint.value = null
        _endpoints.value = emptyList()
        _workspaces.value = emptyList()
        _directServerInfo.value = null
        _lastRefreshAtMs.value = null
        _phase.value = ConnectionPhase.UNPAIRED
        scope.launch {
            runCatching { preferences.update { it.copy(selectedEndpointId = null) } }
            runCatching { endpointRepo.deleteAll() }
        }
        log.info("hub.unpaired", "active endpoint + registry + selection cleared")
    }

    /** Per-endpoint coordinator state does NOT survive a switch (§28.5 single-owner). */
    // ---------------------------------------------------------------- G13: sessions-index live plane

    /** Cross-session liveness per workspace key (conflated latest-wins by sessionId). */
    private val _sessionsIndexByWorkspace =
        MutableStateFlow<Map<String, Map<String, com.zcode.android.domain.model.SessionIndexEntry>>>(emptyMap())

    /** Flattened cross-workspace liveness for the task list (sessionId → entry). */
    val sessionsIndex: kotlinx.coroutines.flow.StateFlow<Map<String, com.zcode.android.domain.model.SessionIndexEntry>> =
        _sessionsIndexByWorkspace
            .map { maps ->
                maps.values.fold(emptyMap<String, com.zcode.android.domain.model.SessionIndexEntry>()) { acc, m -> acc + m }
            }
            .stateIn(scope, kotlinx.coroutines.flow.SharingStarted.Eagerly, emptyMap())

    private val sessionsIndexSubscribedKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var sessionsIndexForwardJob: kotlinx.coroutines.Job? = null

    /** Best-effort per-workspace subscribe (one per connection; failures leave the plane absent). */
    private fun ensureSessionsIndexSubscribed(wsPath: String?, workspaceKey: String) {
        if (wsPath.isNullOrBlank() || !sessionsIndexSubscribedKeys.add(workspaceKey)) return
        scope.launch {
            runCatching {
                activeTransport().subscribeSessionsIndex(wsPath, workspaceKey)
            }.onSuccess {
                log.info("hub.sessionsIndexSubscribe", "workspace=${workspaceKey.take(24)}")
            }.onFailure { e ->
                sessionsIndexSubscribedKeys.remove(workspaceKey)
                val msg = e.message.orEmpty()
                if (msg.contains("runtime is not running", ignoreCase = true)) {
                    log.debug("hub.sessionsIndexSubscribe", "idle workspace=${workspaceKey.take(24)} (runtime not running)")
                } else {
                    log.warn("hub.sessionsIndexSubscribe", "refused: ${formatHubException(e)} (live row activity stays absent)")
                }
            }
        }
    }

    /** Start the (single) inbound collector that decodes sessions-index frames. */
    private fun startSessionsIndexCollector() {
        if (sessionsIndexForwardJob?.isActive == true) return
        sessionsIndexForwardJob = scope.launch {
            activeTransport().inbound.collect { frame ->
                if (frame is com.zcode.android.core.transport.InboundFrame.TopicFrameArrived &&
                    frame.topic.startsWith(com.zcode.android.core.protocol.v4.V4Topics.SESSIONS_INDEX_PREFIX)
                ) {
                    applySessionsIndexFrame(frame)
                }
            }
        }
    }

    private fun applySessionsIndexFrame(arrived: com.zcode.android.core.transport.InboundFrame.TopicFrameArrived) {
        val key = arrived.topic.removePrefix(com.zcode.android.core.protocol.v4.V4Topics.SESSIONS_INDEX_PREFIX)
        when (val payload = arrived.frame.payload) {
            is com.zcode.android.core.protocol.v4.TopicFrame.TopicPayload.Snapshot -> {
                val snap = com.zcode.android.domain.model.SessionIndexEntry.decodeSnapshot(payload.snapshot)
                _sessionsIndexByWorkspace.value = _sessionsIndexByWorkspace.value + (key to snap.sessions)
            }
            is com.zcode.android.core.protocol.v4.TopicFrame.TopicPayload.Deltas -> {
                val current = _sessionsIndexByWorkspace.value[key] ?: emptyMap()
                var next = current
                for (d in payload.deltas) {
                    when (val delta = com.zcode.android.domain.model.SessionsIndexDelta.decode(d.raw)) {
                        is com.zcode.android.domain.model.SessionsIndexDelta.Upserted ->
                            next = next + (delta.session.sessionId to delta.session)
                        is com.zcode.android.domain.model.SessionsIndexDelta.Removed ->
                            next = next - delta.sessionId
                        null -> Unit // INV-8: an unknown delta op is ignored (counted upstream)
                    }
                }
                _sessionsIndexByWorkspace.value = _sessionsIndexByWorkspace.value + (key to next)
            }
        }
    }

    private fun resetEndpointScopedState() {
        // GAP-A3/G14: the workspace-config catalog subscription is endpoint-scoped —
        // release it on the OLD transport before the coordinators die (best-effort;
        // a dead connection drops the record locally either way).
        coordinator = null
        interactionCoordinator = null
        commandCoordinator = null
        openedSessions.clear()
        focusedWorkspaceTarget = null
        managersVersion.value++
        lastReportedPhase = null
        // The catalog is endpoint-scoped (§11.2): a switch/unpair drops it.
        configCollectorJob?.cancel()
        configCollectorJob = null
        _workspaceCatalogs.value = emptyMap()
        sessionsIndexSubscribedKeys.clear()
        _sessionsIndexByWorkspace.value = emptyMap()
        val staleConfigKeys = configSubscribedWorkspaceKeys.toList()
        configSubscribedWorkspaceKeys.clear()
        staleConfigKeys.forEach { key ->
            scope.launch {
                runCatching { gatewayFor().unsubscribeWorkspaceConfig(key.first, key.second) }
            }
        }
    }

    /**
     * Phase 2 (§11.2): the slash-command/config catalog for a workspace identity
     * key (null until the topic delivers a frame — an honest empty catalog).
     */
    fun workspaceCatalog(workspaceKey: String): kotlinx.coroutines.flow.Flow<com.zcode.android.core.protocol.v4.WorkspaceConfigState?> =
        _workspaceCatalogs.map { it[workspaceKey] }

    /** One collector per gateway instance; re-armed on endpoint lifecycle. */
    private fun ensureWorkspaceConfigCollector() {
        if (configCollectorJob?.isActive == true) return
        val gateway = runCatching { gatewayFor(activeTransport()) }.getOrNull() ?: return
        configCollectorJob = scope.launch {
            gateway.topicEvents.collect { event ->
                if (event is com.zcode.android.data.session.GatewayTopicEvent.WorkspaceConfig) {
                    val state = event.state
                    if (state == null) {
                        log.warn("hub.cfgFault", "${event.reason?.take(80)} (workspace=${event.workspaceKey.take(24)})")
                    } else {
                        _workspaceCatalogs.value = _workspaceCatalogs.value + (event.workspaceKey to state)
                        log.info("hub.cfgCatalog", "workspace=${event.workspaceKey.take(24)} slash=${state.slashCommands.size}")
                    }
                }
            }
        }
    }

    /** Best-effort workspace-config subscribe (§11.2): failure = no catalog, logged. */
    private fun launchWorkspaceConfigSubscribe(wsPath: String?, workspaceIdentity: String?) {
        scope.launch {
            runCatching {
                gatewayFor(activeTransport()).subscribeWorkspaceConfig(wsPath, workspaceIdentity)
            }.onSuccess { ack ->
                // GAP-A3/G14: remember the subscribed target so the endpoint-scoped
                // teardown can release the catalog topic by name.
                val resolvedKey = (workspaceIdentity ?: wsPath)?.let { it to workspaceIdentity }
                if (resolvedKey != null) configSubscribedWorkspaceKeys.add(resolvedKey)
                log.info("hub.cfgSubscribe", "workspace=${(workspaceIdentity ?: wsPath)?.take(24)} epoch=${ack.logEpoch.take(12)}")
            }.onFailure { e ->
                log.warn("hub.cfgSubscribe", "refused: ${e.message?.take(80)} (catalog stays absent)")
            }
        }
    }

    /** GAP-A3/G14: live workspace-config subscriptions (path to identity) — released on endpoint reset. */
    private val configSubscribedWorkspaceKeys =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Pair<String, String?>, Boolean>())

    /**
     * G12 (vc51): the PENDING-COMMAND RECOVERY surface — the persisted outbox's
     * replayable set for one session (UNKNOWN input-class entries: sendText /
     * sendGoalCommand / compact / createSession — the desktop's replayable set,
     * pendingCommandReplay.ts). The in-memory pending overlay dies with the process
     * or the conversation; these entries survive and are user-gated (INV-4: sendText
     * is never auto-retransmitted), so the banner is their only user-facing surface.
     */
    fun pendingCommandRecovery(taskId: String): kotlinx.coroutines.flow.Flow<List<com.zcode.android.features.conversation.port.ConversationPort.RecoverableCommand>> =
        kotlinx.coroutines.flow.channelFlow {
            val endpointId = activeEndpointIdRaw() ?: vault.loadMetadata()?.endpointId
            if (endpointId == null) {
                send(emptyList())
                return@channelFlow
            }
            outbox.observePending(EndpointId(endpointId)).collect { entries ->
                send(
                    entries
                        .filter { it.sessionId == taskId }
                        .filter { it.state == com.zcode.android.domain.outbox.OutboxStateMachine.State.UNKNOWN }
                        .filter { it.type in REPLAYABLE_COMMAND_TYPES }
                        .map { entry ->
                            val text = runCatching {
                                val parsed = kotlinx.serialization.json.Json.parseToJsonElement(entry.payloadJson)
                                (parsed as? kotlinx.serialization.json.JsonObject)?.get("text")?.let {
                                    (it as? kotlinx.serialization.json.JsonPrimitive)?.content
                                }
                            }.getOrNull()
                            com.zcode.android.features.conversation.port.ConversationPort.RecoverableCommand(
                                commandId = entry.commandId.raw,
                                type = entry.type,
                                text = text?.takeIf { it.isNotBlank() } ?: entry.type,
                                atMs = entry.issuedAtMs,
                            )
                        },
                )
            }
        }


    /** Validate + add a DIRECT endpoint (§12.2 "write nothing until validation passes"). */
    sealed class AddDirectOutcome {
        data class Added(val endpoint: Endpoint) : AddDirectOutcome()
        data class Rejected(val error: AppError) : AddDirectOutcome()
    }

    suspend fun addDirectEndpoint(
        displayName: String,
        wsUrl: String,
        token: String,
        candidates: List<String> = emptyList(),
    ): AddDirectOutcome {
        // Normalized ws URL + http origin for the probe (phase10-direct.md §2).
        val normalized = wsUrl.trim()
        val origin = com.zcode.android.core.transport.DirectTransport.httpOriginOf(normalized)
        val probe = com.zcode.android.core.transport.DirectServerProbe.probe(origin, token, 10_000, probeDispatcher)
        return when (probe) {
            is com.zcode.android.core.transport.ProbeResult.Ok -> {
                val info = probe.info
                val endpointId = EndpointId(java.util.UUID.randomUUID().toString())
                vault.sealDirectToken(
                    token,
                    com.zcode.android.core.security.vault.DirectEndpointMetadata(
                        endpointId = endpointId.raw,
                        displayName = displayName.ifBlank { info.name ?: info.serverId ?: hostOf(normalized) },
                        wsUrl = normalized,
                        serverId = info.serverId,
                        serverVersion = info.version,
                        addedAtMs = System.currentTimeMillis(),
                    ),
                )
                val endpoint = Endpoint(
                    endpointId = endpointId,
                    kind = com.zcode.android.domain.model.EndpointKind.DIRECT_SERVER,
                    displayName = displayName.ifBlank { info.name ?: info.serverId ?: hostOf(normalized) },
                    wsUrl = normalized,
                    pairedAtMs = System.currentTimeMillis(),
                    desktopAppVersion = info.version,
                    candidates = candidates,
                )
                endpointRepo.save(endpoint)
                refreshRegistry()
                log.info("hub.directAdded", "endpoint=${endpointId.raw.take(8)}… workspaces=${info.workspaces.size}")
                AddDirectOutcome.Added(endpoint)
            }
            else -> AddDirectOutcome.Rejected(addDirectRejection(probe, normalized))
        }
    }

    /** Remove a DIRECT endpoint (token + registry row). The active relay endpoint is not removable here. */
    suspend fun removeDirectEndpoint(endpointId: String) {
        vault.deleteDirectToken(endpointId)
        endpointRepo.delete(EndpointId(endpointId))
        if (_endpoint.value?.endpointId?.raw == endpointId) {
            // Removed the ACTIVE direct endpoint → fall back to the relay pairing.
            resetEndpointScopedState()
            runCatching { directTransport.close("endpoint removed") }
            val meta = vault.loadMetadata()
            _endpoint.value = meta?.let { relayEndpointFromMeta(it) }
            preferences.update { it.copy(selectedEndpointId = null) }
            _phase.value = phaseOf(activeTransport().states.value)
            if (meta != null) connect()
        }
        refreshRegistry()
    }

    private fun hostOf(url: String): String = com.zcode.android.core.transport.DirectTransport.hostOf(url)

    private suspend fun persistEndpoint(descriptor: EndpointDescriptor) {
        val existing = endpointRepo.endpoints().firstOrNull { it.deviceSid == descriptor.deviceSid }
        val endpoint = existing?.copy(
            displayName = descriptor.displayName,
            wsUrl = descriptor.wsUrl,
            desktopAppVersion = descriptor.desktopAppVersion,
            lastHealthyAtMs = System.currentTimeMillis(),
        ) ?: Endpoint(
            endpointId = EndpointId(descriptor.id),
            kind = com.zcode.android.domain.model.EndpointKind.RELAY_ZAI,
            displayName = descriptor.displayName,
            wsUrl = descriptor.wsUrl,
            pairedAtMs = System.currentTimeMillis(),
            deviceSid = descriptor.deviceSid,
            deviceMid = descriptor.deviceMid,
            desktopAppVersion = descriptor.desktopAppVersion,
        )
        endpointRepo.save(endpoint)
        // F-P8-A (pass-8 Part K.A2): the deferred pairing-edge persist (onPairingCompleted's
        // async refreshRegistry+persistEndpoint) landed AFTER resolveActiveEndpoint() had
        // honored the persisted DIRECT selection — rewriting _endpoint back to the RELAY
        // with NO log at all (no hub.switched, no hub.unpaired): every hub decision then
        // used the wrong active kind (the direct transport's own recovery dropped by the
        // sourceKind filter, the first-sync refresh bootstrapping the never-connected relay,
        // and "First sync failed" showing against a healthy direct server). A resolved
        // non-relay selection is user intent: the registry row still persists, but the
        // ACTIVE pointer only moves when there is nothing resolved yet, the resolved
        // endpoint IS this one, or the active selection is itself the relay.
        val current = _endpoint.value
        if (current == null ||
            current.endpointId.raw == descriptor.id ||
            current.kind != com.zcode.android.domain.model.EndpointKind.DIRECT_SERVER
        ) {
            _endpoint.value = endpoint
            _endpointName.value = endpoint.displayName
        }
    }

    private fun onTransportState(state: ConnectionStateMachine.ConnectionState) {
        when (state) {
            ConnectionStateMachine.ConnectionState.CONNECTED -> scope.launch {
                onConnected?.invoke()
                refreshTasks()
                // FIELD (2026-10-04, vc33 device): a stale lastError from the OLD
                // connection (e.g. bridge-degraded) kept rendering "Sync problem" in
                // the connection center/diagnostics while the machine was CONNECTED —
                // a fresh connection invalidates the old failure (§14.4.1).
                _lastError.value = null
                // Phase 7 §17.5/§28.6 reconnect pass: SAFE_AGGRESSIVE retransmits +
                // TTL sweep (sendText stays user-gated — INV-4).
                runCatching { commandCoordinatorOrNull()?.onConnected() }
                    .onFailure { log.warn("hub.commandRecovery", "${it.javaClass.simpleName}") }
            }
            else -> Unit
        }
    }

    private fun phaseOf(state: ConnectionStateMachine.ConnectionState): ConnectionPhase = connectionPhaseOf(state)
}

/**
 * F-VC54-A: the relay's OWN re-pair verdict. [RecoveryAction.RE_PAIR] is attached to
 * exactly the errors that mean "this pairing credential is no longer valid" — relay
 * AUTH_FAILED, ws close 4011 SessionExpired / 4013 InvalidMobileConnection, and
 * (F-VC54-G) relay WRONG_PARAM. The ONE exception is the desktop-approval TIMEOUT
 * ([UserMessageKey.DESKTOP_APPROVAL_TIMEOUT]): that link was ACCEPTED and only the
 * desktop's approval was missing — its own copy directs the user (fresh QR once the
 * desktop is attached) and unpairing there would be wrong.
 */
internal fun isPairingRejectedError(error: com.zcode.android.core.common.error.AppError?): Boolean =
    error != null &&
        error.autoRecovery == com.zcode.android.core.common.error.RecoveryAction.RE_PAIR &&
        error.messageKey != com.zcode.android.core.common.error.UserMessageKey.DESKTOP_APPROVAL_TIMEOUT

/** §12.2 QR staleness window — top-level twin of the companion const for the pure rule. */
internal val PAIRING_STALE_MS_TOP = ConnectionHub.PAIRING_STALE_MS

/** The pure Re-pair suggestion rule (table-pinned in Pass0Vc54RepairSuggestionTest). */
internal fun repairSuggested(
    phase: ConnectionPhase,
    error: com.zcode.android.core.common.error.AppError?,
    sealedAtMs: Long?,
    nowMs: Long,
): Boolean {
    if (phase == ConnectionPhase.CONNECTED) return false
    if (isPairingRejectedError(error)) return true
    return phase == ConnectionPhase.DEGRADED &&
        error?.developerDiagnostic?.contains("desktop-disconnected") == true &&
        sealedAtMs != null &&
        (nowMs - sealedAtMs) > PAIRING_STALE_MS_TOP
}

/** F-VC57-G: readable log string even under R8 minification (never `jl5: ...`). */
internal fun formatHubException(e: Throwable, maxLen: Int = 120): String = when (e) {
    is TransportFailure -> "TransportFailure(${e.error.category}): ${e.error.developerDiagnostic.take(maxLen)}"
    else -> "${e.javaClass.simpleName}: ${e.message?.take(maxLen) ?: "no message"}"
}

/** Total §14.4.1 → UI mirror mapping (unit-tested: no state invented or dropped). */
internal fun connectionPhaseOf(state: ConnectionStateMachine.ConnectionState): ConnectionPhase = when (state) {
    ConnectionStateMachine.ConnectionState.UNPAIRED -> ConnectionPhase.UNPAIRED
    ConnectionStateMachine.ConnectionState.PAIRING -> ConnectionPhase.PAIRING
    ConnectionStateMachine.ConnectionState.AUTHENTICATING -> ConnectionPhase.AUTHENTICATING
    ConnectionStateMachine.ConnectionState.CONNECTING -> ConnectionPhase.CONNECTING
    ConnectionStateMachine.ConnectionState.CONNECTED -> ConnectionPhase.CONNECTED
    ConnectionStateMachine.ConnectionState.RECONNECTING -> ConnectionPhase.RECONNECTING
    ConnectionStateMachine.ConnectionState.RECOVERING -> ConnectionPhase.RECOVERING
    ConnectionStateMachine.ConnectionState.DEGRADED -> ConnectionPhase.DEGRADED
    ConnectionStateMachine.ConnectionState.FAILED -> ConnectionPhase.FAILED
    ConnectionStateMachine.ConnectionState.CLOSED -> ConnectionPhase.CLOSED
}

/**
 * N-BZ-1 (pass-0 Phase 2; the pass-44 receipts, gen1 + gen2): the viewer maps
 * this result true/false/null to requested/refused/offline — and the old
 * `else -> false` fed EVERY non-accepted outcome into the REFUSED note: a DEAD
 * transport (BlockedOffline, the pre-check; Failed with no ack — the throw)
 * rendered "The desktop refused the review request." while the honest offline
 * note was structurally near-unreachable (it required commandCoordinatorOrNull()
 * == null WITH a ledger entry). Receipted both ways on the DB pulls: relay-down
 * → refused (s05, FAILED_TERMINAL "abnormal close 1006"), the refuse arm → the
 * SAME refused note honestly (g2, FAILED_TERMINAL "fault.command.rigRefused").
 * The classes are distinguishable HERE — transport-class outcomes map to NULL
 * (the offline note); typed server verdicts keep FALSE (the refused note); a
 * transmitted-but-unacked request stays TRUE (requested — the outbox holds it).
 */
internal fun mapHookReviewRefresh(outcome: com.zcode.android.data.session.CommandCoordinator.Outcome?): Boolean? =
    when (outcome) {
        null -> null
        is com.zcode.android.data.session.CommandCoordinator.Outcome.Accepted -> true
        is com.zcode.android.data.session.CommandCoordinator.Outcome.BlockedOffline -> null
        is com.zcode.android.data.session.CommandCoordinator.Outcome.UnknownKept -> true
        is com.zcode.android.data.session.CommandCoordinator.Outcome.Stale -> false
        is com.zcode.android.data.session.CommandCoordinator.Outcome.MissingBaseRevision -> false
        // F-P19-A: a typed confirmationRequired is still a host-refused verdict
        // (the hooks-review family never runs the held-queue admission — same face).
        is com.zcode.android.data.session.CommandCoordinator.Outcome.ConfirmationRequired -> false
        is com.zcode.android.data.session.CommandCoordinator.Outcome.Failed ->
            if (outcome.ack == null) null else false
    }
