package com.zcode.android.app.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.core.content.ContextCompat
import android.Manifest
import android.content.pm.PackageManager
import com.zcode.android.core.common.log.ZLog
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.zcode.android.app.AppContainer
import com.zcode.android.app.R
import com.zcode.android.core.ui.components.ZCodeButton
import androidx.compose.material3.Scaffold
import androidx.compose.ui.input.nestedscroll.nestedScroll
import com.zcode.android.core.ui.components.ZCodeTopBar
import com.zcode.android.core.ui.components.rememberZCodeTopBarScroll
import com.zcode.android.core.ui.components.LocalNotifier
import com.zcode.android.core.ui.components.SectionHeader
import com.zcode.android.core.ui.components.Notifier
import com.zcode.android.core.ui.components.connectionPhaseLabel
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import com.zcode.android.core.ui.components.friendlyFaultMessage
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.role

/**
 * Basic Phase 6 settings (ui-ux 13): paired desktop identity, connection entry,
 * diagnostics export, privacy note, about + licenses, unpair (danger, confirmed).
 * Full settings surface (notification levels, privacy toggles) is Phase 8/11.
 */
@Composable
fun SettingsScreen(
    container: AppContainer,
    endpointName: String?,
    desktopVersion: String?,
    onBack: () -> Unit,
    /** GAP-5: opens the read-only Usage screen (v4-wire.md §12.1). */
    onOpenUsage: () -> Unit = {},
    /** GAP-7: opens the read-only plugins viewer (v4-wire.md §12.3). */
    onOpenPlugins: () -> Unit = {},
    /** GAP-8: opens the read-only skills catalog (v4-wire.md §12.4). */
    onOpenSkills: () -> Unit = {},
    /** GAP-9: opens the read-only MCP server viewer (v4-wire.md §12.5). */
    onOpenMcp: () -> Unit = {},
    /** G25 (vc51 Phase 4B): opens the read-only subagents viewer. */
    onOpenSubagents: () -> Unit = {},
    /** G27 (vc51 Phase 4B): opens the read-only provider viewer. */
    onOpenProviders: () -> Unit = {},
    /** G30 (vc51 Phase 4B): opens the read-only bots viewer. */
    onOpenBots: () -> Unit = {},
    /** G71 (vc52 Phase 12): opens the read-only workspace hooks viewer. */
    onOpenHooks: () -> Unit = {},
    /** G74 (vc52 Phase 12): opens the read-only custom-commands viewer. */
    onOpenCommands: () -> Unit = {},
    /** G75 (vc52 Phase 12): opens the read-only workspace-memory viewer. */
    onOpenMemory: () -> Unit = {},
    /** G83 (pass-0 Phase 10): opens the client-scenes read mirror. */
    onOpenScenes: () -> Unit = {},
    /** G84 (pass-0 Phase 10): opens the output-style read mirror. */
    onOpenStyle: () -> Unit = {},
    /** G101 (pass-0 Phase 10): opens the CUA permission-status mirror. */
    onOpenCuaStatus: () -> Unit = {},
    /** G98 (pass-0 Phase 10): opens the source-server read mirror. */
    onOpenSourceServers: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val notifier = LocalNotifier.current
    // G43-P24: the What's-new record (the About-area row + sheet).
    val prefs by container.stores.preferencesRepository.observe()
        .collectAsState(com.zcode.android.domain.model.AppPreferences())
    var showUnpairConfirm by remember { mutableStateOf(false) }
    // H1.6: the feedback form + its channel-backed sender.
    var feedbackOpen by remember { mutableStateOf(false) }
    // G43-P24: the What's-new sheet (Settings entry; the startup owe renders in ZCodeApp).
    var showWhatsNew by remember { mutableStateOf(false) }
    if (showWhatsNew) {
        com.zcode.android.app.settings.WhatsNewDialog(
            versionName = prefs.whatsNewVersionName,
            notes = prefs.whatsNewNotes,
            onDismiss = { showWhatsNew = false },
        )
    }
    // G66 (vc52 Phase 13): the error card's "Report issue" navigates here with the
    // error attached — consume the one-shot slot (the pendingLineComment pattern).
    var feedbackPrefill by remember { androidx.compose.runtime.mutableStateOf<String?>(null) }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        container.pendingFeedbackPrefill.value?.let { details ->
            container.pendingFeedbackPrefill.value = null
            feedbackPrefill = details
            feedbackOpen = true
        }
    }
    val feedbackSender = remember {
        FeedbackSender { type, description, contact ->
            val service = runCatching { container.hub.taskService() }.getOrNull()
                ?: return@FeedbackSender FeedbackResult.Failed("not connected")
            val ticket = service.feedbackCreate(
                type = type,
                description = description,
                contact = contact,
                title = null,
                locale = java.util.Locale.getDefault().toLanguageTag(),
            ) ?: return@FeedbackSender FeedbackResult.Failed(null)
            val id = (ticket["ticket_id"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                ?: return@FeedbackSender FeedbackResult.Failed(null)
            val status = (ticket["status"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "open"
            FeedbackResult.Ticket(id, status)
        }
    }
    if (feedbackOpen) {
        FeedbackFormDialog(
            onDismiss = { feedbackOpen = false },
            sender = feedbackSender,
            prefillDescription = feedbackPrefill,
        )
    }

    val topBarScroll = rememberZCodeTopBarScroll()
    Scaffold(
        modifier = modifier.fillMaxSize().nestedScroll(topBarScroll.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            ZCodeTopBar(
                title = stringResource(R.string.settings_title),
                onBack = onBack,
                backTestTag = "settings_back",
                scrollBehavior = topBarScroll,
            )
        },
    ) { inner ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(inner)
                .verticalScroll(rememberScrollState())
                .testTag("settings_scroll"),
        ) {

            SectionHeader(stringResource(R.string.settings_section_endpoints))
            EndpointsSection(container = container, endpointName = endpointName, desktopVersion = desktopVersion)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            // F-VC58-F: Core phone settings sit immediately below Connection/Endpoints
            // so Appearance, Conversation, and Notifications/Background don't hide behind
            // 14 read-only Desktop inspector rows. Every viewer stays intact right below.
            SectionHeader(stringResource(R.string.settings_section_appearance))
            AppearanceSection(container = container)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            SectionHeader(stringResource(R.string.settings_section_conversation))
            InteractionBehaviorSection(container = container)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            SectionHeader(stringResource(R.string.settings_section_notifications))
            NotificationsSection(container = container)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            SectionHeader(stringResource(R.string.settings_section_insights))
            SettingsRow(
                title = stringResource(R.string.settings_usage_row),
                subtitle = stringResource(R.string.settings_usage_sub),
                tag = "settings_usage",
                onClick = onOpenUsage,
            )
            SettingsRow(
                title = stringResource(R.string.settings_memory_row),
                subtitle = stringResource(R.string.settings_memory_sub),
                tag = "settings_memory",
                onClick = onOpenMemory,
            )
            SettingsRow(
                title = stringResource(R.string.settings_providers_row),
                subtitle = stringResource(R.string.settings_providers_sub),
                tag = "settings_providers",
                onClick = onOpenProviders,
            )
            SettingsRow(
                title = stringResource(R.string.settings_plugins_row),
                subtitle = stringResource(R.string.settings_plugins_sub),
                tag = "settings_plugins",
                onClick = onOpenPlugins,
            )
            SettingsRow(
                title = stringResource(R.string.settings_skills_row),
                subtitle = stringResource(R.string.settings_skills_sub),
                tag = "settings_skills",
                onClick = onOpenSkills,
            )
            SettingsRow(
                title = stringResource(R.string.settings_mcp_row),
                subtitle = stringResource(R.string.settings_mcp_sub),
                tag = "settings_mcp",
                onClick = onOpenMcp,
            )
            SettingsRow(
                title = stringResource(R.string.settings_subagents_row),
                subtitle = stringResource(R.string.settings_subagents_sub),
                tag = "settings_subagents",
                onClick = onOpenSubagents,
            )
            SettingsRow(
                title = stringResource(R.string.settings_commands_row),
                subtitle = stringResource(R.string.settings_commands_sub),
                tag = "settings_commands",
                onClick = onOpenCommands,
            )
            SettingsRow(
                title = stringResource(R.string.hooks_viewer_title),
                subtitle = stringResource(R.string.settings_hooks_sub),
                tag = "settings_hooks",
                onClick = onOpenHooks,
            )
            SettingsRow(
                title = stringResource(R.string.settings_bots_row),
                subtitle = stringResource(R.string.settings_bots_sub),
                tag = "settings_bots",
                onClick = onOpenBots,
            )
            SettingsRow(
                title = stringResource(R.string.settings_scenes_row),
                subtitle = stringResource(R.string.settings_scenes_sub),
                tag = "settings_scenes",
                onClick = onOpenScenes,
            )
            SettingsRow(
                title = stringResource(R.string.settings_style_row),
                subtitle = stringResource(R.string.settings_style_sub),
                tag = "settings_style",
                onClick = onOpenStyle,
            )
            SettingsRow(
                title = stringResource(R.string.settings_cua_row),
                subtitle = stringResource(R.string.settings_cua_sub),
                tag = "settings_cua",
                onClick = onOpenCuaStatus,
            )
            SettingsRow(
                title = stringResource(R.string.settings_srcsrv_row),
                subtitle = stringResource(R.string.settings_srcsrv_sub),
                tag = "settings_srcsrv",
                onClick = onOpenSourceServers,
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            SectionHeader(stringResource(R.string.settings_section_diagnostics))
            val diagBusy = remember { mutableStateOf(false) }
            SettingsRow(
                title = stringResource(if (diagBusy.value) R.string.settings_diag_export_busy else R.string.settings_diag_export),
                subtitle = stringResource(if (diagBusy.value) R.string.settings_diag_export_busy_sub else R.string.settings_diag_export_sub),
                tag = "settings_export_diagnostics",
                onClick = { if (!diagBusy.value) exportDiagnostics(container, context, notifier) { diagBusy.value = it } },
            )
            SettingsRow(
                title = stringResource(if (diagBusy.value) R.string.settings_diag_export_busy else R.string.settings_diag_copy),
                subtitle = stringResource(R.string.settings_diag_copy_sub),
                tag = "settings_copy_diagnostics",
                onClick = { if (!diagBusy.value) copyDiagnostics(container, context, notifier) { diagBusy.value = it } },
            )
            SettingsRow(
                title = stringResource(R.string.settings_diag_marker),
                subtitle = stringResource(R.string.settings_diag_marker_sub),
                tag = "settings_add_marker",
                onClick = {
                    container.log.info("diagnostics.mark", "user marker at ${java.time.Instant.now()} phase=${container.hub.phase.value}")
                    notifier.show(context.getString(R.string.settings_marker_toast))
                },
            )
            // H1.6: the in-app feedback form — the host submits the ticket (device-mid
            // + auth live desktop-side; the phone holds no credentials).
            SettingsRow(
                title = stringResource(R.string.settings_feedback_entry),
                subtitle = stringResource(R.string.settings_feedback_entry_sub),
                tag = "settings_send_feedback",
                onClick = { feedbackOpen = true },
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            SectionHeader(stringResource(R.string.settings_section_privacy))
            SelfReportSection(container = container)
            SettingsRow(
                title = stringResource(R.string.settings_privacy_row),
                subtitle = stringResource(R.string.settings_privacy_sub),
                tag = "settings_privacy",
            )
            ScreenshotProtectionToggle(container = container)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            SectionHeader(stringResource(R.string.settings_section_about))
            SettingsRow(
                title = stringResource(R.string.settings_about_row),
                subtitle = stringResource(R.string.settings_about_sub),
                tag = "settings_about",
            )
            SettingsRow(
                title = stringResource(R.string.settings_licenses_row),
                subtitle = stringResource(R.string.settings_licenses_sub),
                tag = "settings_licenses",
                onClick = { showLicenses(context) },
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            // FIELD (2026-10-12): ALWAYS-VISIBLE update check — the user asked for
            // it "all the time", not buried in the connection center.
            val updateState by container.appUpdate.check.collectAsState()
            val updateDownloading by container.appUpdate.download.collectAsState()
            SettingsRow(
                title = stringResource(R.string.settings_check_updates),
                subtitle = when {
                    updateDownloading is com.zcode.android.app.update.DownloadState.Running ->
                        stringResource(R.string.conn_update_progress,
                            "${(updateDownloading.let { it as com.zcode.android.app.update.DownloadState.Running }.bytesRead * 100 / maxOf(1, updateDownloading.let { it as com.zcode.android.app.update.DownloadState.Running }.totalBytes))}%")
                    updateDownloading is com.zcode.android.app.update.DownloadState.Ready ->
                        stringResource(R.string.conn_update_ready)
                    updateState is com.zcode.android.app.update.UpdateCheckState.Checking ->
                        stringResource(R.string.conn_update_checking)
                    updateState is com.zcode.android.app.update.UpdateCheckState.Available ->
                        stringResource(R.string.settings_check_updates_found, updateState.let { it as com.zcode.android.app.update.UpdateCheckState.Available }.release.versionName)
                    updateState is com.zcode.android.app.update.UpdateCheckState.UpToDate ->
                        stringResource(R.string.settings_check_updates_latest)
                    updateState is com.zcode.android.app.update.UpdateCheckState.Failed ->
                        updateFailureCopy(updateState.let { it as com.zcode.android.app.update.UpdateCheckState.Failed }.detail)
                    updateDownloading is com.zcode.android.app.update.DownloadState.Failed ->
                        updateFailureCopy(updateDownloading.let { it as com.zcode.android.app.update.DownloadState.Failed }.detail.take(80))
                    else -> stringResource(R.string.settings_check_updates_sub)
                },
                tag = "settings_check_updates",
                onClick = { container.appUpdate.checkForUpdate(desktopVersion, force = true) },
            )
            // G43-P24 (vc52 Phase 13): the What's-new sheet — the recorded release's
            // notes (written at the install handoff); the empty face is honest.
            SettingsRow(
                title = stringResource(R.string.settings_whats_new),
                subtitle = prefs.whatsNewVersionName ?: stringResource(R.string.whats_new_empty),
                tag = "settings_whats_new",
                onClick = { showWhatsNew = true },
            )
            // F-UPDATE2 (field 2026-10-26): the update button renders whenever a
            // release is Available — the old gate (download already Ready) made it
            // circular: only the button could start the download that the button's
            // own visibility required, so in-app updates never started. Available →
            // tap downloads (progress in the row) → Ready → the button hands the
            // verified APK to the system installer.
            if (updateState is com.zcode.android.app.update.UpdateCheckState.Available &&
                updateDownloading !is com.zcode.android.app.update.DownloadState.Running
            ) {
                TextButton(
                    onClick = { container.appUpdate.updateNow() },
                    modifier = Modifier.padding(horizontal = 16.dp).testTag("settings_update_now"),
                ) {
                    Text(
                        stringResource(
                            if (updateDownloading is com.zcode.android.app.update.DownloadState.Ready) {
                                R.string.conn_update_now_install
                            } else {
                                R.string.conn_update_now
                            },
                        ),
                    )
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            val signedInAccount by container.pairingPort.signedInAccount.collectAsState()
            if (signedInAccount != null) {
                SettingsRow(
                    title = stringResource(R.string.settings_account_row),
                    subtitle = stringResource(
                        R.string.settings_account_sub,
                        signedInAccount!!.displayName,
                        signedInAccount!!.provider,
                    ),
                    tag = "settings_zcode_account",
                    onClick = null,
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            }

            Spacer(Modifier.height(16.dp))
            if (endpointName != null) {
                ZCodeButton(
                    onClick = { showUnpairConfirm = true },
                    modifier = Modifier
                        .padding(horizontal = 16.dp)
                        .fillMaxWidth()
                        .testTag("settings_unpair"),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) {
                    Text(stringResource(R.string.settings_unpair), color = MaterialTheme.colorScheme.onError)
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.settings_unpair_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    if (showUnpairConfirm) {
        AlertDialog(
            onDismissRequest = { showUnpairConfirm = false },
            title = { Text(stringResource(R.string.settings_unpair_title, endpointName ?: context.getString(R.string.settings_your_desktop_fallback))) },
            text = { Text(stringResource(R.string.settings_unpair_body)) },
            confirmButton = {
                val scope = androidx.compose.runtime.rememberCoroutineScope()
                TextButton(
                    onClick = {
                        showUnpairConfirm = false
                        scope.launch {
                            com.zcode.android.core.notifications.LiveConnectionService.stop(context)
                            container.pairingPort.unpair()
                            container.hub.onUnpaired()
                        }
                    },
                    modifier = Modifier.testTag("settings_unpair_confirm"),
                ) { Text(stringResource(R.string.settings_unpair_action), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showUnpairConfirm = false }) { Text(stringResource(com.zcode.android.core.ui.R.string.action_cancel)) }
            },
        )
    }
}

/**
 * §11.6/U22 endpoint registry UI (Phase 10): every saved endpoint (relay + direct),
 * the ACTIVE one marked, tap = switch, add-direct flow (validated server-info probe
 * → Tink-sealed token → registry row → auto-switch), per-endpoint remove for direct.
 */
@Composable
private fun EndpointsSection(container: AppContainer, endpointName: String?, desktopVersion: String?) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val notifier = LocalNotifier.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val endpoints by container.hub.endpoints.collectAsState()
    val activeEndpoint by container.hub.endpoint.collectAsState()
    val phase by container.hub.phase.collectAsState()
    var showAddDialog by remember { mutableStateOf(false) }
    var removeTarget by remember { mutableStateOf<String?>(null) }
    var switchMessage by remember { mutableStateOf<String?>(null) }

    // The paired RELAY endpoint (lives in the vault; the registry row is lazy).
    val relayRow = endpoints.firstOrNull { it.kind == com.zcode.android.domain.model.EndpointKind.RELAY_ZAI }
    val rows = buildList {
        if (endpointName != null && relayRow != null) add(relayRow)
        else if (endpointName != null && relayRow == null) add(null) // relay placeholder row
        addAll(endpoints.filter { it.kind == com.zcode.android.domain.model.EndpointKind.DIRECT_SERVER })
    }

    for ((index, row) in rows.withIndex()) {
        val active = row != null && activeEndpoint?.endpointId == row.endpointId
        SettingsRow(
            title = row?.displayName ?: endpointName ?: stringResource(R.string.settings_not_paired_row),
            active = active,
            subtitle = buildString {
                val localized = stringResource(
                    if (row?.kind == com.zcode.android.domain.model.EndpointKind.DIRECT_SERVER) R.string.settings_kind_direct
                    else R.string.settings_kind_relay,
                )
                append(localized)
                row?.desktopAppVersion?.let { append(stringResource(R.string.settings_version_suffix, it)) }
                if (active) append(stringResource(R.string.settings_connected_suffix, connectionPhaseLabel(phase)))
            },
            tag = "settings_endpoint_$index",
            onClick = {
                val id = row?.endpointId?.raw
                if (id != null && !active) {
                    scope.launch {
                        val ok = container.hub.switchTo(id)
                        switchMessage = context.getString(
                            if (ok) R.string.settings_switched else R.string.settings_switch_failed,
                        )
                    }
                }
            },
        )
        if (row?.kind == com.zcode.android.domain.model.EndpointKind.DIRECT_SERVER) {
            com.zcode.android.core.ui.components.ZCodeOutlinedButton(
                onClick = { removeTarget = row.endpointId.raw },
                modifier = Modifier
                    .padding(start = 16.dp, bottom = 8.dp)
                    .testTag("settings_endpoint_remove_$index"),
            ) { Text(stringResource(R.string.settings_remove)) }
        }
    }
    SettingsRow(
        title = stringResource(R.string.settings_add_direct),
        subtitle = stringResource(R.string.settings_add_direct_sub),
        tag = "settings_add_direct",
        onClick = { showAddDialog = true },
    )
    AutoDismissMessage(message = switchMessage, onDismiss = { switchMessage = null })

    if (showAddDialog) {
        AddDirectEndpointDialog(
            adder = { name, url, token, candidates ->
                container.hub.addDirectEndpoint(name, url, token, candidates)
            },
            onAdded = { endpoint ->
                showAddDialog = false
                switchMessage = context.getString(R.string.settings_added_connecting)
                scope.launch { container.hub.switchTo(endpoint.endpointId.raw) }
            },
            onDismiss = { showAddDialog = false },
        )
    }
    if (removeTarget != null) {
        AlertDialog(
            onDismissRequest = { removeTarget = null },
            title = { Text(stringResource(R.string.settings_remove_endpoint_title)) },
            text = { Text(stringResource(R.string.settings_remove_endpoint_body)) },
            confirmButton = {
                TextButton(onClick = {
                    val id = removeTarget
                    removeTarget = null
                    if (id != null) scope.launch { container.hub.removeDirectEndpoint(id) }
                }) { Text(stringResource(R.string.settings_remove), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { removeTarget = null }) { Text(stringResource(com.zcode.android.core.ui.R.string.action_cancel)) } },
        )
    }
}

/**
 * §12.2 discipline for the direct flow: nothing is written until validation passes.
 * GAP-A10 (vc51): the dialog OWNS the add attempt — a REJECTED probe keeps it open with
 * the typed fields intact and an inline error (the probe takes ~10 s; the submit is
 * disabled while it runs), and fallback-URL candidates pass the same scheme gate as the
 * primary URL instead of bypassing it.
 *
 * F-37-A (vc52): a plain ws:// / http:// URL the platform will refuse is rejected HERE,
 * before any probe, with honest copy — [cleartextPermitted] is the same network-security
 * policy OkHttp consults mid-probe (release: no cleartext anywhere; debug: loopback only).
 */
@Composable
internal fun AddDirectEndpointDialog(
    adder: suspend (name: String, wsUrl: String, token: String, candidates: List<String>) ->
        com.zcode.android.app.connect.ConnectionHub.AddDirectOutcome,
    onAdded: (com.zcode.android.domain.model.Endpoint) -> Unit,
    onDismiss: () -> Unit,
    cleartextPermitted: (host: String) -> Boolean = ::platformCleartextPermitted,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var candidates by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun schemeOk(s: String): Boolean =
        s.startsWith("ws://") || s.startsWith("wss://") || s.startsWith("http://") || s.startsWith("https://")
    val candidateList = candidates.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    val valid = schemeOk(url) && candidateList.all { schemeOk(it) }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.settings_add_direct_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                androidx.compose.material3.OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.settings_add_name_label)) },
                    singleLine = true,
                    modifier = Modifier.testTag("add_direct_name"),
                )
                androidx.compose.material3.OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text(stringResource(R.string.settings_add_url_label)) },
                    singleLine = true,
                    modifier = Modifier.testTag("add_direct_url"),
                )
                // F-37-C: the token is bearer-equivalent — masked, password IME (never learned).
                com.zcode.android.core.ui.components.SecretTextField(
                    value = token,
                    onValueChange = { token = it },
                    label = { Text(stringResource(R.string.settings_add_token_label)) },
                    modifier = Modifier.testTag("add_direct_token"),
                    revealTag = "add_direct_token_reveal",
                )
                androidx.compose.material3.OutlinedTextField(
                    value = candidates,
                    onValueChange = { candidates = it },
                    label = { Text(stringResource(R.string.settings_add_candidates_label)) },
                    singleLine = true,
                    modifier = Modifier.testTag("add_direct_candidates"),
                )
                error?.let { message ->
                    Text(
                        message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("add_direct_error"),
                    )
                }
                Text(
                    stringResource(R.string.settings_add_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = valid && token.isNotBlank() && !busy,
                onClick = {
                    val refused = cleartextRefusals(listOf(url) + candidateList, cleartextPermitted)
                    if (refused.isNotEmpty()) {
                        error = com.zcode.android.core.ui.components.errorMessage(
                            context,
                            com.zcode.android.core.transport.ErrorMapping.cleartextRefused(refused.first()),
                        )
                    } else {
                        busy = true
                        error = null
                        scope.launch {
                            when (val outcome = adder(name, url, token, candidateList)) {
                                is com.zcode.android.app.connect.ConnectionHub.AddDirectOutcome.Added ->
                                    onAdded(outcome.endpoint)
                                is com.zcode.android.app.connect.ConnectionHub.AddDirectOutcome.Rejected ->
                                    error = com.zcode.android.core.ui.components.errorMessage(context, outcome.error)
                            }
                            busy = false
                        }
                    }
                },
                modifier = Modifier.testTag("add_direct_submit"),
            ) { Text(stringResource(R.string.settings_add_action)) }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) {
                Text(stringResource(com.zcode.android.core.ui.R.string.action_cancel))
            }
        },
    )
}

/**
 * F-37-A: the platform's network-security policy — the ONE authority OkHttp consults before
 * any cleartext connect (release: nowhere; debug: 127.0.0.1 / localhost / 10.0.2.2).
 */
internal fun platformCleartextPermitted(host: String): Boolean =
    android.security.NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(host)

/** F-37-A: the plain ws:// / http:// URLs among [urls] whose host the policy refuses. */
internal fun cleartextRefusals(urls: List<String>, permitted: (host: String) -> Boolean): List<String> =
    urls.map { it.trim() }.filter { url ->
        val cleartext = url.startsWith("ws://") || url.startsWith("http://")
        // Unparsable hosts are left to the probe (it classifies them honestly).
        val host = if (cleartext) runCatching { java.net.URI(url).host }.getOrNull() else null
        host != null && !permitted(host.removePrefix("[").removeSuffix("]"))
    }

private fun copyDiagnostics(container: AppContainer, context: android.content.Context, notifier: Notifier, onBusy: (Boolean) -> Unit) {
    val act = context as? androidx.fragment.app.FragmentActivity
    val scope = act?.lifecycleScope ?: return
    onBusy(true)
    // FIELD (2026-09-30, vc18 ANR): the report is multi-MB (5,000-entry ring + 384 KB×2
    // persisted tails + scrubbing) — building it on the MAIN thread blocked input for
    // tens of seconds ("app doesn't respond to any of my touches"). Build on Default,
    // hop to Main only for the clipboard/toast.
    scope.launch(kotlinx.coroutines.Dispatchers.Default) {
        try {
            val text = buildDiagnosticReport(container, context)
            val clipped = writeDiagnosticsClipboard(context, text)
            withContext(kotlinx.coroutines.Dispatchers.Main) {
                notifier.show(context.getString(if (clipped) R.string.settings_clip_copied_truncated else R.string.settings_clip_copied))
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            withContext(kotlinx.coroutines.Dispatchers.Main) {
                notifier.show(context.getString(R.string.settings_clip_failed, e.message?.take(80) ?: ""), long = true)
            }
        } finally {
            withContext(kotlinx.coroutines.Dispatchers.Main) { onBusy(false) }
        }
    }
}

/**
 * FIELD (2026-10-01, vc20): OEM clipboard services choke on multi-MB strings (the full
 * report exceeds Samsung's clipboard budget once the ring fills) — copy a bounded
 * prefix and say so. Returns whether the payload was clipped.
 *
 * GAP-A5 (vc51 roadmap): [android.content.ClipboardManager.setPrimaryClip] is a
 * SYNCHRONOUS binder IPC — the pass-1 field repro stalled the system clipboard service
 * >5 s and ANRed the app ("Input dispatching timed out") because the write resumed on
 * the Main dispatcher. Clipboard writes are legal from any thread: the write MUST run
 * off-main here, independent of the caller's dispatcher.
 */
internal suspend fun writeDiagnosticsClipboard(context: android.content.Context, text: String): Boolean {
    val clipLimit = 400_000
    val clipped = text.length > clipLimit
    val suffix = context.getString(R.string.settings_clip_truncated_suffix, clipLimit)
    val payload = if (clipped) text.take(clipLimit) + suffix else text
    // GAP-A5: hop the binder IPC to IO — the pass-1 ANR ("Input dispatching timed out
    // … Waited 5006ms") was THIS write resuming on Main while the clipboard service
    // stalled. Clipboard writes are legal from any thread; only the toast needs Main.
    withContext(kotlinx.coroutines.Dispatchers.IO) {
        val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
        cm?.setPrimaryClip(android.content.ClipData.newPlainText("ZCode diagnostics", payload))
    }
    return clipped
}

/**
 * N-BI-3 (vc52 Phase 10): the user copy for a failed diagnostics export — a
 * storage-full failure reads as exactly that; everything else is the generic
 * line. NEVER the raw exception message (it leaked the internal cache path).
 */
internal fun diagnosticsExportFailureCopy(e: Throwable): Int {
    var cause: Throwable? = e
    while (cause != null) {
        val msg = cause.message.orEmpty()
        if (cause is java.io.IOException &&
            (msg.contains("ENOSPC", ignoreCase = true) || msg.contains("No space left", ignoreCase = true))
        ) {
            return R.string.settings_export_failed_storage
        }
        // The write path's FileNotFound IS storage: at 0 bytes the cache dir cannot
        // be created and the open() reports ENOENT on the (missing) target file —
        // the LIVE 0-byte receipt's shape. Any other cause keeps walking.
        if (cause is java.io.FileNotFoundException && msg.contains("/cache/")) {
            return R.string.settings_export_failed_storage
        }
        cause = cause.cause.takeIf { it !== cause }
    }
    return R.string.settings_export_failed_generic
}

private fun exportDiagnostics(container: AppContainer, context: android.content.Context, notifier: Notifier, onBusy: (Boolean) -> Unit) {
    val act = context as? androidx.fragment.app.FragmentActivity
    val scope = act?.lifecycleScope ?: return
    onBusy(true)
    // Same ANR class as copyDiagnostics — build off-main, present on main.
    scope.launch(kotlinx.coroutines.Dispatchers.Default) {
        try {
            val text = buildDiagnosticReport(container, context)
            // FIELD (2026-10-01, vc20): the report shares as a FILE now. The old path
            // put the whole report into Intent.EXTRA_TEXT — the Binder transaction
            // buffer is ~1 MiB SHARED, so once the 5,000-entry ring filled up the
            // startActivity call threw TransactionTooLargeException and the share
            // sheet silently never appeared ("export works right after app open,
            // fails later" — the ring was still small then). A FileProvider stream
            // URI has no size limit.
            val file = writeDiagnosticsFile(context, text)
            withContext(kotlinx.coroutines.Dispatchers.Main) {
                val uri = androidx.core.content.FileProvider.getUriForFile(
                    context, context.packageName + ".fileprovider", file,
                )
                val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(android.content.Intent.EXTRA_STREAM, uri)
                    putExtra(android.content.Intent.EXTRA_TITLE, context.getString(R.string.app_name) + " " + context.getString(R.string.settings_section_diagnostics))
                    // The read grant must survive the chooser hop to the target app.
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    // Samsung-class shares verify the grant via ClipData too.
                    clipData = android.content.ClipData.newRawUri("diagnostics", uri)
                }
                context.startActivity(
                    android.content.Intent.createChooser(intent, context.getString(R.string.settings_export_chooser)),
                )
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // N-BI-3 (vc52 Phase 10): the raw failure message leaked an internal cache
            // path and truncated mid-extension (the 0-bytes-free receipt). The user
            // gets TYPED copy; the exception (path included) goes to the diagnostics
            // ring only.
            container.log.warn(
                "diagnostics.exportFailed",
                "${e.javaClass.simpleName}: ${e.message?.take(200)}",
            )
            withContext(kotlinx.coroutines.Dispatchers.Main) {
                notifier.show(context.getString(diagnosticsExportFailureCopy(e)), long = true)
            }
        } finally {
            withContext(kotlinx.coroutines.Dispatchers.Main) { onBusy(false) }
        }
    }
}

/**
 * Write the report into cacheDir/shared/ (the FileProvider root) and keep the
 * directory BOUNDED (INV-5 spirit): the newest report plus at most 4 older ones.
 */
internal fun writeDiagnosticsFile(context: android.content.Context, text: String): java.io.File {
    val dir = java.io.File(context.cacheDir, "shared").apply { mkdirs() }
    val out = java.io.File(dir, "zcode-diagnostics-${System.currentTimeMillis()}.txt")
    out.writeText(text)
    dir.listFiles()?.sortedByDescending { it.name }?.drop(5)?.forEach { it.delete() }
    return out
}

/**
 * Round-7 diagnostics enhancement: a STRUCTURED report, not just the ring dump —
 * environment, pairing identity (non-secret fields only, INV-3), live connection
 * snapshot, and the full redacted log ring (5,000 entries, DEBUG+).
 */
private suspend fun buildDiagnosticReport(container: AppContainer, context: android.content.Context): String = buildString {
    val pm = context.packageManager.getPackageInfo(context.packageName, 0)
    val phase = container.hub.phase.value
    val endpoint = container.hub.endpoint.value
    val err = container.hub.lastError.value
    val suggestRepair = container.hub.suggestRepair.value
    appendLine("=== ZCode Companion diagnostics ===")
    appendLine("generated: ${java.time.Instant.now()}")
    appendLine()
    appendLine("--- environment ---")
    appendLine("app: ${pm.versionName} (vc${pm.longVersionCode})")
    appendLine("device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} (API ${android.os.Build.VERSION.SDK_INT})")
    appendLine("androidBuild: ${android.os.Build.DISPLAY.take(60)}")
    appendLine("uptimeMs: ${android.os.SystemClock.elapsedRealtime()}")
    val powerManager = context.getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager
    val batteryManager = context.getSystemService(android.content.Context.BATTERY_SERVICE) as? android.os.BatteryManager
    val connectivity = context.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
    val network = connectivity?.activeNetwork
    val caps = network?.let { connectivity.getNetworkCapabilities(it) }
    appendLine("powerSave: ${powerManager?.isPowerSaveMode}")
    appendLine("batteryPercent: ${batteryManager?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)}")
    appendLine("networkOnline: ${caps != null && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)}")
    appendLine("networkMetered: ${connectivity?.isActiveNetworkMetered}")
    appendLine()
    appendLine("--- connection snapshot (at export time) ---")
    appendLine("phase: $phase")
    appendLine("suggestRepair: $suggestRepair")
    appendLine("endpointName: ${endpoint?.displayName}")
    appendLine("desktopAppVersion (endpoint/live): ${endpoint?.desktopAppVersion}")
    appendLine("endpointKind: ${endpoint?.kind}")
    appendLine("lastError: ${err?.let { "${it.category} :: ${it.userMessage} :: ${it.developerDiagnostic.take(120)}" } ?: "none"}")
    appendLine("tasksCached: ${container.hub.cachedTaskCountForDiagnostics()}")
    val diagSnap = container.hub.diagnosticsSnapshot()
    appendLine("desktopAppVersion (caps/hello at connect): ${diagSnap.desktopAppVersion ?: "unknown"}")
    appendLine("desktopAboveTested (vs MAX_TESTED ${com.zcode.android.core.security.pairing.CompatibilityGate.MAX_TESTED_DESKTOP}): ${diagSnap.desktopAboveTested}")
    appendLine()
    appendLine("--- workspace resolution (key → path, bootstrap-reported) ---")
    for (ws in container.hub.workspaces.value) {
        appendLine("  key=${ws.key.take(60)} path=${ws.path?.take(60) ?: "<null>"} label=${ws.label.take(30)}")
    }
    appendLine("--- pairing identity (non-secret, INV-3) ---")
    appendLine("endpointId: ${endpoint?.endpointId?.raw ?: "n/a"}")
    appendLine("deviceSid: ${endpoint?.deviceSid?.take(8) ?: "n/a"}…")
    appendLine("pairedAtMs: ${endpoint?.pairedAtMs ?: "n/a"}")
    appendLine()
    appendLine("--- transport wire counters (cumulative) ---")
    for ((k, v) in container.transport.statsSnapshot().toList().sortedByDescending { it.second }) {
        appendLine("  $k: $v")
    }
    appendLine()
    appendLine("--- event counters (whole ring) ---")
    val entries = container.log.snapshot()
    val byEvent = entries.groupingBy { it.event }.eachCount().entries
        .sortedByDescending { it.value }
        .take(25)
    for ((event, count) in byEvent) appendLine("  $event × $count")
    appendLine("bridge errors by reason:")
    entries.filter { it.event == "bridge.error" }
        .groupingBy { it.details?.removePrefix("reason=") ?: "?" }
        .eachCount()
        .toList().sortedByDescending { it.second }
        .forEach { (reason, count) -> appendLine("  $reason × $count") }
    appendLine()
    appendLine("--- warnings & errors (chronological) ---")
    val problems = entries.filter { it.level == ZLog.LogLevel.WARN || it.level == ZLog.LogLevel.ERROR }
    appendLine("count: ${problems.size}")
    for (e in problems) {
        val ctx = if (e.context.isEmpty()) "" else " " + e.context.entries.joinToString(" ") { "${it.key}=${it.value}" }
        appendLine("  ${java.time.Instant.ofEpochMilli(e.timestampMs)} [${e.level}] ${e.event}$ctx ${e.details ?: ""}")
    }
    appendLine()
    appendLine("--- connection timeline (state transitions, chronological) ---")
    for (e in entries) {
        if (e.event == "hub.phase" || e.event == "app.lifecycle" || e.event == "app.start" ||
            e.event.startsWith("hub.connect") || e.event.startsWith("hub.retry") ||
            e.event.startsWith("pairing.") || e.event.startsWith("bridge.")
        ) {
            val ctx = if (e.context.isEmpty()) "" else " " + e.context.entries.joinToString(" ") { "${it.key}=${it.value}" }
            appendLine("  ${java.time.Instant.ofEpochMilli(e.timestampMs)} ${e.event}${ctx} ${e.details ?: ""}")
        }
    }
    appendLine()
    appendLine("--- live session & protocol state ---")
    val diag = container.hub.diagnosticsSnapshot()
    appendLine("capabilities: ${diag.capabilities ?: "none (never connected)"}")
    appendLine("tasksCached: ${diag.taskCount}")
    if (diag.journalSubscriptions.isEmpty()) {
        appendLine("recovery journal: (empty)")
    } else {
        appendLine("recovery journal:")
        for (sub in diag.journalSubscriptions) appendLine("  $sub")
    }
    if (diag.sessions.isEmpty()) {
        appendLine("conversation sessions: (none attached)")
    } else {
        appendLine("conversation sessions:")
        for (s in diag.sessions) {
            appendLine("  ${s.sessionId.take(20)} state=${s.taskState} stale=${s.stale} cachedRows=${s.cachedRows}")
        }
    }
    appendLine()
    appendLine("--- per-connection timelines (from the current ring) ---")
    val withConn = entries.filter { it.context.containsKey("connectionId") }
    val byConn = withConn.groupBy { it.context["connectionId"]!! }
    if (byConn.isEmpty()) appendLine("  (no connection-scoped entries in the ring)")
    for ((connId, list) in byConn.toList().sortedBy { it.second.firstOrNull()?.timestampMs ?: 0L }) {
        appendLine("  [$connId] ${list.size} events")
        for (e in list) {
            val det = e.details?.let { " :: $it" } ?: ""
            appendLine("    ${java.time.Instant.ofEpochMilli(e.timestampMs)} [${e.level}] ${e.event}$det")
        }
    }
    appendLine()
    appendLine("--- last crash (auto-captured) ---")
    val crash = container.diagnosticsStore.readLastCrash()
    if (crash.isNotBlank()) appendLine(crash.take(12_000)) else appendLine("(none)")
    appendLine()
    appendLine("--- previous session (persisted across restart; capped) ---")
    val prev = container.diagnosticsStore.readPrevious()
    if (prev.isBlank()) appendLine("  (none)")
    else appendLine(prev)
    appendLine()
    appendLine("--- current session persisted tail (capped) ---")
    appendLine(container.diagnosticsStore.readCurrent())
    appendLine()
    appendLine("--- full redacted log ring (chronological; secrets scrubbed, INV-3) ---")
    appendLine(container.log.exportDiagnostics())
    appendLine("=== end ===")
}

private fun showLicenses(context: android.content.Context) {
    val text = buildString {
        appendLine("ZCode Companion — open-source components:")
        appendLine("• Kotlin/Jetbrains (Apache-2.0), Jetpack Compose & AndroidX (Apache-2.0)")
        appendLine("• OkHttp (Apache-2.0), Tink (Apache-2.0), ML Kit barcode (Apache-2.0), CameraX (Apache-2.0)")
        appendLine("• Protobuf (BSD), DataStore/Room (Apache-2.0), Material Icons (Apache-2.0)")
        appendLine("ZCode is a trademark of its owner; this is an unofficial companion client.")
    }
    val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(android.content.Intent.EXTRA_TEXT, text)
    }
    context.startActivity(android.content.Intent.createChooser(intent, context.getString(R.string.settings_licenses_chooser)))
}

/**
 * Phase 8 notifications surface (§24.2/§24.4/§24.5/§25.3): the content-level privacy
 * toggle, the opt-in Live-connection FGS (started from the foreground ONLY — this
 * screen is its sole entry point), and the §25.3 auto-reconnect probe. The §24.4
 * honest copy is mandatory: no push exists via the relay — notifications arrive
 * while the app is in use or while the Live connection is enabled.
 */
/** N-BI-5 (vc52 Phase 10): the notification-detail subtitle describes the CURRENT level. */
internal fun notificationDetailSubtitleRes(
    level: com.zcode.android.domain.model.AppPreferences.NotificationContentLevel,
): Int =
    when (level) {
        com.zcode.android.domain.model.AppPreferences.NotificationContentLevel.CONTENT -> R.string.settings_notif_detail_sub_rich
        else -> R.string.settings_notif_detail_sub_min
    }

@Composable
private fun NotificationsSection(container: AppContainer) {
    val context = LocalContext.current
    val notifier = LocalNotifier.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val prefs by container.stores.preferencesRepository.observe()
        .collectAsState(initial = com.zcode.android.domain.model.AppPreferences())
    // F-34-E / F-33-G: Android's own verdict, re-read on every resume. While it is off,
    // the section LEADS with the off-state row (deep link to the system page) and the
    // category switches read their effective state — never "Approval requests ON".
    val notificationsEnabled = com.zcode.android.app.notifications.rememberNotificationsEnabled()
    if (!notificationsEnabled) {
        com.zcode.android.app.notifications.NotificationsOffRow(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        )
    }

    // §24.2 lock-screen visibility: MINIMAL = category-only (default), CONTENT adds
    // the task title. The pending row shows the CURRENT value; tap toggles.
    SettingsRow(
        title = stringResource(
            R.string.settings_notif_detail,
            stringResource(
                if (prefs.notificationContentLevel == com.zcode.android.domain.model.AppPreferences.NotificationContentLevel.CONTENT) R.string.settings_notif_detail_rich
                else R.string.settings_notif_detail_min,
            ),
        ),
        // N-BI-5 (vc52 Phase 10): the subtitle describes the CURRENT level — the
        // static Minimal copy contradicted the row's own Task-titles value.
        subtitle = stringResource(notificationDetailSubtitleRes(prefs.notificationContentLevel)),
        tag = "settings_notification_content",
        onClick = {
            scope.launch {
                container.stores.preferencesRepository.update { p ->
                    p.copy(
                        notificationContentLevel =
                        if (p.notificationContentLevel == com.zcode.android.domain.model.AppPreferences.NotificationContentLevel.CONTENT) {
                            com.zcode.android.domain.model.AppPreferences.NotificationContentLevel.MINIMAL
                        } else {
                            com.zcode.android.domain.model.AppPreferences.NotificationContentLevel.CONTENT
                        },
                    )
                }
            }
        },
    )

    // Phase 4F (H1.4-phase1): the PER-CATEGORY toggles (the desktop's notification
    // prefs groups) — approvals / task outcomes / connection loss. Unset = ON.
    CategoryToggle(
        label = stringResource(R.string.settings_notif_cat_approvals),
        checked = prefs.notifyApprovals,
        tag = "settings_notif_cat_approvals",
        blocked = !notificationsEnabled,
    ) { checked ->
        scope.launch { container.stores.preferencesRepository.update { p -> p.copy(notifyApprovals = checked) } }
    }
    CategoryToggle(
        label = stringResource(R.string.settings_notif_cat_tasks),
        checked = prefs.notifyTaskOutcomes,
        tag = "settings_notif_cat_tasks",
        blocked = !notificationsEnabled,
    ) { checked ->
        scope.launch { container.stores.preferencesRepository.update { p -> p.copy(notifyTaskOutcomes = checked) } }
    }
    CategoryToggle(
        label = stringResource(R.string.settings_notif_cat_connection),
        checked = prefs.notifyConnection,
        tag = "settings_notif_cat_connection",
        blocked = !notificationsEnabled,
    ) { checked ->
        scope.launch { container.stores.preferencesRepository.update { p -> p.copy(notifyConnection = checked) } }
    }

    // G63 (vc52 Phase 13): the notification-sound mute (the desktop's per-notification
    // "Notification sound" toggle). OFF routes the task-status family to the silent
    // twin channel (API 26+ ignores post-hoc channel sound edits); approvals and
    // questions are never muted by it.
    CategoryToggle(
        label = stringResource(R.string.settings_notif_sound),
        checked = prefs.notifySound,
        tag = "settings_notif_sound",
        blocked = !notificationsEnabled,
    ) { checked ->
        scope.launch { container.stores.preferencesRepository.update { p -> p.copy(notifySound = checked) } }
    }

    // §24.5 (vc35 + FIELD 2026-10-12): the auto-timeout window is CUSTOMIZABLE via
    // a RADIO PICKER — the old tap-to-cycle row looked like static text and users
    // reported the options "don't exist". 0 = stay connected until toggled off.
    val windowOptions = listOf(15, 30, 60, 240, 0)
    // H3.1: the switch COLLECTS the service's observable state — the FGS 30-min
    // auto-timeout flips it OFF live (the old remember{} snapshot lied until the
    // screen was recreated). The service lifecycle is the single writer; no manual
    // mirroring on toggle.
    val liveConnection by com.zcode.android.core.notifications.LiveConnectionService.isRunning.collectAsState()
    var windowPickerOpen by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf(false)
    }
    SettingsRow(
        title = stringResource(R.string.settings_live_window),
        subtitle = stringResource(
            R.string.settings_live_window_sub,
            if (prefs.liveConnectionTimeoutMinutes == 0) stringResource(R.string.settings_live_window_none)
            else stringResource(R.string.settings_live_window_value, prefs.liveConnectionTimeoutMinutes),
        ),
        tag = "settings_live_window",
        onClick = { windowPickerOpen = true },
        enabled = prefs.liveConnectionEnabled || liveConnection,
    )
    if (windowPickerOpen) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { windowPickerOpen = false },
            title = { Text(stringResource(R.string.settings_live_window)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    for (minutes in windowOptions) {
                        val selected = prefs.liveConnectionTimeoutMinutes == minutes
                        PickerRadioRow(
                            label = if (minutes == 0) stringResource(R.string.settings_live_window_none)
                            else stringResource(R.string.settings_live_window_value, minutes),
                            selected = selected,
                            tag = "settings_live_window_opt_$minutes",
                            onClick = {
                                scope.launch {
                                    container.stores.preferencesRepository.update { p ->
                                        p.copy(liveConnectionTimeoutMinutes = minutes)
                                    }
                                }
                                windowPickerOpen = false
                            },
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { windowPickerOpen = false }) {
                    Text(stringResource(com.zcode.android.core.ui.R.string.action_cancel))
                }
            },
        )
    }

    // §24.5/§25.2 + F-VC58-E: Live connection (FGS) — defaults ON so switching apps stays
    // instant; explicit toggle OFF persists `liveConnectionEnabled = false`.
    val notifPermissionLauncher = rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { granted ->
        container.log.info("settings.notifPermission", "granted=$granted")
        if (granted || android.os.Build.VERSION.SDK_INT < 33) {
            runCatching { com.zcode.android.core.notifications.LiveConnectionService.start(context) }
        }
    }
    SwitchRow(
        title = stringResource(R.string.settings_live_connection),
        subtitle = stringResource(R.string.settings_live_connection_sub),
        tag = "settings_live_connection",
        checked = prefs.liveConnectionEnabled,
        onToggle = { want ->
            scope.launch {
                container.stores.preferencesRepository.update { p -> p.copy(liveConnectionEnabled = want) }
            }
            if (want) {
                if (android.os.Build.VERSION.SDK_INT >= 33 &&
                    ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    notifPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    runCatching { com.zcode.android.core.notifications.LiveConnectionService.start(context) }
                }
            } else {
                com.zcode.android.core.notifications.LiveConnectionService.stop(context)
            }
        },
    )

    // §25.3 auto-reconnect probe — the app's ONLY periodic work (≥15 min, network-
    // constrained; §29 no-polling rule).
    SwitchRow(
        title = stringResource(R.string.settings_auto_reconnect),
        subtitle = stringResource(R.string.settings_auto_reconnect_sub),
        tag = "settings_auto_reconnect",
        checked = prefs.autoReconnectProbe,
        onToggle = { want ->
            scope.launch {
                container.stores.preferencesRepository.update { p -> p.copy(autoReconnectProbe = want) }
            }
            if (want) {
                com.zcode.android.core.notifications.ReconnectProbeWorker.schedule(context)
            } else {
                com.zcode.android.core.notifications.ReconnectProbeWorker.cancel(context)
            }
        },
    )

    // §21/§13.3 terminal opt-in (Phase 9) — default OFF; the view-only terminal
    // renders nothing until this is on (never enabled silently).
    SwitchRow(
        title = stringResource(R.string.settings_terminal_opt_in),
        subtitle = stringResource(R.string.settings_terminal_opt_in_sub),
        tag = "settings_terminal_opt_in",
        checked = prefs.terminalOptIn,
        onToggle = { want ->
            scope.launch {
                container.stores.preferencesRepository.update { p -> p.copy(terminalOptIn = want) }
                if (!want) container.terminalPort.detach()
            }
        },
    )

    // ADR-022 gate 3 (G104 executed): the credential-confirmed INPUT opt-in — the
    // second, stricter opt-in. Flipping ON requires the device-credential confirm
    // (BiometricPrompt with the DEVICE_CREDENTIAL fallback; the injected seam is
    // the unit-test pin); a refused/absent confirm FAILS CLOSED. OFF never prompts.
    val credentialConfirm = container.terminalInputCredentialConfirm
    SwitchRow(
        title = stringResource(R.string.settings_terminal_input_opt_in),
        subtitle = stringResource(R.string.settings_terminal_input_opt_in_sub),
        tag = "settings_terminal_input_opt_in",
        checked = prefs.terminalInputOptIn,
        // VC61: the deferred-prompt title resolves in composition (LocalContext.getString
        // inside the coroutine is the flagged pattern).
        val terminalInputConfirmCopy = stringResource(R.string.settings_terminal_input_confirm_title)
        onToggle = { want ->
            scope.launch {
                if (want) {
                    val granted = credentialConfirm?.invoke(terminalInputConfirmCopy) ?: false
                    container.terminalPort.setInputOptIn(enabled = true, granted = granted)
                } else {
                    // OFF never prompts; the controller disarms now (ADR-022 layer 3).
                    container.terminalPort.setInputOptIn(enabled = false, granted = false)
                }
            }
        },
    )

    // §24.4 honest statement (mandatory copy).
    Text(
        text = stringResource(R.string.settings_honest_push),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
    )
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    tag: String,
    checked: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    // N-BG-3 (vc52 Phase 9): the whole row toggles and exposes the checked state —
    // the custom switches were plain views with no checkable/checked a11y state and
    // the label was not tappable.
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(
                value = checked,
                role = androidx.compose.ui.semantics.Role.Switch,
                onValueChange = onToggle,
            )
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onBackground)
            Spacer(Modifier.height(2.dp))
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(8.dp))
        androidx.compose.material3.Switch(
            checked = checked,
            onCheckedChange = null,
            modifier = Modifier.testTag("${tag}_switch"),
        )
    }
}

