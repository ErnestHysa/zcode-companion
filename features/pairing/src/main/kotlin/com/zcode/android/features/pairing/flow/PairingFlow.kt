package com.zcode.android.features.pairing.flow

/**
 * Pairing-flow state machine — §2.6 journey with error branches E1–E7, §18.3 screen
 * states. PURE reducer: (state, event) → state. IO (validation, sealing, connect)
 * lives behind [com.zcode.android.features.pairing.port.PairingPort] and arrives as
 * result-carrying events.
 *
 * Branch coverage (normative):
 *  E1 camera denied → [State.CameraPermissionNeeded] rationale → retry / manual entry
 *  E2 not a ZCode pairing URL → [State.Rejected], no state written (port never sealed)
 *  E3 unsupported app_version → [State.CompatBlocked], pairing blocked
 *  E4 network unreachable → [State.ConnectFailed] retryable (transport class)
 *  E5 AUTH_FAILED / 4013 / 4011 → [State.ConnectFailed] re-pair → re-scan
 *  E6 4009 / KICKED (single terminal) → [State.TakenOver] explainer + takeover consent
 *  E7 no secure lock screen → [State.SecuritySetup] presents explicit reduced-security
 *     consent — never a silent fallback (INV-14)
 */
object PairingFlow {

    /** Display-only link view — the SECRET hash never reaches this layer (§26.3). */
    data class LinkView(
        val deviceSid: String,
        val desktopName: String,
        val desktopAppVersion: String,
        val origin: String,
        val issuedAtMs: Long,
        /** True for Relay V2 links (Desktop 3.18.1+) that authenticate via ZCode account JWT. */
        val requiresAccountAuth: Boolean = false,
    )

    /** Secret-free view of the signed-in ZCode account for Relay V2 pairing & device picking. */
    data class AccountView(
        val displayName: String,
        val provider: String,
        val origin: String,
    )

    /** Online/offline desktop registered under the signed-in ZCode account (Relay V2). */
    data class RemoteDeviceView(
        val deviceSid: String,
        val deviceMid: String,
        val name: String,
        val platform: String?,
        val version: String?,
        val online: Boolean,
    )

    /** Live-verified OAuth login providers for Relay V2 (`/api/v1/oauth/cli/init`). */
    enum class AuthRegion(val wireId: String) {
        GLOBAL("zai"),
        CHINA("zai_cn"),
        BIGMODEL("bigmodel"),
    }

    data class ErrorView(
        /** English fallback; the UI localizes [messageKey] when present (C5-i18n). */
        val userMessage: String,
        val diagnostic: String,
        /** true = AUTH class (E5): the only remedy is re-pair (re-scan). */
        val rePair: Boolean,
        /** true = transport/network class (E4): retry makes sense. */
        val retryable: Boolean,
        val messageKey: com.zcode.android.core.common.error.UserMessageKey? = null,
        val messageArgs: List<String> = emptyList(),
    )

    sealed class State {
        abstract val link: LinkView?

        /** Welcome/security explainer; [link] non-null when a credential is already sealed. */
        data class Welcome(
            override val link: LinkView?,
            val account: AccountView? = null,
        ) : State()

        /** E1: camera permission missing/denied — rationale + retry / manual entry. */
        data object CameraPermissionNeeded : State() { override val link: LinkView? = null }

        /** Live scanner. */
        data object Scanning : State() { override val link: LinkView? = null }

        /** Manual paste/typed link entry (§12.2 step 1: first-class fallback). */
        data class ManualEntry(val draft: String = "", val error: String? = null) : State() {
            override val link: LinkView? = null
        }

        data object Validating : State() { override val link: LinkView? = null }

        /** E2: invalid input — user edits or re-scans. NOTHING was written (§12.2 step 5). */
        data class Rejected(val reason: String, val detail: String) : State() {
            override val link: LinkView? = null
        }

        /** QR older than the stale window → warn-continue (§12.2 `t` sanity). */
        data class StaleWarning(
            override val link: LinkView,
            /** F-VC55-E: preserve E7/biometric/compat/V2 flags across warn-continue. */
            val requireE7Consent: Boolean = false,
            val offerBiometricEnrollment: Boolean = false,
            val compatAboveTested: Boolean = false,
            val maxTestedDesktop: String? = null,
            val needsAccountSignIn: Boolean = false,
        ) : State()

        /** E3: below minimum supported desktop — pairing blocked. */
        data class CompatBlocked(
            val version: String,
            val detail: String,
            /** B2.10: the gate's minimum-supported boundary — rendered from the gate,
             *  never a UI literal. */
            val minSupported: String? = null,
        ) : State() {
            override val link: LinkView? = null
        }

