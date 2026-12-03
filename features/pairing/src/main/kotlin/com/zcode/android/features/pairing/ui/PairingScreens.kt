package com.zcode.android.features.pairing.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.zcode.android.features.pairing.PairingViewModel
import com.zcode.android.features.pairing.flow.PairingFlow
import com.zcode.android.features.pairing.R
import com.zcode.android.core.ui.components.ZCodeOutlinedButton
import com.zcode.android.core.ui.components.ZCodeButton

/**
 * Pairing screens — §18.3 (Welcome/Pairing row) + §2.6 journey states E1–E7.
 * One composable per machine state; the host renders exactly the current state.
 * Restraint: flat surfaces, one accent, no decoration (native-first, §18.1).
 */
@Composable
fun PairingHost(vm: PairingViewModel, scannerContent: @Composable (() -> Unit)?) {
    val state by vm.state.collectAsState()
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        when (val s = state) {
            is PairingFlow.State.Welcome -> WelcomeScreen(s, vm)
            PairingFlow.State.CameraPermissionNeeded -> CameraNeededScreen(vm)
            PairingFlow.State.Scanning -> ScanScreen(vm, scannerContent)
            is PairingFlow.State.ManualEntry -> ManualEntryScreen(s, vm)
            PairingFlow.State.Validating -> ProgressScreen(stringResource(R.string.validating_title))
            is PairingFlow.State.Rejected -> RejectedScreen(s, vm)
            is PairingFlow.State.StaleWarning -> StaleScreen(s, vm)
            is PairingFlow.State.CompatBlocked -> CompatBlockedScreen(s, vm)
            is PairingFlow.State.CompatAboveTested -> CompatAboveScreen(s, vm)
            is PairingFlow.State.AccountSignIn -> AccountSignInScreen(s, vm)
            is PairingFlow.State.DevicePicker -> DevicePickerScreen(s, vm)
            is PairingFlow.State.SecuritySetup -> SecuritySetupScreen(s, vm)
            PairingFlow.State.Connecting -> ProgressScreen(stringResource(R.string.connecting_title))
            is PairingFlow.State.ConnectFailed -> ConnectFailedScreen(s, vm)
            PairingFlow.State.TakenOver -> TakenOverScreen(vm)
            is PairingFlow.State.Connected -> ConnectedScreen(s, vm)
            is PairingFlow.State.UnpairConfirm -> UnpairConfirmScreen(s, vm)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PairingTitle() {
    TopAppBar(title = { Text(stringResource(R.string.pairing_title)) })
}

@Composable
private fun WelcomeScreen(s: PairingFlow.State.Welcome, vm: PairingViewModel) {
    val securityExplainerA11y = stringResource(R.string.security_explainer_a11y)
    Scaffold(topBar = { PairingTitle() }) { pad ->
        Column(
            modifier = Modifier
                .padding(pad)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // M1.2 (Phase 6D): the small Z mark — the README brand claim is now code.
            com.zcode.android.core.ui.components.ZMark(
                modifier = Modifier.testTag("z_mark"),
            )
            Text(
                stringResource(R.string.welcome_heading),
                style = MaterialTheme.typography.headlineSmall,
            )
            Text(
                stringResource(R.string.welcome_explainer),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.semantics { contentDescription = securityExplainerA11y },
            )
            if (s.link != null) {
                Card(colors = CardDefaults.cardColors()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            stringResource(R.string.welcome_resumed_with, s.link.desktopName),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        ZCodeButton(onClick = { vm.dispatch(PairingFlow.Event.RetryRequested) }, modifier = Modifier.testTag("resume-connect")) {
                            Text(stringResource(R.string.action_connect))
                        }
                        ZCodeOutlinedButton(onClick = { vm.dispatch(PairingFlow.Event.UnpairRequested) }, modifier = Modifier.testTag("resume-unpair")) {
                            Text(stringResource(R.string.action_unpair))
                        }
                    }
                }
            }
            if (s.account != null) {
                Card(colors = CardDefaults.cardColors()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            stringResource(R.string.welcome_signed_in_as, s.account.displayName),
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.testTag("welcome-account-name"),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ZCodeButton(
                                onClick = { vm.dispatch(PairingFlow.Event.OpenDevicePicker) },
                                modifier = Modifier.testTag("open-devices"),
                            ) {
                                Text(stringResource(R.string.action_choose_desktop))
                            }
                            ZCodeOutlinedButton(
                                onClick = { vm.dispatch(PairingFlow.Event.SignOutAccount) },
                                modifier = Modifier.testTag("account-signout"),
                            ) {
                                Text(stringResource(R.string.action_sign_out))
                            }
                        }
                    }
                }
            }
            ZCodeButton(onClick = { vm.dispatch(PairingFlow.Event.StartScan) }, modifier = Modifier.fillMaxWidth().testTag("start-scan")) {
                Text(stringResource(R.string.action_scan_qr))
            }
            ZCodeOutlinedButton(onClick = { vm.dispatch(PairingFlow.Event.OpenManualEntry) }, modifier = Modifier.fillMaxWidth().testTag("open-manual")) {
                Text(stringResource(R.string.action_enter_link))
            }
            if (s.account == null) {
                ZCodeOutlinedButton(
                    onClick = { vm.dispatch(PairingFlow.Event.OpenAccountSignIn()) },
                    modifier = Modifier.fillMaxWidth().testTag("account-signin"),
                ) {
                    Text(stringResource(R.string.action_sign_in_account))
                }
            }
        }
    }
}