@Composable
private fun SettingsRow(
    title: String,
    subtitle: String?,
    tag: String,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    /** M5.3: the active-endpoint marker is a semantic badge (TalkBack reads it), not a symbol-only suffix. */
    active: Boolean = false,
) {
    // VC61-S-18: the disabled-emphasis constant, named with its contrast rationale
    // (0.38 alpha keeps the title >= the 4.5:1 floor on both surface pairs).
    val disabledAlpha = 0.38f
    val alpha = if (enabled) 1f else disabledAlpha
    // VC61-S-10/S-23: one merged, role-carrying row for TalkBack — title + subtitle +
    // chevron announce together as a single button, never a separate "›" node.
    val openLabel = stringResource(R.string.settings_row_open_a11y)
    Row(
        Modifier
            .fillMaxWidth()
            .then(
                if (onClick != null && enabled) {
                    Modifier
                        .clickable(onClick = onClick, onClickLabel = openLabel)
                        .semantics(mergeDescendants = true) { role = Role.Button }
                } else {
                    Modifier.semantics(mergeDescendants = true) {}
                },
            )
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onBackground.copy(alpha = alpha))
                if (active) {
                    Spacer(Modifier.width(8.dp))
                    val activeA11y = stringResource(R.string.settings_active_endpoint_a11y)
                    androidx.compose.foundation.layout.Box(
                        Modifier
                            .size(8.dp)
                            .background(MaterialTheme.colorScheme.primary, androidx.compose.foundation.shape.CircleShape)
                            .semantics { contentDescription = activeA11y },
                    )
                }
            }
            if (subtitle != null) {
                Spacer(Modifier.height(2.dp))
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = alpha),
                )
            }
        }
        if (onClick != null) {
            Spacer(Modifier.width(8.dp))
            Text(
                text = "›",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

/**
 * B2.6 seam: the endpoint-switch message banner with its auto-clear. [delay] is
 * injectable so the pin can observe launches without real clocks. [churn] models
 * ANY unrelated parent state change: the original inline code re-ran its launch
 * on EVERY recomposition while visible (timer restarted, dismissals piled up,
 * message vanished abruptly) — the red state replicates that by re-arming per
 * recomposition; the fix keys ONE effect on the message.
 */
@Composable
internal fun AutoDismissMessage(
    message: String?,
    autoDismissMs: Long = 2_500,
    churn: Int = 0,
    onDismiss: () -> Unit,
    delay: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
) {
    if (message == null) return
    androidx.compose.material3.ListItem(
        headlineContent = { Text(message) },
        modifier = Modifier.testTag("settings_switch_message"),
    )
    // B2.6 fix: ONE effect keyed on the message — parent recompositions never
    // re-arm it; the dismissal is exactly once per message, after the full window.
    androidx.compose.runtime.LaunchedEffect(message) {
        delay(autoDismissMs)
        onDismiss()
    }
}

/** Phase 4F (H1.4-phase1): the theme override — light/dark/system radio row (the desktop's settings.appearance.themeMode); applies WITHOUT restart. */
@Composable
private fun AppearanceSection(container: AppContainer) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val prefs by container.stores.preferencesRepository.observe()
        .collectAsState(com.zcode.android.domain.model.AppPreferences())
    var pickerOpen by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    SettingsRow(
        title = stringResource(R.string.settings_theme_row, modeLabel(prefs.themeMode)),
        subtitle = stringResource(R.string.settings_theme_sub),
        tag = "settings_theme",
        onClick = { pickerOpen = true },
    )
    // G36 (vc51): the presentation mode (the desktop's interfaceMode) — office
    // focuses the timeline on summaries/results; coding shows commands/output.
    var modePickerOpen by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    SettingsRow(
        title = stringResource(R.string.settings_interface_mode_row),
        subtitle = stringResource(R.string.settings_interface_mode_sub),
        tag = "settings_interface_mode",
        onClick = { modePickerOpen = true },
    )
    if (modePickerOpen) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { modePickerOpen = false },
            title = { Text(stringResource(R.string.settings_interface_mode_row)) },
            text = {
                Column {
                    for (mode in com.zcode.android.domain.model.AppPreferences.InterfaceMode.entries) {
                        val selected = prefs.interfaceMode == mode
                        Row(
                            Modifier
                                .fillMaxWidth()
                                // N-BH-4: same a11y contract as PickerRadioRow.
                                .selectable(
                                    selected = selected,
                                    role = androidx.compose.ui.semantics.Role.RadioButton,
                                ) {
                                    scope.launch {
                                        container.stores.preferencesRepository.update { p -> p.copy(interfaceMode = mode) }
                                    }
                                    modePickerOpen = false
                                }
                                .padding(vertical = 10.dp)
                                .testTag("settings_interface_mode_${mode.name}"),
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        ) {
                            androidx.compose.material3.RadioButton(selected = selected, onClick = null)
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(when (mode) {
                                com.zcode.android.domain.model.AppPreferences.InterfaceMode.OFFICE -> R.string.settings_interface_mode_office
                                com.zcode.android.domain.model.AppPreferences.InterfaceMode.CODING -> R.string.settings_interface_mode_coding
                            }))
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { modePickerOpen = false }) {
                    Text(stringResource(com.zcode.android.core.ui.R.string.action_cancel)) // VC61-S-16
                }
            },
        )
    }
    if (pickerOpen) {
        ThemePickerDialog(
            current = prefs.themeMode,
            onDismiss = { pickerOpen = false },
        ) { mode ->
            scope.launch { container.stores.preferencesRepository.update { p -> p.copy(themeMode = mode) } }
            pickerOpen = false
        }
    }

    // G37 (vc51): the in-app locale (System / English / 中文) — the zh-CN resources ship;
    // MainActivity re-wraps the base context on the flip (instant-apply via recreate).
    var localePickerOpen by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    SettingsRow(
        title = stringResource(R.string.settings_locale_row),
        subtitle = localeLabel(prefs.appLocale),
        tag = "settings_locale",
        onClick = { localePickerOpen = true },
    )
    if (localePickerOpen) {
        LocalePickerDialog(
            current = prefs.appLocale,
            onDismiss = { localePickerOpen = false },
        ) { locale ->
            scope.launch { container.stores.preferencesRepository.update { p -> p.copy(appLocale = locale) } }
            localePickerOpen = false
        }
    }

    // G38 (vc51): the in-app TEXT SIZE (0.85× / default / 1.15×) on top of the OS scale —
    // instant-apply like the theme (the ZCodeTheme typography is scaled per composition).
    var scalePickerOpen by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    SettingsRow(
        title = stringResource(R.string.settings_fontscale_row),
        subtitle = stringResource(
            R.string.settings_fontscale_value,
            scaleLabel(prefs.fontScale),
        ),
        tag = "settings_fontscale",
        onClick = { scalePickerOpen = true },
    )
    if (scalePickerOpen) {
        FontScalePickerDialog(
            current = prefs.fontScale,
            onDismiss = { scalePickerOpen = false },
        ) { scale ->
            scope.launch { container.stores.preferencesRepository.update { p -> p.copy(fontScale = scale) } }
            scalePickerOpen = false
        }
    }

    // G39 (vc51): the task AGING POLICY over the archive verb (0 = off, manual-only).
    var archivePickerOpen by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    SettingsRow(
        title = stringResource(R.string.settings_autoarchive_row),
        subtitle = autoArchiveLabel(prefs.taskAutoArchiveDays),
        tag = "settings_autoarchive",
        onClick = { archivePickerOpen = true },
    )
    if (archivePickerOpen) {
        AutoArchivePickerDialog(
            current = prefs.taskAutoArchiveDays,
            onDismiss = { archivePickerOpen = false },
        ) { days ->
            scope.launch { container.stores.preferencesRepository.update { p -> p.copy(taskAutoArchiveDays = days) } }
            archivePickerOpen = false
        }
    }
}

