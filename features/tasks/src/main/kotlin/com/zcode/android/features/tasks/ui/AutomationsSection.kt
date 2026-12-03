package com.zcode.android.features.tasks.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.zcode.android.core.ui.components.LocalNotifier
import com.zcode.android.core.ui.components.ZCodeButton
import com.zcode.android.core.ui.components.ZCodeModalBottomSheet
import com.zcode.android.core.ui.components.friendlyFaultMessage
import com.zcode.android.core.ui.components.relativeTimeLabelLive
import com.zcode.android.domain.model.AutomationRow
import com.zcode.android.domain.model.AutomationRunRow
import com.zcode.android.domain.model.OffPeakTaskRow
import com.zcode.android.features.tasks.AppScopeReads
import com.zcode.android.features.tasks.R
import com.zcode.android.features.tasks.port.AutomationSchedule
import com.zcode.android.features.tasks.port.AutomationsPort
import kotlinx.coroutines.launch

/**
 * GAP-6 + FIELD (2026-10-12) + Phase 4B (J2-target, A3.2+B2.11): the Tasks-tab
 * AUTOMATIONS + OFF-PEAK section with full CRUD at the desktop's shape. The editor
 * lives in [AutomationEditorDialog]; this file owns the list, the lifecycle
 * (pause / continue / restart), the run-history sheet (list, trigger, status filter,
 * open-session-from-run, delete run) and a Run-Now that LANDS its result (busy state,
 * queued/duplicate/failed notice, double-tap guard — B2.11's fire-and-forget is gone).
 */
/**
 * VC61-T-05 correction (OffPeakLongTail regression): the failure fields carry the
 * DESKTOP's own refusal prose ("quota exhausted") which IS user-facing copy —
 * rendering it through the fault classifier erased real content into a generic
 * desktop-error line. Transport-shaped strings still classify; desktop prose renders
 * verbatim.
 */
@Composable
internal fun desktopReasonOrFriendly(raw: String?): String {
    val r = raw ?: return ""
    val lower = r.lowercase()
    val transportShaped = lower.startsWith("fault.") ||
        lower.contains("timed out") || lower.contains("timeout") ||
        lower.contains("channel closed") || lower.contains("outbound sink") ||
        lower.contains("socket") || lower.contains("disconnected") ||
        lower.contains("unreachable") || lower.contains("connection_error")
    return if (transportShaped) friendlyFaultMessage(r) else r
}