@Composable
private fun CameraNeededScreen(vm: PairingViewModel) {
    Scaffold(topBar = { PairingTitle() }) { pad ->
        Column(
            modifier = Modifier.padding(pad).fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.camera_needed_title), style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.camera_needed_rationale), style = MaterialTheme.typography.bodyMedium)
            ZCodeButton(
                onClick = { vm.dispatch(PairingFlow.Event.CameraPermissionGranted) }, // re-asks via host launcher
                modifier = Modifier.fillMaxWidth().testTag("retry-camera"),
            ) { Text(stringResource(R.string.action_grant_camera)) }
            ZCodeOutlinedButton(
                onClick = { vm.dispatch(PairingFlow.Event.OpenManualEntry) },
                modifier = Modifier.fillMaxWidth().testTag("manual-from-camera"),
            ) { Text(stringResource(R.string.action_use_manual)) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ScanScreen(vm: PairingViewModel, scannerContent: @Composable (() -> Unit)?) {
    Scaffold(topBar = { PairingTitle() }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            if (scannerContent != null) {
                scannerContent()
            }
            Text(
                stringResource(R.string.scan_hint),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 24.dp),
            )
            ZCodeOutlinedButton(
                onClick = { vm.dispatch(PairingFlow.Event.OpenManualEntry) },
                modifier = Modifier.padding(24.dp).fillMaxWidth().testTag("manual-from-scan"),
            ) { Text(stringResource(R.string.action_use_manual)) }
        }
    }
}

@Composable
private fun ManualEntryScreen(s: PairingFlow.State.ManualEntry, vm: PairingViewModel) {
    Scaffold(topBar = { PairingTitle() }) { pad ->
        Column(
            modifier = Modifier.padding(pad).fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.manual_title), style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.manual_hint), style = MaterialTheme.typography.bodyMedium)
            // F-37-C: the link carries the sid + passHash (the QR-equivalent credential) —
            // masked, password IME (never learned or suggested), reveal re-masks on blur.
            com.zcode.android.core.ui.components.SecretTextField(
                value = s.draft,
                onValueChange = { vm.dispatch(PairingFlow.Event.DraftChanged(it)) },
                label = { Text(stringResource(R.string.manual_field_label)) },
                isError = s.error != null,
                supportingText = s.error?.let { msg -> { Text(msg) } },
                singleLine = false,
                minLines = 3,
                modifier = Modifier.fillMaxWidth().testTag("manual-field"),
                revealTag = "manual-field-reveal",
            )
            ZCodeButton(
                onClick = { vm.dispatch(PairingFlow.Event.QrDecoded(s.draft)) },
                enabled = s.draft.isNotBlank(),
                modifier = Modifier.fillMaxWidth().testTag("manual-submit"),
            ) { Text(stringResource(R.string.action_validate)) }
            ZCodeOutlinedButton(
                onClick = { vm.dispatch(PairingFlow.Event.CancelScan) },
                modifier = Modifier.fillMaxWidth().testTag("manual-cancel"),
            ) { Text(stringResource(R.string.action_cancel)) }
        }
    }
}

