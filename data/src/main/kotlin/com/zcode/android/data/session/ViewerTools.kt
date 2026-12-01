package com.zcode.android.data.session

import com.zcode.android.core.transport.AppTransport
import com.zcode.android.domain.model.AppUsageSnapshot
import com.zcode.android.domain.model.AutomationRow
import com.zcode.android.domain.model.McpStatuses
import com.zcode.android.domain.model.OffPeakTaskRow
import com.zcode.android.domain.model.CodingPlanResetStatus
import com.zcode.android.domain.model.CodingPlanUsageSnapshot
import com.zcode.android.domain.model.ResetOpportunityResult
import com.zcode.android.domain.model.ResetUseResult
import com.zcode.android.domain.model.UsageEntitlement
import com.zcode.android.domain.model.PluginsView
import com.zcode.android.domain.model.SkillCatalog
import com.zcode.android.domain.model.ClientScenesView
import com.zcode.android.domain.model.CuaPermissionStatus
import com.zcode.android.domain.model.OutputStylesView
import com.zcode.android.domain.model.SourceServersView
import kotlinx.serialization.json.JsonObject

/**
 * Phase 3 read-only viewer tool plane (android-native-gaps.md GAP-5…GAP-9;
 * docs/protocol/v4-wire.md §12) — the ONE place the viewer transport surfaces
 * map onto domain models (§40.2). READ-ONLY: every method here is an R-class
 * read; the write half of these channels is Deferred scope and exists nowhere
 * in this class or the transport's typed surface (INV-9). Transport failures
 * propagate as [com.zcode.android.core.transport.TransportFailure]; the port
 * layer translates them into the §13.3 hidden/disabled fallbacks.
 */
class ViewerTools(private val transport: AppTransport) {

    // ---------------------------------------------------------------- GAP-5: usage

    /**
     * `getAppUsageStats` → CLI `v4/usage/stats` (v4-wire.md §12.1). [range] is
     * "all"|"7d"|"30d" (verified enum); [timeZone] is the CLIENT's IANA zone
     * (the desktop passes Intl.DateTimeFormat().resolvedOptions().timeZone,
     * useUsageStats.ts:210-213) — null lets the host fall back to its own zone.
     */
    suspend fun appUsageStats(range: String, timeZone: String? = null): AppUsageSnapshot =
        AppUsageSnapshot.decode(transport.appUsageStats(range, timeZone))

    // ---------------------------------------------------------------- GAP-6: automations + off-peak

    /**
     * `listAutomations` (zcode-agent, workspace-target form; v4-wire.md §12.2).
     * Read-only: NO create/update/delete/enable surface exists anywhere (Deferred scope).
     */
    suspend fun automations(workspacePath: String?, workspaceIdentity: String?): List<AutomationRow> =
        AutomationRow.decodeList(transport.listAutomations(workspacePath, workspaceIdentity))

    /** FIELD (2026-10-12): automation CRUD — the phone-reachable zcodeAgent surface
     *  (createAutomation/updateAutomation/deleteAutomation/setAutomationEnabled/
     *  runAutomationNow — zcodeAgent.ts:679-688). Workspace target comes from the
     *  caller (the automations section already carries it). */
    suspend fun createAutomation(workspacePath: String?, workspaceIdentity: String?, request: kotlinx.serialization.json.JsonObject): kotlinx.serialization.json.JsonObject =
        transport.createAutomation(workspacePath, workspaceIdentity, request)

    suspend fun updateAutomation(workspacePath: String?, workspaceIdentity: String?, automationId: String, request: kotlinx.serialization.json.JsonObject): kotlinx.serialization.json.JsonObject =
        transport.updateAutomation(workspacePath, workspaceIdentity, automationId, request)

    suspend fun deleteAutomation(workspacePath: String?, workspaceIdentity: String?, automationId: String) =
        transport.deleteAutomation(workspacePath, workspaceIdentity, automationId)

    suspend fun setAutomationEnabled(workspacePath: String?, workspaceIdentity: String?, automationId: String, enabled: Boolean) =
        transport.setAutomationEnabled(workspacePath, workspaceIdentity, automationId, enabled)