@Composable
fun AutomationsSection(
    port: AutomationsPort,
    modifier: Modifier = Modifier,
    modelPicker: @Composable (
        current: Pair<String, String>?,
        onPick: (provider: String, model: String) -> Unit,
        onDismiss: () -> Unit,
    ) -> Unit = { _, _, _ -> },
    /** A3.2: open-session-from-run (the run's back-filled sessionId). */
    onOpenTask: (taskId: String) -> Unit = {},
    /** L6.4 (Phase 5A): the saved-workflow hub — the tasks a run can target + the start sender. */
    workflowTasks: List<com.zcode.android.domain.model.Task> = emptyList(),
    onStartWorkflow: ((taskId: String, name: String, scope: String?, args: Map<String, String>) -> Unit)? = null,
    /** Connect-race: the hub's CONNECTED truth — a flip to true re-runs the load. */
    connected: Boolean = true,
    /** G42-P23 (vc52 Phase 12): the received workspaces for the hub's Move-to-project. */
    workspaces: List<com.zcode.android.domain.model.WorkspaceOption> = emptyList(),
) {
    var loading by remember { mutableStateOf(true) }
    var lists by remember { mutableStateOf<AutomationsPort.Lists?>(null) }
    val scope = rememberCoroutineScope()
    val notifier = LocalNotifier.current
    var busy by remember { mutableStateOf(false) }
    // B2.11: per-automation in-flight set — a second tap while busy is DROPPED.
    var busyIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var editing by remember { mutableStateOf<AutomationRow?>(null) }
    // VC61-L5: stable reload epoch for WorkflowsHub (bumped on mutation reloads only).
    var workflowsEpoch by remember { mutableStateOf(0) }
    var creating by remember { mutableStateOf(false) }
    // L6.2: the off-peak row awaiting its cancel confirm.
    var pendingCancel by remember { mutableStateOf<OffPeakTaskRow?>(null) }
    // G29 (vc51 Phase 4C): the create-sheet flag + the history row awaiting delete confirm.
    var showOffPeakCreate by remember { mutableStateOf(false) }
    var pendingOffPeakDelete by remember { mutableStateOf<OffPeakTaskRow?>(null) }
    var confirmDelete by remember { mutableStateOf<AutomationRow?>(null) }
    var historyFor by remember { mutableStateOf<AutomationRow?>(null) }

    val limitCopy = stringResource(R.string.automations_limit_reached)
    val createFailedCopy = stringResource(R.string.automations_create_failed)
    val queuedCopy = stringResource(R.string.automation_run_queued)
    val duplicateCopy = stringResource(R.string.automation_run_duplicate)
    val runFailedCopy = stringResource(R.string.automation_run_failed)
    val offpeakCreateFailedCopy = stringResource(R.string.offpeak_create_failed)
    val offpeakDeleteFailedCopy = stringResource(R.string.offpeak_delete_failed)


    fun workspaceKeyFor(): String = lists?.automations?.firstOrNull()?.workspaceKey ?: "active"

    suspend fun load(force: Boolean = false) {
        AppScopeReads.resetFor(port)
        // VC61-L5: instant paint from the process cache, then a background-fresh fetch;
        // a fresh-enough cache skips the wire on passive re-entry (pull-to-refresh and
        // mutation write-throughs always re-fetch via load(force = true)).
        if (!force) {
            AppScopeReads.lists?.let { cached ->
                if (AppScopeReads.listsWorkspaceKey == workspaceKeyFor()) {
                    lists = cached
                    loading = false
                    if (System.currentTimeMillis() - AppScopeReads.listsAtMs < AppScopeReads.FRESH_MS) return
                }
            }
        }
        try {
            lists = runCatching { port.lists() }.getOrElse { err ->
                AutomationsPort.Lists(null, null, err.message ?: "connection_error")
            }
            if (lists?.error == null) {
                AppScopeReads.lists = lists
                AppScopeReads.listsWorkspaceKey = workspaceKeyFor()
                AppScopeReads.listsAtMs = System.currentTimeMillis()
            }
        } finally {
            loading = false
        }
    }
    // Connect-race + F-VC57-C: do NOT fire listAutomations/off-peak RPCs while the
    // transport is disconnected/recovering (mirroring WorkflowsHub). Firing during
    // RECOVERING injected seq=1 frames ahead of bridge.open and spammed closed channels.
    LaunchedEffect(port, connected) {
        if (!connected) return@LaunchedEffect
        load(force = false)
    }

    fun refresh() {
        scope.launch { load(force = true) }
    }

    /** One guarded op per automation id: drops re-entry while in flight. */
    fun guarded(id: String, op: suspend () -> Unit) {
        if (id in busyIds) return
        busyIds = busyIds + id
        scope.launch {
            try { op() } finally { busyIds = busyIds - id }
        }
    }

    Column(
        // GAP-A14: the caller's modifier (the height cap + internal scroll) must land
        // on the root column — the old code dropped it and the cap never applied.
        modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag("automations_section"),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.automations_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onBackground,
            )
            TextButton(onClick = { creating = true }, modifier = Modifier.testTag("automations_new")) {
                Text(stringResource(R.string.automations_new))
            }
        }
        Spacer(Modifier.height(4.dp))
        when {
            loading -> com.zcode.android.core.ui.components.LoadingSkeleton(rows = 2)
            // F5 + VC61-T06: an errored channel is not a capability statement — classify it
            // and offer an inline retry affordance so a mid-call throw never wedges loading.
            lists?.error != null -> com.zcode.android.core.ui.components.AttentionStrip(
                title = friendlyFaultMessage(lists?.error),
                tone = com.zcode.android.core.ui.components.StatusTone.ERROR,
                actionLabel = stringResource(com.zcode.android.core.ui.R.string.action_retry),
                onAction = {
                    loading = true
                    refresh()
                },
                modifier = Modifier.testTag("automations_error"),
            )
            lists?.automations?.isEmpty() == true -> Text(
                stringResource(R.string.automations_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("automations_empty"),
            )
            else -> {
                val autos = lists?.automations.orEmpty()
                autos.forEachIndexed { index, automation ->
                    val id = automation.automationId
                    AutomationLine(
                        a = automation,
                        busy = id in busyIds,
                        onRunNow = {
                            guarded(id) {
                                when (port.runNowTyped(id)) {
                                    AutomationsPort.RunNowOutcome.QUEUED -> notifier.show(queuedCopy)
                                    AutomationsPort.RunNowOutcome.DUPLICATE -> notifier.show(duplicateCopy)
                                    AutomationsPort.RunNowOutcome.FAILED -> notifier.show(runFailedCopy, long = true)
                                }
                                load(force = true); workflowsEpoch++
                            }
                        },
                        onToggle = { enabled -> guarded(id) { port.setEnabled(id, enabled); load(force = true); workflowsEpoch++ } },
                        onRestart = { guarded(id) { port.restart(id); load(force = true); workflowsEpoch++ } },
                        onEdit = { editing = automation },
                        onDelete = { confirmDelete = automation },
                        onHistory = { historyFor = automation },
                    )
                    // B2.18: dividers BETWEEN rows — no dangling divider before the off-peak section.
                    if (index != autos.lastIndex) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    }
                }
            }
        }

        // L6.4: the saved-workflow hub shares the automations page (desktop pageTab.workflow).
        // F-SPAM (field 2026-10-26): the hub's load keys on `connected` like the lists
        // load — the old port-only key fired listSavedWorkflows into the dead transport
        // on every cold launch ("no outbound sink" ×4 per start).
        onStartWorkflow?.let { start ->
            WorkflowsHub(
                port = port,
                tasks = workflowTasks,
                onStartWorkflow = start,
                // VC61-L5: the hub's effect keyed on the lists INSTANCE — every load()
                // produced a fresh data class and refetched BOTH workflow RPCs (the
                // doubled per-entry calls in the field census). Key on a stable epoch
                // that only mutation reloads bump; the hub paints its own cache seed.
                reloadKey = workflowsEpoch,
                cacheKey = workspaceKeyFor(),
                connected = connected,
                workspaces = workspaces,
            )
        }
        lists?.offPeak?.let { peaks ->
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.automations_offpeak),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f),
                )
                // G29 (vc51 Phase 4C) + F-VC58-F: keep the authoring entry visible even when
                // the queue is empty so users can create their first off-peak task from Android.
                TextButton(
                    onClick = { showOffPeakCreate = true },
                    enabled = !busy,
                    modifier = Modifier.testTag("offpeak_new"),
                ) { Text(stringResource(R.string.offpeak_new)) }
            }
            // G29: ACTIVE (queued/running/paused) rows keep the monitor verbs; terminal
            // rows move under a History subheader with Delete.
            val (active, history) = peaks.partition { it.status !in OffPeakHistoryStatuses }
            active.forEachIndexed { index, task ->
                OffPeakLine(
                    task,
                    busy = task.offPeakTaskId in busyIds,
                    onPause = { guarded(task.offPeakTaskId) { port.pauseOffPeak(task.offPeakTaskId); load(force = true); workflowsEpoch++ } },
                    onContinue = { guarded(task.offPeakTaskId) { port.continueOffPeak(task.offPeakTaskId); load(force = true); workflowsEpoch++ } },
                    onCancel = { pendingCancel = task },
                )
                if (index != active.lastIndex) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                }
            }
            if (history.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    stringResource(R.string.offpeak_history),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("offpeak_history_header"),
                )
                history.forEach { task ->
                    OffPeakLine(
                        task,
                        busy = task.offPeakTaskId in busyIds,
                        onPause = null,
                        onContinue = null,
                        onCancel = null,
                        onDelete = { pendingOffPeakDelete = task },
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                }
            }
        }
    }

    // L6.2: the desktop's cancel confirm ("Files it already changed are kept.").
    pendingCancel?.let { target ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pendingCancel = null },
            title = { Text(stringResource(R.string.offpeak_cancel_confirm_title)) },
            text = { Text(stringResource(R.string.offpeak_cancel_confirm_body, target.title)) },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    onClick = {
                        val id = target.offPeakTaskId
                        pendingCancel = null
                        guarded(id) { port.cancelOffPeak(id); load(force = true); workflowsEpoch++ }
                    },
                    modifier = Modifier.testTag("offpeak_cancel_confirm"),
                ) { Text(stringResource(R.string.offpeak_cancel_confirm_yes)) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { pendingCancel = null }) {
                    Text(stringResource(com.zcode.android.core.ui.R.string.action_cancel))
                }
            },
        )
    }

    // G29: the off-peak create dialog (title + prompt → createTask {title, prompt}).
    if (showOffPeakCreate) {
        OffPeakCreateDialog(
            busy = busy,
            onDismiss = { showOffPeakCreate = false },
            onCreate = { title, prompt ->
                showOffPeakCreate = false
                scope.launch {
                    val ok = try {
                        port.createOffPeakTask(title, prompt)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        false
                    }
                    if (!ok) notifier.show(offpeakCreateFailedCopy, long = true)
                    load(force = true); workflowsEpoch++
                }
            },
        )
    }
    pendingOffPeakDelete?.let { target ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pendingOffPeakDelete = null },
            title = { Text(stringResource(R.string.offpeak_delete_confirm_title)) },
            text = { Text(stringResource(R.string.offpeak_delete_confirm_body, target.title)) },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    onClick = {
                        val id = target.offPeakTaskId
                        pendingOffPeakDelete = null
                        guarded(id) {
                            val ok = try {
                                port.deleteOffPeakTask(id)
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                false
                            }
                            if (!ok) notifier.show(offpeakDeleteFailedCopy, long = true)
                            load(force = true); workflowsEpoch++
                        }
                    },
                    modifier = Modifier.testTag("offpeak_delete_confirm"),
                ) { Text(stringResource(R.string.offpeak_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { pendingOffPeakDelete = null }) {
                    Text(stringResource(com.zcode.android.core.ui.R.string.action_cancel))
                }
            },
        )
    }

    if (creating || editing != null) {
        AutomationEditorDialog(
            existing = editing,
            busy = busy,
            modelPicker = modelPicker,
            onDismiss = {
                creating = false
                editing = null
            },
            onSave = { r ->
                val target = editing
                creating = false
                editing = null
                scope.launch {
                    busy = true
                    val write = AutomationsPort.AutomationWrite(
                        title = r.title, prompt = r.prompt, schedule = r.schedule,
                        modelProvider = r.model?.first, modelId = r.model?.second, mode = r.mode,
                        scheduleRule = r.scheduleRule, recurring = r.recurring, maxRuns = r.maxRuns,
                        endAt = r.endAt, clearScheduleRule = r.clearScheduleRule,
                    )
                    if (target != null) {
                        port.update(target.automationId, write)
                    } else {
                        when (port.createTyped(workspaceKeyFor(), write)) {
                            AutomationsPort.CreateOutcome.OK -> Unit
                            // automation-types.ts AUTOMATION_CREATE_LIMIT (20): a distinct, honest outcome.
                            AutomationsPort.CreateOutcome.LIMIT_REACHED -> notifier.show(limitCopy, long = true)
                            AutomationsPort.CreateOutcome.FAILED -> notifier.show(createFailedCopy, long = true)
                        }
                    }
                    busy = false
                    load(force = true); workflowsEpoch++
                }
            },
        )
    }

    confirmDelete?.let { doomed ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text(stringResource(R.string.automations_delete_title)) },
            text = { Text(stringResource(R.string.automations_delete_body, doomed.title)) },
            confirmButton = {
                ZCodeButton(
                    onClick = {
                        val id = doomed.automationId
                        confirmDelete = null
                        guarded(id) { port.delete(id); load(force = true); workflowsEpoch++ }
                    },
                    enabled = doomed.automationId !in busyIds,
                ) { Text(stringResource(R.string.automations_delete_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = null }) { Text(stringResource(R.string.automations_delete_cancel)) }
            },
        )
    }

    historyFor?.let { a ->
        AutomationRunsSheet(
            automation = a,
            port = port,
            onDismiss = { historyFor = null },
            onOpenTask = onOpenTask,
        )
    }
}

