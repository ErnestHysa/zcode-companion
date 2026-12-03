package com.zcode.android.app.connect

import com.zcode.android.app.settings.UsagePort
import com.zcode.android.app.settings.PluginsPort
import com.zcode.android.app.settings.CodingPlanPort
import com.zcode.android.domain.model.ResetOpportunityResult
import com.zcode.android.domain.model.ResetUseResult
import com.zcode.android.domain.model.accountAccessFromProviderId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import com.zcode.android.app.settings.McpPort
import com.zcode.android.app.settings.HooksPort
import com.zcode.android.app.settings.CommandsPort
import com.zcode.android.app.settings.MemoryPort
import com.zcode.android.features.files.port.FilesPort
import com.zcode.android.app.settings.SkillsPort
import com.zcode.android.features.tasks.port.AutomationsPort
import java.util.TimeZone
import kotlinx.coroutines.CancellationException

/**
 * Phase 3 app-side viewer port bindings (INV-2/INV-6: screens see ONLY these —
 * never the transport). Thin adapters over the hub-owned viewer tool plane; the
 * §13.3 fallback semantics (channel refused / not connected → error face)
 * live HERE. READ-ONLY: none of these ports expose a write method (INV-9 —
 * the write half of these channels is Deferred scope and exists nowhere).
 */

/**
 * VC61-L4/S-03: a typed desktop verdict (a snake_case refusal like
 * `no_bigmodel_api_key`, optionally behind the `fault.` prefix) is TERMINAL for the
 * provider ladders — walking the remaining providers only produced the field's
 * signature of three refused calls inside 1.3 s. Transient shapes (IO, timeouts,
 * prose faults) still walk the ladder.
 */
internal fun isTypedRefusal(message: String?): Boolean {
    val m = message?.trim()?.removePrefix("fault.") ?: return false
    return Regex("^[a-z][a-z0-9_]*$").matches(m)
}

