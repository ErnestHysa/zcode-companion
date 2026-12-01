package com.zcode.android.core.transport

import com.zcode.android.core.common.error.AppError
import com.zcode.android.core.common.log.ZLog
import com.zcode.android.core.protocol.bytes.ProtocolException
import com.zcode.android.core.protocol.bytes.RpcSerialization.RpcValue
import com.zcode.android.core.protocol.channel.ChannelSession
import com.zcode.android.core.protocol.v4.ClientHello
import com.zcode.android.core.protocol.v4.CommandAck
import com.zcode.android.core.protocol.v4.CommandEnvelope
import com.zcode.android.core.protocol.v4.Hello
import com.zcode.android.core.protocol.v4.LogicalFrameAssembler
import com.zcode.android.core.protocol.v4.RowsRangeParams
import com.zcode.android.core.protocol.v4.RowsRangeResult
import com.zcode.android.core.protocol.v4.SubscribeAck
import com.zcode.android.core.protocol.v4.TopicFrame
import com.zcode.android.core.protocol.v4.TopicWireFrame
import com.zcode.android.core.protocol.v4.V4Topics
import com.zcode.android.core.protocol.v4.V4WireVersionException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * Shared failure surface (§33): every transport throws [TransportFailure] carrying
 * the already-classified [AppError]. Transports may subclass it; higher layers
 * extract `.error` from the BASE type so both transports surface identically.
 */
open class TransportFailure(val error: AppError) : Exception(error.developerDiagnostic)

/**
 * N-BQ-1 (pass-0 Phase 6): the PROTOCOL plane's revision-mismatch verdict — the
 * host's `FQ` CAS check answered the JSON-RPC error `Dl(-32009, "Session state
 * revision mismatch", {actualRevision, expectedRevision})` (the sentinel error
 * code; the verbatim message is the envelope fallback). An AUTHORITATIVE stale
 * verdict (serverSpoke — the server DID speak, never the UNKNOWN/retry class):
 * callers map it to the typed try-again face, never the generic refusal. The
 * three live receipts (high/medium/xhigh) rendered the generic FAILED face
 * because every ChannelError collapsed into taskRejected(detail).
 */
class StaleRevisionFailure(error: AppError) : TransportFailure(error)

/** The host's pinned protocol-plane CAS identities (Y.B: `Dl(-32009, …)` — zcode.cjs sPi/FQ). */
private const val PROTOCOL_REVISION_MISMATCH_CODE = -32009
private const val PROTOCOL_REVISION_MISMATCH_MESSAGE = "Session state revision mismatch"

/**
 * N-BQ-1: the -32009 revision-mismatch identity — the pinned JSON-RPC error code,
 * with the verbatim host message as the envelope-shape fallback (a body without a
 * code field still carries the message; the mock's arm exercises both shapes).
 */
internal fun isRevisionMismatch(e: ChannelSession.Failure.ChannelError): Boolean {
    val obj = (e.body as? RpcValue.Obj)?.json as? JsonObject
    if (obj != null) {
        val code = (obj["code"] as? JsonPrimitive)?.content?.toIntOrNull()
        if (code == PROTOCOL_REVISION_MISMATCH_CODE) return true
    }
    return e.detail == PROTOCOL_REVISION_MISMATCH_MESSAGE
}

/**
 * The v4 conversation + service-channel surface (docs/protocol/v4-wire.md §4–§10,
 * docs/protocol/phase9-channels.md) — byte-identical on BOTH transports (§8.3.1:
 * "both share ~90% of the stack"). Implemented by [RelayTransport] (over relay
 * rpc-frame envelopes) and [DirectTransport] (over raw binary SocketProtocol
 * frames) through the shared [ChannelV4Plane].
 *
 * Auth models stay OUT of this surface by construction (§11.4): nothing here
 * knows how the connection authenticated.
 */
interface V4Plane {
    /** The clientId the v4 handshake bound for THIS connection (fault.command.clientMismatch guard). */
    val commandClientId: String?

    /** The connected endpoint's discovered workspace target (path, identity) — Phase 9 tool-plane routing. */
    val activeWorkspaceTarget: Pair<String?, String?>?

    /** The v4 hello's connectionId — attachment begin/chunk/commit/abort require it. */
    val v4ConnectionId: String?

    suspend fun subscribeSession(
        sessionId: String,
        visibility: String? = "foreground",
        workspacePath: String? = null,
        workspaceIdentity: String? = null,
    ): SubscribeAck

    /**
     * Phase 2 (§11.2, GAP-12): subscribe the workspace-level `workspace-config/
     * <workspaceKey>` catalog topic on the SAME `subscribeConversationV4` RPC with
     * an EXPLICIT topic (the desktop adapter's own subscribeWorkspaceConfigV4 shape,
     * zcodeAgentService.ts:5562-5584). workspaceKey = the §7.11 identity key
     * (workspaceIdentity ?: workspacePath — the desktop's resolveWorkspaceKey).
     * The initial frame rides the same post-response notification; the scoped
     * conversation listen already routes it (dispatch is by topic prefix).
     */
    suspend fun subscribeWorkspaceConfig(
        workspacePath: String?,
        workspaceIdentity: String?,
    ): SubscribeAck

    suspend fun rowsRange(sessionId: String, beforeRowId: Long?, limit: Int): RowsRangeResult
    suspend fun rowsRange(
        sessionId: String,
        beforeRowId: Long?,
        limit: Int,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): RowsRangeResult = rowsRange(sessionId, beforeRowId, limit)
    suspend fun rowsRange(params: RowsRangeParams): RowsRangeResult

    suspend fun resyncSession(
        sessionId: String,
        base: Pair<String, Long>?,
        forceSnapshot: Boolean = false,
        workspacePath: String? = null,
        workspaceIdentity: String? = null,
    ): SubscribeAck

    /**
     * GAP-A3/G14 (vc51): unsubscribe the conversation topic on teardown — the host
     * serves `unsubscribeConversationV4` ({workspacePath, workspaceIdentity?,
     * subscriptionId}) and the desktop adapter always releases its pane's topic on
     * exit. The LOCAL subscription record is dropped on send so the transport's
     * recover() pass re-subscribes only still-owned topics. Best-effort by contract:
     * no record (never subscribed / already dropped) sends NOTHING.
     */
    suspend fun unsubscribeConversation(
        sessionId: String,
        workspacePath: String?,
        workspaceIdentity: String?,
    )

    /**
     * GAP-A3/G14: unsubscribe the workspace-config catalog topic — the same shape,
     * the `workspace-config/<key>` record. Called on endpoint-scoped teardown (the
     * catalog plane dies with the endpoint); the live catalog refresh path never
     * calls this (other surfaces share the subscription).
     */
    suspend fun unsubscribeWorkspaceConfig(
        workspacePath: String?,
        workspaceIdentity: String?,
    )

    /**
     * G13 (vc51): subscribe the workspace's sessions-index topic (the desktop
     * sidebar's list-liveness feed). Params are the desktop adapter's shape
     * ({workspacePath, workspaceIdentity?, runtimePolicy:"existing-only"});
     * frames ride the `onDynamicSessionsIndexFrame` scoped listen onto the
     * `sessions-index/<key>` topic. The record lands in the plane's subscription
     * map so recover() re-subscribes it with the dedicated method.
     */
    suspend fun subscribeSessionsIndex(
        workspacePath: String?,
        workspaceIdentity: String?,
    ): SubscribeAck

    /** G13: the scoped listen for sessions-index frames (idempotent per path). */
    fun ensureSessionsIndexListen(workspacePath: String?, workspaceIdentity: String?)

    /**
     * G15 (vc51): the background-bash output read — `backgroundBashOutputV4
     * {sessionId, workId}` (v4/conversation/backgroundBashOutput; read-only,
     * task-authorized bounded snapshot). The result is the typed union decoded
     * domain-side ([com.zcode.android.domain.model.BackgroundBashOutput]).
     */
    suspend fun backgroundBashOutput(sessionId: String, workId: String): JsonObject
    suspend fun backgroundBashOutput(
        sessionId: String,
        workId: String,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): JsonObject = backgroundBashOutput(sessionId, workId)

    suspend fun sendConversationCommand(
        envelope: CommandEnvelope,
        workspacePath: String? = null,
        workspaceIdentity: String? = null,
    ): CommandAck

    /**
     * F-VC56-B: Desktop 3.18.1 `createSession` attaches the new task to a project
     * when `projectId` rides the `sendConversationCommandV4` arg (`host/index.js` Wg).
     */
    suspend fun sendConversationCommandWithProject(
        envelope: CommandEnvelope,
        workspacePath: String? = null,
        workspaceIdentity: String? = null,
        projectId: String? = null,
    ): CommandAck = sendConversationCommand(envelope, workspacePath, workspaceIdentity)

    /** Scoped onDynamicConversationFrame listen (FIELD-KILLER #5) — idempotent per path. */
    fun ensureConversationListen(workspacePath: String?, workspaceIdentity: String?)

    /** Workspace targets seen at subscribe time (session → path/identity), recovery + command routing. */
    fun subscriptionWorkspace(sessionId: String): Pair<String?, String?>?

    /** Server-acked logEpoch for a subscribed session (§15-S9 fresh after every subscribe). */
    fun subscriptionEpoch(sessionId: String): String?

    // ---- Phase 9 read surfaces (INV-9: no write methods exist — typed-surface enforcement)

    suspend fun conversationFileChanges(
        sessionId: String,
        targetRowId: Long,
        targetEntityId: String,
        baseRevision: Long,
        baseLogEpoch: String,
        workspacePath: String? = null,
        workspaceIdentity: String? = null,
    ): JsonObject

    suspend fun attachmentBegin(
        uploadId: String,
        sessionId: String,
        fileName: String,
        mime: String,
        totalBytes: Long,
        totalChunks: Int,
        checksum: String,
        workspacePath: String? = null,
        workspaceIdentity: String? = null,
    ): JsonObject

    suspend fun attachmentChunk(
        uploadId: String,
        sessionId: String,
        chunkIndex: Int,
        dataBase64: String,
        workspacePath: String? = null,
        workspaceIdentity: String? = null,
    ): JsonObject

    suspend fun attachmentCommit(uploadId: String, sessionId: String): JsonObject
    suspend fun attachmentCommit(
        uploadId: String,
        sessionId: String,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): JsonObject = attachmentCommit(uploadId, sessionId)
    suspend fun attachmentAbort(uploadId: String, sessionId: String): JsonObject
    suspend fun attachmentAbort(
        uploadId: String,
        sessionId: String,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): JsonObject = attachmentAbort(uploadId, sessionId)

    suspend fun attachmentRead(
        sessionId: String,
        ref: String,
        offset: Long,
        limit: Int,
        targetRowId: Long? = null,
        targetEntityId: String? = null,
        attachmentIndex: Int? = null,
        workspacePath: String? = null,
        workspaceIdentity: String? = null,
    ): JsonObject

    // ---- G16 (vc51 Phase 4D): the attachment PREVIEW-SOURCE + conversation-scoped words.

    /** `attachmentPreviewSourceV4` → `{kind:"chunked"}` | `{kind:"local_path", path}`.
     *  F-VC59-A: target + attachmentIndex ride together when the row identity is known
     *  (Desktop `K2` schema pairs them; mobile clients short-circuit to "chunked"). */
    suspend fun attachmentPreviewSource(
        sessionId: String,
        ref: String,
        attachmentIndex: Int? = null,
        targetRowId: Long? = null,
        targetEntityId: String? = null,
        workspacePath: String? = null,
        workspaceIdentity: String? = null,
    ): JsonObject

    /** `conversationAttachmentStatV4` — the conversation-scoped stat (mediaType/totalBytes).
     *  F-VC59-A: Desktop 3.18.1's `X2` schema REQUIRES `target` + `attachmentIndex`. */
    suspend fun conversationAttachmentStat(
        sessionId: String,
        ref: String,
        targetRowId: Long,
        targetEntityId: String,
        attachmentIndex: Int,
        workspacePath: String? = null,
        workspaceIdentity: String? = null,
    ): JsonObject

    /** `conversationAttachmentReadV4` — the conversation-scoped chunk read (preview budget).
     *  F-VC59-A: Desktop 3.18.1's `J2` schema REQUIRES `target` + `attachmentIndex`. */
    suspend fun conversationAttachmentRead(
        sessionId: String,
        ref: String,
        offset: Long,
        limit: Int,
        targetRowId: Long,
        targetEntityId: String,
        attachmentIndex: Int,
        workspacePath: String? = null,
        workspaceIdentity: String? = null,
    ): JsonObject

    // ---- Phase 3 read-only viewer surfaces (INV-9: read methods only — v4-wire.md §12)

    /**
     * GAP-5: `getAppUsageStats` (zcodeAgent.ts:592, scope passthrough) → the CLI
     * `v4/usage/stats` — read-only, stateless, safe to re-send (transport.ts:363-366).
     * Params {range: "all"|"7d"|"30d", timeZone?} (strict); result = AppUsageSnapshot.
     */
    suspend fun appUsageStats(range: String, timeZone: String?): JsonObject

    /**
     * GAP-6: `listAutomations` (zcodeAgent.ts:677, workspace-target form) → the
     * automation list. Result = the desktop ZCodeAutomation[] channel type —
     * a top-level ARRAY (ProxyChannel convention) normalized to {automations:[…]}
     * for the shared decoder (the git.getChanges precedent).
     */
    suspend fun listAutomations(workspacePath: String?, workspaceIdentity: String?): JsonObject

    suspend fun createAutomation(workspacePath: String?, workspaceIdentity: String?, request: JsonObject): JsonObject
    suspend fun updateAutomation(workspacePath: String?, workspaceIdentity: String?, automationId: String, request: JsonObject): JsonObject
    suspend fun deleteAutomation(workspacePath: String?, workspaceIdentity: String?, automationId: String)
    suspend fun setAutomationEnabled(workspacePath: String?, workspaceIdentity: String?, automationId: String, enabled: Boolean)
    suspend fun runAutomationNow(workspacePath: String?, workspaceIdentity: String?, automationId: String): JsonObject

