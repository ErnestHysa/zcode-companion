package com.zcode.android.features.pairing.port

import com.zcode.android.features.pairing.flow.PairingFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * PairingPort — the consumer-side seam between the pairing UI and the app composition
 * root. features:pairing NEVER imports core:security or core:transport (INV-2/§40.2
 * credential isolation): all IO is expressed with the value types above, and the app
 * module maps them from/to security + transport internals.
 *
 * Implementations MUST: write nothing on invalid input (§12.2 step 5), seal only after
 * every gate, never expose secret material through any of these value types (INV-3).
 */
interface PairingPort {

    /** Currently sealed credential metadata (null = unpaired). Drives Welcome resume. */
    val pairedEndpoint: StateFlow<PairingFlow.LinkView?>

    /** Currently signed-in ZCode account for Relay V2 (null = signed out). */
    val signedInAccount: StateFlow<PairingFlow.AccountView?>
        get() = EMPTY_ACCOUNT_FLOW

    companion object {
        internal val EMPTY_ACCOUNT_FLOW: StateFlow<PairingFlow.AccountView?> =
            kotlinx.coroutines.flow.MutableStateFlow(null)
    }

    /**
     * Validate a raw link through the full gate chain (parse → stale → compat, §12.2).
     * Pure from the caller's perspective: no credential state is written here.
     */
    suspend fun validate(raw: String): Validation

    /** Suspend until the pairing connect attempt reaches a terminal outcome.
     *
     * F-PERM2 (field 2026-10-26): [e7Required] is the flag the SecuritySetup
     * screen RENDERED (the E7 requirement the user actually answered) — the gate
     * is stateful and re-deriving the policy here can disagree with the screen
     * (the refusal loop on no-lock re-pairing). INV-14: refuse when the E7 setup
     * was required and the reduced-security consent was not given. */
    suspend fun completePairing(
        link: PairingFlow.LinkView,
        e7Required: Boolean,
        reducedSecurityConsent: Boolean,
    ): ConnectOutcome

    /** Reconnect attempt after E4/E6 (retry / takeover-consent path). */
    suspend fun retry(): ConnectOutcome

    /** Unpair: wipe credential + key material locally (§12.7). */
    suspend fun unpair()

    // ------------------------------------------------ Relay V2 account & device picker (F-VC55-B/C)

    /** Initiate polling browser OAuth for [region] at [origin] and await completion. */
    suspend fun startAccountSignIn(
        origin: String,
        region: PairingFlow.AuthRegion,
    ): SignInOutcome = SignInOutcome.Failed("Account sign-in is not supported in this configuration")

    /** Cancel any in-flight OAuth polling session. */
    fun cancelAccountSignIn() {}

    /** Sign out of the stored Relay V2 ZCode account (does not wipe direct endpoints). */
    suspend fun signOutAccount() {}

    /** List desktops registered to the signed-in ZCode account (`GET /api/v1/remote/device`). */
    suspend fun listRemoteDevices(origin: String = PairingFlow.DEFAULT_ORIGIN): DeviceListOutcome =
        DeviceListOutcome.Failed("Device listing is not supported in this configuration")

    /** Prepare a selected online desktop from the V2 device picker for [completePairing]. */
    suspend fun selectRemoteDevice(
        origin: String,
        device: PairingFlow.RemoteDeviceView,
    ): Validation = Validation.Invalid("UNSUPPORTED", "Device selection is not supported in this configuration")

    sealed class Validation {
        /** All gates passed; [stale] and [compatAboveTested] are warn-continue flags. */
        data class Ready(
            val link: PairingFlow.LinkView,
            val stale: Boolean,
            val compatAboveTested: Boolean,
            /** §3.3 policy decision surface for the SecuritySetup step. */
            val requireE7Consent: Boolean,
            val offerBiometricEnrollment: Boolean,
            /** B2.10: the gate's max-tested boundary (the warn-continue copy). */
            val maxTestedDesktop: String? = null,
            /** F-VC55-B: true when this is a V2 link and the phone has no ZCode account session for its origin. */
            val needsAccountSignIn: Boolean = false,
        ) : Validation()

        data class Invalid(val reason: String, val detail: String) : Validation()

        /** E3 — hard block. */
        data class CompatBlocked(
            val version: String,
            val detail: String,
            /** B2.10: the gate's minimum-supported boundary (the block copy). */
            val minSupported: String? = null,
        ) : Validation()
    }

    sealed class SignInOutcome {
        data class SignedIn(val account: PairingFlow.AccountView) : SignInOutcome()
        data class Failed(val message: String) : SignInOutcome()
        data object Cancelled : SignInOutcome()
    }

    sealed class DeviceListOutcome {
        data class Loaded(val devices: List<PairingFlow.RemoteDeviceView>) : DeviceListOutcome()
        data object AuthRequired : DeviceListOutcome()
        data class Failed(val message: String) : DeviceListOutcome()
    }

    sealed class ConnectOutcome {
        data class Success(val link: PairingFlow.LinkView) : ConnectOutcome()
        data class Failure(val error: PairingFlow.ErrorView) : ConnectOutcome()
        data object TakenOver : ConnectOutcome()
    }
}