        /** Above maximum-tested → warn-continue (§39.2). */
        data class CompatAboveTested(
            override val link: LinkView,
            /** B2.10: the gate's max-tested boundary — rendered from the gate. */
            val maxTestedDesktop: String? = null,
            /** F-VC55-E: preserve E7/biometric/V2 flags across warn-continue. */
            val requireE7Consent: Boolean = false,
            val offerBiometricEnrollment: Boolean = false,
            val needsAccountSignIn: Boolean = false,
        ) : State()

        /**
         * F-VC55-B/C: Relay V2 ZCode account sign-in (polling browser OAuth).
         * When [pendingLink] is non-null (arrived from scanning/pasting a V2 QR), signing in
         * proceeds straight to [SecuritySetup] for that desktop; when null, signing in opens
         * [DevicePicker] so the user can pick an online desktop without even scanning a QR.
         */
        data class AccountSignIn(
            val pendingLink: LinkView?,
            val origin: String,
            val selectedRegion: AuthRegion = AuthRegion.GLOBAL,
            val waitingInBrowser: Boolean = false,
            val error: String? = null,
            // VC61-S-06: localized failure copy (the English [error] stays the fallback).
            val messageKey: com.zcode.android.core.common.error.UserMessageKey? = null,
            val requireE7Consent: Boolean = false,
            val offerBiometricEnrollment: Boolean = false,
        ) : State() {
            override val link: LinkView? get() = pendingLink
        }

        /**
         * F-VC55-C: Relay V2 online desktop picker (`GET /api/v1/remote/device`).
         */
        data class DevicePicker(
            val account: AccountView,
            val devices: List<RemoteDeviceView> = emptyList(),
            val loading: Boolean = true,
            val error: String? = null,
            // VC61-S-06: localized failure copy (the English [error] stays the fallback).
            val messageKey: com.zcode.android.core.common.error.UserMessageKey? = null,
        ) : State() {
            override val link: LinkView? = null
        }

        /**
         * Keystore setup + biometric policy presentation. [requireE7Consent] marks the
         * no-secure-lock device (E7 — explicit consent REQUIRED to proceed);
         * [reducedSecurityConsent] records that acceptance.
         */
        data class SecuritySetup(
            override val link: LinkView,
            val requireE7Consent: Boolean,
            val offerBiometricEnrollment: Boolean,
            val reducedSecurityConsent: Boolean = false,
        ) : State()

        data object Connecting : State() { override val link: LinkView? = null }

        /** E4 (retryable) / E5 (rePair → re-scan). */
        data class ConnectFailed(val error: ErrorView, override val link: LinkView?) : State()

        /** E6: another terminal took the single slot (§15.3) — takeover consent UX. */
        data object TakenOver : State() { override val link: LinkView? = null }

        data class Connected(override val link: LinkView) : State()

        /** Unpair confirmation (§12.7 — includes the desktop "Stop" guidance). */
        data class UnpairConfirm(
            override val link: LinkView,
            /** F-VC55-D: remember whether Unpair was opened from Welcome or Connected so Cancel returns honestly. */
            val returnToWelcome: Boolean = false,
        ) : State()
    }

    sealed class Event {
        object StartScan : Event()
        object CameraPermissionDenied : Event()
        object CameraPermissionGranted : Event()
        object OpenManualEntry : Event()
        data class DraftChanged(val draft: String) : Event()
        object CancelScan : Event()
        data class QrDecoded(val raw: String) : Event()

        /** Results of port.validate(raw) — one event per verdict shape. */
        data class ValidationRejected(val reason: String, val detail: String) : Event()
        data class ValidationReady(
            val link: LinkView,
            val stale: Boolean,
            val compatAboveTested: Boolean,
            val requireE7Consent: Boolean,
            val offerBiometricEnrollment: Boolean,
            val maxTestedDesktop: String? = null,
            val needsAccountSignIn: Boolean = false,
        ) : Event()
        data class ValidationCompatBlocked(
            val version: String,
            val detail: String,
            val minSupported: String? = null,
        ) : Event()

        object StaleAccepted : Event()
        object CompatAccepted : Event()
        data class SecurityConfirmed(val reducedSecurityConsent: Boolean) : Event()