    /**
     * Phase 4B (A3.2): the run-history trio on the shipped 3.14.5 facade (bundle offset
     * ~348362: `listAutomationRuns(m){return o.listRuns(m.automationId,{workspacePath,
     * workspaceIdentity})}` / `deleteAutomationRun(m){o.deleteRun(m.runId,…)}` /
     * `restartAutomation(m){o.restart(m.automationId,…)}`). listAutomationRuns returns a
     * top-level ARRAY normalized to {runs:[…]} (the listAutomations precedent).
     */
    suspend fun listAutomationRuns(workspacePath: String?, workspaceIdentity: String?, automationId: String): JsonObject
    suspend fun deleteAutomationRun(workspacePath: String?, workspaceIdentity: String?, runId: String)
    suspend fun restartAutomation(workspacePath: String?, workspaceIdentity: String?, automationId: String)

    /**
     * Phase 4C (C2): the slash panel's extra sections over their own service channels
     * (C1's unused-channel rows): `commands.list` → CommandsListResult and
     * `subagents.list` → AgentsListResult. Both take the workspace-target form.
     */
    suspend fun commandsList(workspacePath: String?, workspaceIdentity: String?): JsonObject
    suspend fun subagentsList(workspacePath: String?, workspaceIdentity: String?, provider: String?): JsonObject

    /** G30 (vc51 Phase 4B): the read-only bots viewer's scripted inventory leg (INV-9: read only). */
    suspend fun botsList(): JsonObject
    /**
     * Phase 4C (A3.4): the reasoning-effort facade call (zcodeAgent.ts:705) —
     * `{sessionId, thoughtLevel, expectedRevision, persistAsWorkspaceLastUsed}`.
     * Returns the session snapshot (tolerant: the §10.3 `config` echo is the truth).
     */
    suspend fun setThoughtLevel(workspacePath: String?, workspaceIdentity: String?, sessionId: String, thoughtLevel: String, expectedRevision: Long?): JsonObject
    /**
     * Phase 4C (C7): the scratch-workspace facade call (shipped 3.14.5: params
     * `{name}` → `{path}` — desktop-local; NO workspace target keys, the strict
     * create-params schema would refuse them).
     */
    suspend fun createScratchWorkspace(name: String): JsonObject
    /**
     * Generic service-channel call (terminal/git/file/model-selection — phase9-channels.md).
     * Same error mapping as v4Call; a channel REFUSAL is a server-spoke rejection the
     * feature layers translate into their §13.3 disabled state.
     */
    suspend fun channelCall(channelName: String, method: String, arg: RpcValue, timeoutMs: Long): RpcValue

    /**
     * GAP-6: the `off-peak-task` channel `list` read (offPeakTask.ts:41 — NO args,
     * Arr([]) like model-selection.getView). Result normalized to {tasks:[…]}.
     */
    suspend fun offPeakTaskList(): JsonObject

    /**
     * GAP-7: `listPlugins` (zcodeAgent.ts:608) → the CLI `plugins/list` word
     * (including the host's own one-retry-on-timeout recovery, which lives
     * host-side). Result = zcodePluginsListResultSchema (STRICT).
     */
    suspend fun listPlugins(workspacePath: String?, workspaceIdentity: String?): JsonObject

    /**
     * GAP-8: `getSkillReferenceCatalog` (zcodeAgent.ts:617) → the CLI
     * `skills/referenceCatalog` word. Params {workspacePath, workspaceIdentity?,
     * sessionId?}; result = zcodeSkillsReferenceCatalogResultSchema (STRICT).
     */
    suspend fun skillReferenceCatalog(workspacePath: String?, workspaceIdentity: String?, sessionId: String?): JsonObject

    /**
     * GAP-9: `listMcpServerStatuses` (zcodeAgent.ts:607) → the CLI `mcp/list`
     * word. The phone pins `mode: "status"` — the passive last-known read;
     * `mode: "connect"` triggers REAL server connects (a viewer must not
     * side-effect the desktop's MCP runtime on browse).
     */
    suspend fun mcpServerStatuses(workspacePath: String?, workspaceIdentity: String?): JsonObject

    // ---- pass-0 Phase 10: the desktop-parity read mirrors (G83/G84/G101/G98)
    // Service-channel reads on the asar `ec475e6e…` channel registry
    // (ChannelNames.ClientScenes="client-scenes", OutputStyle="output-style",
    // CuaPermission="cua-permission", SourceServerManagement=
    // "source-server-management"). READ-ONLY: the authoring half of these
    // planes (output-style set/delete, CUA restartHelper, source-server
    // connect/rename/remove) exists nowhere on the typed surface (INV-9).

    /** G83: `client-scenes.list` — the desktop's ONE client-scenes verb. */
    suspend fun clientScenesList(): JsonObject

    /** G84: `output-style.listStyles` — the styles catalog (built-ins + customs). */
    suspend fun outputStyleList(): JsonObject

    /** G84: `output-style.getActiveStyle` — `{styleId: string|null}`. */
    suspend fun outputStyleActive(): JsonObject

    /** G101: `cua-permission.getStatus` — the desktop's typed CUA health. */
    suspend fun cuaPermissionStatus(): JsonObject

    /** G98: `source-server-management.getSnapshot` — the source-server directory. */
    suspend fun sourceServerSnapshot(): JsonObject

    // ---- Phase 4 coding-plan quota plane (ADR-020; v4-wire.md §13)

    /**
     * GAP-3: `getEntitlementSnapshot` (usageStats.ts:29) on the `usage-stats`
     * channel — the desktop UI's own quota-panel data source (POLLED; there is
     * no quota push channel anywhere in the desktop, ADR-020). Args
     * `Arr([{}])` — every UsageEntitlementRequest field is optional and the
     * host resolves the current account/provider. Read-only.
     */
    suspend fun usageEntitlementSnapshot(request: JsonObject = JsonObject(emptyMap())): JsonObject

    /**
     * G20 (vc51) + F-VC56-D (Desktop 3.18.1): the coding-plan usage snapshot
     * (`usage-stats.getCodingPlanUsageSnapshot`). Desktop 3.18.1 requires
     * `preferredProviderId` (+ `accountAccess`) — omitting it throws `no_bigmodel_api_key`.
     */
    suspend fun codingPlanUsageSnapshot(range: String, timeZone: String?): JsonObject

    suspend fun codingPlanUsageSnapshot(
        range: String,
        timeZone: String?,
        preferredProviderId: String?,
        accountAccess: JsonObject?,
    ): JsonObject = codingPlanUsageSnapshot(range, timeZone)

    /**
     * F-VC56-A: Desktop 3.18.1 `project.readTree` — the authoritative project + task
     * inventory (Desktop 3.18.1 removed `tasks[]` from `bootstrap-response`).
     */
    suspend fun projectReadTree(
        includeDeleted: Boolean = false,
        includeDeletedTasks: Boolean = false,
    ): JsonObject = throw UnsupportedOperationException("project.readTree not implemented")

    /**
     * F-VC56-B: Desktop 3.18.1 `project.saveProject` — registers a newly created
     * scratch workspace directory as a named project so it appears on desktop & phone.
     */
    suspend fun projectSave(
        name: String,
        roots: List<String>,
        primaryRoot: String? = roots.firstOrNull(),
    ): JsonObject = throw UnsupportedOperationException("project.saveProject not implemented")

    /**
     * F-VC58-B: Desktop 3.18.1 `project.saveProject({ id, name })` — renames an existing
     * Desktop project in-place (`projects.name_overridden = 1`).
     */
    suspend fun projectRename(
        projectId: String,
        name: String,
    ): JsonObject = throw UnsupportedOperationException("project.saveProject rename not implemented")

    /**
     * F-VC56-D: Desktop 3.18.1 `memory.listProjectMemories` — returns `{workspaces: [...]}`
     * normalized from the host's top-level array.
     */
    suspend fun memoryListProjectMemories(): JsonObject =
        throw UnsupportedOperationException("memory.listProjectMemories not implemented")

    /**
     * F-VC56-D: Desktop 3.18.1 `memory.readProjectMemoryFile` — `{workspaceId, fileName}` → `{content, updatedAt}`.
     */
    suspend fun memoryReadProjectMemoryFile(workspaceId: String, fileName: String): JsonObject =
        throw UnsupportedOperationException("memory.readProjectMemoryFile not implemented")

    /**
     * GAP-4 reset words (ADR-020 — the roadmap's second ruling is recorded in
     * the ADR and the GAP-4 commit). Params are the coding-plan-reset.ts
     * request interfaces: scope = {preferredProviderId, accountAccess} where
     * accountAccess is the phone-DERIVED credential-free plan descriptor
     * (domain accountAccessFromProviderId). `codingPlanResetUse` is the
     * quota plane's ONLY destructive-adjacent write word — it consumes a
     * server-granted reset opportunity and is reachable ONLY through the
     * typed-confirm dialog (T19; pinned by CodingPlanQuotaResetUiTest).
     */
    suspend fun codingPlanResetStatus(preferredProviderId: String, accountAccess: JsonObject): JsonObject
    suspend fun codingPlanResetOpportunity(
        preferredProviderId: String,
        accountAccess: JsonObject,
        idempotencyKey: String,
    ): JsonObject
    suspend fun codingPlanResetUse(
        preferredProviderId: String,
        accountAccess: JsonObject,
        idempotencyKey: String,
        resetType: String,
    ): JsonObject
    suspend fun codingPlanResetHistoryRead(preferredProviderId: String, accountAccess: JsonObject)

    // terminal (view-only — INV-9 EXCEPT the ADR-022 armed write tier)
    suspend fun terminalCreate(cols: Int, rows: Int, cwd: String? = null): JsonObject
    suspend fun terminalDispose(id: String)

    /**
     * ADR-022 (Phase 5D, A3.18): the armed write tier — `write {id, data}` /
     * `resize {id, cols, rows}` (host/index.js ≈250695 createTerminalService). The typed
     * gate is the CONTROLLER's arm (check{} above): the plane methods are reachable only
     * through the armed composer (pinned: zero calls while disarmed).
     */
    suspend fun terminalWrite(id: String, data: String)
    suspend fun terminalResize(id: String, cols: Int, rows: Int)
    fun terminalListenData(id: String, handler: (String) -> Unit): Int
    fun terminalListenExit(id: String, handler: (Int?) -> Unit): Int
    fun disposeListener(listenerId: Int)

    // git (read-only subset + the ADR-021 write tier — the ONLY sanctioned git mutations)
    suspend fun gitRepositorySummary(workspacePath: String): JsonObject
    suspend fun gitChanges(workspacePath: String, sourceId: String): JsonObject
    suspend fun gitDiff(workspacePath: String, path: String, staged: Boolean?): JsonObject
    suspend fun gitCommitGraph(workspacePath: String, maxCount: Int, skip: Int): JsonObject
    // G53 (vc52 Phase 11): the git-plane depth trio (read-only).
    suspend fun gitBranchComparison(workspacePath: String): JsonObject
    suspend fun gitIgnoredPaths(workspacePath: String, paths: List<String>): JsonObject
    suspend fun gitWorkspaceRepositoryInfo(workspacePath: String): JsonObject

    /**
     * ADR-021 (gaps-and-polish Phase 5D, A3.17+J1.3): the git write tier — stage/unstage
     * (reversible, one tap), commit/push/switch/createBranchAndSwitch (dialog-gated),
     * discardPaths (Tier C: the DESTRUCTIVE worktree write, typed-confirm DISCARD).
     * Shapes bundle-extracted (host/index.js ≈200265–202500); the branch result carries
     * the typed issue map (`issues:[{code: kebab-case, message, detail?, paths?}]`).
     * NEVER ported: pull/fetch/force-push/rebase/merge/reset/stash/identity-mutation.
     */
    suspend fun gitStagePaths(workspacePath: String, paths: List<String>)
    suspend fun gitUnstagePaths(workspacePath: String, paths: List<String>)
    suspend fun gitDiscardPaths(workspacePath: String, paths: List<String>, staged: Boolean)
    suspend fun gitCommit(workspacePath: String, message: String, paths: List<String>?, stagedOnly: Boolean): JsonObject
    suspend fun gitGenerateCommitMessage(workspacePath: String, includeUnstaged: Boolean): JsonObject
    suspend fun gitPush(workspacePath: String): JsonObject
    suspend fun gitSwitchBranch(workspacePath: String, targetBranchName: String): JsonObject
    suspend fun gitCreateBranchAndSwitch(workspacePath: String, branchName: String, startPoint: String?): JsonObject
    suspend fun gitLocalBranches(workspacePath: String): JsonObject
    suspend fun gitIdentity(workspacePath: String): JsonObject

    // file (read-only subset)
    suspend fun fileReaddir(path: String, includeHidden: Boolean = false): RpcValue
    suspend fun fileStat(path: String): JsonObject
    suspend fun fileReadText(path: String, offset: Long?, length: Long?): JsonObject
    suspend fun fileReadBytes(path: String, offset: Long, length: Long): ByteArray
    suspend fun fileBinaryPreview(path: String, maxBytes: Long?): JsonObject
    suspend fun fileSearch(rootPath: String, workspaceIdentity: String?, query: String, limit: Int, refresh: Boolean = false): RpcValue

    // model-selection (read-only view)
    suspend fun modelSelectionView(): JsonObject

    /**
     * ADR-024 (gaps-and-polish Phase 5D, A3.20): the hooks-trust grant (host/index.js
     * ≈340201 → `workspaceHookTrustGrant`). Reachable ONLY from the review card's
     * confirmed path (the ADR's §26 T25 gates); never a free-form digest entry UI.
     */
    suspend fun grantWorkspaceHookTrust(workspacePath: String?, workspaceIdentity: String?, bundleDigest: String, hookDeclarationDigest: String): JsonObject

    /**
     * ADR-023 (gaps-and-polish Phase 5D, A3.19): the ONE sanctioned plugin write —
     * `setPluginEnabled {workspacePath, workspaceIdentity, pluginId, enabled, operationId?,
     * scope?}` (host/index.js ≈346624 → the CLI `plugins/setEnabled` word).
     * install/uninstall/update/configure stay desktop-only per the ADR (T24).
     */
    suspend fun setPluginEnabled(workspacePath: String?, workspaceIdentity: String?, pluginId: String, enabled: Boolean): JsonObject

    // C7 (Phase 3C): task-plane tool-output slice. The 3.14.5.7961 facade body is a
    // `return null` stub — a null result is DISTINCT here (the caller falls back to the
    // row's retained payload), so this returns JsonObject?, never throws on null.
    suspend fun taskSnapshotToolCallsSlice(taskId: String, toolCallIds: List<String>): JsonObject?
    suspend fun taskSnapshotToolCallsSlice(
        taskId: String,
        toolCallIds: List<String>,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): JsonObject? = taskSnapshotToolCallsSlice(taskId, toolCallIds)