    suspend fun runAutomationNow(workspacePath: String?, workspaceIdentity: String?, automationId: String): kotlinx.serialization.json.JsonObject =
        transport.runAutomationNow(workspacePath, workspaceIdentity, automationId)

    /** Phase 4B (A3.2): run history — `listAutomationRuns` (array normalized to {runs}) + delete + restart. */
    suspend fun automationRuns(workspacePath: String?, workspaceIdentity: String?, automationId: String): List<com.zcode.android.domain.model.AutomationRunRow> =
        com.zcode.android.domain.model.AutomationRunRow.decodeList(transport.listAutomationRuns(workspacePath, workspaceIdentity, automationId))

    suspend fun deleteAutomationRun(workspacePath: String?, workspaceIdentity: String?, runId: String) =
        transport.deleteAutomationRun(workspacePath, workspaceIdentity, runId)

    suspend fun restartAutomation(workspacePath: String?, workspaceIdentity: String?, automationId: String) =
        transport.restartAutomation(workspacePath, workspaceIdentity, automationId)

    /** Phase 4C (C2): the slash panel's extra sections — custom/plugin commands + subagents. */
    suspend fun slashUserCommands(workspacePath: String?, workspaceIdentity: String?): List<com.zcode.android.domain.model.SlashCatalogExtras.CommandEntry> =
        com.zcode.android.domain.model.SlashCatalogExtras.decodeCommands(transport.commandsList(workspacePath, workspaceIdentity))

    suspend fun subagents(workspacePath: String?, workspaceIdentity: String?, provider: String?): List<com.zcode.android.domain.model.SlashCatalogExtras.AgentEntry> =
        com.zcode.android.domain.model.SlashCatalogExtras.decodeAgents(transport.subagentsList(workspacePath, workspaceIdentity, provider))

    /** G25 (vc51 Phase 4B): the viewer decode — disabled agents kept, for the badges. */
    suspend fun subagentsDetailed(workspacePath: String?, workspaceIdentity: String?, provider: String?): List<com.zcode.android.domain.model.SlashCatalogExtras.AgentEntryFull> =
        com.zcode.android.domain.model.SlashCatalogExtras.decodeAgentsFull(transport.subagentsList(workspacePath, workspaceIdentity, provider))

    /** G30 (vc51 Phase 4B): the read-only bots viewer's list leg (INV-9: read only). */
    suspend fun bots(): List<com.zcode.android.domain.model.SlashCatalogExtras.BotEntry> =
        com.zcode.android.domain.model.SlashCatalogExtras.decodeBots(transport.botsList())

    /** Phase 4C (A3.4): the reasoning-effort switch (zcodeAgent.ts:705; echo-reconciled). */
    suspend fun setThoughtLevel(workspacePath: String?, workspaceIdentity: String?, sessionId: String, thoughtLevel: String, expectedRevision: Long?): kotlinx.serialization.json.JsonObject =
        transport.setThoughtLevel(workspacePath, workspaceIdentity, sessionId, thoughtLevel, expectedRevision)

    /** Phase 4C (C7): workspace file search for the composer @-mentions (paths, tolerant). */
    suspend fun searchWorkspaceFiles(workspacePath: String?, workspaceIdentity: String?, query: String, limit: Int = 20, refresh: Boolean = false): List<String> {
        val raw = transport.fileSearch(workspacePath.orEmpty(), workspaceIdentity, query, limit, refresh)
        val arr = (raw as? com.zcode.android.core.protocol.bytes.RpcSerialization.RpcValue.Arr)?.items
            ?: return emptyList()
        return arr.mapNotNull { el ->
            when (el) {
                is com.zcode.android.core.protocol.bytes.RpcSerialization.RpcValue.Obj -> ((el.json as? kotlinx.serialization.json.JsonObject)?.get("path") as? kotlinx.serialization.json.JsonPrimitive)?.content
                is com.zcode.android.core.protocol.bytes.RpcSerialization.RpcValue.Str -> el.value
                else -> null
            }
        }
    }

    /** Phase 4C (C7) + F-VC56-B: the scratch workspace — `{name}` → `{path}`; null = refused. */
    suspend fun createScratchWorkspace(name: String): String? =
        (transport.createScratchWorkspace(name)["path"] as? kotlinx.serialization.json.JsonPrimitive)?.content