class DefaultUsagePort(
    private val hub: ConnectionHub,
) : UsagePort {
    override suspend fun codingPlanUsage(range: String, timeZone: String?): com.zcode.android.domain.model.CodingPlanUsageSnapshot? {
        // F-VC56-D (Desktop 3.18.1): `getCodingPlanUsageSnapshot` enforces
        // `if (!Hm(preferredProviderId)) throw "no_bigmodel_api_key"`. Try Global Z.ai
        // and China BigModel coding-plan descriptors (matching DefaultCodingPlanPort),
        // then fall back to the bare request for legacy/mock hosts.
        val tools = hub.viewerTools()
        for (providerId in listOf("account:zai-individual-coding-plan", "account:bigmodel-individual-coding-plan")) {
            val access = accountAccessFromProviderId(providerId, entitled = true)
            val snap = try {
                tools.codingPlanUsage(range, timeZone, providerId, access)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // VC61-L4: expected refusals are DEBUG facts, not silent drops.
                hub.log.debug("usageport.planUsage", "provider refused: ${e.message?.take(120)}")
                if (isTypedRefusal(e.message)) return null // terminal verdict — no ladder
                null
            }
            if (snap != null) return snap
        }
        return try {
            tools.codingPlanUsage(range, timeZone)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.debug("usageport.planUsage", "bare request refused: ${e.message?.take(120)}")
            null // the section hides (its honest-fault contract)
        }
    }

    override suspend fun appUsage(range: String): UsagePort.Result {
        // Usage is app-level, not workspace-scoped — it needs a connected transport,
        // not an active workspace (the CLI aggregates across the whole desktop).
        return try {
            // The desktop passes the CLIENT's IANA zone (useUsageStats.ts:210-213).
            UsagePort.Result(hub.viewerTools().appUsageStats(range, TimeZone.getDefault().id), null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("usageport.appUsage", "${e.javaClass.simpleName}: ${e.message?.take(120)}")
            UsagePort.Result(null, e.message ?: "usage is unavailable on this connection")
        }
    }
}

class DefaultAutomationsPort(
    private val hub: ConnectionHub,
) : AutomationsPort {
    override suspend fun lists(): AutomationsPort.Lists {
        val target = hub.activeWorkspaceTarget()
        val workspacePath = target?.first
            ?: return AutomationsPort.Lists(null, null, "no active workspace")
        // §7.11 identity key (identity ?: path) — the desktop's resolveWorkspaceKey.
        val workspaceKey = target.second?.trim()?.takeIf { it.isNotEmpty() } ?: workspacePath
        return try {
            val tools = hub.viewerTools()
            AutomationsPort.Lists(
                automations = tools.automations(workspacePath, target.second),
                offPeak = tools.offPeakTasks(workspaceKey),
                error = null,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("automationsport.lists", formatHubException(e))
            AutomationsPort.Lists(null, null, e.message ?: "automations unavailable")
        }
    }

    /** FIELD (2026-10-12): automation CRUD (zcodeAgent.ts:679-688 surface). */
    private fun writeRequest(write: AutomationsPort.AutomationWrite): kotlinx.serialization.json.JsonObject =
        automationWriteRequest(write)

    private fun workspaceTarget(): Pair<String, String?>? {
        val target = hub.activeWorkspaceTarget() ?: return null
        val path = target.first ?: return null
        return path to target.second
    }

    override suspend fun create(workspaceKey: String, write: AutomationsPort.AutomationWrite): Boolean {
        val (workspacePath, workspaceIdentity) = hub.workspaceTargetForKey(workspaceKey) ?: return false
        return try {
            hub.viewerTools().createAutomation(workspacePath, workspaceIdentity, writeRequest(write))
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("automationsport.create", formatHubException(e))
            false
        }
    }

    override suspend fun update(automationId: String, write: AutomationsPort.AutomationWrite): Boolean {
        val (workspacePath, workspaceIdentity) = workspaceTarget() ?: return false
        return try {
            hub.viewerTools().updateAutomation(workspacePath, workspaceIdentity, automationId, writeRequest(write))
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("automationsport.update", "${e.javaClass.simpleName}: ${e.message?.take(140)}")
            false
        }
    }

    override suspend fun delete(automationId: String): Boolean {
        val (workspacePath, workspaceIdentity) = workspaceTarget() ?: return false
        return try {
            hub.viewerTools().deleteAutomation(workspacePath, workspaceIdentity, automationId)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("automationsport.delete", "${e.javaClass.simpleName}: ${e.message?.take(140)}")
            false
        }
    }

    override suspend fun setEnabled(automationId: String, enabled: Boolean): Boolean {
        val (workspacePath, workspaceIdentity) = workspaceTarget() ?: return false
        return try {
            hub.viewerTools().setAutomationEnabled(workspacePath, workspaceIdentity, automationId, enabled)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("automationsport.setEnabled", "${e.javaClass.simpleName}: ${e.message?.take(140)}")
            false
        }
    }

    override suspend fun runNow(automationId: String): Boolean =
        runNowTyped(automationId) != AutomationsPort.RunNowOutcome.FAILED

    // ---------------------------------------------------------------- Phase 4B (J2 / A3.2 / B2.11)

    /** automation-types.ts: the create limit surfaces as `AUTOMATION_CREATE_LIMIT_REACHED` in the error text. */
    override suspend fun createTyped(workspaceKey: String, write: AutomationsPort.AutomationWrite): AutomationsPort.CreateOutcome {
        val (workspacePath, workspaceIdentity) = hub.workspaceTargetForKey(workspaceKey) ?: return AutomationsPort.CreateOutcome.FAILED
        return try {
            hub.viewerTools().createAutomation(workspacePath, workspaceIdentity, writeRequest(write))
            AutomationsPort.CreateOutcome.OK
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("automationsport.create", formatHubException(e))
            if (e.message?.contains(AUTOMATION_CREATE_LIMIT_ERROR_CODE) == true) AutomationsPort.CreateOutcome.LIMIT_REACHED
            else AutomationsPort.CreateOutcome.FAILED
        }
    }

    /** B2.11: `{status: queued|duplicate}` lands as a typed outcome (never fire-and-forget). */
    override suspend fun runNowTyped(automationId: String): AutomationsPort.RunNowOutcome {
        val (workspacePath, workspaceIdentity) = workspaceTarget() ?: return AutomationsPort.RunNowOutcome.FAILED
        return try {
            val result = hub.viewerTools().runAutomationNow(workspacePath, workspaceIdentity, automationId)
            when ((result["status"] as? kotlinx.serialization.json.JsonPrimitive)?.content) {
                "duplicate" -> AutomationsPort.RunNowOutcome.DUPLICATE
                else -> AutomationsPort.RunNowOutcome.QUEUED
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("automationsport.runNow", "${e.javaClass.simpleName}: ${e.message?.take(140)}")
            AutomationsPort.RunNowOutcome.FAILED
        }
    }

    override suspend fun runs(automationId: String): AutomationsPort.RunsResult {
        val (workspacePath, workspaceIdentity) = workspaceTarget()
            ?: return AutomationsPort.RunsResult(null, "no active workspace")
        return try {
            AutomationsPort.RunsResult(hub.viewerTools().automationRuns(workspacePath, workspaceIdentity, automationId), null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("automationsport.runs", "${e.javaClass.simpleName}: ${e.message?.take(140)}")
            AutomationsPort.RunsResult(null, e.message ?: "run history unavailable")
        }
    }

    override suspend fun deleteRun(runId: String): Boolean {
        val (workspacePath, workspaceIdentity) = workspaceTarget() ?: return false
        return try {
            hub.viewerTools().deleteAutomationRun(workspacePath, workspaceIdentity, runId)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("automationsport.deleteRun", "${e.javaClass.simpleName}: ${e.message?.take(140)}")
            false
        }
    }

    override suspend fun restart(automationId: String): Boolean {
        val (workspacePath, workspaceIdentity) = workspaceTarget() ?: return false
        return try {
            hub.viewerTools().restartAutomation(workspacePath, workspaceIdentity, automationId)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("automationsport.restart", "${e.javaClass.simpleName}: ${e.message?.take(140)}")
            false
        }
    }

    private companion object {
        /** automation-types.ts AUTOMATION_CREATE_LIMIT_ERROR_CODE. */
        const val AUTOMATION_CREATE_LIMIT_ERROR_CODE = "AUTOMATION_CREATE_LIMIT_REACHED"
    }
    // ---------------------------------------------------------------- Phase 5A (A3.10 as shipped)

    // ---------------------------------------------------------------- Phase 5A (L6.4): saved-workflow hub

    private suspend fun <T> hubRead(tag: String, block: suspend (com.zcode.android.data.session.AgentFacadeClient) -> T): T? = try {
        block(hub.agentFacade())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        hub.log.warn("automationsport.workflows.$tag", "${e.javaClass.simpleName}: ${e.message?.take(120)}")
        null
    }

    override suspend fun savedWorkflows(): com.zcode.android.domain.model.SavedWorkflowList? {
        val target = workspaceTarget()
        return hubRead("list") {
            com.zcode.android.domain.model.SavedWorkflowList.decode(
                it.listSavedWorkflows(workspacePath = target?.first, workspaceIdentity = target?.second),
            )
        }
    }

    override suspend fun savedWorkflowRuns(name: String?, limit: Int): List<com.zcode.android.domain.model.SavedWorkflowRun>? {
        val target = workspaceTarget()
        return hubRead("runs") {
            com.zcode.android.domain.model.SavedWorkflowRun.decodeList(
                it.listSavedWorkflowRuns(name, limit, workspacePath = target?.first, workspaceIdentity = target?.second),
            )
        }
    }

    override suspend fun savedWorkflow(name: String, scope: String?): com.zcode.android.domain.model.SavedWorkflow? {
        val target = workspaceTarget()
        return hubRead("get") { facade ->
            val obj = facade.getSavedWorkflow(name, scope, workspacePath = target?.first, workspaceIdentity = target?.second)
            val ok = (obj["ok"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: true
            if (!ok) null else com.zcode.android.domain.model.SavedWorkflow.decode(
                // FJ ok-arm carries name/path/scope + meta{description, whenToUse, args}; flatten meta for the row decoder.
                kotlinx.serialization.json.buildJsonObject {
                    obj.forEach { (k, v) -> if (k != "meta") put(k, v) }
                    (obj["meta"] as? kotlinx.serialization.json.JsonObject)?.forEach { (k, v) -> put(k, v) }
                },
            )
        }
    }

    override suspend fun pauseOffPeak(offPeakTaskId: String): Boolean = offPeak("pause") { hub.taskService().offPeakPause(offPeakTaskId) }

    override suspend fun continueOffPeak(offPeakTaskId: String): Boolean = offPeak("continue") { hub.taskService().offPeakContinue(offPeakTaskId) }

    override suspend fun cancelOffPeak(offPeakTaskId: String): Boolean = offPeak("cancel") { hub.taskService().offPeakCancel(offPeakTaskId) }

    override suspend fun createOffPeakTask(title: String, prompt: String): Boolean =
        offPeak("create") {
            val result = hub.taskService().offPeakCreate(title, prompt, hub.activeWorkspaceTarget()?.first)
            // the desktop's {ok:false} failure union degrades to the failed copy
            if ((result?.get("ok") as? kotlinx.serialization.json.JsonPrimitive)?.content == "false") {
                throw IllegalStateException("off-peak create refused: ${result["errorCategory"]}")
            }
        }

    override suspend fun deleteOffPeakTask(offPeakTaskId: String): Boolean =
        offPeak("delete") { hub.taskService().offPeakDelete(offPeakTaskId) }

    private suspend fun offPeak(tag: String, call: suspend () -> Any?): Boolean = try {
        call(); true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        hub.log.warn("automationsport.offpeak.$tag", "${e.javaClass.simpleName}: ${e.message?.take(120)}")
        false
    }

    // ---- G42-P23 (vc52 Phase 12): the management verbs over the facade ----

    private fun managementResult(raw: kotlinx.serialization.json.JsonObject?): AutomationsPort.ManagementResult? =
        raw?.let {
            AutomationsPort.ManagementResult(
                ok = (it["ok"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false,
                reason = (it["reason"] as? kotlinx.serialization.json.JsonPrimitive)?.content,
            )
        }

    override suspend fun deleteSavedWorkflow(name: String): AutomationsPort.ManagementResult? = try {
        val target = workspaceTarget()
        managementResult(hub.agentFacade().deleteSavedWorkflow(name, target?.first, target?.second))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        hub.log.warn("automationsport.wfDelete", e.message?.take(120))
        null
    }

    override suspend fun renameSavedWorkflow(name: String, newDescription: String, whenToUse: String?): AutomationsPort.ManagementResult? = try {
        val target = workspaceTarget()
        managementResult(hub.agentFacade().updateSavedWorkflowMeta(name, newDescription, whenToUse, null, target?.first, target?.second))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        hub.log.warn("automationsport.wfRename", e.message?.take(120))
        null
    }

    override suspend fun moveSavedWorkflow(
        name: String,
        targetWorkspacePath: String,
        targetWorkspaceIdentity: String?,
    ): AutomationsPort.ManagementResult? = try {
        managementResult(hub.agentFacade().moveSavedWorkflow(name, targetWorkspacePath, targetWorkspaceIdentity))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        hub.log.warn("automationsport.wfMove", e.message?.take(120))
        null
    }
}


/**
 * J2-target: the automation write request — ZCodeAutomationCreateParams / UpdateParams
 * (automation-types.ts). A CUSTOM repeat carries the authoritative `scheduleRule`
 * beside the compat `cronExpr`; plain-cron kinds carry none; `clearScheduleRule`
 * (update) sends an explicit null so a carried rule is dropped — "undefined=不修改；
 * null=恢复为普通 cron".
 */
internal fun automationWriteRequest(write: AutomationsPort.AutomationWrite): kotlinx.serialization.json.JsonObject =
    kotlinx.serialization.json.buildJsonObject {
        put("title", kotlinx.serialization.json.JsonPrimitive(write.title))
        put("prompt", kotlinx.serialization.json.JsonPrimitive(write.prompt))
        put("cronExpr", kotlinx.serialization.json.JsonPrimitive(write.schedule.cronExprOrPlaceholder()))
        write.schedule.everyMinutes?.let {
            put("relativeDelayMinutes", kotlinx.serialization.json.JsonPrimitive(it))
            put("recurring", kotlinx.serialization.json.JsonPrimitive(false))
        } ?: run {
            put("recurring", kotlinx.serialization.json.JsonPrimitive(write.recurring))
        }
        write.maxRuns?.let { put("maxRuns", kotlinx.serialization.json.JsonPrimitive(it)) }
        write.endAt?.let { put("endAt", kotlinx.serialization.json.JsonPrimitive(it)) }
        val rule = write.scheduleRule
        when {
            rule != null -> put("scheduleRule", kotlinx.serialization.json.buildJsonObject {
                put("unit", kotlinx.serialization.json.JsonPrimitive(rule.unit))
                put("interval", kotlinx.serialization.json.JsonPrimitive(rule.interval))
                put("hour", kotlinx.serialization.json.JsonPrimitive(rule.hour))
                put("minute", kotlinx.serialization.json.JsonPrimitive(rule.minute))
                put("anchorAt", kotlinx.serialization.json.JsonPrimitive(rule.anchorAt))
                put("weekdays", kotlinx.serialization.json.JsonArray(rule.weekdays.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                put("monthDays", kotlinx.serialization.json.JsonArray(rule.monthDays.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                rule.months?.let { m -> put("months", kotlinx.serialization.json.JsonArray(m.map { kotlinx.serialization.json.JsonPrimitive(it) })) }
                rule.monthlyMode?.let { put("monthlyMode", kotlinx.serialization.json.JsonPrimitive(it)) }
            })
            write.clearScheduleRule -> put("scheduleRule", kotlinx.serialization.json.JsonNull)
        }
        if (write.modelProvider != null && write.modelId != null) {
            put("modelSelection", kotlinx.serialization.json.buildJsonObject {
                put("providerId", kotlinx.serialization.json.JsonPrimitive(write.modelProvider))
                put("modelId", kotlinx.serialization.json.JsonPrimitive(write.modelId))
            })
        }
        write.mode?.let { put("mode", kotlinx.serialization.json.JsonPrimitive(it)) }
    }

class DefaultPluginsPort(
    private val hub: ConnectionHub,
) : PluginsPort {
    override suspend fun plugins(): PluginsPort.Result {
        val target = hub.activeWorkspaceTarget()
            ?: return PluginsPort.Result(null, "plugins are unavailable on this connection")
        return try {
            PluginsPort.Result(hub.viewerTools().plugins(target.first, target.second), null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("pluginsport.plugins", "${e.javaClass.simpleName}: ${e.message?.take(120)}")
            PluginsPort.Result(null, e.message ?: "plugins are unavailable on this connection")
        }
    }
}

/** G25 (vc51 Phase 4B): the subagents viewer's read leg (no provider filter — the Settings viewer is task-agnostic). */
class DefaultSubagentsPort(
    private val hub: ConnectionHub,
) : com.zcode.android.app.settings.SubagentsPort {
    override suspend fun subagents(): com.zcode.android.app.settings.SubagentsPort.Result {
        val target = hub.activeWorkspaceTarget()
            ?: return com.zcode.android.app.settings.SubagentsPort.Result(null, "subagents are unavailable on this connection")
        return try {
            com.zcode.android.app.settings.SubagentsPort.Result(
                hub.viewerTools().subagentsDetailed(target.first, target.second, null),
                null,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("subagentsport.subagents", "${e.javaClass.simpleName}: ${e.message?.take(120)}")
            com.zcode.android.app.settings.SubagentsPort.Result(null, e.message ?: "subagents are unavailable on this connection")
        }
    }
}

/** G27 (vc51 Phase 4B): the provider viewer's read leg — the picker's own view, no credential plane. */
class DefaultProvidersPort(
    private val hub: ConnectionHub,
) : com.zcode.android.app.settings.ProvidersPort {
    override suspend fun providers(): com.zcode.android.app.settings.ProvidersPort.Result = try {
        com.zcode.android.app.settings.ProvidersPort.Result(hub.phase9().modelOptions(), null)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        hub.log.warn("providersport.providers", "${e.javaClass.simpleName}: ${e.message?.take(120)}")
        com.zcode.android.app.settings.ProvidersPort.Result(null, e.message ?: "providers are unavailable on this connection")
    }
}

/** G30 (vc51 Phase 4B): the bots viewer's read leg (INV-9 seed; honest fault on hosts without the RPC). */
class DefaultBotsPort(
    private val hub: ConnectionHub,
) : com.zcode.android.app.settings.BotsPort {
    override suspend fun bots(): com.zcode.android.app.settings.BotsPort.Result = try {
        com.zcode.android.app.settings.BotsPort.Result(hub.viewerTools().bots(), null)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        hub.log.warn("botsport.bots", "${e.javaClass.simpleName}: ${e.message?.take(120)}")
        com.zcode.android.app.settings.BotsPort.Result(null, e.message ?: "bots are unavailable on this connection")
    }
}

class DefaultSkillsPort(
    private val hub: ConnectionHub,
) : SkillsPort {
    override suspend fun catalog(): SkillsPort.Result {
        val target = hub.activeWorkspaceTarget()
            ?: return SkillsPort.Result(null, "the skills catalog is unavailable on this connection")
        return try {
            SkillsPort.Result(hub.viewerTools().skillCatalog(target.first, target.second), null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("skillsport.catalog", "${e.javaClass.simpleName}: ${e.message?.take(120)}")
            SkillsPort.Result(null, e.message ?: "the skills catalog is unavailable on this connection")
        }
    }
}

/**
 * The desktop usage-summary's request shape, verbatim keys
 * (WorkspaceSidebarFooterUsageSummary.tsx: includeSubscription +
 * preferredProviderId + the static zhipu-account descriptor +
 * requirePreferredProvider/allowDisabledPreferredProvider + allowEnvApiKey:false).
 * Without these the service resolves nothing and answers
 * unavailableReason="not_configured" — the "no account connected" face
 * (live-verified 2026-10-09; fixture entitlement-live-zai-coding-plan).
 */
internal fun codingPlanEntitlementRequest(providerId: String): JsonObject {
    val access = accountAccessFromProviderId(providerId, entitled = true)
        ?: return JsonObject(emptyMap())
    return buildJsonObject {
        put("includeSubscription", JsonPrimitive(true))
        put("preferredProviderId", JsonPrimitive(providerId))
        put("accountAccess", access)
        put("allowDisabledPreferredProvider", JsonPrimitive(true))
        put("requirePreferredProvider", JsonPrimitive(true))
        put("allowEnvApiKey", JsonPrimitive(false))
    }
}

class DefaultCodingPlanPort(
    private val hub: ConnectionHub,
) : CodingPlanPort {
    override suspend fun entitlement(): CodingPlanPort.Snapshot {
        // Quota is app-level (the account lives on the desktop), not workspace-scoped.
        // The desktop's own usage summary (WorkspaceSidebarFooterUsageSummary.tsx)
        // addresses the builtin coding-plan provider DIRECTLY: preferredProviderId +
        // the static zhipu-account descriptor + requirePreferredProvider — without
        // them the service resolves nothing and answers not_configured (the
        // "no account connected" face; live-verified 2026-10-09).
        val zai = try {
            CodingPlanPort.Snapshot(
                hub.viewerTools().entitlement(codingPlanEntitlementRequest("account:zai-individual-coding-plan")),
                null,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.debug("codingplanport.entitlement", "${e.javaClass.simpleName}: ${e.message?.take(120)}")
            CodingPlanPort.Snapshot(null, e.message ?: "the coding-plan quota is unavailable on this connection")
        }
        val zaiDead = zai.entitlement == null ||
            zai.entitlement.limits.isEmpty() && zai.entitlement.remainingCount == null
        if (!zaiDead) return zai
        // VC61-L4/S-03: a typed verdict on the first provider is terminal — no twin.
        if (zai.entitlement == null && isTypedRefusal(zai.error)) return zai
        // bigmodel twin (the desktop footer queries both families and shows the
        // one that answers).
        return try {
            val bigmodel = CodingPlanPort.Snapshot(
                hub.viewerTools().entitlement(codingPlanEntitlementRequest("account:bigmodel-individual-coding-plan")),
                null,
            )
            if (bigmodel.entitlement != null &&
                (bigmodel.entitlement.limits.isNotEmpty() || bigmodel.entitlement.remainingCount != null)
            ) {
                bigmodel
            } else {
                zai
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            zai
        }
    }



    /** The reset surface exists ONLY for a derivable builtin provider id —
     *  the ADR-020 rule: unknown ids derive NOTHING (never guessed). */
    private fun access(providerId: String, entitled: Boolean) =
        accountAccessFromProviderId(providerId, entitled)

    override suspend fun resetStatus(providerId: String, entitled: Boolean): CodingPlanPort.ResetStatusResult {
        val access = access(providerId, entitled)
            ?: return CodingPlanPort.ResetStatusResult(null, "no coding-plan provider")
        return try {
            CodingPlanPort.ResetStatusResult(hub.viewerTools().resetStatus(providerId, access), null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CodingPlanPort.ResetStatusResult(null, e.message ?: "reset status unavailable")
        }
    }

    override suspend fun requestOpportunity(
        providerId: String,
        entitled: Boolean,
        idempotencyKey: String,
    ): ResetOpportunityResult? {
        val access = access(providerId, entitled) ?: return null
        return try {
            hub.viewerTools().resetOpportunity(providerId, access, idempotencyKey)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // grant evaluation failures are non-fatal (desktop parity: log + skip)
            hub.log.warn("codingplanport.opportunity", "${e.javaClass.simpleName}: ${e.message?.take(120)}")
            null
        }
    }

    override suspend fun useReset(
        providerId: String,
        entitled: Boolean,
        idempotencyKey: String,
        resetType: String,
    ): ResetUseResult {
        val access = access(providerId, entitled)
            ?: throw IllegalStateException("no coding-plan provider")
        // Errors PROPAGATE — the section surfaces the honest failure face.
        return hub.viewerTools().useReset(providerId, access, idempotencyKey, resetType)
    }

    override suspend fun markHistoryRead(providerId: String, entitled: Boolean) {
        val access = access(providerId, entitled) ?: return
        runCatching { hub.viewerTools().markResetHistoryRead(providerId, access) }
    }
}

class DefaultMcpPort(
    private val hub: ConnectionHub,
) : McpPort {
    override suspend fun statuses(): McpPort.Result {
        val target = hub.activeWorkspaceTarget()
            ?: return McpPort.Result(null, "MCP server statuses are unavailable on this connection")
        return try {
            McpPort.Result(hub.viewerTools().mcpStatuses(target.first, target.second), null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("mcpport.statuses", "${e.javaClass.simpleName}: ${e.message?.take(120)}")
            McpPort.Result(null, e.message ?: "MCP server statuses are unavailable on this connection")
        }
    }
}

/** G71 (vc52 Phase 12): the retained hook reviews + the re-request verb. */
class DefaultHooksPort(
    private val hub: ConnectionHub,
) : HooksPort {
    override suspend fun reviews(): List<HooksPort.Entry> = hub.hookReviewsSnapshot()
        .map { (taskId, review) -> HooksPort.Entry(taskId, review) }

    override suspend fun refresh(taskId: String): Boolean? = hub.requestHookReview(taskId)
}

/** G74 (vc52 Phase 12): the read-only custom-command list (commands.list). */
class DefaultCommandsPort(
    private val hub: ConnectionHub,
) : CommandsPort {
    override suspend fun commands(): CommandsPort.Result {
        val target = hub.activeWorkspaceTarget()
            ?: return CommandsPort.Result(null, "custom commands are unavailable on this connection")
        return try {
            CommandsPort.Result(hub.viewerTools().slashUserCommands(target.first, target.second), null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("commandsport.commands", "${e.javaClass.simpleName}: ${e.message?.take(120)}")
            CommandsPort.Result(null, e.message ?: "custom commands are unavailable on this connection")
        }
    }
}

// ---------------------------------------------------------------- pass-0 Phase 10 parity mirrors (read-only)

/**
 * G83: the client-scenes ONE-VERB read mirror. App-level (the scenes feed is
 * the desktop account's cloud data, not workspace-scoped).
 */
class DefaultClientScenesPort(
    private val hub: ConnectionHub,
) : com.zcode.android.app.settings.ClientScenesPort {
    override suspend fun scenes(): com.zcode.android.app.settings.ClientScenesPort.Result = try {
        com.zcode.android.app.settings.ClientScenesPort.Result(hub.viewerTools().clientScenes(), null)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        hub.log.warn("scenesport.list", "${e.javaClass.simpleName}: ${e.message?.take(120)}")
        com.zcode.android.app.settings.ClientScenesPort.Result(null, e.message ?: "client scenes are unavailable on this connection")
    }
}

/** G84: the output-style read mirror (listStyles + getActiveStyle — no writes). */
class DefaultOutputStylePort(
    private val hub: ConnectionHub,
) : com.zcode.android.app.settings.OutputStylePort {
    override suspend fun styles(): com.zcode.android.app.settings.OutputStylePort.Result = try {
        com.zcode.android.app.settings.OutputStylePort.Result(hub.viewerTools().outputStyles(), null)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        hub.log.warn("styleport.styles", "${e.javaClass.simpleName}: ${e.message?.take(120)}")
        com.zcode.android.app.settings.OutputStylePort.Result(null, e.message ?: "output styles are unavailable on this connection")
    }
}

/** G101: the CUA permission-status mirror (getStatus — restartHelper stays desktop-only). */
class DefaultCuaStatusPort(
    private val hub: ConnectionHub,
) : com.zcode.android.app.settings.CuaStatusPort {
    override suspend fun status(): com.zcode.android.app.settings.CuaStatusPort.Result = try {
        com.zcode.android.app.settings.CuaStatusPort.Result(hub.viewerTools().cuaPermissionStatus(), null)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        hub.log.warn("cuastatusport.status", "${e.javaClass.simpleName}: ${e.message?.take(120)}")
        com.zcode.android.app.settings.CuaStatusPort.Result(null, e.message ?: "the CUA status is unavailable on this connection")
    }
}

/** G98: the source-server directory mirror (getSnapshot — authoring stays desktop-side). */
class DefaultSourceServersPort(
    private val hub: ConnectionHub,
) : com.zcode.android.app.settings.SourceServersPort {
    override suspend fun servers(): com.zcode.android.app.settings.SourceServersPort.Result = try {
        com.zcode.android.app.settings.SourceServersPort.Result(hub.viewerTools().sourceServers(), null)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        hub.log.warn("srcsrvport.snapshot", "${e.javaClass.simpleName}: ${e.message?.take(120)}")
        com.zcode.android.app.settings.SourceServersPort.Result(null, e.message ?: "source servers are unavailable on this connection")
    }
}

/**
 * G75 (vc52 Phase 12): the workspace-memory reader over the `file` channel (readdir
 * + readTextFile, raw paths — the only transport the desktop offers for the memory
 * tree; fresh asar 4a6080ed… has NO memory wire verbs, its own viewer reads local
 * node:fs). The root is derived from the ACTIVE workspace path's first segment
 * (the desktop home) + `.zcode/cli/memories/projects` — the desktop's own
 * getProjectMemoriesRoot layout; per-workspace memories live in `<dir>/memory/`.
 */
class DefaultMemoryPort(
    private val hub: ConnectionHub,
    private val filesPort: FilesPort,
) : MemoryPort {

    /**
     * Maps listed file paths to `(workspaceId, fileName)` when loaded through Desktop
     * 3.18.1's native `memory` channel (`memory.listProjectMemories` / `readProjectMemoryFile`).
     */
    private val channelRefByPath = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()

    private fun workspacePath(): String? {
        hub.activeWorkspaceTarget()?.first?.takeIf { it.isNotEmpty() }?.let { return it }
        return hub.workspaces.value.firstOrNull()?.path?.takeIf { it.isNotEmpty() }
    }

    private fun projectsRoot(): String? {
        val ws = workspacePath() ?: return null
        val home = deriveHomeDirectory(ws) ?: return null
        return "$home/.zcode/cli/memories/projects"
    }

    override suspend fun snapshot(): MemoryPort.Snapshot {
        // F-VC56-D (Desktop 3.18.1): prefer the real exposed `memory` channel
        // (`memory.listProjectMemories`) — works regardless of active workspace path
        // and never suffers from `$HOME` guessing bugs on `.zcode/workspace/<uuid>`.
        try {
            val raw = hub.viewerTools().memoryListProjectMemories()
            val arr = raw["workspaces"] as? kotlinx.serialization.json.JsonArray
            if (arr != null) {
                val out = ArrayList<MemoryPort.WorkspaceMemories>()
                channelRefByPath.clear()
                for (el in arr.take(MAX_WORKSPACES)) {
                    val o = el as? JsonObject ?: continue
                    val id = (o["id"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() } ?: continue
                    val label = (o["label"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() } ?: id
                    val files = (o["files"] as? kotlinx.serialization.json.JsonArray)
                        ?.mapNotNull { fe ->
                            val fo = fe as? JsonObject ?: return@mapNotNull null
                            val name = (fo["name"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
                                ?: return@mapNotNull null
                            val path = (fo["path"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
                                ?: "$id/$name"
                            val size = (fo["size"] as? JsonPrimitive)?.content?.toLongOrNull()
                            channelRefByPath[path] = id to name
                            MemoryPort.MemoryFile(path = path, name = name, sizeBytes = size)
                        }
                        ?.take(MAX_FILES_PER_WORKSPACE)
                        ?: emptyList()
                    out += MemoryPort.WorkspaceMemories(
                        dir = id,
                        label = label,
                        files = files,
                        indexMissing = files.none { it.name == "MEMORY.md" },
                    )
                }
                return MemoryPort.Snapshot(out, null)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.debug("memoryport.channelFallback", "${e.javaClass.simpleName}: ${e.message?.take(100)}")
        }

        // Fallback for older hosts (<3.18) without `memory.listProjectMemories`.
        val root = projectsRoot()
            ?: return MemoryPort.Snapshot(null, "memory is unavailable without an active workspace")
        val dirs = filesPort.list(root)
        dirs.error?.let { return MemoryPort.Snapshot(null, it) }
        val out = ArrayList<MemoryPort.WorkspaceMemories>()
        for (dir in dirs.entries.orEmpty().filter { it.isDirectory }.take(MAX_WORKSPACES)) {
            val listing = filesPort.list(dir.path + "/memory")
            val entries = listing.entries.orEmpty().filter { !it.isDirectory }
            out += MemoryPort.WorkspaceMemories(
                dir = dir.path,
                label = dir.path.substringAfterLast('/'),
                files = entries.take(MAX_FILES_PER_WORKSPACE).map { e ->
                    MemoryPort.MemoryFile(e.path, e.path.substringAfterLast('/'), null)
                },
                indexMissing = entries.none { it.path.substringAfterLast('/') == "MEMORY.md" },
            )
        }
        return MemoryPort.Snapshot(out.sortedBy { it.label }, null)
    }

    override suspend fun readText(path: String): MemoryPort.TextPage {
        val ref = channelRefByPath[path]
        if (ref != null) {
            try {
                val obj = hub.viewerTools().memoryReadProjectMemoryFile(ref.first, ref.second)
                val content = (obj["content"] as? JsonPrimitive)?.content ?: ""
                val bytes = content.toByteArray(Charsets.UTF_8).size.toLong()
                return MemoryPort.TextPage(content = content, totalBytes = bytes, truncated = false, error = null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: "unreadable"
                val tooLarge = msg.contains("5 MiB", ignoreCase = true) || msg.contains("preview limit", ignoreCase = true)
                if (tooLarge) {
                    return MemoryPort.TextPage(content = "", totalBytes = MemoryPort.MAX_PREVIEW_BYTES, truncated = true, error = null)
                }
                hub.log.warn("memoryport.readChannel", "${e.javaClass.simpleName}: ${msg.take(120)}")
                return MemoryPort.TextPage(content = null, totalBytes = null, truncated = false, error = msg)
            }
        }
        val page = filesPort.readText(path, 0L, MemoryPort.MAX_PREVIEW_BYTES)
        val slice = page.slice
        return MemoryPort.TextPage(slice?.content, slice?.totalBytes, slice?.truncated ?: false, page.error)
    }

    internal companion object {
        /** Bounded fetches (INV-5): the viewer never walks unbounded trees. */
        const val MAX_WORKSPACES = 20
        const val MAX_FILES_PER_WORKSPACE = 50

        /**
         * F-VC56-D: derive desktop `$HOME` accurately for legacy file-channel fallback.
         * Previously `.substringBeforeLast('/')` on `/Users/ernest/.zcode/workspace/<uuid>`
         * produced `/Users/ernest/.zcode/workspace` → ENOENT on `.../workspace/.zcode/cli/...`.
         */
        internal fun deriveHomeDirectory(workspacePath: String): String? {
            val clean = workspacePath.trimEnd('/')
            if (clean.isEmpty()) return null
            val zcodeIdx = clean.indexOf("/.zcode/")
            if (zcodeIdx > 0) return clean.substring(0, zcodeIdx)
            val segments = clean.split('/').filter { it.isNotEmpty() }
            if (clean.startsWith("/") && segments.size >= 2 && (segments[0] == "Users" || segments[0] == "home")) {
                return "/${segments[0]}/${segments[1]}"
            }
            val parent = clean.substringBeforeLast('/', missingDelimiterValue = clean)
            return parent.takeIf { it.isNotEmpty() && it != clean }
        }
    }
}