    /** G60 (vc52 Phase 12): the per-task token usage (v4/conversation/usage). Null = refused/unavailable. */
    suspend fun getTaskTokenUsage(sessionId: String): JsonObject?
    suspend fun getTaskTokenUsage(
        sessionId: String,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): JsonObject? = getTaskTokenUsage(sessionId)
}

/** Transport + v4 plane — what the data/app layers consume (INV-2/INV-6). */
interface AppTransport : Transport, V4Plane

/**
 * Shared Channel/v4 engine. Owns the [ChannelSession], the subscription records,
 * the scoped-listen registry, topic-frame decode/assembly and every v4 +
 * phase-9 call shape. Both transports feed it Channel frames and delegate the
 * [V4Plane] methods to it. Transport-specific behavior enters ONLY through
 * [Host] (inbound emission, loss signalling, workspace target, counters).
 *
 * FIELD hardening history is preserved verbatim from RelayTransport (the live-
 * proven shapes and the FIELD-KILLER notes moved with the code, unchanged).
 */
internal class ChannelV4Plane(
    val channel: ChannelSession,
    private val host: Host,
    private val log: ZLog,
    private val clock: () -> Long,
    private val timeouts: Timeouts,
    private val clientKind: String = EndpointDescriptor.CLIENT_KIND_DEFAULT,
) {
    interface Host {
        fun endpointId(): String?
        fun workspaceTarget(): Pair<String?, String?>?
        /** Async inbound emission (transport owns the bounded flow + overflow policy). */
        fun emitInbound(frame: InboundFrame)
        /** Wire-version mismatch — transport kills the connection (§39.3 hard gate). */
        fun onWireVersionMismatch(message: String?)
        /** Counted data fault: serialization-fault emit + INV-8 counter. */
        fun onCountedFault(reason: String)
        /** Serialization-fault emit only (wire sound, payload unknown — INV-8 degrade). */
        fun onSerializationFault(reason: String)
        /** G64 (vc52 Phase 11): the CUA permission observation (the 4th notify method). */
        fun onCuaPermissionObservation(o: com.zcode.android.core.protocol.v4.CuaPermissionObservation)
        fun onV4Call()
        fun connectionId(): String?
        fun boundLog(): ZLog.Bound
    }

    data class Timeouts(
        val channelInitTimeoutMs: Long,
        val v4CallTimeoutMs: Long,
        val bridgeHandshakeTimeoutMs: Long,
        val controlRequestTimeoutMs: Long,
        val authTimeoutMs: Long,
    )

    fun bound(): ZLog.Bound = host.boundLog()

    // ---------------------------------------------------------------- topic decode

    private val v4Assembler = LogicalFrameAssembler(clock = clock)

    /** Active v4 subscriptions for recover(): topic → record (lastSeq = -1 → no watermark). */
    data class SubscriptionRecord(val subscriptionId: String, val logEpoch: String, val lastSeq: Long)
    val subscriptions = LinkedHashMap<String, SubscriptionRecord>()

    /** Conversation-topic listen scopes already registered on the CURRENT channel. */
    private val listenedScopes = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    /** Workspace targets seen at subscribe time (session → resolved path/identity). */
    private val subscriptionWorkspaces = HashMap<String, Pair<String?, String?>>()

    /** Workspace targets seen at subscribe time keyed by full topic (conversation / workspace-config / sessions-index). */
    private val topicWorkspaces = HashMap<String, Pair<String?, String?>>()

    fun topicWorkspace(topic: String): Pair<String?, String?>? =
        synchronized(topicWorkspaces) { topicWorkspaces[topic] }

    /**
     * F-VC58-C: preserve subscription records AND their resolved `(workspacePath, workspaceIdentity)`
     * pairs when rotating `ChannelV4Plane` on reconnect so recovery never re-subscribes
     * non-default workspace conversations against the initial bridge workspace.
     */
    fun copySubscriptionsFrom(other: ChannelV4Plane) {
        val subs = synchronized(other.subscriptions) { other.subscriptions.toMap() }
        val sessionWs = synchronized(other.subscriptionWorkspaces) { other.subscriptionWorkspaces.toMap() }
        val topicWs = synchronized(other.topicWorkspaces) { other.topicWorkspaces.toMap() }
        synchronized(subscriptions) { subscriptions.putAll(subs) }
        synchronized(subscriptionWorkspaces) { subscriptionWorkspaces.putAll(sessionWs) }
        synchronized(topicWorkspaces) { topicWorkspaces.putAll(topicWs) }
    }

    fun resetForNewConnection() {
        synchronized(subscriptions) { subscriptions.clear() }
        listenedScopes.clear()
        synchronized(subscriptionWorkspaces) { subscriptionWorkspaces.clear() }
        synchronized(topicWorkspaces) { topicWorkspaces.clear() }
    }

    /**
     * F-VC58-C: resolve `(workspacePath, workspaceIdentity)` for a session-scoped RPC:
     * explicit caller target → recorded subscription workspace for [sessionId] → bridge target.
     * Never mixes an explicit/session `workspacePath` with a foreign bridge `workspaceIdentity`.
     */
    private fun resolveSessionWorkspace(
        sessionId: String?,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): Pair<String?, String?> {
        val explicitPath = workspacePath?.takeIf { it.isNotBlank() }
        if (explicitPath != null) {
            val cleanId = workspaceIdentity?.trim()?.takeIf { it.isNotEmpty() }
            return explicitPath to cleanId
        }
        val fromSub = sessionId?.let { synchronized(subscriptionWorkspaces) { subscriptionWorkspaces[it] } }
        val subPath = fromSub?.first?.takeIf { it.isNotBlank() }
        if (subPath != null) {
            val cleanId = (workspaceIdentity ?: fromSub.second)?.trim()?.takeIf { it.isNotEmpty() }
            return subPath to cleanId
        }
        val target = host.workspaceTarget()
        val wp = target?.first?.takeIf { it.isNotBlank() }
        val wi = (workspaceIdentity ?: target?.second)?.trim()?.takeIf { it.isNotEmpty() }
        return wp to wi
    }

    private fun resolveWorkspace(
        workspacePath: String?,
        workspaceIdentity: String?,
    ): Pair<String?, String?> {
        val explicitPath = workspacePath?.takeIf { it.isNotBlank() }
        if (explicitPath != null) {
            val cleanId = workspaceIdentity?.trim()?.takeIf { it.isNotEmpty() }
            return explicitPath to cleanId
        }
        val target = host.workspaceTarget()
        val wp = target?.first?.takeIf { it.isNotBlank() }
        val wi = (workspaceIdentity ?: target?.second)?.trim()?.takeIf { it.isNotEmpty() }
        return wp to wi
    }

    fun handleTopicWireFrame(obj: JsonObject) {
        // Shape disambiguation (FIELD-KILLER #3): the arg is the TopicWireFrame when it
        // carries wireVersion; the wrapped {frame: topicFrame} shape is unwrapped;
        // anything else decodes as-is (mock/legacy direct shape).
        val wireObj: JsonObject = when {
            obj["wireVersion"] != null -> obj
            (obj["frame"] as? JsonObject)?.get("wireVersion") != null -> obj["frame"] as JsonObject
            else -> obj
        }
        val wire = try {
            TopicWireFrame.decode(wireObj)
        } catch (e: V4WireVersionException) {
            host.onWireVersionMismatch(e.message)
            return
        } catch (e: ProtocolException) {
            // FIELD POLICY (round 12): a malformed TOPIC frame is a data fault, not a
            // transport fault — surface + drop it (INV-8). Tearing the connection down
            // here turned a single bad snapshot into an endless reconnect loop.
            host.onCountedFault("topic frame fault (counted): ${e.message?.take(80)}")
            return
        }
        val assembled = try {
            v4Assembler.accept(wire)
        } catch (e: ProtocolException) {
            host.onCountedFault("assembly fault (counted): ${e.message?.take(80)}")
            return
        } ?: return
        val frame = try {
            TopicFrame.decode(assembled.frame)
        } catch (e: ProtocolException) {
            // Wire sound, payload shape unknown → degrade (INV-8), never merge.
            host.onSerializationFault(e.message ?: "topic frame decode")
            return
        }
        synchronized(subscriptions) {
            subscriptions[frame.topic]?.let { rec ->
                subscriptions[frame.topic] = rec.copy(lastSeq = frame.toSeq)
            }
        }
        host.emitInbound(
            InboundFrame.TopicFrameArrived(
                topic = frame.topic,
                subscriptionId = frame.subscriptionId,
                deliveryKind = assembled.deliveryKind,
                fromSeq = frame.fromSeq,
                toSeq = frame.toSeq,
                frame = frame,
            )
        )
    }

    // ---------------------------------------------------------------- scoped listen

    /**
     * FIELD FIX (round 3) + FIELD-KILLER #5 (2026-09-30, vc10): the EventListen ARG is
     * the WORKSPACE SCOPE that routes the zcode-agent channel on production; the scope
     * routes TOPIC FRAMES TOO — a scoped listener is attached PER WORKSPACE before
     * subscribing into it, or initial snapshots route to no listener.
     */
    fun ensureConversationListen(workspacePath: String?, workspaceIdentity: String?) {
        // A BLANK scope attaches the channel to no workspace — the desktop then routes
        // nothing to it AND (mock-observed) it deregisters the prior scoped listen.
        if (workspacePath.isNullOrBlank()) return
        // Path-only key: the desktop routes by workspacePath; registering the SAME path
        // with a different workspaceIdentity created TWO listeners → the snapshot fired
        // to both (field: gateway.frame ×2-×5).
        val key = workspacePath
        if (!listenedScopes.add(key)) return
        val scopeJson = buildJsonObject {
            put("workspacePath", JsonPrimitive(workspacePath))
            workspaceIdentity?.let { put("workspaceIdentity", JsonPrimitive(it)) }
        }
        channel.listen("zcode-agent", "onDynamicConversationFrame", RpcValue.Obj(scopeJson)) { args ->
            val obj = (args as? RpcValue.Obj)?.json as? JsonObject ?: return@listen
            handleTopicWireFrame(obj)
        }
        // G64 (vc52 Phase 11): the CUA permission observation rides its OWN scoped
        // listen (`onDynamicCuaPermissionObservation` — the desktop's adapter method,
        // byte-verified asar `12a2fc93…`) on the SAME workspace scope; the phone
        // declared the constant since Phase 3 and handled it nowhere.
        if (listenedScopes.add("cua-permission:$key")) {
            channel.listen("zcode-agent", "onDynamicCuaPermissionObservation", RpcValue.Obj(scopeJson)) { args ->
                val obj = (args as? RpcValue.Obj)?.json as? JsonObject ?: return@listen
                try {
                    host.onCuaPermissionObservation(com.zcode.android.core.protocol.v4.CuaPermissionObservation.decode(obj))
                } catch (e: com.zcode.android.core.protocol.bytes.ProtocolException) {
                    host.onCountedFault("cua-permission decode: ${e.message?.take(80)}")
                }
            }
        }
    }

    // ---------------------------------------------------------------- calls

    suspend fun channelReady(timeoutMs: Long) {
        try {
            channel.awaitInitialize(timeoutMs)
        } catch (e: ChannelSession.Failure.TimedOut) {
            throw TransportFailure(ErrorMapping.timeout("channel initialize", timeoutMs))
        } catch (e: ChannelSession.Failure) {
            throw TransportFailure(ErrorMapping.protocolFault(e.message ?: "channel failure"))
        }
    }

    /**
     * Channel call with the LIVE-PROVEN ProxyChannel convention (Phase 1 finding 5):
     * Promise-call args are wrapped in an ARRAY; a bare object arrives as undefined.
     */
    suspend fun v4Call(name: String, arg: RpcValue): RpcValue {
        val started = clock()
        host.onV4Call()
        bound().debug("v4.call", "$name begin")
        return try {
            val raw = channel.call("zcode-agent", name, RpcValue.Arr(listOf(arg)), timeouts.v4CallTimeoutMs)
            bound().debug("v4.call", "$name ok in ${clock() - started}ms")
            raw
        } catch (e: ChannelSession.Failure.TimedOut) {
            bound().warn("v4.call", "$name TIMEOUT after ${clock() - started}ms")
            throw TransportFailure(ErrorMapping.timeout(name, timeouts.v4CallTimeoutMs))
        } catch (e: ChannelSession.Failure.ChannelError) {
            // N-BQ-1 (pass-0 Phase 6): the protocol plane's CAS verdict — the host's
            // FQ revision check answers Dl(-32009, "Session state revision mismatch")
            // as a JSON-RPC error body, never a {status:"stale"} ack. The typed
            // identity propagates (an authoritative stale verdict, serverSpoke) so
            // the effort switch renders its honest try-again face; every other
            // server-side fault keeps the task-class rejection.
            if (isRevisionMismatch(e)) {
                bound().warn("v4.call", "$name channel error: revision mismatch (-32009)")
                throw StaleRevisionFailure(ErrorMapping.taskRejected(e.detail))
            }
            // Server-side fault (fault.* namespace) — task-class rejection, user-retry.
            // Passive sessions-index subscribes use runtimePolicy="existing-only"; idle
            // workspaces legitimately answer "ZCode Agent runtime is not running." — keep
            // those at DEBUG so diagnostics aren't flooded with benign warnings.
            if (name == "subscribeSessionsIndexV4" && e.detail.contains("runtime is not running", ignoreCase = true)) {
                bound().debug("v4.call", "$name idle workspace: ${e.detail.take(100)}")
            } else {
                bound().warn("v4.call", "$name channel error: ${e.detail.take(100)}")
            }
            throw TransportFailure(ErrorMapping.taskRejected(e.detail))
        } catch (e: ChannelSession.Failure.Closed) {
            // F-P7-B (pass-0 Phase 2): a CLOSED channel is a TRANSPORT-class loss,
            // never a server verdict. The old generic-failure mapping
            // (protocolFault → PROTOCOL) sat in the serverSpoke set, so the
            // InteractionCoordinator treated a dead channel as an AUTHORITATIVE
            // rejection — the shade answer died FAILED (no retry, no face; the
            // pass-7/13 receipts: "interaction.rejected :: channel closed:
            // abnormal close 1006"). TRANSPORT means the outcome is genuinely
            // UNKNOWN (§15.5) → the coordinator's retryable path.
            bound().warn("v4.call", "$name channel closed: ${e.message?.take(100)}")
            throw TransportFailure(transportLoss(e.message ?: "channel closed"))
        } catch (e: ChannelSession.Failure.NotInitialized) {
            // Same class: the channel was never initialized — a local connection-
            // state fact, not a server verdict (the F-P7-A Approvals-screen shape).
            bound().warn("v4.call", "$name before initialize")
            throw TransportFailure(transportLoss("channel not initialized"))
        } catch (e: ChannelSession.Failure) {
            bound().warn("v4.call", "$name failed: ${e.message?.take(100)}")
            throw TransportFailure(ErrorMapping.protocolFault(e.message ?: "channel call failed"))
        }
    }

    suspend fun helloV4(): Hello {
        channelReady(timeouts.channelInitTimeoutMs)
        bound().debug("v4.call", "helloConversationV4 begin")
        val raw = try {
            channel.call("zcode-agent", "helloConversationV4", RpcValue.Arr(emptyList()), timeouts.bridgeHandshakeTimeoutMs)
        } catch (e: ChannelSession.Failure.TimedOut) {
            throw TransportFailure(ErrorMapping.timeout("helloConversationV4", timeouts.bridgeHandshakeTimeoutMs))
        } catch (e: ChannelSession.Failure) {
            throw TransportFailure(ErrorMapping.protocolFault(e.message ?: "hello failed"))
        }
        val obj = (raw as? RpcValue.Obj)?.json as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("hello response not an object"))
        return try {
            Hello.decode(obj)
        } catch (e: V4WireVersionException) {
            throw TransportFailure(ErrorMapping.versionIncompatible(e.message ?: "wire version"))
        } catch (e: ProtocolException) {
            throw TransportFailure(ErrorMapping.protocolFault(e.message ?: "hello decode"))
        }
    }

    suspend fun initializeV4(endpointId: String, appVersion: String) {
        // G48 (vc52 Phase 11): the phone DECLARES its capabilities — the desktop's
        // strict clientHelloSchema accepts exactly {workspaceHookReviewUi,
        // workflowRunDeltas, historyFirst} and `clientSupportsWorkflowRunDeltas =
        // capabilities?.workflowRunDeltas === true` gates the workflowRun delta
        // stream. Declaring the bit enables the push stream (the ~8s
        // conversationWorkflowRunsV4 poll is the defect this closes); the
        // consumer-side decode (G51) ships in the same round.
        val clientHello = ClientHello(
            clientId = endpointId,
            clientKind = clientKind,
            appVersion = appVersion,
            capabilities = buildJsonObject {
                put("workflowRunDeltas", JsonPrimitive(true))
                put("workspaceHookReviewUi", JsonPrimitive(true))
            },
        )
        v4Call("initializeConversationV4", RpcValue.Obj(clientHello.encode()))
    }

    /**
     * The connect-time handshake: scoped listen FIRST (the scope gates the whole
     * conversation plane on production — calls before it are silenced), then
     * channelReady → hello → clientHello initialize. Returns the decoded hello.
     */
    suspend fun helloAndInitialize(endpointId: String, appVersion: String): Hello {
        val target = host.workspaceTarget()
        ensureConversationListen(target?.first, target?.second)
        val hello = helloV4()
        connectionId = hello.connectionId
        initializeV4(endpointId, appVersion)
        return hello
    }

    suspend fun subscribeSession(
        sessionId: String,
        visibility: String?,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): SubscribeAck {
        val (resolvedPath, resolvedIdentity) = resolveSessionWorkspace(sessionId, workspacePath, workspaceIdentity)
        val params = buildJsonObject {
            put("workspacePath", JsonPrimitive(resolvedPath ?: ""))
            resolvedIdentity?.let { put("workspaceIdentity", JsonPrimitive(it)) }
            put("sessionId", JsonPrimitive(sessionId))
            visibility?.let { put("visibility", JsonPrimitive(it)) }
        }
        val raw = v4Call("subscribeConversationV4", RpcValue.Obj(params))
        val obj = (raw as? RpcValue.Obj)?.json as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("subscribe result not an object"))
        val ackObj = obj["ack"] as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("subscribe ack missing"))
        val ack = SubscribeAck.decode(ackObj)
        val topic = V4Topics.conversation(sessionId)
        synchronized(subscriptions) {
            subscriptions[topic] = SubscriptionRecord(ack.subscriptionId, ack.logEpoch, -1)
        }
        synchronized(subscriptionWorkspaces) {
            subscriptionWorkspaces[sessionId] = resolvedPath to resolvedIdentity
        }
        synchronized(topicWorkspaces) {
            topicWorkspaces[topic] = resolvedPath to resolvedIdentity
        }
        return ack
    }

    suspend fun rowsRange(
        sessionId: String,
        beforeRowId: Long?,
        limit: Int,
        workspacePath: String? = null,
        workspaceIdentity: String? = null,
    ): RowsRangeResult {
        val (resolvedPath, resolvedIdentity) = resolveSessionWorkspace(sessionId, workspacePath, workspaceIdentity)
        bound().debug("v4.call", "rowsRange session=$sessionId ws=${resolvedPath?.take(48)} before=$beforeRowId limit=$limit")
        val params = buildJsonObject {
            put("workspacePath", JsonPrimitive(resolvedPath ?: ""))
            resolvedIdentity?.let { put("workspaceIdentity", JsonPrimitive(it)) }
            put("sessionId", JsonPrimitive(sessionId))
            beforeRowId?.let { put("beforeRowId", JsonPrimitive(it)) }
            put("limit", JsonPrimitive(limit))
        }
        val raw = v4Call("conversationRowsRangeV4", RpcValue.Obj(params))
        val obj = (raw as? RpcValue.Obj)?.json as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("rowsRange result not an object"))
        return RowsRangeResult.decode(obj)
    }

    suspend fun subscribeWorkspaceConfig(
        workspacePath: String?,
        workspaceIdentity: String?,
    ): SubscribeAck {
        val (path, identity) = resolveWorkspace(workspacePath, workspaceIdentity)
        // §7.11 identity key — the desktop's resolveWorkspaceKey (identity ?: path).
        val workspaceKey = identity?.trim()?.takeIf { it.isNotEmpty() } ?: path
            ?: throw TransportFailure(ErrorMapping.protocolFault("workspace-config subscribe without a workspace target"))
        bound().debug("v4.call", "subscribeWorkspaceConfig key=$workspaceKey")
        // The LOCAL record key (routing + recovery) — the adapter builds its own topic
        // from the same key; the phone no longer sends it on the wire.
        val topic = V4Topics.workspaceConfig(workspaceKey)
        // F-CHAT-FOCUS4 (field 2026-10-27, vc50 S23 diagnostics): this MUST be the
        // desktop adapter's subscribeWorkspaceConfigV4 method — its params are the
        // workspace target ONLY ({workspacePath, workspaceIdentity}; the adapter
        // builds the topic itself). Calling subscribeConversationV4 with our topic
        // field never worked on production: the session adapter builds
        // `conversationTopic(params.sessionId)` and never forwards a topic — the
        // CLI received sessionId=undefined and refused EVERY catalog subscribe with
        // "Session is not active and not persisted: undefined" (the field: the
        // slash catalog silently absent on every conversation, vc46→vc50).
        val params = buildJsonObject {
            put("workspacePath", JsonPrimitive(path ?: ""))
            identity?.let { put("workspaceIdentity", JsonPrimitive(identity)) }
        }
        val raw = v4Call("subscribeWorkspaceConfigV4", RpcValue.Obj(params))
        val obj = (raw as? RpcValue.Obj)?.json as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("subscribe result not an object"))
        val ackObj = obj["ack"] as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("subscribe ack missing"))
        val ack = SubscribeAck.decode(ackObj)
        // Record like a session subscription so recover() knows to re-subscribe the
        // topic after a reconnect (the subscription lives in the CLI process memory).
        synchronized(subscriptions) {
            subscriptions[topic] = SubscriptionRecord(ack.subscriptionId, ack.logEpoch, -1)
        }
        synchronized(topicWorkspaces) {
            topicWorkspaces[topic] = path to identity
        }
        return ack
    }

    suspend fun resyncSession(
        sessionId: String,
        base: Pair<String, Long>?,
        forceSnapshot: Boolean,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): SubscribeAck {
        val (resolvedPath, resolvedIdentity) = resolveSessionWorkspace(sessionId, workspacePath, workspaceIdentity)
        val params = buildJsonObject {
            put("workspacePath", JsonPrimitive(resolvedPath ?: ""))
            resolvedIdentity?.let { put("workspaceIdentity", JsonPrimitive(it)) }
            put("sessionId", JsonPrimitive(sessionId))
            if (base == null) put("base", kotlinx.serialization.json.JsonNull) else put("base", buildJsonObject {
                put("logEpoch", JsonPrimitive(base.first))
                put("seq", JsonPrimitive(base.second))
            })
            if (forceSnapshot) put("forceSnapshot", JsonPrimitive(true))
        }
        val raw = v4Call("resyncConversationV4", RpcValue.Obj(params))
        val obj = (raw as? RpcValue.Obj)?.json as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("resync result not an object"))
        val ackObj = obj["ack"] as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("resync ack missing"))
        val ack = SubscribeAck.decode(ackObj)
        // FIELD (2026-10-04, vc32): the resync ack REPLACES the session's subscription
        // record exactly like a subscribe ack — the old code left the stale
        // subscriptionId/epoch in place, so post-resync frame routing and escalation
        // base comparisons ran against a generation the server had already retired.
        val topic = V4Topics.conversation(sessionId)
        synchronized(subscriptions) {
            subscriptions[topic] = SubscriptionRecord(ack.subscriptionId, ack.logEpoch, -1)
        }
        synchronized(subscriptionWorkspaces) {
            subscriptionWorkspaces[sessionId] = resolvedPath to resolvedIdentity
        }
        synchronized(topicWorkspaces) {
            topicWorkspaces[topic] = resolvedPath to resolvedIdentity
        }
        return ack
    }

    suspend fun sendConversationCommand(
        envelope: CommandEnvelope,
        workspacePath: String?,
        workspaceIdentity: String?,
        projectId: String? = null,
    ): CommandAck {
        val (wp, wi) = resolveSessionWorkspace(envelope.sessionId, workspacePath, workspaceIdentity)
        val arg = buildJsonObject {
            wp?.let { put("workspacePath", JsonPrimitive(it)) }
            wi?.let { put("workspaceIdentity", JsonPrimitive(it)) }
            projectId?.takeIf { it.isNotBlank() }?.let { put("projectId", JsonPrimitive(it)) }
            put("envelope", envelope.encode())
        }
        val raw = v4Call("sendConversationCommandV4", RpcValue.Obj(arg))
        val obj = (raw as? RpcValue.Obj)?.json as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("command ack not an object"))
        return CommandAck.decode(obj)
    }

    suspend fun unsubscribeConversation(
        sessionId: String,
        workspacePath: String?,
        workspaceIdentity: String?,
    ) {
        val (wp, wi) = resolveSessionWorkspace(sessionId, workspacePath, workspaceIdentity)
        unsubscribeTopic(
            topic = V4Topics.conversation(sessionId),
            workspacePath = wp,
            workspaceIdentity = wi,
            method = "unsubscribeConversationV4",
        )
        synchronized(subscriptionWorkspaces) { subscriptionWorkspaces.remove(sessionId) }
    }

    suspend fun unsubscribeWorkspaceConfig(
        workspacePath: String?,
        workspaceIdentity: String?,
    ) {
        val key = workspaceIdentity?.trim()?.takeIf { it.isNotEmpty() } ?: workspacePath ?: return
        val topic = V4Topics.workspaceConfig(key)
        val saved = synchronized(topicWorkspaces) { topicWorkspaces[topic] }
        val (wp, wi) = resolveWorkspace(workspacePath ?: saved?.first, workspaceIdentity ?: saved?.second)
        unsubscribeTopic(
            topic = topic,
            workspacePath = wp,
            workspaceIdentity = wi,
            method = "unsubscribeWorkspaceConfigV4",
        )
    }

    /**
     * Shared unsubscribe body (the desktop adapter's owned-subscription shape):
     * params are the workspace target + the ACK's subscriptionId; the record drops
     * BEFORE the call so a failed send can never leave a phantom recover() entry.
     */
    private suspend fun unsubscribeTopic(
        topic: String,
        workspacePath: String?,
        workspaceIdentity: String?,
        method: String,
    ) {
        val record = synchronized(subscriptions) { subscriptions.remove(topic) } ?: return
        val saved = synchronized(topicWorkspaces) { topicWorkspaces.remove(topic) }
        val (wp, wi) = resolveWorkspace(workspacePath ?: saved?.first, workspaceIdentity ?: saved?.second)
        val params = buildJsonObject {
            put("workspacePath", JsonPrimitive(wp ?: ""))
            wi?.let { put("workspaceIdentity", JsonPrimitive(it)) }
            put("subscriptionId", JsonPrimitive(record.subscriptionId))
        }
        try {
            v4Call(method, RpcValue.Obj(params))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // The subscription is dropped locally either way — a teardown send racing
            // a dead connection must never tear the exit path down with it (§15.5).
            bound().warn("v4.call", "$method failed: ${e.message?.take(80)}")
        }
    }

    suspend fun backgroundBashOutput(
        sessionId: String,
        workId: String,
        workspacePath: String? = null,
        workspaceIdentity: String? = null,
    ): JsonObject {
        val (wp, wi) = resolveSessionWorkspace(sessionId, workspacePath, workspaceIdentity)
        val params = buildJsonObject {
            put("workspacePath", JsonPrimitive(wp ?: ""))
            wi?.let { put("workspaceIdentity", JsonPrimitive(it)) }
            put("sessionId", JsonPrimitive(sessionId))
            put("workId", JsonPrimitive(workId))
        }
        return v4CallObject("backgroundBashOutputV4", params)
    }

    suspend fun subscribeSessionsIndex(
        workspacePath: String?,
        workspaceIdentity: String?,
    ): SubscribeAck {
        val (path, identity) = resolveWorkspace(workspacePath, workspaceIdentity)
        // §7.11 identity key — the desktop's resolveWorkspaceKey (identity ?: path).
        val key = identity?.trim()?.takeIf { it.isNotEmpty() } ?: path
            ?: throw TransportFailure(ErrorMapping.protocolFault("sessions-index subscribe without a workspace target"))
        ensureSessionsIndexListen(path, identity)
        val topic = V4Topics.sessionsIndex(key)
        bound().debug("v4.call", "subscribeSessionsIndex key=$key")
        val params = buildJsonObject {
            put("workspacePath", JsonPrimitive(path ?: ""))
            identity?.let { put("workspaceIdentity", JsonPrimitive(identity)) }
            // The desktop sidebar's own value — a passive list feed must never SPAWN
            // a runtime (agentSessionsIndexTransport.ts).
            put("runtimePolicy", JsonPrimitive("existing-only"))
        }
        val raw = v4Call("subscribeSessionsIndexV4", RpcValue.Obj(params))
        val obj = (raw as? RpcValue.Obj)?.json as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("sessions-index subscribe result not an object"))
        val ackObj = obj["ack"] as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("sessions-index ack missing"))
        val ack = SubscribeAck.decode(ackObj)
        synchronized(subscriptions) {
            subscriptions[topic] = SubscriptionRecord(ack.subscriptionId, ack.logEpoch, -1)
        }
        synchronized(topicWorkspaces) {
            topicWorkspaces[topic] = path to identity
        }
        return ack
    }

    /** G13: the sessions-index scoped listen — same shape as the conversation listen. */
    fun ensureSessionsIndexListen(workspacePath: String?, workspaceIdentity: String?) {
        if (workspacePath.isNullOrBlank()) return
        val key = workspacePath
        if (!listenedScopes.add("sessions-index:$key")) return
        val scopeJson = buildJsonObject {
            put("workspacePath", JsonPrimitive(workspacePath))
            workspaceIdentity?.let { put("workspaceIdentity", JsonPrimitive(it)) }
        }
        channel.listen("zcode-agent", "onDynamicSessionsIndexFrame", RpcValue.Obj(scopeJson)) { args ->
            val obj = (args as? RpcValue.Obj)?.json as? JsonObject ?: return@listen
            handleTopicWireFrame(obj)
        }
    }

    fun subscriptionWorkspace(sessionId: String): Pair<String?, String?>? =
        synchronized(subscriptionWorkspaces) { subscriptionWorkspaces[sessionId] }

    /**
     * G43-P13 (vc52 Phase 11): the sessions-index RESYNC verb — the desktop serves
     * `resyncSessionsIndexV4 {subscriptionId, base?, forceSnapshot?}` →
     * `{ack: {subscriptionId, mode: snapshot|resume, logEpoch}}` (byte-verified asar
     * `12a2fc93…`, request schema `A7e`). Reads the phone's record for the topic;
     * null when never subscribed (nothing to resync — the caller re-subscribes).
     */
    suspend fun resyncSessionsIndex(workspacePath: String?, forceSnapshot: Boolean): SubscribeAck? {
        val key = workspacePath
            ?: throw TransportFailure(ErrorMapping.protocolFault("sessions-index resync without a workspace target"))
        val topic = V4Topics.sessionsIndex(key)
        val rec = synchronized(subscriptions) { subscriptions[topic] } ?: return null
        val params = buildJsonObject {
            put("subscriptionId", JsonPrimitive(rec.subscriptionId))
            put("base", buildJsonObject {
                put("logEpoch", JsonPrimitive(rec.logEpoch))
                put("seq", JsonPrimitive(maxOf(rec.lastSeq, 0L)))
            })
            if (forceSnapshot) put("forceSnapshot", JsonPrimitive(true))
        }
        val raw = v4Call("resyncSessionsIndexV4", RpcValue.Obj(params))
        val ackObj = ((raw as? RpcValue.Obj)?.json as? JsonObject)?.get("ack") as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("sessions-index resync ack missing"))
        val ack = SubscribeAck.decode(ackObj)
        synchronized(subscriptions) {
            subscriptions[topic] = SubscriptionRecord(ack.subscriptionId, ack.logEpoch, rec.lastSeq)
        }
        return ack
    }

    /** G43-P13: the workspace-config RESYNC verb — same shape as the index resync. */
    suspend fun resyncWorkspaceConfig(workspacePath: String?, forceSnapshot: Boolean): SubscribeAck? {
        val key = workspacePath
            ?: throw TransportFailure(ErrorMapping.protocolFault("workspace-config resync without a workspace target"))
        val topic = V4Topics.workspaceConfig(key)
        val rec = synchronized(subscriptions) { subscriptions[topic] } ?: return null
        val params = buildJsonObject {
            put("subscriptionId", JsonPrimitive(rec.subscriptionId))
            put("base", buildJsonObject {
                put("logEpoch", JsonPrimitive(rec.logEpoch))
                put("seq", JsonPrimitive(maxOf(rec.lastSeq, 0L)))
            })
            if (forceSnapshot) put("forceSnapshot", JsonPrimitive(true))
        }
        val raw = v4Call("resyncWorkspaceConfigV4", RpcValue.Obj(params))
        val ackObj = ((raw as? RpcValue.Obj)?.json as? JsonObject)?.get("ack") as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("workspace-config resync ack missing"))
        val ack = SubscribeAck.decode(ackObj)
        synchronized(subscriptions) {
            subscriptions[topic] = SubscriptionRecord(ack.subscriptionId, ack.logEpoch, rec.lastSeq)
        }
        return ack
    }

    fun subscriptionEpoch(sessionId: String): String? =
        synchronized(subscriptions) { subscriptions[V4Topics.conversation(sessionId)]?.logEpoch }

    // ---------------------------------------------------------------- Phase 9 read surfaces
    // docs/protocol/v4-wire.md §10 + docs/protocol/phase9-channels.md. READ-ONLY: the
    // terminal surface deliberately exposes NO write/resize and the git/file surfaces
    // expose no mutation methods (INV-9 — the typed surface is the enforcement).

    suspend fun conversationFileChanges(
        sessionId: String,
        targetRowId: Long,
        targetEntityId: String,
        baseRevision: Long,
        baseLogEpoch: String,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): JsonObject {
        val (wp, wi) = resolveSessionWorkspace(sessionId, workspacePath, workspaceIdentity)
        val params = buildJsonObject {
            put("workspacePath", JsonPrimitive(wp ?: ""))
            wi?.let { put("workspaceIdentity", JsonPrimitive(it)) }
            put("sessionId", JsonPrimitive(sessionId))
            put("target", buildJsonObject {
                put("rowId", JsonPrimitive(targetRowId))
                put("entityId", JsonPrimitive(targetEntityId))
            })
            put("baseRevision", JsonPrimitive(baseRevision))
            put("baseLogEpoch", JsonPrimitive(baseLogEpoch))
        }
        return v4CallObject("conversationFileChangesV4", params)
    }

    private fun v4ConnectionIdOrThrow(): String =
        host.connectionId() ?: throw TransportFailure(ErrorMapping.internal("no v4 connectionId (not connected)"))

    suspend fun attachmentBegin(
        uploadId: String,
        sessionId: String,
        fileName: String,
        mime: String,
        totalBytes: Long,
        totalChunks: Int,
        checksum: String,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): JsonObject {
        val (wp, wi) = resolveSessionWorkspace(sessionId, workspacePath, workspaceIdentity)
        val params = buildJsonObject {
            put("workspacePath", JsonPrimitive(wp ?: ""))
            wi?.let { put("workspaceIdentity", JsonPrimitive(it)) }
            put("connectionId", JsonPrimitive(v4ConnectionIdOrThrow()))
            put("uploadId", JsonPrimitive(uploadId))
            put("sessionId", JsonPrimitive(sessionId))
            put("fileName", JsonPrimitive(fileName))
            put("mime", JsonPrimitive(mime))
            put("totalBytes", JsonPrimitive(totalBytes))
            put("totalChunks", JsonPrimitive(totalChunks))
            put("checksum", JsonPrimitive(checksum))
        }
        return v4CallObject("attachmentBeginV4", params)
    }

    suspend fun attachmentChunk(
        uploadId: String,
        sessionId: String,
        chunkIndex: Int,
        dataBase64: String,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): JsonObject {
        val (wp, wi) = resolveSessionWorkspace(sessionId, workspacePath, workspaceIdentity)
        val params = buildJsonObject {
            put("workspacePath", JsonPrimitive(wp ?: ""))
            wi?.let { put("workspaceIdentity", JsonPrimitive(it)) }
            put("connectionId", JsonPrimitive(v4ConnectionIdOrThrow()))
            put("uploadId", JsonPrimitive(uploadId))
            put("sessionId", JsonPrimitive(sessionId))
            put("chunkIndex", JsonPrimitive(chunkIndex))
            put("dataBase64", JsonPrimitive(dataBase64))
        }
        return v4CallObject("attachmentChunkV4", params)
    }

    private suspend fun attachmentTerminal(
        method: String,
        uploadId: String,
        sessionId: String,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): JsonObject {
        val (wp, wi) = resolveSessionWorkspace(sessionId, workspacePath, workspaceIdentity)
        val params = buildJsonObject {
            put("workspacePath", JsonPrimitive(wp ?: ""))
            wi?.let { put("workspaceIdentity", JsonPrimitive(it)) }
            put("connectionId", JsonPrimitive(v4ConnectionIdOrThrow()))
            put("uploadId", JsonPrimitive(uploadId))
            put("sessionId", JsonPrimitive(sessionId))
        }
        return v4CallObject(method, params)
    }

    suspend fun attachmentCommit(
        uploadId: String,
        sessionId: String,
        workspacePath: String? = null,
        workspaceIdentity: String? = null,
    ): JsonObject = attachmentTerminal("attachmentCommitV4", uploadId, sessionId, workspacePath, workspaceIdentity)

    suspend fun attachmentAbort(
        uploadId: String,
        sessionId: String,
        workspacePath: String? = null,
        workspaceIdentity: String? = null,
    ): JsonObject = attachmentTerminal("attachmentAbortV4", uploadId, sessionId, workspacePath, workspaceIdentity)

    suspend fun attachmentRead(
        sessionId: String,
        ref: String,
        offset: Long,
        limit: Int,
        targetRowId: Long?,
        targetEntityId: String?,
        attachmentIndex: Int?,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): JsonObject {
        val (wp, wi) = resolveSessionWorkspace(sessionId, workspacePath, workspaceIdentity)
        // F-VC59-A: Desktop 3.18.1's `q2` superRefine REQUIRES target and attachmentIndex
        // TOGETHER (either both present or both absent) — emit them strictly as a pair.
        val hasTarget = targetRowId != null && !targetEntityId.isNullOrBlank()
        val params = buildJsonObject {
            put("workspacePath", JsonPrimitive(wp ?: ""))
            wi?.let { put("workspaceIdentity", JsonPrimitive(it)) }
            put("sessionId", JsonPrimitive(sessionId))
            put("ref", JsonPrimitive(ref))
            if (hasTarget) {
                put("target", buildJsonObject {
                    put("rowId", JsonPrimitive(targetRowId))
                    put("entityId", JsonPrimitive(targetEntityId))
                })
                put("attachmentIndex", JsonPrimitive(attachmentIndex ?: 0))
            }
            put("offset", JsonPrimitive(offset))
            put("limit", JsonPrimitive(limit))
        }
        return v4CallObject("attachmentReadV4", params)
    }

    // ---- G16 (vc51 Phase 4D): the attachment PREVIEW-SOURCE + conversation-scoped words.

    /** `attachmentPreviewSourceV4` -> `{kind:"chunked"}` | `{kind:"local_path", path}`. */
    suspend fun attachmentPreviewSource(
        sessionId: String,
        ref: String,
        attachmentIndex: Int?,
        targetRowId: Long?,
        targetEntityId: String?,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): JsonObject {
        val (wp, wi) = resolveSessionWorkspace(sessionId, workspacePath, workspaceIdentity)
        // F-VC59-A: `K2` pairs target + attachmentIndex — emit both or neither.
        val hasTarget = targetRowId != null && !targetEntityId.isNullOrBlank()
        val params = buildJsonObject {
            put("workspacePath", JsonPrimitive(wp ?: ""))
            wi?.let { put("workspaceIdentity", JsonPrimitive(it)) }
            put("sessionId", JsonPrimitive(sessionId))
            put("ref", JsonPrimitive(ref))
            if (hasTarget) {
                put("target", buildJsonObject {
                    put("rowId", JsonPrimitive(targetRowId))
                    put("entityId", JsonPrimitive(targetEntityId))
                })
                put("attachmentIndex", JsonPrimitive(attachmentIndex ?: 0))
            }
        }
        return v4CallObject("attachmentPreviewSourceV4", params)
    }

    /** `conversationAttachmentStatV4` — the conversation-scoped stat (mediaType/totalBytes).
     *  F-VC59-A: Desktop 3.18.1's `X2` schema REQUIRES `target` + `attachmentIndex` —
     *  both always emitted (the vc59 field round: their absence answered the strict
     *  Zod fault `[{"expected":"object","code":"invalid_type","path":["target"]}]` and
     *  every attachment preview died as "couldn't load, retry"). */
    suspend fun conversationAttachmentStat(
        sessionId: String,
        ref: String,
        targetRowId: Long,
        targetEntityId: String,
        attachmentIndex: Int,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): JsonObject {
        val (wp, wi) = resolveSessionWorkspace(sessionId, workspacePath, workspaceIdentity)
        val params = buildJsonObject {
            put("workspacePath", JsonPrimitive(wp ?: ""))
            wi?.let { put("workspaceIdentity", JsonPrimitive(it)) }
            put("sessionId", JsonPrimitive(sessionId))
            put("ref", JsonPrimitive(ref))
            put("target", buildJsonObject {
                put("rowId", JsonPrimitive(targetRowId))
                put("entityId", JsonPrimitive(targetEntityId))
            })
            put("attachmentIndex", JsonPrimitive(attachmentIndex))
        }
        return v4CallObject("conversationAttachmentStatV4", params)
    }

    /** `conversationAttachmentReadV4` — the conversation-scoped chunk read (preview budget).
     *  F-VC59-A: Desktop 3.18.1's `J2` schema REQUIRES `target` + `attachmentIndex`. */
    suspend fun conversationAttachmentRead(
        sessionId: String,
        ref: String,
        offset: Long,
        limit: Int,
        targetRowId: Long,
        targetEntityId: String,
        attachmentIndex: Int,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): JsonObject {
        val (wp, wi) = resolveSessionWorkspace(sessionId, workspacePath, workspaceIdentity)
        val params = buildJsonObject {
            put("workspacePath", JsonPrimitive(wp ?: ""))
            wi?.let { put("workspaceIdentity", JsonPrimitive(it)) }
            put("sessionId", JsonPrimitive(sessionId))
            put("ref", JsonPrimitive(ref))
            put("target", buildJsonObject {
                put("rowId", JsonPrimitive(targetRowId))
                put("entityId", JsonPrimitive(targetEntityId))
            })
            put("attachmentIndex", JsonPrimitive(attachmentIndex))
            put("offset", JsonPrimitive(offset))
            put("limit", JsonPrimitive(limit))
        }
        return v4CallObject("conversationAttachmentReadV4", params)
    }


    /** v4Call variant returning the decoded JsonObject (the Phase 9 calls all return objects). */
    private suspend fun v4CallObject(name: String, params: JsonObject): JsonObject {
        val raw = v4Call(name, RpcValue.Obj(params))
        return (raw as? RpcValue.Obj)?.json as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("$name result not an object"))
    }

    /**
     * Generic service-channel call (terminal/git/file/model-selection — phase9-channels.md).
     * Same error mapping as v4Call; a channel REFUSAL (unknown channel / role gate) is a
     * server-spoke rejection the feature layers translate into their §13.3 disabled state.
     */
    suspend fun channelCall(
        channelName: String,
        method: String,
        arg: RpcValue,
        timeoutMs: Long,
    ): RpcValue {
        host.onV4Call()
        bound().debug("channel.call", "$channelName.$method begin")
        return try {
            val raw = channel.call(channelName, method, arg, timeoutMs)
            bound().debug("channel.call", "$channelName.$method ok")
            raw
        } catch (e: ChannelSession.Failure.TimedOut) {
            bound().warn("channel.call", "$channelName.$method TIMEOUT")
            throw TransportFailure(ErrorMapping.timeout("$channelName.$method", timeoutMs))
        } catch (e: ChannelSession.Failure.ChannelError) {
            bound().warn("channel.call", "$channelName.$method refused: ${e.detail.take(100)}")
            // G79: a typed fault.<code> maps to its family copy (the raw code kept);
            // unknown/non-fault details keep the generic refusal face.
            throw TransportFailure(ErrorMapping.faultRefusal(e.detail))
        } catch (e: ChannelSession.Failure) {
            bound().warn("channel.call", "$channelName.$method failed: ${e.message?.take(100)}")
            throw TransportFailure(ErrorMapping.protocolFault(e.message ?: "channel call failed"))
        }
    }

    // ---------------------------------------------------------------- Phase 3 read-only viewer surfaces
    // v4-wire.md §12. Read-only R-class reads on §13.3-sanctioned channels — the
    // typed surface exposes NO write method (INV-9): no automation create/update/
    // delete/enable, no plugin install/uninstall/enable, no skills setEnabled, no
    // mcp mutations (§13.3 fallbacks apply via TransportFailure at the port layer).

    suspend fun appUsageStats(range: String, timeZone: String?): JsonObject {
        val params = buildJsonObject {
            put("range", JsonPrimitive(range))
            timeZone?.let { put("timeZone", JsonPrimitive(it)) }
        }
        return v4CallObject("getAppUsageStats", params)
    }

    /** Top-level ARRAY results normalize to {key:[…]} for the shared decoders. */
    private suspend fun v4CallArrayNormalized(name: String, params: JsonObject, key: String): JsonObject =
        when (val raw = v4Call(name, RpcValue.Obj(params))) {
            is RpcValue.Arr -> buildJsonObject {
                put(key, JsonArray(raw.items.map { el ->
                    (el as? RpcValue.Obj)?.json as? JsonObject ?: JsonObject(emptyMap())
                }))
            }
            is RpcValue.Obj -> (raw.json as? JsonObject)?.takeIf { it[key] is JsonArray }
                ?: throw TransportFailure(ErrorMapping.protocolFault("$name result missing $key"))
            else -> throw TransportFailure(ErrorMapping.protocolFault("$name result not a list"))
        }

    suspend fun listAutomations(workspacePath: String?, workspaceIdentity: String?): JsonObject {
        val target = host.workspaceTarget()
        val params = buildJsonObject {
            put("workspacePath", JsonPrimitive(workspacePath ?: target?.first ?: ""))
            (workspaceIdentity ?: target?.second)?.let { put("workspaceIdentity", JsonPrimitive(it)) }
        }
        return v4CallArrayNormalized("listAutomations", params, "automations")
    }

    // ---- FIELD (2026-10-12): automation CRUD — sibling v4 methods to
    // listAutomations (the phone-reachable zcodeAgent surface). Params mirror
    // ZCodeAgentCreateAutomationParams (automation-types.ts:149-171).

    suspend fun createAutomation(
        workspacePath: String?,
        workspaceIdentity: String?,
        request: JsonObject,
    ): JsonObject {
        val target = host.workspaceTarget()
        val params = buildJsonObject {
            put("workspacePath", JsonPrimitive(workspacePath ?: target?.first ?: ""))
            (workspaceIdentity ?: target?.second)?.let { put("workspaceIdentity", JsonPrimitive(it)) }
            request.forEach { (k, v) -> put(k, v) }
        }
        val raw = v4Call("createAutomation", RpcValue.Obj(params))
        return ((raw as? RpcValue.Obj)?.json as? kotlinx.serialization.json.JsonObject)
            ?: throw TransportFailure(ErrorMapping.protocolFault("createAutomation result not an object"))
    }

    suspend fun updateAutomation(
        workspacePath: String?,
        workspaceIdentity: String?,
        automationId: String,
        request: JsonObject,
    ): JsonObject {
        val target = host.workspaceTarget()
        val params = buildJsonObject {
            put("workspacePath", JsonPrimitive(workspacePath ?: target?.first ?: ""))
            (workspaceIdentity ?: target?.second)?.let { put("workspaceIdentity", JsonPrimitive(it)) }
            put("automationId", JsonPrimitive(automationId))
            request.forEach { (k, v) -> put(k, v) }
        }
        val raw = v4Call("updateAutomation", RpcValue.Obj(params))
        return ((raw as? RpcValue.Obj)?.json as? kotlinx.serialization.json.JsonObject)
            ?: throw TransportFailure(ErrorMapping.protocolFault("updateAutomation result not an object"))
    }

    suspend fun deleteAutomation(workspacePath: String?, workspaceIdentity: String?, automationId: String) {
        val target = host.workspaceTarget()
        v4Call(
            "deleteAutomation",
            RpcValue.Obj(buildJsonObject {
                put("workspacePath", JsonPrimitive(workspacePath ?: target?.first ?: ""))
                (workspaceIdentity ?: target?.second)?.let { put("workspaceIdentity", JsonPrimitive(it)) }
                put("automationId", JsonPrimitive(automationId))
            }),
        )
    }

    suspend fun setAutomationEnabled(
        workspacePath: String?,
        workspaceIdentity: String?,
        automationId: String,
        enabled: Boolean,
    ) {
        val target = host.workspaceTarget()
        v4Call(
            "setAutomationEnabled",
            RpcValue.Obj(buildJsonObject {
                put("workspacePath", JsonPrimitive(workspacePath ?: target?.first ?: ""))
                (workspaceIdentity ?: target?.second)?.let { put("workspaceIdentity", JsonPrimitive(it)) }
                put("automationId", JsonPrimitive(automationId))
                put("enabled", JsonPrimitive(enabled))
            }),
        )
    }

    suspend fun runAutomationNow(
        workspacePath: String?,
        workspaceIdentity: String?,
        automationId: String,
    ): JsonObject {
        val target = host.workspaceTarget()
        val raw = v4Call(
            "runAutomationNow",
            RpcValue.Obj(buildJsonObject {
                put("workspacePath", JsonPrimitive(workspacePath ?: target?.first ?: ""))
                (workspaceIdentity ?: target?.second)?.let { put("workspaceIdentity", JsonPrimitive(it)) }
                put("automationId", JsonPrimitive(automationId))
            }),
        )
        return ((raw as? RpcValue.Obj)?.json as? kotlinx.serialization.json.JsonObject)
            ?: throw TransportFailure(ErrorMapping.protocolFault("runAutomationNow result not an object"))
    }

    // ---- Phase 4B (A3.2): run history — ZCodeAgentAutomationIdParams / DeleteAutomationRunParams.

    suspend fun listAutomationRuns(workspacePath: String?, workspaceIdentity: String?, automationId: String): JsonObject {
        val target = host.workspaceTarget()
        val params = buildJsonObject {
            put("workspacePath", JsonPrimitive(workspacePath ?: target?.first ?: ""))
            (workspaceIdentity ?: target?.second)?.let { put("workspaceIdentity", JsonPrimitive(it)) }
            put("automationId", JsonPrimitive(automationId))
        }
        return v4CallArrayNormalized("listAutomationRuns", params, "runs")
    }

    suspend fun deleteAutomationRun(workspacePath: String?, workspaceIdentity: String?, runId: String) {
        val target = host.workspaceTarget()
        v4Call(
            "deleteAutomationRun",
            RpcValue.Obj(buildJsonObject {
                put("workspacePath", JsonPrimitive(workspacePath ?: target?.first ?: ""))
                (workspaceIdentity ?: target?.second)?.let { put("workspaceIdentity", JsonPrimitive(it)) }
                put("runId", JsonPrimitive(runId))
            }),
        )
    }

    suspend fun restartAutomation(workspacePath: String?, workspaceIdentity: String?, automationId: String) {
        val target = host.workspaceTarget()
        v4Call(
            "restartAutomation",
            RpcValue.Obj(buildJsonObject {
                put("workspacePath", JsonPrimitive(workspacePath ?: target?.first ?: ""))
                (workspaceIdentity ?: target?.second)?.let { put("workspaceIdentity", JsonPrimitive(it)) }
                put("automationId", JsonPrimitive(automationId))
            }),
        )
    }

    suspend fun commandsList(workspacePath: String?, workspaceIdentity: String?): JsonObject {
        val target = host.workspaceTarget()
        return when (val raw = channelCall("commands", "list", RpcValue.Arr(listOf(RpcValue.Obj(buildJsonObject {
            put("workspacePath", JsonPrimitive(workspacePath ?: target?.first ?: ""))
            (workspaceIdentity ?: target?.second)?.let { put("workspaceIdentity", JsonPrimitive(it)) }
        }))), timeouts.v4CallTimeoutMs)) {
            is RpcValue.Obj -> raw.json as JsonObject
            is RpcValue.Arr -> buildJsonObject { put("commands", JsonArray(raw.items.map { (it as? RpcValue.Obj)?.json as? JsonObject ?: JsonObject(emptyMap()) })) }
            else -> throw TransportFailure(ErrorMapping.protocolFault("commands.list result not an object"))
        }
    }

    private fun isMethodNotFound(e: TransportFailure): Boolean {
        val d = e.error.developerDiagnostic
        return d.contains("Method not found", ignoreCase = true) ||
            d.contains("unknownMethod", ignoreCase = true) ||
            d.contains("unknownChannel", ignoreCase = true)
    }

    suspend fun botsList(): JsonObject {
        // F-VC56-D (Desktop 3.18.1): the host exposes `bots.listBots()` returning BotConfig[].
        // Fall back to legacy `bots.list` only when the host explicitly reports Method not found.
        val raw = try {
            channelCall("bots", "listBots", RpcValue.Arr(emptyList()), timeouts.v4CallTimeoutMs)
        } catch (e: TransportFailure) {
            if (!isMethodNotFound(e)) throw e
            channelCall("bots", "list", RpcValue.Arr(emptyList()), timeouts.v4CallTimeoutMs)
        }
        return when (raw) {
            is RpcValue.Obj -> raw.json as JsonObject
            is RpcValue.Arr -> buildJsonObject {
                put("bots", JsonArray(raw.items.map { (it as? RpcValue.Obj)?.json as? JsonObject ?: JsonObject(emptyMap()) }))
            }
            else -> throw TransportFailure(ErrorMapping.protocolFault("bots.listBots result not an object"))
        }
    }

    suspend fun subagentsList(workspacePath: String?, workspaceIdentity: String?, provider: String?): JsonObject {
        val target = host.workspaceTarget()
        return when (val raw = channelCall("subagents", "list", RpcValue.Arr(listOf(RpcValue.Obj(buildJsonObject {
            put("workspacePath", JsonPrimitive(workspacePath ?: target?.first ?: ""))
            (workspaceIdentity ?: target?.second)?.let { put("workspaceIdentity", JsonPrimitive(it)) }
            provider?.let { put("provider", JsonPrimitive(it)) }
        }))), timeouts.v4CallTimeoutMs)) {
            is RpcValue.Obj -> raw.json as JsonObject
            is RpcValue.Arr -> buildJsonObject { put("agents", JsonArray(raw.items.map { (it as? RpcValue.Obj)?.json as? JsonObject ?: JsonObject(emptyMap()) })) }
            else -> throw TransportFailure(ErrorMapping.protocolFault("subagents.list result not an object"))
        }
    }

    suspend fun setThoughtLevel(workspacePath: String?, workspaceIdentity: String?, sessionId: String, thoughtLevel: String, expectedRevision: Long?): JsonObject {
        val (wp, wi) = resolveSessionWorkspace(sessionId, workspacePath, workspaceIdentity)
        val raw = v4Call("setThoughtLevel", RpcValue.Obj(buildJsonObject {
            put("workspacePath", JsonPrimitive(wp ?: ""))
            wi?.let { put("workspaceIdentity", JsonPrimitive(it)) }
            put("sessionId", JsonPrimitive(sessionId))
            put("thoughtLevel", JsonPrimitive(thoughtLevel))
            expectedRevision?.let { put("expectedRevision", JsonPrimitive(it)) }
            put("persistAsWorkspaceLastUsed", JsonPrimitive(true))
        }))
        return ((raw as? RpcValue.Obj)?.json as? kotlinx.serialization.json.JsonObject)
            ?: throw TransportFailure(ErrorMapping.protocolFault("setThoughtLevel result not an object"))
    }

    suspend fun createScratchWorkspace(name: String): JsonObject {
        val params = buildJsonObject { put("name", JsonPrimitive(name)) }
        // F-VC56-B (Desktop 3.18.1): `createScratchWorkspace` lives on the `file` channel
        // (`fileService.createScratchWorkspace({ name })`), not on `zcode-agent`.
        // Fall back to legacy `zcode-agent.createScratchWorkspace` only on Method not found.
        val raw = try {
            channelCall("file", "createScratchWorkspace", RpcValue.Arr(listOf(RpcValue.Obj(params))), timeouts.v4CallTimeoutMs)
        } catch (e: TransportFailure) {
            if (!isMethodNotFound(e)) throw e
            v4Call("createScratchWorkspace", RpcValue.Obj(params))
        }
        return ((raw as? RpcValue.Obj)?.json as? kotlinx.serialization.json.JsonObject)
            ?: throw TransportFailure(ErrorMapping.protocolFault("createScratchWorkspace result not an object"))
    }

    suspend fun projectReadTree(
        includeDeleted: Boolean = false,
        includeDeletedTasks: Boolean = false,
    ): JsonObject {
        val params = buildJsonObject {
            put("includeDeleted", JsonPrimitive(includeDeleted))
            put("includeDeletedTasks", JsonPrimitive(includeDeletedTasks))
        }
        val raw = channelCall("project", "readTree", RpcValue.Arr(listOf(RpcValue.Obj(params))), timeouts.controlRequestTimeoutMs)
        return (raw as? RpcValue.Obj)?.json as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("project.readTree result not an object"))
    }

    suspend fun projectSave(
        name: String,
        roots: List<String>,
        primaryRoot: String? = roots.firstOrNull(),
    ): JsonObject {
        val params = buildJsonObject {
            put("name", JsonPrimitive(name))
            put("defaultName", JsonPrimitive(name))
            put("roots", JsonArray(roots.map { JsonPrimitive(it) }))
            primaryRoot?.let { put("primaryRoot", JsonPrimitive(it)) }
        }
        val raw = channelCall("project", "saveProject", RpcValue.Arr(listOf(RpcValue.Obj(params))), timeouts.v4CallTimeoutMs)
        return (raw as? RpcValue.Obj)?.json as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("project.saveProject result not an object"))
    }

    suspend fun projectRename(
        projectId: String,
        name: String,
    ): JsonObject {
        val params = buildJsonObject {
            put("id", JsonPrimitive(projectId))
            put("name", JsonPrimitive(name))
        }
        val raw = channelCall("project", "saveProject", RpcValue.Arr(listOf(RpcValue.Obj(params))), timeouts.v4CallTimeoutMs)
        return (raw as? RpcValue.Obj)?.json as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("project.saveProject rename result not an object"))
    }

    suspend fun memoryListProjectMemories(): JsonObject =
        when (val raw = channelCall("memory", "listProjectMemories", RpcValue.Arr(emptyList()), timeouts.controlRequestTimeoutMs)) {
            is RpcValue.Arr -> buildJsonObject {
                put("workspaces", JsonArray(raw.items.map { (it as? RpcValue.Obj)?.json as? JsonObject ?: JsonObject(emptyMap()) }))
            }
            is RpcValue.Obj -> (raw.json as? JsonObject)
                ?: throw TransportFailure(ErrorMapping.protocolFault("memory.listProjectMemories result not an object"))
            else -> throw TransportFailure(ErrorMapping.protocolFault("memory.listProjectMemories result not a list"))
        }

    suspend fun memoryReadProjectMemoryFile(workspaceId: String, fileName: String): JsonObject {
        val params = buildJsonObject {
            put("workspaceId", JsonPrimitive(workspaceId))
            put("fileName", JsonPrimitive(fileName))
        }
        val raw = channelCall("memory", "readProjectMemoryFile", RpcValue.Arr(listOf(RpcValue.Obj(params))), timeouts.controlRequestTimeoutMs)
        return (raw as? RpcValue.Obj)?.json as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("memory.readProjectMemoryFile result not an object"))
    }

    suspend fun offPeakTaskList(): JsonObject =
        when (val raw = channelCall("off-peak-task", "list", RpcValue.Arr(emptyList()), timeouts.controlRequestTimeoutMs)) {
            is RpcValue.Arr -> buildJsonObject {
                put("tasks", JsonArray(raw.items.map { el ->
                    (el as? RpcValue.Obj)?.json as? JsonObject ?: JsonObject(emptyMap())
                }))
            }
            is RpcValue.Obj -> (raw.json as? JsonObject)?.takeIf { it["tasks"] is JsonArray }
                ?: throw TransportFailure(ErrorMapping.protocolFault("off-peak list result missing tasks"))
            else -> throw TransportFailure(ErrorMapping.protocolFault("off-peak list result not a list"))
        }

    suspend fun listPlugins(workspacePath: String?, workspaceIdentity: String?): JsonObject {
        val target = host.workspaceTarget()
        val params = buildJsonObject {
            put("workspacePath", JsonPrimitive(workspacePath ?: target?.first ?: ""))
            (workspaceIdentity ?: target?.second)?.let { put("workspaceIdentity", JsonPrimitive(it)) }
        }
        return v4CallObject("listPlugins", params)
    }

    suspend fun grantWorkspaceHookTrust(workspacePath: String?, workspaceIdentity: String?, bundleDigest: String, hookDeclarationDigest: String): JsonObject {
        val target = host.workspaceTarget()
        val params = buildJsonObject {
            put("workspacePath", JsonPrimitive(workspacePath ?: target?.first ?: ""))
            (workspaceIdentity ?: target?.second)?.let { put("workspaceIdentity", JsonPrimitive(it)) }
            put("bundleDigest", JsonPrimitive(bundleDigest))
            put("hookDeclarationDigest", JsonPrimitive(hookDeclarationDigest))
        }
        return v4CallObject("grantWorkspaceHookTrust", params)
    }

    suspend fun setPluginEnabled(workspacePath: String?, workspaceIdentity: String?, pluginId: String, enabled: Boolean): JsonObject {
        val target = host.workspaceTarget()
        val params = buildJsonObject {
            put("workspacePath", JsonPrimitive(workspacePath ?: target?.first ?: ""))
            (workspaceIdentity ?: target?.second)?.let { put("workspaceIdentity", JsonPrimitive(it)) }
            put("pluginId", JsonPrimitive(pluginId))
            put("enabled", JsonPrimitive(enabled))
        }
        return v4CallObject("setPluginEnabled", params)
    }

    suspend fun skillReferenceCatalog(
        workspacePath: String?,
        workspaceIdentity: String?,
        sessionId: String?,
    ): JsonObject {
        val target = host.workspaceTarget()
        val params = buildJsonObject {
            put("workspacePath", JsonPrimitive(workspacePath ?: target?.first ?: ""))
            (workspaceIdentity ?: target?.second)?.let { put("workspaceIdentity", JsonPrimitive(it)) }
            sessionId?.let { put("sessionId", JsonPrimitive(it)) }
        }
        return v4CallObject("getSkillReferenceCatalog", params)
    }

    suspend fun mcpServerStatuses(workspacePath: String?, workspaceIdentity: String?): JsonObject {
        val target = host.workspaceTarget()
        val params = buildJsonObject {
            put("workspacePath", JsonPrimitive(workspacePath ?: target?.first ?: ""))
            (workspaceIdentity ?: target?.second)?.let { put("workspaceIdentity", JsonPrimitive(it)) }
            put("mode", JsonPrimitive("status"))
        }
        return v4CallObject("listMcpServerStatuses", params)
    }

    // ---- pass-0 Phase 10 parity mirrors: shared no-arg service-channel read
    // (the desktop's ProxyChannel convention — promise args ARRAY-wrapped, §7;
    // same as offPeakTaskList's empty-arg shape).
    private suspend fun mirrorChannelObject(channelName: String, method: String): JsonObject =
        when (
            val raw = channelCall(channelName, method, RpcValue.Arr(emptyList()), timeouts.controlRequestTimeoutMs)
        ) {
            is RpcValue.Obj -> (raw.json as? JsonObject)
                ?: throw TransportFailure(ErrorMapping.protocolFault("$channelName.$method result not an object"))
            else -> throw TransportFailure(ErrorMapping.protocolFault("$channelName.$method result not an object"))
        }

    /** G83: `client-scenes.list` — the desktop's ONE client-scenes verb (asar QF). */
    suspend fun clientScenesList(): JsonObject = mirrorChannelObject("client-scenes", "list")

    /** G84: `output-style.listStyles` (asar createOutputStyleService). */
    suspend fun outputStyleList(): JsonObject = mirrorChannelObject("output-style", "listStyles")

    /** G84: `output-style.getActiveStyle` — `{styleId: string|null}`. */
    suspend fun outputStyleActive(): JsonObject = mirrorChannelObject("output-style", "getActiveStyle")

    /** G101: `cua-permission.getStatus` — the desktop's typed CUA health (asar gm). */
    suspend fun cuaPermissionStatus(): JsonObject = mirrorChannelObject("cua-permission", "getStatus")

    /** G98: `source-server-management.getSnapshot` — the directory snapshot (asar eS). */
    suspend fun sourceServerSnapshot(): JsonObject = mirrorChannelObject("source-server-management", "getSnapshot")

    // ---- Phase 4 coding-plan quota plane (ADR-020; v4-wire.md §13)
    // The `usage-stats` ProxyChannel (promise args ARRAY-wrapped, §7). The
    // entitlement read is the GAP-3 data source; the reset words land with
    // GAP-4 behind the typed-confirm gate (ADR-020: useCodingPlanReset is the
    // plane's ONE destructive-adjacent word).

    suspend fun codingPlanUsageSnapshot(
        range: String,
        timeZone: String?,
        preferredProviderId: String? = null,
        accountAccess: JsonObject? = null,
    ): JsonObject =
        usageStatsObject(
            "getCodingPlanUsageSnapshot",
            buildJsonObject {
                put("range", JsonPrimitive(range))
                timeZone?.let { put("timeZone", JsonPrimitive(it)) }
                preferredProviderId?.let { put("preferredProviderId", JsonPrimitive(it)) }
                accountAccess?.let { put("accountAccess", it) }
            },
        )

    suspend fun usageEntitlementSnapshot(request: JsonObject = JsonObject(emptyMap())): JsonObject =
        when (
            val raw = channelCall(
                "usage-stats", "getEntitlementSnapshot",
                RpcValue.Arr(listOf(RpcValue.Obj(request))),
                timeouts.controlRequestTimeoutMs,
            )
        ) {
            is RpcValue.Obj -> (raw.json as? JsonObject)
                ?: throw TransportFailure(ErrorMapping.protocolFault("getEntitlementSnapshot result not an object"))
            else -> throw TransportFailure(ErrorMapping.protocolFault("getEntitlementSnapshot result not an object"))
        }

    /** Shared scope-request shape for the reset words (coding-plan-reset.ts). */
    private fun resetScopeParams(preferredProviderId: String, accountAccess: JsonObject): JsonObject =
        buildJsonObject {
            put("preferredProviderId", JsonPrimitive(preferredProviderId))
            put("accountAccess", accountAccess)
        }

    private suspend fun usageStatsObject(method: String, request: JsonObject): JsonObject =
        when (
            val raw = channelCall(
                "usage-stats", method, RpcValue.Arr(listOf(RpcValue.Obj(request))),
                timeouts.controlRequestTimeoutMs,
            )
        ) {
            is RpcValue.Obj -> (raw.json as? JsonObject)
                ?: throw TransportFailure(ErrorMapping.protocolFault("$method result not an object"))
            else -> throw TransportFailure(ErrorMapping.protocolFault("$method result not an object"))
        }

    suspend fun codingPlanResetStatus(preferredProviderId: String, accountAccess: JsonObject): JsonObject =
        usageStatsObject("getCodingPlanResetStatus", resetScopeParams(preferredProviderId, accountAccess))

    suspend fun codingPlanResetOpportunity(
        preferredProviderId: String,
        accountAccess: JsonObject,
        idempotencyKey: String,
    ): JsonObject = usageStatsObject(
        "requestCodingPlanResetOpportunity",
        buildJsonObject {
            resetScopeParams(preferredProviderId, accountAccess).forEach { (k, v) -> put(k, v) }
            put("idempotencyKey", JsonPrimitive(idempotencyKey))
        },
    )

    suspend fun codingPlanResetUse(
        preferredProviderId: String,
        accountAccess: JsonObject,
        idempotencyKey: String,
        resetType: String,
    ): JsonObject = usageStatsObject(
        "useCodingPlanReset",
        buildJsonObject {
            resetScopeParams(preferredProviderId, accountAccess).forEach { (k, v) -> put(k, v) }
            put("idempotencyKey", JsonPrimitive(idempotencyKey))
            put("resetType", JsonPrimitive(resetType))
        },
    )

    suspend fun codingPlanResetHistoryRead(preferredProviderId: String, accountAccess: JsonObject) {
        // Promise<void> on the desktop — the reply is deliberately unexamined.
        channelCall(
            "usage-stats", "markCodingPlanResetHistoryRead",
            RpcValue.Arr(listOf(RpcValue.Obj(resetScopeParams(preferredProviderId, accountAccess)))),
            timeouts.controlRequestTimeoutMs,
        )
    }

    // ---- ADR-021 git write tier (channel `git`; the workspace target is the resolved one)
    private suspend fun gitWrite(method: String, params: JsonObject): JsonObject =
        when (val raw = channelCall("git", method, RpcValue.Arr(listOf(RpcValue.Obj(params))), 60_000)) {
            is RpcValue.Obj -> raw.json as? JsonObject ?: JsonObject(emptyMap())
            is RpcValue.Undefined, null -> JsonObject(emptyMap())
            else -> throw TransportFailure(ErrorMapping.protocolFault("git.$method result not an object"))
        }

    suspend fun gitStagePaths(workspacePath: String, paths: List<String>) {
        gitWrite("stagePaths", buildJsonObject {
            put("workspacePath", JsonPrimitive(workspacePath)); put("paths", JsonArray(paths.map { JsonPrimitive(it) }))
        })
    }

    suspend fun gitUnstagePaths(workspacePath: String, paths: List<String>) {
        gitWrite("unstagePaths", buildJsonObject {
            put("workspacePath", JsonPrimitive(workspacePath)); put("paths", JsonArray(paths.map { JsonPrimitive(it) }))
        })
    }

    suspend fun gitDiscardPaths(workspacePath: String, paths: List<String>, staged: Boolean) {
        gitWrite("discardPaths", buildJsonObject {
            put("workspacePath", JsonPrimitive(workspacePath)); put("paths", JsonArray(paths.map { JsonPrimitive(it) }))
            put("staged", JsonPrimitive(staged))
        })
    }

    suspend fun gitCommit(workspacePath: String, message: String, paths: List<String>?, stagedOnly: Boolean): JsonObject =
        gitWrite("commit", buildJsonObject {
            put("workspacePath", JsonPrimitive(workspacePath)); put("message", JsonPrimitive(message))
            paths?.let { put("paths", JsonArray(it.map { p -> JsonPrimitive(p) })) }
            put("stagedOnly", JsonPrimitive(stagedOnly))
        })

    suspend fun gitGenerateCommitMessage(workspacePath: String, includeUnstaged: Boolean): JsonObject =
        gitWrite("generateCommitMessage", buildJsonObject {
            put("workspacePath", JsonPrimitive(workspacePath)); put("includeUnstaged", JsonPrimitive(includeUnstaged))
        })

    suspend fun gitPush(workspacePath: String): JsonObject =
        gitWrite("push", buildJsonObject { put("workspacePath", JsonPrimitive(workspacePath)) })

    suspend fun gitSwitchBranch(workspacePath: String, targetBranchName: String): JsonObject =
        gitWrite("switchBranch", buildJsonObject {
            put("workspacePath", JsonPrimitive(workspacePath)); put("targetBranchName", JsonPrimitive(targetBranchName))
        })

    suspend fun gitCreateBranchAndSwitch(workspacePath: String, branchName: String, startPoint: String?): JsonObject =
        gitWrite("createBranchAndSwitch", buildJsonObject {
            put("workspacePath", JsonPrimitive(workspacePath)); put("branchName", JsonPrimitive(branchName))
            startPoint?.let { put("startPoint", JsonPrimitive(it)) }
        })

    suspend fun gitLocalBranches(workspacePath: String): JsonObject =
        when (val raw = channelCall("git", "getLocalBranches", RpcValue.Arr(listOf(RpcValue.Obj(buildJsonObject { put("workspacePath", JsonPrimitive(workspacePath)) }))), 30_000)) {
            is RpcValue.Obj -> raw.json as? JsonObject ?: JsonObject(emptyMap())
            else -> throw TransportFailure(ErrorMapping.protocolFault("git.getLocalBranches result not an object"))
        }

    suspend fun gitIdentity(workspacePath: String): JsonObject =
        when (val raw = channelCall("git", "getIdentity", RpcValue.Arr(listOf(RpcValue.Obj(buildJsonObject { put("workspacePath", JsonPrimitive(workspacePath)) }))), 30_000)) {
            is RpcValue.Obj -> raw.json as? JsonObject ?: JsonObject(emptyMap())
            else -> throw TransportFailure(ErrorMapping.protocolFault("git.getIdentity result not an object"))
        }

    // ---- terminal (view-only: create/dispose/data/exit ONLY — INV-9, phase9-channels.md §1)

    suspend fun terminalCreate(cols: Int, rows: Int, cwd: String?): JsonObject {
        val params = buildJsonObject {
            put("cols", JsonPrimitive(cols))
            put("rows", JsonPrimitive(rows))
            cwd?.let { put("cwd", JsonPrimitive(it)) }
        }
        val raw = channelCall("terminal", "create", RpcValue.Arr(listOf(RpcValue.Obj(params))), timeouts.authTimeoutMs)
        return (raw as? RpcValue.Obj)?.json as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("terminal.create result not an object"))
    }

    suspend fun terminalWrite(id: String, data: String) {
        channelCall("terminal", "write", RpcValue.Arr(listOf(RpcValue.Obj(buildJsonObject {
            put("id", JsonPrimitive(id)); put("data", JsonPrimitive(data))
        }))), 30_000)
    }

    suspend fun terminalResize(id: String, cols: Int, rows: Int) {
        channelCall("terminal", "resize", RpcValue.Arr(listOf(RpcValue.Obj(buildJsonObject {
            put("id", JsonPrimitive(id)); put("cols", JsonPrimitive(cols)); put("rows", JsonPrimitive(rows))
        }))), 30_000)
    }

    suspend fun terminalDispose(id: String) {
        channelCall("terminal", "dispose", RpcValue.Arr(listOf(RpcValue.Obj(buildJsonObject {
            put("id", JsonPrimitive(id))
        }))), timeouts.controlRequestTimeoutMs)
    }

    /** Dynamic event listen (`onDynamicData(id)`) — arg passed RAW (proxy-channel.ts:127). */
    fun terminalListenData(id: String, handler: (String) -> Unit): Int =
        channel.listen("terminal", "onDynamicData", RpcValue.Str(id)) { value ->
            val text = (value as? RpcValue.Str)?.value
            if (text != null) handler(text)
        }

    fun terminalListenExit(id: String, handler: (Int?) -> Unit): Int =
        channel.listen("terminal", "onDynamicExit", RpcValue.Str(id)) { value ->
            handler((value as? RpcValue.Int)?.value?.toInt())
        }

    fun disposeListener(listenerId: Int) = channel.disposeListener(listenerId)

    // ---- git (read-only subset — phase9-channels.md §2)

    private suspend fun gitCall(method: String, params: JsonObject): JsonObject {
        val raw = channelCall("git", method, RpcValue.Arr(listOf(RpcValue.Obj(params))), timeouts.controlRequestTimeoutMs)
        return (raw as? RpcValue.Obj)?.json as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("git.$method result not an object"))
    }

    suspend fun gitRepositorySummary(workspacePath: String): JsonObject =
        gitCall("getRepositorySummary", buildJsonObject { put("workspacePath", JsonPrimitive(workspacePath)) })

    /**
     * G53 (vc52 Phase 11): `getBranchComparison {workspacePath}` — the desktop's
     * base/head + per-file change comparison (byte-verified asar `12a2fc93…`:
     * `{baseRef, headRef, comparisonLabel, changes: [{path, originalPath?, kind,
     * added, removed}]}`). Read-only.
     */
    suspend fun gitBranchComparison(workspacePath: String): JsonObject =
        gitCall("getBranchComparison", buildJsonObject { put("workspacePath", JsonPrimitive(workspacePath)) })

    /**
     * G53 plumbing: `getIgnoredPaths {workspacePath, paths[]}` → the ignored subset.
     * The desktop returns a top-level STRING ARRAY (check-ignore's stdout) —
     * normalized to {items:[…]} for the shared decoder (the getChanges pattern).
     */
    suspend fun gitIgnoredPaths(workspacePath: String, paths: List<String>): JsonObject {
        val raw = channelCall("git", "getIgnoredPaths", RpcValue.Arr(listOf(RpcValue.Obj(buildJsonObject {
            put("workspacePath", JsonPrimitive(workspacePath))
            put("paths", JsonArray(paths.map { JsonPrimitive(it) }))
        }))), timeouts.controlRequestTimeoutMs)
        return when (raw) {
            is RpcValue.Obj -> raw.json as? JsonObject
                ?: throw TransportFailure(ErrorMapping.protocolFault("git.getIgnoredPaths result not an object"))
            is RpcValue.Arr -> buildJsonObject {
                put("items", JsonArray(raw.items.mapNotNull { el -> (el as? RpcValue.Str)?.let { JsonPrimitive(it.value) } }))
            }
            else -> throw TransportFailure(ErrorMapping.protocolFault("git.getIgnoredPaths result not an object"))
        }
    }

    /** G53 plumbing: `getWorkspaceRepositoryInfo {workspacePath}` → {kind, isGitAvailable}. */
    suspend fun gitWorkspaceRepositoryInfo(workspacePath: String): JsonObject =
        gitCall("getWorkspaceRepositoryInfo", buildJsonObject { put("workspacePath", JsonPrimitive(workspacePath)) })

    suspend fun gitChanges(workspacePath: String, sourceId: String): JsonObject {
        val raw = channelCall("git", "getChanges", RpcValue.Arr(listOf(RpcValue.Obj(buildJsonObject {
            put("workspacePath", JsonPrimitive(workspacePath))
            put("sourceId", JsonPrimitive(sourceId))
        }))), timeouts.controlRequestTimeoutMs)
        return when (raw) {
            is RpcValue.Obj -> raw.json as? JsonObject
                ?: throw TransportFailure(ErrorMapping.protocolFault("git.getChanges result not an object"))
            is RpcValue.Arr -> buildJsonObject {
                // getChanges returns a top-level ARRAY (GitFileChange[]) — normalize to
                // {items:[…]} for the shared decoder.
                put("items", JsonArray(raw.items.map { el ->
                    (el as? RpcValue.Obj)?.json as? JsonObject ?: JsonObject(emptyMap())
                }))
            }
            else -> throw TransportFailure(ErrorMapping.protocolFault("git.getChanges result not an object"))
        }
    }

    suspend fun gitDiff(workspacePath: String, path: String, staged: Boolean?): JsonObject =
        gitCall("getDiff", buildJsonObject {
            put("workspacePath", JsonPrimitive(workspacePath))
            put("path", JsonPrimitive(path))
            staged?.let { put("staged", JsonPrimitive(staged)) }
        })

    suspend fun gitCommitGraph(workspacePath: String, maxCount: Int, skip: Int): JsonObject =
        gitCall("getCommitGraph", buildJsonObject {
            put("workspacePath", JsonPrimitive(workspacePath))
            put("maxCount", JsonPrimitive(maxCount))
            put("skip", JsonPrimitive(skip))
        })

    // ---- file (read-only subset — phase9-channels.md §3)

    private suspend fun fileCall(method: String, params: JsonObject, timeoutMs: Long): RpcValue =
        channelCall("file", method, RpcValue.Arr(listOf(RpcValue.Obj(params))), timeoutMs)

    suspend fun fileReaddir(path: String, includeHidden: Boolean): RpcValue =
        fileCall("readdir", buildJsonObject {
            put("path", JsonPrimitive(path))
            put("includeHidden", JsonPrimitive(includeHidden))
        }, timeouts.controlRequestTimeoutMs)

    suspend fun fileStat(path: String): JsonObject {
        val raw = fileCall("stat", buildJsonObject { put("path", JsonPrimitive(path)) }, timeouts.controlRequestTimeoutMs)
        return (raw as? RpcValue.Obj)?.json as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("file.stat result not an object"))
    }

    suspend fun fileReadText(path: String, offset: Long?, length: Long?): JsonObject {
        val raw = fileCall("readTextFile", buildJsonObject {
            put("path", JsonPrimitive(path))
            offset?.let { put("offset", JsonPrimitive(it)) }
            length?.let { put("length", JsonPrimitive(it)) }
        }, timeouts.controlRequestTimeoutMs)
        return (raw as? RpcValue.Obj)?.json as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("file.readTextFile result not an object"))
    }

    /** Raw byte range (top-level binary fast path — protocol.ts readFileRange comment). */
    suspend fun fileReadBytes(path: String, offset: Long, length: Long): ByteArray {
        val raw = fileCall("readFileRange", buildJsonObject {
            put("path", JsonPrimitive(path)); put("offset", JsonPrimitive(offset)); put("length", JsonPrimitive(length))
        }, timeouts.controlRequestTimeoutMs)
        return when (raw) {
            is RpcValue.Buf -> raw.bytes
            is RpcValue.Str -> raw.value.toByteArray(Charsets.ISO_8859_1)
            else -> throw TransportFailure(ErrorMapping.protocolFault("file.readFileRange result not binary"))
        }
    }

    suspend fun fileBinaryPreview(path: String, maxBytes: Long?): JsonObject {
        val raw = fileCall("readBinaryPreview", buildJsonObject {
            put("path", JsonPrimitive(path))
            maxBytes?.let { put("maxBytes", JsonPrimitive(maxBytes)) }
        }, timeouts.controlRequestTimeoutMs)
        return (raw as? RpcValue.Obj)?.json as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("file.readBinaryPreview result not an object"))
    }

    suspend fun fileSearch(rootPath: String, workspaceIdentity: String?, query: String, limit: Int, refresh: Boolean = false): RpcValue =
        fileCall("searchWorkspaceFiles", buildJsonObject {
            put("rootPath", JsonPrimitive(rootPath))
            workspaceIdentity?.let { put("workspaceIdentity", JsonPrimitive(it)) }
            put("query", JsonPrimitive(query))
            put("limit", JsonPrimitive(limit))
            // GAP-21-A: the desktop's refresh:true miss-retry (host cache invalidation).
            if (refresh) put("refresh", JsonPrimitive(true))
        }, timeouts.controlRequestTimeoutMs)

    // ---- model-selection (read-only view for the §19.5 picker — phase9-channels.md §4)

    suspend fun modelSelectionView(): JsonObject {
        val raw = channelCall("model-selection", "getView", RpcValue.Arr(emptyList()), timeouts.controlRequestTimeoutMs)
        return (raw as? RpcValue.Obj)?.json as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("model-selection.getView result not an object"))
    }

    // ---- C7 (Phase 3C): task-plane tool-output slice — phase3c notes; the shipped
    // facade answers null (stub), which maps to a null result (fallback path).

    suspend fun taskSnapshotToolCallsSlice(
        taskId: String,
        toolCallIds: List<String>,
        workspacePath: String? = null,
        workspaceIdentity: String? = null,
    ): JsonObject? {
        val (wp, wi) = resolveSessionWorkspace(taskId, workspacePath, workspaceIdentity)
        val params = buildJsonObject {
            put("taskId", JsonPrimitive(taskId))
            put("workspacePath", JsonPrimitive(wp ?: ""))
            wi?.let { put("workspaceIdentity", JsonPrimitive(it)) }
            put("toolCallIds", JsonArray(toolCallIds.map { JsonPrimitive(it) }))
        }
        return when (val raw = v4Call("getTaskSnapshotToolCallsSlice", RpcValue.Obj(params))) {
            is RpcValue.Obj -> raw.json as? JsonObject
            else -> null
        }
    }

    /**
     * G60 (vc52 Phase 12): the per-task token usage (`getTaskTokenUsage`, the
     * `v4/conversation/usage` read — the per-session usage the pass-24 upgrade
     * left open). Null = the host refused/unavailable (typed fault surfaced by the
     * caller's error face, never a silent 0).
     */
    suspend fun getTaskTokenUsage(
        sessionId: String,
        workspacePath: String? = null,
        workspaceIdentity: String? = null,
    ): JsonObject? {
        val (wp, wi) = resolveSessionWorkspace(sessionId, workspacePath, workspaceIdentity)
        val params = buildJsonObject {
            put("sessionId", JsonPrimitive(sessionId))
            wp?.let { put("workspacePath", JsonPrimitive(it)) }
            wi?.let { put("workspaceIdentity", JsonPrimitive(it)) }
        }
        return when (val raw = v4Call("getTaskTokenUsage", RpcValue.Obj(params))) {
            is RpcValue.Obj -> raw.json as? JsonObject
            else -> null
        }
    }

    /** The hello's connectionId, stamped by [helloAndInitialize]. */
    @Volatile var connectionId: String? = null
        private set
}