@Composable
private fun modeLabel(mode: com.zcode.android.domain.model.AppPreferences.ThemeMode): String = stringResource(
    when (mode) {
        com.zcode.android.domain.model.AppPreferences.ThemeMode.LIGHT -> R.string.settings_theme_light
        com.zcode.android.domain.model.AppPreferences.ThemeMode.DARK -> R.string.settings_theme_dark
        com.zcode.android.domain.model.AppPreferences.ThemeMode.ZAI_LIGHT -> R.string.settings_theme_zai_light
        com.zcode.android.domain.model.AppPreferences.ThemeMode.ZAI_DARK -> R.string.settings_theme_zai_dark
        com.zcode.android.domain.model.AppPreferences.ThemeMode.SYSTEM -> R.string.settings_theme_system
    },
)

@Composable
private fun localeLabel(locale: com.zcode.android.domain.model.AppPreferences.AppLocale): String = stringResource(
    when (locale) {
        com.zcode.android.domain.model.AppPreferences.AppLocale.SYSTEM -> R.string.settings_locale_system
        com.zcode.android.domain.model.AppPreferences.AppLocale.EN -> R.string.settings_locale_en
        com.zcode.android.domain.model.AppPreferences.AppLocale.ZH_RCN -> R.string.settings_locale_zh
    },
)