@Composable
private fun ProgressScreen(text: String) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator()
        Text(text, textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun RejectedScreen(s: PairingFlow.State.Rejected, vm: PairingViewModel) {
    Scaffold(topBar = { PairingTitle() }) { pad ->
        Column(
            modifier = Modifier.padding(pad).fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.rejected_title), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.error)
            Text(stringResource(R.string.rejected_format), style = MaterialTheme.typography.bodyMedium)
            Text(s.detail, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("reject-detail"))
            ZCodeButton(
                onClick = { vm.dispatch(PairingFlow.Event.StartScan) },
                modifier = Modifier.fillMaxWidth().testTag("rejected-rescan"),
            ) { Text(stringResource(R.string.action_rescan)) }
            ZCodeOutlinedButton(
                onClick = { vm.dispatch(PairingFlow.Event.OpenManualEntry) },
                modifier = Modifier.fillMaxWidth().testTag("rejected-edit"),
            ) { Text(stringResource(R.string.action_enter_link)) }
        }
    }
}

@Composable
private fun StaleScreen(s: PairingFlow.State.StaleWarning, vm: PairingViewModel) {
    Scaffold(topBar = { PairingTitle() }) { pad ->
        Column(
            modifier = Modifier.padding(pad).fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.stale_title), style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.stale_detail), style = MaterialTheme.typography.bodyMedium)
            Text(
                "${s.link.desktopName} · ${s.link.desktopAppVersion}",
                style = MaterialTheme.typography.bodySmall,
            )
            ZCodeButton(
                onClick = { vm.dispatch(PairingFlow.Event.StaleAccepted) },
                modifier = Modifier.fillMaxWidth().testTag("stale-continue"),
            ) { Text(stringResource(R.string.action_continue_anyway)) }
            ZCodeOutlinedButton(
                onClick = { vm.dispatch(PairingFlow.Event.StartScan) },
                modifier = Modifier.fillMaxWidth().testTag("stale-rescan"),
            ) { Text(stringResource(R.string.action_rescan)) }
        }
    }
}

@Composable
private fun CompatBlockedScreen(s: PairingFlow.State.CompatBlocked, vm: PairingViewModel) {
    Scaffold(topBar = { PairingTitle() }) { pad ->
        Column(
            modifier = Modifier.padding(pad).fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.compat_blocked_title), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.error)
            Text(
                // B2.10: the boundary comes from the gate (through the port), never
                // a UI literal; blank falls back to the blocked version's own copy.
                stringResource(
                    R.string.compat_blocked_detail,
                    s.version,
                    s.minSupported?.takeIf { it.isNotBlank() } ?: s.version,
                ),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("compat-detail"),
            )
            ZCodeOutlinedButton(
                onClick = { vm.dispatch(PairingFlow.Event.CancelScan) },
                modifier = Modifier.fillMaxWidth().testTag("compat-close"),
            ) { Text(stringResource(R.string.action_cancel)) }
        }
    }
}