        /** Relay V2 account sign-in & device picker events (F-VC55-B/C). */
        data class OpenAccountSignIn(
            val origin: String = DEFAULT_ORIGIN,
            val pendingLink: LinkView? = null,
            val defaultRegion: AuthRegion = AuthRegion.GLOBAL,
        ) : Event()
        data class SelectAuthRegion(val region: AuthRegion) : Event()
        object StartBrowserSignIn : Event()
        object CancelBrowserSignIn : Event()
        data class AccountSignInSucceeded(
            val account: AccountView,
            val pendingLink: LinkView?,
            val requireE7Consent: Boolean = false,
            val offerBiometricEnrollment: Boolean = false,
        ) : Event()
        data class AccountSignInFailed(val message: String) : Event()
        object OpenDevicePicker : Event()
        object RefreshDevices : Event()
        data class DevicesLoaded(val devices: List<RemoteDeviceView>) : Event()
        data class DevicesLoadFailed(
        val message: String,
        val authRequired: Boolean = false,
        // VC61-S-06: localized failure copy.
        val messageKey: com.zcode.android.core.common.error.UserMessageKey? = null,
    ) : Event()
        data class SelectRemoteDevice(val device: RemoteDeviceView) : Event()
        object SignOutAccount : Event()

        /** Port outcome events. */
        data class ConnectSucceeded(val link: LinkView) : Event()
        data class ConnectFailed(val error: ErrorView, val link: LinkView?) : Event()
        object TerminalTakenOver : Event()

        object RetryRequested : Event()
        object TakeOverRequested : Event()
        object DismissTakenOver : Event()
        object UnpairRequested : Event()
        object UnpairConfirmed : Event()
        object UnpairCancelled : Event()
    }

    const val DEFAULT_ORIGIN = "https://zcode.z.ai"

    fun initial(resumed: LinkView?, account: AccountView? = null): State = State.Welcome(resumed, account)

    fun reduce(state: State, event: Event): State {
        // F-VC55-D: Unpair is offered on BOTH ConnectedScreen AND WelcomeScreen's resume card.
        if (event is Event.UnpairRequested) {
            when (state) {
                is State.Connected -> return State.UnpairConfirm(state.link, returnToWelcome = false)
                is State.Welcome -> if (state.link != null) {
                    return State.UnpairConfirm(state.link, returnToWelcome = true)
                }
                else -> Unit
            }
        }
        return when (event) {
            is Event.StartScan -> State.Scanning
            is Event.CameraPermissionDenied -> State.CameraPermissionNeeded
            is Event.CameraPermissionGranted -> State.Scanning
            is Event.OpenManualEntry -> State.ManualEntry()
            is Event.DraftChanged -> if (state is State.ManualEntry) state.copy(draft = event.draft) else state
            is Event.CancelScan -> State.Welcome(resumedLink(state), currentAccount(state))
            is Event.QrDecoded -> State.Validating
            is Event.ValidationRejected -> State.Rejected(event.reason, event.detail)
            is Event.ValidationCompatBlocked ->
                State.CompatBlocked(event.version, event.detail, event.minSupported)
            is Event.ValidationReady -> when {
                event.stale -> State.StaleWarning(
                    link = event.link,
                    requireE7Consent = event.requireE7Consent,
                    offerBiometricEnrollment = event.offerBiometricEnrollment,
                    compatAboveTested = event.compatAboveTested,
                    maxTestedDesktop = event.maxTestedDesktop,
                    needsAccountSignIn = event.needsAccountSignIn,
                )
                event.compatAboveTested -> State.CompatAboveTested(
                    link = event.link,
                    maxTestedDesktop = event.maxTestedDesktop,
                    requireE7Consent = event.requireE7Consent,
                    offerBiometricEnrollment = event.offerBiometricEnrollment,
                    needsAccountSignIn = event.needsAccountSignIn,
                )
                event.needsAccountSignIn -> State.AccountSignIn(
                    pendingLink = event.link,
                    origin = event.link.origin.ifBlank { DEFAULT_ORIGIN },
                    requireE7Consent = event.requireE7Consent,
                    offerBiometricEnrollment = event.offerBiometricEnrollment,
                )
                else -> State.SecuritySetup(
                    link = event.link,
                    requireE7Consent = event.requireE7Consent,
                    offerBiometricEnrollment = event.offerBiometricEnrollment,
                )
            }
            is Event.StaleAccepted -> (state as? State.StaleWarning)?.toNext()
                ?: State.SecuritySetup(unknownLink(), requireE7Consent = false, offerBiometricEnrollment = false)
            is Event.CompatAccepted -> (state as? State.CompatAboveTested)?.toNext()
                ?: State.SecuritySetup(unknownLink(), requireE7Consent = false, offerBiometricEnrollment = false)
            is Event.SecurityConfirmed ->
                (state as? State.SecuritySetup)?.copy(reducedSecurityConsent = event.reducedSecurityConsent)
                    ?: state
            is Event.OpenAccountSignIn -> State.AccountSignIn(
                pendingLink = event.pendingLink,
                origin = event.origin.ifBlank { DEFAULT_ORIGIN },
                selectedRegion = event.defaultRegion,
            )
            is Event.SelectAuthRegion ->
                if (state is State.AccountSignIn) state.copy(selectedRegion = event.region, error = null) else state
            is Event.StartBrowserSignIn ->
                if (state is State.AccountSignIn) state.copy(waitingInBrowser = true, error = null) else state
            is Event.CancelBrowserSignIn ->
                if (state is State.AccountSignIn) state.copy(waitingInBrowser = false, error = null) else state
            is Event.AccountSignInSucceeded -> if (event.pendingLink != null) {
                State.SecuritySetup(
                    link = event.pendingLink,
                    requireE7Consent = event.requireE7Consent,
                    offerBiometricEnrollment = event.offerBiometricEnrollment,
                )
            } else {
                State.DevicePicker(account = event.account, loading = true)
            }
            is Event.AccountSignInFailed ->
                if (state is State.AccountSignIn) state.copy(waitingInBrowser = false, error = event.message) else state
            is Event.OpenDevicePicker -> currentAccount(state)?.let { acct ->
                State.DevicePicker(account = acct, loading = true)
            } ?: State.AccountSignIn(pendingLink = null, origin = DEFAULT_ORIGIN)
            is Event.RefreshDevices ->
                if (state is State.DevicePicker) state.copy(loading = true, error = null) else state
            is Event.DevicesLoaded ->
                if (state is State.DevicePicker) state.copy(devices = event.devices, loading = false, error = null) else state
            is Event.DevicesLoadFailed -> when {
                state !is State.DevicePicker -> state
                event.authRequired -> State.AccountSignIn(
                    pendingLink = null,
                    origin = state.account.origin.ifBlank { DEFAULT_ORIGIN },
                    error = event.message,
                    messageKey = event.messageKey,
                )
                else -> state.copy(loading = false, error = event.message, messageKey = event.messageKey)
            }
            is Event.SelectRemoteDevice -> State.Validating
            is Event.SignOutAccount -> State.Welcome(resumedLink(state), account = null)
            is Event.ConnectSucceeded -> State.Connected(event.link)
            is Event.ConnectFailed -> State.ConnectFailed(event.error, event.link ?: resumedLink(state))
            is Event.TerminalTakenOver -> State.TakenOver
            is Event.RetryRequested -> State.Connecting
            is Event.TakeOverRequested -> State.Connecting
            is Event.DismissTakenOver -> State.Welcome(null, currentAccount(state))
            is Event.UnpairConfirmed -> State.Welcome(null, account = null)
            // F-VC55-D: Cancel returns honestly to the exact screen that opened UnpairConfirm.
            is Event.UnpairCancelled -> if (state is State.UnpairConfirm) {
                if (state.returnToWelcome) State.Welcome(state.link) else State.Connected(state.link)
            } else state
            is Event.UnpairRequested -> state // handled by the guard above
        }
    }