@Composable
private fun scaleLabel(scale: Float): String = when {
    scale < 1f -> stringResource(R.string.settings_fontscale_small)
    scale > 1f -> stringResource(R.string.settings_fontscale_large)
    else -> stringResource(R.string.settings_fontscale_default)
}

@Composable
private fun autoArchiveLabel(days: Int): String = when (days) {
    0 -> stringResource(R.string.settings_autoarchive_off)
    else -> stringResource(R.string.settings_autoarchive_days, days)
}

/** G37 (vc51): the Language picker (System / English / 中文) — the testable surface. */
@Composable
internal fun LocalePickerDialog(
    current: com.zcode.android.domain.model.AppPreferences.AppLocale,
    onDismiss: () -> Unit,
    onPick: (com.zcode.android.domain.model.AppPreferences.AppLocale) -> Unit,
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_locale_row)) },
        text = {
            Column {
                for (locale in com.zcode.android.domain.model.AppPreferences.AppLocale.entries) {
                    PickerRadioRow(
                        selected = current == locale,
                        label = localeLabel(locale),
                        tag = "settings_locale_${locale.name}",
                        onClick = { onPick(locale) },
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(com.zcode.android.core.ui.R.string.action_cancel))
            }
        },
    )
}

/** G38 (vc51): the Text-size picker (0.85× / 1.0× / 1.15×). */
@Composable
internal fun FontScalePickerDialog(
    current: Float,
    onDismiss: () -> Unit,
    onPick: (Float) -> Unit,
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_fontscale_row)) },
        text = {
            Column {
                for (scale in listOf(0.85f, 1f, 1.15f)) {
                    PickerRadioRow(
                        selected = kotlin.math.abs(current - scale) < 0.001f,
                        label = scaleLabel(scale),
                        tag = "settings_fontscale_${(scale * 1000).toInt()}",
                        onClick = { onPick(scale) },
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(com.zcode.android.core.ui.R.string.action_cancel))
            }
        },
    )
}