@Composable
private fun CompatAboveScreen(s: PairingFlow.State.CompatAboveTested, vm: PairingViewModel) {
    Scaffold(topBar = { PairingTitle() }) { pad ->
        Column(
            modifier = Modifier.padding(pad).fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.compat_above_title), style = MaterialTheme.typography.headlineSmall)
            Text(
                stringResource(
                    R.string.compat_above_detail,
                    s.link.desktopAppVersion,
                    s.maxTestedDesktop?.takeIf { it.isNotBlank() } ?: s.link.desktopAppVersion,
                ),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("compat-above-detail"),
            )
            ZCodeButton(
                onClick = { vm.dispatch(PairingFlow.Event.CompatAccepted) },
                modifier = Modifier.fillMaxWidth().testTag("compat-continue"),
            ) { Text(stringResource(R.string.action_continue_anyway)) }
            ZCodeOutlinedButton(
                onClick = { vm.dispatch(PairingFlow.Event.StartScan) },
                modifier = Modifier.fillMaxWidth().testTag("compat-above-rescan"),
            ) { Text(stringResource(R.string.action_rescan)) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AccountSignInScreen(s: PairingFlow.State.AccountSignIn, vm: PairingViewModel) {
    Scaffold(topBar = { PairingTitle() }) { pad ->
        Column(
            modifier = Modifier
                .padding(pad)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                stringResource(R.string.account_signin_title),
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.testTag("account-signin-title"),
            )
            Text(
                if (s.pendingLink != null) {
                    stringResource(R.string.account_signin_for_desktop, s.pendingLink.desktopName)
                } else {
                    stringResource(R.string.account_signin_body)
                },
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                stringResource(R.string.account_region_label),
                style = MaterialTheme.typography.labelLarge,
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                listOf(
                    PairingFlow.AuthRegion.GLOBAL to R.string.account_region_global,
                    PairingFlow.AuthRegion.CHINA to R.string.account_region_china,
                    PairingFlow.AuthRegion.BIGMODEL to R.string.account_region_bigmodel,
                ).forEach { (region, labelRes) ->
                    FilterChip(
                        selected = s.selectedRegion == region,
                        enabled = !s.waitingInBrowser,
                        onClick = { vm.dispatch(PairingFlow.Event.SelectAuthRegion(region)) },
                        label = { Text(stringResource(labelRes)) },
                        modifier = Modifier.testTag("region-${region.wireId}"),
                    )
                }
            }
            if (s.waitingInBrowser) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.testTag("oauth-waiting"),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text(
                        stringResource(R.string.account_signin_waiting),
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
                Text(
                    stringResource(R.string.account_signin_waiting_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ZCodeOutlinedButton(
                    onClick = { vm.dispatch(PairingFlow.Event.CancelBrowserSignIn) },
                    modifier = Modifier.fillMaxWidth().testTag("oauth-cancel"),
                ) { Text(stringResource(R.string.action_cancel)) }
            } else {
                ZCodeButton(
                    onClick = { vm.dispatch(PairingFlow.Event.StartBrowserSignIn) },
                    modifier = Modifier.fillMaxWidth().testTag("oauth-start"),
                ) { Text(stringResource(R.string.action_authorize_browser)) }
                ZCodeOutlinedButton(
                    onClick = { vm.dispatch(PairingFlow.Event.CancelScan) },
                    modifier = Modifier.fillMaxWidth().testTag("oauth-back"),
                ) { Text(stringResource(R.string.action_cancel)) }
            }
            if (!s.error.isNullOrBlank()) {
                Text(
                    // VC61-S-06: localized copy rides the key; English stays the fallback.
                    s.messageKey?.let { stringResource(com.zcode.android.core.ui.components.userMessageRes(it)) }
                        ?: s.error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("oauth-error"),
                )
            }
        }
    }
}

@Composable
private fun DevicePickerScreen(s: PairingFlow.State.DevicePicker, vm: PairingViewModel) {
    Scaffold(topBar = { PairingTitle() }) { pad ->
        Column(
            modifier = Modifier
                .padding(pad)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                stringResource(R.string.device_picker_title),
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.testTag("device-picker-title"),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.device_picker_signed_in, s.account.displayName),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(
                    onClick = { vm.dispatch(PairingFlow.Event.SignOutAccount) },
                    modifier = Modifier.testTag("devices-switch-account"),
                ) { Text(stringResource(R.string.action_switch_account)) }
            }
            if (s.loading) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.testTag("devices-loading"),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text(stringResource(R.string.device_picker_loading), style = MaterialTheme.typography.bodyMedium)
                }
            } else if (s.devices.isEmpty()) {
                Text(
                    stringResource(R.string.device_picker_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("devices-empty"),
                )
            } else {
                for (device in s.devices) {
                    Card(colors = CardDefaults.cardColors(), modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(device.name, style = MaterialTheme.typography.titleMedium)
                                Text(
                                    text = stringResource(
                                        if (device.online) R.string.device_status_online else R.string.device_status_offline,
                                    ),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (device.online) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            val metaLine = listOfNotNull(device.platform, device.version).joinToString(" · ")
                            if (metaLine.isNotEmpty()) {
                                Text(
                                    metaLine,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (device.online) {
                                ZCodeButton(
                                    onClick = { vm.dispatch(PairingFlow.Event.SelectRemoteDevice(device)) },
                                    modifier = Modifier.fillMaxWidth().testTag("device-connect-${device.deviceSid}"),
                                ) { Text(stringResource(R.string.action_connect)) }
                            }
                        }
                    }
                }
            }
            if (!s.error.isNullOrBlank()) {
                Text(
                    // VC61-S-06: the localized copy rides the key; the English state
                    // message stays the fallback.
                    s.messageKey?.let { stringResource(com.zcode.android.core.ui.components.userMessageRes(it)) }
                        ?: s.error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("devices-error"),
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ZCodeOutlinedButton(
                    onClick = { vm.dispatch(PairingFlow.Event.RefreshDevices) },
                    modifier = Modifier.weight(1f).testTag("devices-refresh"),
                ) { Text(stringResource(R.string.action_refresh_devices)) }
                Spacer(Modifier.width(4.dp))
                ZCodeOutlinedButton(
                    onClick = { vm.dispatch(PairingFlow.Event.StartScan) },
                    modifier = Modifier.weight(1f).testTag("devices-scan"),
                ) { Text(stringResource(R.string.action_scan_qr)) }
            }
            ZCodeOutlinedButton(
                onClick = { vm.dispatch(PairingFlow.Event.CancelScan) },
                modifier = Modifier.fillMaxWidth().testTag("devices-back"),
            ) { Text(stringResource(R.string.action_cancel)) }
        }
    }
}

@Composable
private fun SecuritySetupScreen(s: PairingFlow.State.SecuritySetup, vm: PairingViewModel) {
    Scaffold(topBar = { PairingTitle() }) { pad ->
        Column(
            modifier = Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.setup_title), style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.setup_body), style = MaterialTheme.typography.bodyMedium)
            if (s.requireE7Consent) {
                // E7 — explicit reduced-security consent; never a silent fallback (INV-14).
                Card(colors = CardDefaults.cardColors()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.setup_no_lock_title), style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(R.string.setup_no_lock_detail), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                ZCodeButton(
                    onClick = { vm.dispatch(PairingFlow.Event.SecurityConfirmed(reducedSecurityConsent = true)) },
                    modifier = Modifier.fillMaxWidth().testTag("consent-reduced"),
                ) { Text(stringResource(R.string.action_accept_reduced)) }
            } else {
                if (s.offerBiometricEnrollment) {
                    Text(stringResource(R.string.setup_biometric_offer), style = MaterialTheme.typography.bodyMedium)
                }
                ZCodeButton(
                    onClick = { vm.dispatch(PairingFlow.Event.SecurityConfirmed(reducedSecurityConsent = false)) },
                    modifier = Modifier.fillMaxWidth().testTag("setup-confirm"),
                ) { Text(stringResource(R.string.action_continue_anyway)) }
            }
            ZCodeOutlinedButton(
                onClick = { vm.dispatch(PairingFlow.Event.CancelScan) },
                modifier = Modifier.fillMaxWidth().testTag("setup-cancel"),
            ) { Text(stringResource(R.string.action_cancel)) }
        }
    }
}