    private fun State.StaleWarning.toNext(): State = when {
        compatAboveTested -> State.CompatAboveTested(
            link = link,
            maxTestedDesktop = maxTestedDesktop,
            requireE7Consent = requireE7Consent,
            offerBiometricEnrollment = offerBiometricEnrollment,
            needsAccountSignIn = needsAccountSignIn,
        )
        needsAccountSignIn -> State.AccountSignIn(
            pendingLink = link,
            origin = link.origin.ifBlank { DEFAULT_ORIGIN },
            requireE7Consent = requireE7Consent,
            offerBiometricEnrollment = offerBiometricEnrollment,
        )
        else -> State.SecuritySetup(
            link = link,
            requireE7Consent = requireE7Consent,
            offerBiometricEnrollment = offerBiometricEnrollment,
        )
    }

    private fun State.CompatAboveTested.toNext(): State = if (needsAccountSignIn) {
        State.AccountSignIn(
            pendingLink = link,
            origin = link.origin.ifBlank { DEFAULT_ORIGIN },
            requireE7Consent = requireE7Consent,
            offerBiometricEnrollment = offerBiometricEnrollment,
        )
    } else {
        State.SecuritySetup(
            link = link,
            requireE7Consent = requireE7Consent,
            offerBiometricEnrollment = offerBiometricEnrollment,
        )
    }

    private fun resumedLink(s: State): LinkView? = when (s) {
        is State.Welcome -> s.link
        is State.Connected -> s.link
        is State.ConnectFailed -> s.link
        else -> null
    }

    private fun currentAccount(s: State): AccountView? = when (s) {
        is State.Welcome -> s.account
        is State.DevicePicker -> s.account
        else -> null
    }

    private fun unknownLink() = LinkView("pending", "desktop", "", "", 0)
}