@Composable
private fun AutomationLine(
    a: AutomationRow,
    busy: Boolean,
    onRunNow: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onRestart: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onHistory: () -> Unit,
) {
    val labels = scheduleLabels()
    // Desktop: terminal lifecycles (completed/failed) never show pause/resume — Restart re-arms.
    val terminal = a.lifecycleStatus == "completed" || a.lifecycleStatus == "failed"
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .testTag("automation_row_${a.automationId}"),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).clickable { onEdit() }) {
            Text(a.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                AutomationSchedule.describeRow(a.recurring, a.maxRuns, AutomationSchedule.forRow(a), labels),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("automation_schedule_${a.automationId}"),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                a.nextRunAt?.let { next ->
                    val nextLabel = relativeTimeLabelLive(next)
                        ?: com.zcode.android.core.ui.components.messageTimeLabel(next.toDouble(), System.currentTimeMillis())
                        ?: ""
                    Text(
                        stringResource(R.string.automation_next_run, nextLabel),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    stringResource(R.string.automation_runs, a.runCount),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            a.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                Text(
                    stringResource(R.string.automation_last_error, desktopReasonOrFriendly(err)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        val lifecycleLabel = when (a.lifecycleStatus) {
            "active" -> stringResource(R.string.automation_lifecycle_active)
            "completed" -> stringResource(R.string.automation_lifecycle_completed)
            "failed" -> stringResource(R.string.automation_lifecycle_failed)
            "paused" -> stringResource(R.string.automation_lifecycle_paused)
            else -> a.lifecycleStatus
        }
        androidx.compose.material3.Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.testTag("automation_state_${a.automationId}"),
        ) {
            Text(
                stringResource(if (a.enabled) R.string.automation_on else R.string.automation_off) + " · " + lifecycleLabel,
                style = MaterialTheme.typography.labelSmall,
                color = if (a.enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
    }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = onRunNow, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).testTag("automation_run_${a.automationId}")) {
            if (busy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp).testTag("automation_run_busy_${a.automationId}"),
                    strokeWidth = 2.dp,
                )
                Spacer(Modifier.width(6.dp))
            }
            Text(stringResource(R.string.automation_run_now), style = MaterialTheme.typography.labelSmall)
        }
        if (terminal) {
            TextButton(onClick = onRestart, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).testTag("automation_restart_${a.automationId}")) {
                Text(stringResource(R.string.automation_restart), style = MaterialTheme.typography.labelSmall)
            }
        } else {
            TextButton(onClick = { onToggle(!a.enabled) }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).testTag("automation_pause_${a.automationId}")) {
                Text(stringResource(if (a.enabled) R.string.automation_pause else R.string.automation_resume), style = MaterialTheme.typography.labelSmall)
            }
        }
        TextButton(onClick = onHistory, modifier = Modifier.heightIn(min = 48.dp).testTag("automation_history_${a.automationId}")) {
            Text(stringResource(R.string.automation_history), style = MaterialTheme.typography.labelSmall)
        }
        TextButton(onClick = onEdit, modifier = Modifier.heightIn(min = 48.dp).testTag("automation_edit_${a.automationId}")) {
            Text(stringResource(R.string.automation_edit), style = MaterialTheme.typography.labelSmall)
        }
        TextButton(
            onClick = onDelete,
            enabled = !busy,
            modifier = Modifier.heightIn(min = 48.dp).testTag("automation_delete_${a.automationId}"),
            colors = androidx.compose.material3.ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
        ) {
            Text(stringResource(R.string.automation_delete), style = MaterialTheme.typography.labelSmall)
        }
    }
}