    /** F-VC56-A: Desktop 3.18.1 `project.readTree` (projects + tasks). */
    suspend fun projectReadTree(
        includeDeleted: Boolean = false,
        includeDeletedTasks: Boolean = false,
    ): JsonObject = transport.projectReadTree(includeDeleted, includeDeletedTasks)

    /** F-VC56-B: Desktop 3.18.1 `project.saveProject` → saved project object (`{id, ...}`). */
    suspend fun projectSave(
        name: String,
        roots: List<String>,
        primaryRoot: String? = roots.firstOrNull(),
    ): JsonObject = transport.projectSave(name, roots, primaryRoot)

    /** F-VC58-B: Desktop 3.18.1 `project.saveProject({ id, name })` — sync rename to Desktop. */
    suspend fun projectRename(
        projectId: String,
        name: String,
    ): JsonObject = transport.projectRename(projectId, name)

    /** F-VC56-D: Desktop 3.18.1 `memory.listProjectMemories`. */
    suspend fun memoryListProjectMemories(): JsonObject = transport.memoryListProjectMemories()

    /** F-VC56-D: Desktop 3.18.1 `memory.readProjectMemoryFile`. */
    suspend fun memoryReadProjectMemoryFile(workspaceId: String, fileName: String): JsonObject =
        transport.memoryReadProjectMemoryFile(workspaceId, fileName)

    /**
     * `off-peak-task` channel `list` with the desktop's own list projection mirrored
     * CLIENT-SIDE (zcodeAgentService.ts:2666-2761): workspace filter, createdAt DESC,
     * cap 20.
     */
    suspend fun offPeakTasks(workspaceKey: String): List<OffPeakTaskRow> =
        OffPeakTaskRow.decodeList(transport.offPeakTaskList())
            .filter { it.workspaceKey == workspaceKey }
            .sortedByDescending { it.createdAt }
            .take(20)

    /**
     * G63 (vc52 Phase 13): the UNFILTERED off-peak list for the outcome notifier —
     * the desktop's own idle-time notifications are app-global (they fire for any
     * workspace's run); the phone's diff mirrors that, not the Automations
     * section's workspace-scoped view.
     */
    suspend fun offPeakTaskRowsAll(): List<OffPeakTaskRow> =
        OffPeakTaskRow.decodeList(transport.offPeakTaskList())

    // ---------------------------------------------------------------- GAP-7: plugins

    /** `listPlugins` → CLI `plugins/list` (v4-wire.md §12.3). Viewer-only — INV-9. */
    suspend fun plugins(workspacePath: String?, workspaceIdentity: String?): PluginsView =
        PluginsView.decode(transport.listPlugins(workspacePath, workspaceIdentity))

    // ---------------------------------------------------------------- GAP-8: skills

    /** `getSkillReferenceCatalog` → CLI `skills/referenceCatalog` (v4-wire.md §12.4). */
    suspend fun skillCatalog(
        workspacePath: String?,
        workspaceIdentity: String?,
        sessionId: String? = null,
    ): SkillCatalog =
        SkillCatalog.decode(transport.skillReferenceCatalog(workspacePath, workspaceIdentity, sessionId))

    // ---------------------------------------------------------------- GAP-9: mcp

    /** `listMcpServerStatuses` with `mode: "status"` (passive; v4-wire.md §12.5). */
    suspend fun mcpStatuses(workspacePath: String?, workspaceIdentity: String?): McpStatuses =
        McpStatuses.decode(transport.mcpServerStatuses(workspacePath, workspaceIdentity))

    // ---------------------------------------------------------------- pass-0 Phase 10: parity mirrors (G83/G84/G101/G98)

    /**
     * G83: `client-scenes.list` — the desktop's ONE client-scenes verb; the
     * phone consumes the draft-suggestion scene's prompts (the mirror renders
     * them read-only; the plane has no write anywhere).
     */
    suspend fun clientScenes(): ClientScenesView = ClientScenesView.decode(transport.clientScenesList())