@Composable
private fun ConnectFailedScreen(s: PairingFlow.State.ConnectFailed, vm: PairingViewModel) {
    Scaffold(topBar = { PairingTitle() }) { pad ->
        Column(
            modifier = Modifier.padding(pad).fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                if (s.error.rePair) stringResource(R.string.connect_failed_repair_title) else stringResource(R.string.connect_failed_retry_title),
                style = MaterialTheme.typography.headlineSmall,
                color = if (s.error.rePair) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            )
            if (s.error.rePair) {
                Text(stringResource(R.string.connect_failed_repair_detail), style = MaterialTheme.typography.bodyMedium)
            }
            Text(
                errorUserMessageForView(s.error),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("fail-message"),
            )
            if (s.error.retryable) {
                ZCodeButton(
                    onClick = { vm.dispatch(PairingFlow.Event.RetryRequested) },
                    modifier = Modifier.fillMaxWidth().testTag("fail-retry"),
                ) { Text(stringResource(R.string.action_retry)) }
            }
            // E1-hint (Phase 4G): a stale QR is the DESKTOP's to refresh (the
            // web-remote section already has refreshQr + confirm) — the failure state
            // must SAY so instead of dead-ending into a blind re-scan loop.
            if (s.error.rePair) {
                Text(
                    stringResource(R.string.pair_expired_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("fail-refresh-hint"),
                )
            }
            // F-VC55-B/C: when a V2 connection failed because the account session expired
            // or doesn't own this desktop, offer one-tap "Switch account" right here!
            val accountAuthFailure = s.error.messageKey == com.zcode.android.core.common.error.UserMessageKey.ACCOUNT_SIGN_IN_REQUIRED ||
                s.error.messageKey == com.zcode.android.core.common.error.UserMessageKey.ACCOUNT_DEVICE_NOT_OWNED
            if (accountAuthFailure) {
                ZCodeButton(
                    onClick = {
                        vm.dispatch(
                            PairingFlow.Event.OpenAccountSignIn(
                                origin = s.link?.origin?.ifBlank { PairingFlow.DEFAULT_ORIGIN } ?: PairingFlow.DEFAULT_ORIGIN,
                                pendingLink = s.link,
                            ),
                        )
                    },
                    modifier = Modifier.fillMaxWidth().testTag("fail-switch-account"),
                ) { Text(stringResource(R.string.action_switch_account)) }
            }
            ZCodeOutlinedButton(
                onClick = { vm.dispatch(PairingFlow.Event.StartScan) },
                modifier = Modifier.fillMaxWidth().testTag("fail-rescan"),
            ) { Text(stringResource(R.string.action_rescan)) }
        }
    }
}