/** G39 (vc51): the task auto-archive policy picker (0 = off | 3 | 7 | 14 | 30). */
@Composable
internal fun AutoArchivePickerDialog(
    current: Int,
    onDismiss: () -> Unit,
    onPick: (Int) -> Unit,
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_autoarchive_row)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                for (days in listOf(0, 3, 7, 14, 30)) {
                    PickerRadioRow(
                        selected = current == days,
                        label = autoArchiveLabel(days),
                        tag = "settings_autoarchive_$days",
                        onClick = { onPick(days) },
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(com.zcode.android.core.ui.R.string.action_cancel))
            }
        },
    )
}

/** THEME-ZAI: the theme picker (Light/Dark/System + the zai variants — ThemeMode.entries). */
@Composable
internal fun ThemePickerDialog(
    current: com.zcode.android.domain.model.AppPreferences.ThemeMode,
    onDismiss: () -> Unit,
    onPick: (com.zcode.android.domain.model.AppPreferences.ThemeMode) -> Unit,
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_theme_row_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                for (mode in com.zcode.android.domain.model.AppPreferences.ThemeMode.entries) {
                    PickerRadioRow(
                        selected = current == mode,
                        label = modeLabel(mode),
                        tag = "settings_theme_${mode.name}",
                        onClick = { onPick(mode) },
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(com.zcode.android.core.ui.R.string.action_cancel))
            }
        },
    )
}

