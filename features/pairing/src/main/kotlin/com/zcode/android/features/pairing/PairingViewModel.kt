package com.zcode.android.features.pairing

import com.zcode.android.features.pairing.flow.PairingFlow
import com.zcode.android.features.pairing.port.PairingPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * PairingViewModel — binds the pure [PairingFlow] reducer to the [PairingPort].
 * Plain state holder (manual DI, no framework — §10.1); all coroutine work runs in
 * the injected scope; UI observes [state].
 */
class PairingViewModel(
    private val port: PairingPort,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow<PairingFlow.State>(
        PairingFlow.initial(port.pairedEndpoint.value, port.signedInAccount.value),
    )
    val state: StateFlow<PairingFlow.State> = _state

    init {
        // F-VC54-H (field 2026-11-29): mirror the port's pairedEndpoint flow into the
        // machine for RESUME-shaped states only — an in-flight pairing journey is never yanked.
        // UNDISPATCHED attaches the StateFlow collector synchronously at construction so an
        // immediate state mutation never races registration on another dispatcher.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            port.pairedEndpoint.collect { view ->
                val current = _state.value
                when {
                    view == null && current.link != null &&
                        (current is PairingFlow.State.Welcome || current is PairingFlow.State.Connected) ->
                        _state.value = PairingFlow.State.Welcome(null, port.signedInAccount.value)
                    view != null && current is PairingFlow.State.Welcome && current.link == null ->
                        _state.value = current.copy(link = view)
                }
            }
        }
        // F-VC55-B: mirror signed-in ZCode account changes into Welcome (never yank in-flight).
        if (port.signedInAccount !== PairingPort.EMPTY_ACCOUNT_FLOW) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                port.signedInAccount.collect { account ->
                    val current = _state.value
                    if (current is PairingFlow.State.Welcome && current.account != account) {
                        _state.value = current.copy(account = account)
                    }
                }
            }
        }
    }

    /** Link for the in-flight connect attempt (rides out of SecuritySetup). */
    private var pendingLink: PairingFlow.LinkView? = null
    private var connectJob: Job? = null
    private var signInJob: Job? = null
    private var devicesJob: Job? = null

    fun dispatch(event: PairingFlow.Event) {
        when (event) {
            is PairingFlow.Event.QrDecoded -> {
                // F-VC55-H: suppress duplicate camera frames while already validating/connecting.
                val cur = _state.value
                if (cur is PairingFlow.State.Validating || cur is PairingFlow.State.Connecting) return
                _state.value = PairingFlow.reduce(cur, event)
                validate(event.raw)
            }
            is PairingFlow.Event.StartBrowserSignIn -> {
                val cur = _state.value as? PairingFlow.State.AccountSignIn ?: return
                if (cur.waitingInBrowser) return
                _state.value = PairingFlow.reduce(cur, event)
                launchSignIn(cur)
            }
            is PairingFlow.Event.CancelBrowserSignIn -> {
                signInJob?.cancel()
                port.cancelAccountSignIn()
                _state.value = PairingFlow.reduce(_state.value, event)
            }
            is PairingFlow.Event.CancelScan -> {
                signInJob?.cancel()
                port.cancelAccountSignIn()
                devicesJob?.cancel()
                _state.value = PairingFlow.reduce(_state.value, event)
            }
            is PairingFlow.Event.OpenDevicePicker -> {
                val account = port.signedInAccount.value
                if (account != null) {
                    _state.value = PairingFlow.State.DevicePicker(account = account, loading = true)
                    loadDevices(account.origin)
                } else {
                    _state.value = PairingFlow.State.AccountSignIn(pendingLink = null, origin = PairingFlow.DEFAULT_ORIGIN)
                }
            }
            is PairingFlow.Event.RefreshDevices -> {
                val picker = _state.value as? PairingFlow.State.DevicePicker ?: return
                _state.value = PairingFlow.reduce(picker, event)
                loadDevices(picker.account.origin)
            }
            is PairingFlow.Event.SelectRemoteDevice -> {
                val picker = _state.value as? PairingFlow.State.DevicePicker ?: return
                _state.value = PairingFlow.reduce(picker, event)
                selectDevice(picker.account.origin, event.device)
            }
            is PairingFlow.Event.SignOutAccount -> {
                signInJob?.cancel()
                port.cancelAccountSignIn()
                devicesJob?.cancel()
                scope.launch {
                    runCatching { port.signOutAccount() }
                    _state.value = PairingFlow.reduce(_state.value, event)
                }
            }
            is PairingFlow.Event.SecurityConfirmed -> {
                val setup = _state.value as? PairingFlow.State.SecuritySetup ?: return
                _state.value = PairingFlow.reduce(_state.value, event)
                pendingLink = setup.link
                _state.value = PairingFlow.State.Connecting
                // F-PERM2: the E7 requirement the user ANSWERED rides with the consent.
                launchConnect {
                    port.completePairing(setup.link, setup.requireE7Consent, event.reducedSecurityConsent)
                }
            }
            is PairingFlow.Event.RetryRequested -> {
                _state.value = PairingFlow.reduce(_state.value, event)
                launchConnect { port.retry() }
            }
            is PairingFlow.Event.TakeOverRequested -> {
                _state.value = PairingFlow.reduce(_state.value, event)
                launchConnect { port.retry() }
            }
            is PairingFlow.Event.UnpairConfirmed -> {
                signInJob?.cancel()
                port.cancelAccountSignIn()
                devicesJob?.cancel()
                scope.launch {
                    port.unpair()
                    _state.value = PairingFlow.reduce(_state.value, event)
                }
            }
            else -> _state.value = PairingFlow.reduce(_state.value, event)
        }
    }

    private fun launchSignIn(signInState: PairingFlow.State.AccountSignIn) {
        signInJob?.cancel()
        signInJob = scope.launch {
            when (
                val outcome = runCatching {
                    port.startAccountSignIn(signInState.origin, signInState.selectedRegion)
                }.getOrElse { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    PairingPort.SignInOutcome.Failed(e.message ?: "Sign-in failed")
                }
            ) {
                is PairingPort.SignInOutcome.SignedIn -> {
                    dispatch(
                        PairingFlow.Event.AccountSignInSucceeded(
                            account = outcome.account,
                            pendingLink = signInState.pendingLink,
                            requireE7Consent = signInState.requireE7Consent,
                            offerBiometricEnrollment = signInState.offerBiometricEnrollment,
                        ),
                    )
                    if (signInState.pendingLink == null) {
                        loadDevices(outcome.account.origin)
                    }
                }
                is PairingPort.SignInOutcome.Failed ->
                    dispatch(PairingFlow.Event.AccountSignInFailed(outcome.message))
                PairingPort.SignInOutcome.Cancelled ->
                    dispatch(PairingFlow.Event.CancelBrowserSignIn)
            }
        }
    }

    private fun loadDevices(origin: String) {
        devicesJob?.cancel()
        devicesJob = scope.launch {
            when (
                val res = runCatching { port.listRemoteDevices(origin) }.getOrElse { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    PairingPort.DeviceListOutcome.Failed(e.message ?: "Could not load desktops")
                }
            ) {
                is PairingPort.DeviceListOutcome.Loaded ->
                    dispatch(PairingFlow.Event.DevicesLoaded(res.devices))
                PairingPort.DeviceListOutcome.AuthRequired ->
                    dispatch(
                        PairingFlow.Event.DevicesLoadFailed(
                            message = "Your ZCode session expired — sign in again",
                            authRequired = true,
                            // VC61-S-06: localized copy rides the key.
                            messageKey = com.zcode.android.core.common.error.UserMessageKey.ACCOUNT_SIGN_IN_REQUIRED,
                        ),
                    )
                is PairingPort.DeviceListOutcome.Failed ->
                    dispatch(PairingFlow.Event.DevicesLoadFailed(
                        res.message,
                        authRequired = false,
                        messageKey = com.zcode.android.core.common.error.UserMessageKey.DESKTOP_UNREACHABLE,
                    ))
            }
        }
    }

    private fun selectDevice(origin: String, device: PairingFlow.RemoteDeviceView) {
        scope.launch {
            val v = runCatching { port.selectRemoteDevice(origin, device) }.getOrElse { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                PairingPort.Validation.Invalid("internal", e.message ?: "Could not select desktop")
            }
            handleValidationResult(v)
        }
    }

    private fun launchConnect(call: suspend () -> PairingPort.ConnectOutcome) {
        connectJob?.cancel()
        connectJob = scope.launch {
            when (val outcome = runCatching { call() }.getOrElse {
                android.util.Log.e("ZCODE-FLOW", "connect failed", it)
                PairingPort.ConnectOutcome.Failure(
                    PairingFlow.ErrorView(
                        userMessage = "Unexpected error — please retry",
                        // VC61-S-06: localized copy rides the key.
                        messageKey = com.zcode.android.core.common.error.UserMessageKey.SOMETHING_WENT_WRONG,
                        diagnostic = it.message ?: it.javaClass.simpleName,
                        rePair = false,
                        retryable = true,
                    ),
                )
            }) {
                is PairingPort.ConnectOutcome.Success ->
                    dispatch(PairingFlow.Event.ConnectSucceeded(outcome.link))
                is PairingPort.ConnectOutcome.Failure ->
                    dispatch(PairingFlow.Event.ConnectFailed(outcome.error, pendingLink))
                PairingPort.ConnectOutcome.TakenOver ->
                    dispatch(PairingFlow.Event.TerminalTakenOver)
            }
        }
    }

    private fun validate(raw: String) {
        scope.launch {
            val v = runCatching { port.validate(raw) }.getOrElse {
                android.util.Log.e("ZCODE-FLOW", "validate failed", it)
                PairingPort.Validation.Invalid("internal", it.message ?: "validation failed")
            }
            handleValidationResult(v)
        }
    }

    private fun handleValidationResult(v: PairingPort.Validation) {
        when (v) {
            is PairingPort.Validation.Ready -> {
                pendingLink = v.link
                dispatch(
                    PairingFlow.Event.ValidationReady(
                        link = v.link,
                        stale = v.stale,
                        compatAboveTested = v.compatAboveTested,
                        requireE7Consent = v.requireE7Consent,
                        offerBiometricEnrollment = v.offerBiometricEnrollment,
                        maxTestedDesktop = v.maxTestedDesktop,
                        needsAccountSignIn = v.needsAccountSignIn,
                    ),
                )
            }
            is PairingPort.Validation.Invalid ->
                dispatch(PairingFlow.Event.ValidationRejected(v.reason, v.detail))
            is PairingPort.Validation.CompatBlocked ->
                dispatch(PairingFlow.Event.ValidationCompatBlocked(v.version, v.detail, v.minSupported))
        }
    }
}