@Composable
private fun TakenOverScreen(vm: PairingViewModel) {
    Scaffold(topBar = { PairingTitle() }) { pad ->
        Column(
            modifier = Modifier.padding(pad).fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.takenover_title), style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.takenover_detail), style = MaterialTheme.typography.bodyMedium)
            ZCodeButton(
                onClick = { vm.dispatch(PairingFlow.Event.TakeOverRequested) },
                modifier = Modifier.fillMaxWidth().testTag("takeover-reconnect"),
            ) { Text(stringResource(R.string.action_takeover_back)) }
            ZCodeOutlinedButton(
                onClick = { vm.dispatch(PairingFlow.Event.DismissTakenOver) },
                modifier = Modifier.fillMaxWidth().testTag("takeover-dismiss"),
            ) { Text(stringResource(R.string.action_dismiss)) }
        }
    }
}

@Composable
private fun ConnectedScreen(s: PairingFlow.State.Connected, vm: PairingViewModel) {
    Scaffold(topBar = { PairingTitle() }) { pad ->
        Column(
            modifier = Modifier.padding(pad).fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.connected_title), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.primary)
            Text(
                stringResource(R.string.connected_detail, s.link.desktopName),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("connected-detail"),
            )
            ZCodeOutlinedButton(
                onClick = { vm.dispatch(PairingFlow.Event.UnpairRequested) },
                modifier = Modifier.fillMaxWidth().testTag("connected-unpair"),
            ) { Text(stringResource(R.string.action_unpair)) }
        }
    }
}

@Composable
private fun UnpairConfirmScreen(s: PairingFlow.State.UnpairConfirm, vm: PairingViewModel) {
    Scaffold(topBar = { PairingTitle() }) { pad ->
        Column(
            modifier = Modifier.padding(pad).fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.unpair_title), style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.unpair_detail), style = MaterialTheme.typography.bodyMedium)
            ZCodeButton(
                onClick = { vm.dispatch(PairingFlow.Event.UnpairConfirmed) },
                modifier = Modifier.fillMaxWidth().testTag("unpair-confirm"),
            ) { Text(stringResource(R.string.action_unpair_confirm)) }
            ZCodeOutlinedButton(
                onClick = { vm.dispatch(PairingFlow.Event.UnpairCancelled) },
                modifier = Modifier.fillMaxWidth().testTag("unpair-cancel"),
            ) { Text(stringResource(R.string.action_cancel)) }
        }
    }
}

/** C5-i18n: the pairing ErrorView's copy per locale; `userMessage` is the English fallback. */
@Composable
private fun errorUserMessageForView(e: PairingFlow.ErrorView): String =
    e.messageKey?.let { stringResource(com.zcode.android.core.ui.components.userMessageRes(it), *e.messageArgs.toTypedArray()) } ?: e.userMessage