    /**
     * G84: `output-style.listStyles` + `getActiveStyle` — the read half of the
     * desktop's outputStyleService; the styles catalog + the active id.
     */
    suspend fun outputStyles(): OutputStylesView {
        val active = try {
            (transport.outputStyleActive()["styleId"] as? kotlinx.serialization.json.JsonPrimitive)
                ?.content?.takeIf { it.isNotBlank() && it != "null" }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null // the active read degrading keeps the list render (the badge drops)
        }
        return OutputStylesView.decode(transport.outputStyleList(), active)
    }

    /** G101: `cua-permission.getStatus` — the desktop's typed CUA health (read-only). */
    suspend fun cuaPermissionStatus(): CuaPermissionStatus =
        CuaPermissionStatus.decode(transport.cuaPermissionStatus())

    /** G98: `source-server-management.getSnapshot` — the directory snapshot (read-only). */
    suspend fun sourceServers(): SourceServersView =
        SourceServersView.decode(transport.sourceServerSnapshot())

    // ---------------------------------------------------------------- GAP-3: coding-plan quota (ADR-020)

    /**
     * `usage-stats` channel `getEntitlementSnapshot` (v4-wire.md §13.1) — the
     * desktop's own quota-panel read, POLLED client-side (one read per Usage-screen
     * load + explicit refresh; ADR-020: no push channel exists). The reset words
     * land with GAP-4 behind the typed-confirm gate.
     */
    suspend fun entitlement(request: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap())): UsageEntitlement =
        UsageEntitlement.decode(transport.usageEntitlementSnapshot(request))

    /**
     * G20 (vc51) + F-VC56-D (Desktop 3.18.1): the coding-plan usage snapshot (the
     * desktop's plan charts' data source). Passes `preferredProviderId` + `accountAccess`
     * when provided (required by Desktop 3.18.1's `Hm(preferredProviderId)` guard).
     * Null = the channel refused - the section hides (its own honest-fault contract).
     */
    suspend fun codingPlanUsage(
        range: String,
        timeZone: String?,
        preferredProviderId: String? = null,
        accountAccess: JsonObject? = null,
    ): CodingPlanUsageSnapshot? = try {
        val raw = if (preferredProviderId != null || accountAccess != null) {
            transport.codingPlanUsageSnapshot(range, timeZone, preferredProviderId, accountAccess)
        } else {
            transport.codingPlanUsageSnapshot(range, timeZone)
        }
        CodingPlanUsageSnapshot.decode(raw)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    // ---------------------------------------------------------------- GAP-4: reset words (ADR-020)

    /**
     * `getCodingPlanResetStatus` (v4-wire.md §13.2). [accountAccess] is the
     * phone-DERIVED plan descriptor (domain accountAccessFromProviderId) — the
     * [accountAccessFromProviderId] null case means "no reset surface".
     */
    suspend fun resetStatus(preferredProviderId: String, accountAccess: JsonObject): CodingPlanResetStatus =
        CodingPlanResetStatus.decode(transport.codingPlanResetStatus(preferredProviderId, accountAccess))

    /** `requestCodingPlanResetOpportunity` — server-side grant evaluation. */
    suspend fun resetOpportunity(
        preferredProviderId: String,
        accountAccess: JsonObject,
        idempotencyKey: String,
    ): ResetOpportunityResult =
        ResetOpportunityResult.decode(
            transport.codingPlanResetOpportunity(preferredProviderId, accountAccess, idempotencyKey),
        )

    /**
     * `useCodingPlanReset` — the quota plane's ONLY destructive-adjacent word
     * (ADR-020/T19): consumes a server-granted reset opportunity. The UI layer
     * reaches this ONLY behind the typed-confirm dialog.
     */
    suspend fun useReset(
        preferredProviderId: String,
        accountAccess: JsonObject,
        idempotencyKey: String,
        resetType: String,
    ): ResetUseResult = ResetUseResult.decode(
        transport.codingPlanResetUse(preferredProviderId, accountAccess, idempotencyKey, resetType),
    )

    /** `markCodingPlanResetHistoryRead` — clears the desktop's unread cursor. */
    suspend fun markResetHistoryRead(preferredProviderId: String, accountAccess: JsonObject) {
        transport.codingPlanResetHistoryRead(preferredProviderId, accountAccess)
    }
}