@Composable
private fun PickerRadioRow(selected: Boolean, label: String, tag: String, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            // N-BH-4 (vc52 Phase 9): the ROW exposes the selected state with the
            // RadioButton role — clickable-only rows exposed no checked state to
            // TalkBack (the presentation-mode dialog announced nothing).
            .selectable(selected = selected, role = androidx.compose.ui.semantics.Role.RadioButton, onClick = onClick)
            .padding(vertical = 10.dp)
            .testTag(tag),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        androidx.compose.material3.RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(8.dp))
        Text(label)
    }
}

/**
 * G4/AC6 (vc51): the default interaction behavior — the desktop's
 * `settings.zcodeInteractionBehavior` (Queue = hold follow-ups, Guide = steer the running
 * turn). Null = follow the desktop (no local default; the pre-G4 behavior).
 */
@Composable
private fun InteractionBehaviorSection(container: AppContainer) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val prefs by container.stores.preferencesRepository.observe()
        .collectAsState(com.zcode.android.domain.model.AppPreferences())
    var pickerOpen by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    @androidx.compose.runtime.Composable
    fun behaviorLabel(behavior: String?): String = stringResource(
        when (behavior) {
            "queue" -> R.string.settings_interaction_queue
            "guide" -> R.string.settings_interaction_guide
            else -> R.string.settings_interaction_desktop
        },
    )
    SettingsRow(
        title = stringResource(R.string.settings_interaction_row, behaviorLabel(prefs.interactionBehavior)),
        subtitle = stringResource(R.string.settings_interaction_sub),
        tag = "settings_interaction_behavior",
        onClick = { pickerOpen = true },
    )
    if (pickerOpen) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pickerOpen = false },
        title = { Text(stringResource(R.string.settings_interaction_row_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                val options: List<String?> = listOf(null, "queue", "guide")
                for (behavior in options) {
                    PickerRadioRow(
                        selected = prefs.interactionBehavior == behavior,
                        label = behaviorLabel(behavior),
                        tag = "settings_interaction_${behavior ?: "desktop"}",
                        onClick = {
                            scope.launch {
                                container.stores.preferencesRepository.update { p -> p.copy(interactionBehavior = behavior) }
                            }
                            pickerOpen = false
                        },
                    )
                }
            }
        },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { pickerOpen = false }) {
                    Text(stringResource(com.zcode.android.core.ui.R.string.action_cancel))
                }
            },
        )
    }
}