/**
 * A3.2 (desktop automations.runs.*): the run history for ONE automation — trigger
 * column, status (the dispatch+outcome fold), duration, open-session-from-run,
 * delete run, a status filter and client-side paging ("Show more").
 */
@Composable
private fun AutomationRunsSheet(
    automation: AutomationRow,
    port: AutomationsPort,
    onDismiss: () -> Unit,
    onOpenTask: (String) -> Unit,
) {
    var result by remember(automation.automationId) { mutableStateOf<AutomationsPort.RunsResult?>(null) }
    var filter by remember { mutableStateOf("all") }
    var shown by remember { mutableStateOf(PAGE) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(automation.automationId) { result = port.runs(automation.automationId) }

    ZCodeModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 520.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .testTag("automation_runs_sheet"),
        ) {
            Text(stringResource(R.string.automations_runs_title), style = MaterialTheme.typography.titleMedium)
            Text(automation.title, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                stringResource(R.string.automations_runs_awake_hint),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((key, label) in listOf(
                    "all" to R.string.automations_runs_filter_all,
                    "running" to R.string.automations_runs_status_running,
                    "succeeded" to R.string.automations_runs_status_succeeded,
                    "failed" to R.string.automations_runs_status_failed,
                )) {
                    FilterChip(
                        selected = filter == key,
                        onClick = { filter = key; shown = PAGE },
                        label = { Text(stringResource(label), style = MaterialTheme.typography.labelMedium) },
                        modifier = Modifier.testTag("automation_runs_filter_$key"),
                    )
                }
            }
            val r = result
            when {
                r == null -> Text(stringResource(R.string.automations_loading), style = MaterialTheme.typography.bodySmall)
                r.error != null -> Text(
                    desktopReasonOrFriendly(r.error),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("automation_runs_error"),
                )
                else -> {
                    val runs = (r.runs ?: emptyList()).filter { filter == "all" || it.status == filter }
                    if (runs.isEmpty()) {
                        Text(
                            stringResource(R.string.automations_runs_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("automation_runs_empty"),
                        )
                    }
                    runs.take(shown).forEach { run ->
                        RunRow(
                            run = run,
                            onOpen = run.sessionId?.let { sid -> { onOpenTask(sid) } },
                            onDelete = {
                                scope.launch {
                                    if (port.deleteRun(run.runId)) result = port.runs(automation.automationId)
                                }
                            },
                        )
                    }
                    if (runs.size > shown) {
                        TextButton(onClick = { shown += PAGE }, modifier = Modifier.testTag("automation_runs_more")) {
                            Text(stringResource(R.string.automations_runs_show_more))
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun RunRow(run: AutomationRunRow, onOpen: (() -> Unit)?, onDelete: () -> Unit) {
    val statusRes = when (run.status) {
        "succeeded" -> R.string.automations_runs_status_succeeded
        "failed" -> R.string.automations_runs_status_failed
        "stopped" -> R.string.automations_runs_status_stopped
        "skipped" -> R.string.automations_runs_status_skipped
        else -> R.string.automations_runs_status_running
    }
    val statusColor = when (run.status) {
        "succeeded" -> MaterialTheme.colorScheme.primary
        "failed" -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp).testTag("automation_run_row")) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(
                listOfNotNull(
                    relativeTimeLabelLive(run.createdAt),
                    stringResource(if (run.trigger == "manual") R.string.automations_runs_col_trigger_manual else R.string.automations_runs_col_trigger_schedule),
                    run.durationMs?.let { "${it / 1000}s" },
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(stringResource(statusRes), style = MaterialTheme.typography.labelMedium, color = statusColor)
        }
        run.error?.takeIf { it.isNotBlank() }?.let { err ->
            Text(friendlyFaultMessage(err), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (onOpen != null) {
                TextButton(onClick = onOpen, modifier = Modifier.testTag("automation_run_open_${run.runId}")) {
                    Text(stringResource(R.string.automations_runs_open_session), style = MaterialTheme.typography.labelSmall)
                }
            }
            TextButton(
                onClick = onDelete,
                modifier = Modifier.testTag("automation_run_delete_${run.runId}"),
                colors = androidx.compose.material3.ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Text(stringResource(R.string.automations_runs_delete), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
}

private const val PAGE = 10

@Composable
private fun OffPeakLine(
    t: OffPeakTaskRow,
    busy: Boolean = false,
    onPause: (() -> Unit)? = null,
    onContinue: (() -> Unit)? = null,
    // L6.2 (Phase 6B): cancel arms the section-level confirm.
    onCancel: (() -> Unit)? = null,
    // G29 (vc51 Phase 4C): history rows offer Delete (arms the section-level confirm).
    onDelete: (() -> Unit)? = null,
) {
    val pauseHint = stringResource(R.string.offpeak_hint_pause)
    val continueHint = stringResource(R.string.offpeak_hint_continue)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .testTag("offpeak_row_${t.offPeakTaskId}"),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(t.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            // L6.2: failed rows surface the desktop's failure reason under the title.
            val failureReason = t.failureReason
            if (!failureReason.isNullOrBlank()) {
                Text(
                    desktopReasonOrFriendly(failureReason),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val createdLabel = relativeTimeLabelLive(t.createdAt)
                ?: com.zcode.android.core.ui.components.messageTimeLabel(t.createdAt.toDouble(), System.currentTimeMillis())
                ?: ""
            Text(createdLabel, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            // L6.2 + rig fix (vc51 Phase 4 exit gate): the status/badge line lives INSIDE
            // the weighted title column — as a sibling it squeezed the title to a
            // one-char-per-line sliver when the row carried three buttons.
            val position = t.queuePosition
            Text(
                buildString {
                    append(offPeakStatusLabel(t.status))
                    // The desktop's badges: "#N in queue" while queued, "#N Paused" while
                    // paused; terminal states keep the plain status word.
                    when {
                        t.status == "queued" && position != null ->
                            append(" · ").append(stringResource(R.string.offpeak_badge_queue, position))
                        t.status == "paused" && position != null ->
                            append(" · ").append(stringResource(R.string.offpeak_badge_paused, position))
                        else -> Unit
                    }
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // A3.10: queued/running → Pause; paused → Continue (the status vocabulary is the wire's).
        when (t.status) {
            "queued", "running" -> onPause?.let { cb ->
                TextButton(
                    onClick = cb,
                    enabled = !busy,
                    modifier = Modifier
                        .testTag("offpeak_pause_${t.offPeakTaskId}")
                        .semantics { contentDescription = pauseHint },
                ) {
                    Text(stringResource(R.string.offpeak_pause))
                }
            }
            "paused" -> onContinue?.let { cb ->
                TextButton(
                    onClick = cb,
                    enabled = !busy,
                    modifier = Modifier
                        .testTag("offpeak_continue_${t.offPeakTaskId}")
                        .semantics { contentDescription = continueHint },
                ) {
                    Text(stringResource(R.string.offpeak_continue))
                }
            }
            else -> Unit
        }
        // L6.2: queued/running rows can be cancelled (terminal `cancelled`, files kept) —
        // behind the section-level confirm.
        if ((t.status == "queued" || t.status == "running") && onCancel != null) {
            TextButton(onClick = onCancel, enabled = !busy, modifier = Modifier.testTag("offpeak_cancel_${t.offPeakTaskId}")) {
                Text(stringResource(R.string.offpeak_cancel))
            }
        }
        // G29: terminal (history) rows offer Delete behind the section-level confirm.
        if (t.status in OffPeakHistoryStatuses && onDelete != null) {
            TextButton(onClick = onDelete, enabled = !busy, modifier = Modifier.testTag("offpeak_delete_${t.offPeakTaskId}")) {
                Text(stringResource(R.string.offpeak_delete))
            }
        }
    }
}

/** G29: the terminal statuses that render under the History subheader. */
private val OffPeakHistoryStatuses = setOf("completed", "failed", "cancelled")

/** G29: the mobile-shaped create dialog (title + prompt → createTask). */
@Composable
private fun OffPeakCreateDialog(
    busy: Boolean,
    onDismiss: () -> Unit,
    onCreate: (title: String, prompt: String) -> Unit,
) {
    var title by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf("") }
    var prompt by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf("") }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.offpeak_create_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                androidx.compose.material3.OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text(stringResource(R.string.offpeak_name_label)) },
                    singleLine = true,
                    modifier = Modifier.testTag("offpeak_title_field"),
                )
                androidx.compose.material3.OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    label = { Text(stringResource(R.string.offpeak_prompt_label)) },
                    minLines = 2,
                    modifier = Modifier.testTag("offpeak_prompt_field"),
                )
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(
                enabled = !busy && title.isNotBlank() && prompt.isNotBlank(),
                onClick = { onCreate(title.trim(), prompt.trim()) },
                modifier = Modifier.testTag("offpeak_create_confirm"),
            ) { Text(stringResource(R.string.offpeak_create_action)) }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(enabled = !busy, onClick = onDismiss) {
                Text(stringResource(com.zcode.android.core.ui.R.string.action_cancel))
            }
        },
    )
}

/** L6.2: the desktop `offPeak.status.*` vocabulary (INV-8: unknown → the raw word). */
@Composable
private fun offPeakStatusLabel(status: String): String {
    val res = when (status) {
        "queued" -> R.string.offpeak_status_queued
        "paused" -> R.string.offpeak_status_paused
        "running" -> R.string.offpeak_status_running
        "completed" -> R.string.offpeak_status_completed
        "failed" -> R.string.offpeak_status_failed
        "cancelled" -> R.string.offpeak_status_cancelled
        else -> return status
    }
    return stringResource(res)
}