/**
 * F-37-F (§27): the screenshot-protection switch — default ON. MainActivity observes the
 * preference and applies FLAG_SECURE live (no restart): Recents shows a blank card and
 * screenshots / screen recording capture nothing while it is on.
 */
@Composable
private fun ScreenshotProtectionToggle(container: AppContainer) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val prefs by container.stores.preferencesRepository.observe()
        .collectAsState(initial = com.zcode.android.domain.model.AppPreferences())
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag("settings_privacy_screenshot"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(R.string.settings_privacy_screenshot),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                stringResource(R.string.settings_privacy_screenshot_sub),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(8.dp))
        androidx.compose.material3.Switch(
            checked = prefs.screenshotProtection,
            onCheckedChange = { checked ->
                scope.launch {
                    container.stores.preferencesRepository.update { p -> p.copy(screenshotProtection = checked) }
                }
            },
            modifier = Modifier.testTag("settings_privacy_screenshot_switch"),
        )
    }
}

/** Phase 4F: one per-category notification switch (the desktop's per-category prefs). */
@Composable
private fun CategoryToggle(
    label: String,
    checked: Boolean,
    tag: String,
    blocked: Boolean = false,
    onChange: (Boolean) -> Unit,
) {
    // U5 (verification pass 2, 2026-10-21): the list's 16dp horizontal inset — without it
    // the three category rows rendered flush against both screen edges (label at x=0,
    // the switch's track on the right edge) between properly inset neighbours.
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .testTag(tag),
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceBetween,
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            // F-33-G: the EFFECTIVE state — Android blocks every category; say so.
            if (blocked) {
                Text(
                    stringResource(R.string.settings_notif_blocked_sub),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        // F-33-G: never render ON while Android blocks the app's notifications — the
        // stored preference is kept and shows again the moment notifications are on.
        androidx.compose.material3.Switch(
            checked = checked && !blocked,
            onCheckedChange = onChange,
            enabled = !blocked,
            modifier = Modifier.testTag("${tag}_switch"),
        )
    }
}

/**
 * G68 (vc52 Phase 12): the OPT-IN self-report toggle (privacy section) — default
 * OFF, the analytics-free disclosure copy in the subtitle. The pref gates both
 * senders (the conversation-open view-state update + the socket-close diagnostic).
 */
@Composable
private fun SelfReportSection(container: AppContainer) {
    val prefs by container.stores.preferencesRepository.observe().collectAsState(initial = com.zcode.android.domain.model.AppPreferences())
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    SwitchRow(
        title = stringResource(R.string.settings_self_report_row),
        subtitle = stringResource(R.string.settings_self_report_sub),
        tag = "settings_self_report",
        checked = prefs.mobileSelfReport,
        onToggle = { on ->
            scope.launch { container.stores.preferencesRepository.update { p -> p.copy(mobileSelfReport = on) } }
        },
    )
}

/**
 * VC61-S-05: the update failure copy. The controller emits stable tokens (or the
 * downloader's raw detail); the raw exception strings never render — the tokens map
 * to localized copy, everything else runs through the fault classifier.
 */
@Composable
internal fun updateFailureCopy(detail: String): String = when (detail) {
    com.zcode.android.app.update.AppUpdateController.DETAIL_CHECK_UNREACHABLE ->
        stringResource(com.zcode.android.app.R.string.conn_update_failed_check)
    com.zcode.android.app.update.AppUpdateController.DETAIL_INSTALL_HANDOFF ->
        stringResource(com.zcode.android.app.R.string.conn_update_failed_install)
    else -> stringResource(com.zcode.android.app.R.string.conn_update_failed, friendlyFaultMessage(detail))
}
