package com.zcode.android.app.pairing

import com.zcode.android.core.common.RelayProtocolVersion
import com.zcode.android.core.common.error.AppError
import com.zcode.android.core.common.error.UserMessageKey
import com.zcode.android.core.common.log.ZLog
import com.zcode.android.core.security.biometric.AndroidBiometricGate
import com.zcode.android.core.security.biometric.BiometricGatePolicy
import com.zcode.android.core.security.pairing.CompatibilityGate
import com.zcode.android.core.security.pairing.PairingLink
import com.zcode.android.core.security.pairing.PairingLinkParser
import com.zcode.android.core.security.vault.AccountMetadata
import com.zcode.android.core.security.vault.AccountSealOutcome
import com.zcode.android.core.security.vault.CredentialVault
import com.zcode.android.core.security.vault.SealOutcome
import com.zcode.android.core.transport.EndpointDescriptor
import com.zcode.android.core.transport.ErrorMapping
import com.zcode.android.core.transport.ReboundDevice
import com.zcode.android.core.transport.RelayDeviceRebinder
import com.zcode.android.core.transport.RelayTokenProvider
import com.zcode.android.core.transport.RelayTransport
import com.zcode.android.core.transport.RelayV2Client
import com.zcode.android.core.transport.TransportFailure
import com.zcode.android.core.transport.ZCodeAccountAuthClient
import com.zcode.android.features.pairing.flow.PairingFlow
import com.zcode.android.features.pairing.port.PairingPort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Composition-root implementation of the pairing port: security (parser/gate/vault)
 * + transport (Relay V1 + Relay V2 OAuth/token/device APIs), mapped into the feature-owned
 * value types. This is the ONLY place the two worlds meet (§40.2 — features never import
 * security/transport; INV-2/6).
 *
 * The raw [PairingLink] (carrying the V1 SECRET hash) lives ONLY in [lastValidated] —
 * in-memory, replaced on each validation, never logged (INV-3; ZLog scrubbers are
 * registered at seal time by the vault). The UI receives display-only views.
 */
class DefaultPairingPort(
    private val parser: PairingLinkParser,
    private val vault: CredentialVault,
    private val gate: AndroidBiometricGate,
    private val transport: RelayTransport,
    private val log: ZLog,
    private val authClient: ZCodeAccountAuthClient = ZCodeAccountAuthClient(log = log),
    private val v2Client: RelayV2Client = RelayV2Client(log = log),
    private val openBrowser: (String) -> Boolean = { false },
    private val authScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : PairingPort {

    private var lastValidated: PairingLink? = null

    private val _pairedEndpoint = MutableStateFlow<PairingFlow.LinkView?>(vault.loadMetadata()?.let(::toView))
    override val pairedEndpoint: StateFlow<PairingFlow.LinkView?> = _pairedEndpoint

    private val _signedInAccount = MutableStateFlow<PairingFlow.AccountView?>(vault.loadAccountMetadata()?.let(::toAccountView))
    override val signedInAccount: StateFlow<PairingFlow.AccountView?> = _signedInAccount

    @Volatile private var activeSignInDeferred: Deferred<PairingPort.SignInOutcome>? = null

    override suspend fun validate(raw: String): PairingPort.Validation {
        log.info("pairing.validate.begin", "len=${raw.length} scheme=${raw.substringBefore(":", "").take(12)}")
        val parsed = parser.parse(raw, nowMs = System.currentTimeMillis())
        val ready = when (parsed) {
            is PairingLinkParser.Result.Rejected -> {
                // F-VC55-A: log the safe parameter-level detail (zero secrets) for diagnostics.
                log.info("pairing.validate.rejected", "${parsed.reason.name} (${parsed.detail})")
                return PairingPort.Validation.Invalid(
                    reason = parsed.reason.name,
                    detail = rejectionCopy(parsed.reason, parsed.detail),
                )
            }
            is PairingLinkParser.Result.Ready -> parsed
        }
        return validateParsedLink(ready.link, stale = ready.staleWarning)
    }

    private fun validateParsedLink(link: PairingLink, stale: Boolean): PairingPort.Validation {
        val needsAccount = link.relayVersion == RelayProtocolVersion.V2 && !hasSignedInAccountFor(link.endpointOrigin)
        if (link.appVersion.isNotBlank()) {
            when (val compat = CompatibilityGate.check(link.appVersion)) {
                is CompatibilityGate.Verdict.Blocked -> {
                    log.warn("pairing.compat.blocked", "desktop=${link.appVersion}")
                    return PairingPort.Validation.CompatBlocked(
                        version = compat.version,
                        detail = compat.detail,
                        minSupported = CompatibilityGate.MIN_SUPPORTED_DESKTOP,
                    )
                }
                is CompatibilityGate.Verdict.AboveTested -> {
                    lastValidated = link
                    val (e7, offer) = policyDecision()
                    return PairingPort.Validation.Ready(
                        link = toView(link),
                        stale = stale,
                        compatAboveTested = true,
                        requireE7Consent = e7,
                        offerBiometricEnrollment = offer,
                        maxTestedDesktop = CompatibilityGate.MAX_TESTED_DESKTOP,
                        needsAccountSignIn = needsAccount,
                    )
                }
                CompatibilityGate.Verdict.Supported -> Unit
            }
        }
        lastValidated = link
        val (e7, offer) = policyDecision()
        return PairingPort.Validation.Ready(
            link = toView(link),
            stale = stale,
            compatAboveTested = false,
            requireE7Consent = e7,
            offerBiometricEnrollment = offer,
            needsAccountSignIn = needsAccount,
        )
    }

    private fun hasSignedInAccountFor(origin: String): Boolean {
        val meta = vault.loadAccountMetadata() ?: return false
        val normalizedMeta = meta.endpointOrigin.trim().trimEnd('/')
        val normalizedOrigin = origin.trim().trimEnd('/')
        return normalizedMeta.equals(normalizedOrigin, ignoreCase = true) && vault.loadAccountJwtSource() != null
    }

    override suspend fun startAccountSignIn(
        origin: String,
        region: PairingFlow.AuthRegion,
    ): PairingPort.SignInOutcome {
        activeSignInDeferred?.cancel()
        val deferred = authScope.async {
            try {
                val provider = ZCodeAccountAuthClient.OAuthProvider.fromWireId(region.wireId)
                val flow = authClient.initFlow(origin, provider)
                val opened = openBrowser(flow.authorizeUrl)
                if (!opened) {
                    log.warn("oauth.browser.failed", "could not launch browser intent")
                    return@async PairingPort.SignInOutcome.Failed(
                        "Could not open a browser to sign in — install or enable a web browser and try again.",
                    )
                }
                while (System.currentTimeMillis() < flow.expiresAtMs) {
                    delay(flow.pollIntervalMs)
                    when (val poll = authClient.pollOnce(flow)) {
                        ZCodeAccountAuthClient.PollOutcome.Pending -> continue
                        is ZCodeAccountAuthClient.PollOutcome.Ready -> {
                            val acct = poll.account
                            return@async when (
                                val sealed = vault.sealAccount(
                                    endpointOrigin = acct.origin,
                                    provider = acct.provider.wireId,
                                    userId = acct.userId,
                                    displayName = acct.displayName,
                                    avatarUrl = acct.avatarUrl,
                                    zcodeJwtToken = acct.zcodeJwtToken,
                                    businessAccessToken = acct.businessAccessToken,
                                )
                            ) {
                                is AccountSealOutcome.Sealed -> {
                                    val view = toAccountView(sealed.metadata)
                                    _signedInAccount.value = view
                                    PairingPort.SignInOutcome.SignedIn(view)
                                }
                                is AccountSealOutcome.Unavailable -> PairingPort.SignInOutcome.Failed(
                                    "Could not save your ZCode account securely (${sealed.reason}). Restart the phone and try again.",
                                )
                            }
                        }
                        is ZCodeAccountAuthClient.PollOutcome.Failed -> {
                            if (poll.retryable) continue
                            return@async PairingPort.SignInOutcome.Failed(poll.message)
                        }
                    }
                }
                PairingPort.SignInOutcome.Failed("Sign-in timed out — please try again.")
            } catch (e: CancellationException) {
                PairingPort.SignInOutcome.Cancelled
            } catch (e: Exception) {
                log.warn("oauth.signin.failed", "${e.javaClass.simpleName}: ${e.message?.take(120)}")
                PairingPort.SignInOutcome.Failed(e.message ?: "Sign-in failed — check your connection and try again.")
            }
        }
        activeSignInDeferred = deferred
        return try {
            deferred.await()
        } catch (_: CancellationException) {
            PairingPort.SignInOutcome.Cancelled
        } finally {
            if (activeSignInDeferred === deferred) activeSignInDeferred = null
        }
    }

    override fun cancelAccountSignIn() {
        activeSignInDeferred?.cancel()
        activeSignInDeferred = null
    }

    override suspend fun signOutAccount() {
        cancelAccountSignIn()
        vault.wipeAccount()
        _signedInAccount.value = null
    }

    override suspend fun listRemoteDevices(origin: String): PairingPort.DeviceListOutcome {
        val jwtSource = vault.loadAccountJwtSource() ?: return PairingPort.DeviceListOutcome.AuthRequired
        return try {
            val devices = v2Client.listDevices(origin, jwtSource())
            PairingPort.DeviceListOutcome.Loaded(
                devices.map { d ->
                    PairingFlow.RemoteDeviceView(
                        deviceSid = d.deviceSid,
                        deviceMid = d.deviceMid,
                        name = d.name?.takeIf { it.isNotBlank() } ?: "ZCode Desktop",
                        platform = d.platform,
                        version = d.version,
                        online = d.online,
                    )
                },
            )
        } catch (e: TransportFailure) {
            if (e.error.messageKey == UserMessageKey.ACCOUNT_SIGN_IN_REQUIRED) {
                PairingPort.DeviceListOutcome.AuthRequired
            } else {
                PairingPort.DeviceListOutcome.Failed(e.error.userMessage)
            }
        } catch (e: Exception) {
            PairingPort.DeviceListOutcome.Failed(e.message ?: "Could not load desktops")
        }
    }

    override suspend fun selectRemoteDevice(
        origin: String,
        device: PairingFlow.RemoteDeviceView,
    ): PairingPort.Validation {
        val link = PairingLink(
            endpointOrigin = origin.trim().trimEnd('/'),
            route = "/remote/v4",
            deviceSid = device.deviceSid,
            passHash = "",
            issuedAtMs = 0L,
            deviceMid = device.deviceMid,
            desktopName = device.name,
            appVersion = device.version.orEmpty(),
            relayVersion = RelayProtocolVersion.V2,
        )
        return validateParsedLink(link, stale = false)
    }

    override suspend fun completePairing(
        link: PairingFlow.LinkView,
        e7Required: Boolean,
        reducedSecurityConsent: Boolean,
    ): PairingPort.ConnectOutcome {
        val raw = lastValidated?.takeIf { it.deviceSid == link.deviceSid }
            ?: return failure("Pairing link expired in memory — re-enter it", rePair = true, retryable = false)
        // E7 consent is REQUIRED before any seal on a no-lock-screen device (INV-14).
        if (e7Required && !reducedSecurityConsent) {
            return failure("Reduced-security consent was not given", rePair = false, retryable = false)
        }
        // Seal (or rotate) the credential — §12.2 step 5: nothing written before all gates.
        log.info("pairing.seal.begin", "sid=${raw.deviceSid.take(8)}… relay=${raw.relayVersion}")
        val sealOutcome = vault.seal(raw)
        when (sealOutcome) {
            is SealOutcome.Conflicts -> {
                log.warn("pairing.seal.conflict", "existing=${sealOutcome.existingSid.take(8)}…")
                return failure(
                    "A different desktop is already paired on this device. Unpair it first.",
                    rePair = false,
                    retryable = false,
                )
            }
            is SealOutcome.Unavailable -> {
                log.warn("pairing.seal.unavailable", sealOutcome.reason.take(80))
                return failure(
                    "This device's secure storage is unavailable — restart the phone and pair again. If it persists, unpair and pair again.",
                    rePair = false,
                    retryable = false,
                )
            }
            is SealOutcome.Rotated -> log.info("pairing.seal.rotated", "same-sid rotation (§12.7) generation=${sealOutcome.metadata.generation}")
            is SealOutcome.Created -> log.info("pairing.seal.created", "endpointId=${sealOutcome.metadata.endpointId}")
        }
        // Keystore gate provision when biometrics are enforceable (§3.3).
        if (gate.capability() == BiometricGatePolicy.Capability.AVAILABLE) {
            gate.provisionGateKey()
        }
        // pairedEndpoint flips ONLY on a successful connect (§12.6).
        val outcome = connect(raw)
        // F-VC54-B rollback: on a rejected CREATED seal, roll the pairing back.
        // For V2, wipe ONLY the pairing credential (`wipePairingOnly`) so the user's
        // signed-in ZCode account survives (they can immediately pick another desktop
        // or tap "Switch account" without re-running browser OAuth on an unrelated error).
        if (outcome is PairingPort.ConnectOutcome.Failure &&
            outcome.error.rePair &&
            outcome.error.messageKey != UserMessageKey.DESKTOP_APPROVAL_TIMEOUT &&
            sealOutcome is SealOutcome.Created
        ) {
            log.warn(
                "pairing.rollback",
                "the relay rejected the fresh seal (${outcome.error.diagnostic.take(60)}) — rolling back",
            )
            if (raw.relayVersion == RelayProtocolVersion.V2) {
                vault.wipePairingOnly()
            } else {
                vault.wipe()
                gate.wipeGate()
            }
        }
        log.info(
            "pairing.connect.outcome",
            when (outcome) {
                is PairingPort.ConnectOutcome.Success -> "success"
                is PairingPort.ConnectOutcome.TakenOver -> "takenOver"
                is PairingPort.ConnectOutcome.Failure ->
                    "failure rePair=${outcome.error.rePair} retryable=${outcome.error.retryable} " +
                        "msg=${outcome.error.userMessage.take(80)} diag=${outcome.error.diagnostic.take(100)}"
            },
        )
        if (outcome is PairingPort.ConnectOutcome.Success) {
            _pairedEndpoint.value = outcome.link
        }
        return outcome
    }

    override suspend fun retry(): PairingPort.ConnectOutcome {
        val meta = vault.loadMetadata()
            ?: return failure("Nothing to connect to — pair first", rePair = true, retryable = false)
        // Origin: the in-flight link when present, else the sealed endpoint identity (§15-S2).
        val origin = lastValidated?.takeIf { it.deviceSid == meta.deviceSid }?.endpointOrigin
            ?: meta.endpointOrigin
        if (origin.isBlank()) {
            return failure("Endpoint origin unknown — pair again", rePair = true, retryable = false)
        }
        val isV2 = meta.relayVersion == RelayProtocolVersion.V2
        val signer = if (isV2) {
            if (vault.loadAccountJwtSource() == null) {
                return mapError(ErrorMapping.accountSignInRequired("retry: no signed-in V2 account"))
            }
            bindV2Transport(origin)
            null
        } else {
            vault.loadSigner()
                ?: return failure("No sealed credential — pair again", rePair = true, retryable = false)
        }
        val endpoint = EndpointDescriptor(
            id = meta.endpointId,
            kind = com.zcode.android.core.transport.EndpointKind.RELAY_ZAI,
            displayName = meta.desktopName,
            wsUrl = wsUrlForOrigin(origin, meta.relayVersion),
            deviceSid = meta.deviceSid,
            deviceMid = meta.deviceMid,
            desktopAppVersion = meta.desktopAppVersion,
            relayProtocolVersion = meta.relayVersion,
        )
        return try {
            transport.connect(endpoint) { nonce, role, sid -> signer?.proof(nonce, role, sid) ?: "" }
            val updatedMeta = vault.loadMetadata() ?: meta
            val view = toView(updatedMeta)
            _pairedEndpoint.value = view // retry success → paired (§12.6 recovery)
            PairingPort.ConnectOutcome.Success(view)
        } catch (e: TransportFailure) {
            mapError(e.error)
        } catch (e: Exception) {
            mapError(ErrorMapping.internal("connect: ${e.javaClass.simpleName}: ${e.message}"))
        }
    }

    /**
     * Transport reached CONNECTED while the port still reports unpaired — the
     * background self-heal loop connected with the SEALED credential after a
     * retryable pairing failure (e.g. transient bridge/desktop-disconnected).
     */
    fun onTransportConnected() {
        if (_pairedEndpoint.value != null) return
        val meta = vault.loadMetadata() ?: return
        log.info("pairing.resumedFromBackgroundConnect", "sid=${meta.deviceSid.take(6)}…")
        _pairedEndpoint.value = toView(meta)
    }

    override suspend fun unpair() {
        cancelAccountSignIn()
        transport.close("unpair")
        gate.wipeGate()
        vault.wipe()
        _pairedEndpoint.value = null
        _signedInAccount.value = null
        lastValidated = null
    }

    // ------------------------------------------------------------------ internals

    private fun bindV2Transport(origin: String) {
        transport.v2TokenProvider = RelayTokenProvider {
            val jwt = vault.loadAccountJwtSource()
                ?: throw TransportFailure(ErrorMapping.accountSignInRequired("V2 token fetch: not signed in"))
            v2Client.fetchTerminalToken(origin, jwt()).token
        }
        transport.v2DeviceRebinder = RelayDeviceRebinder { currentSid, deviceMid ->
            val jwt = vault.loadAccountJwtSource() ?: return@RelayDeviceRebinder null
            val devices = v2Client.listDevices(origin, jwt())
            val repl = RelayV2Client.findReplacementDevice(devices, currentSid, deviceMid)
                ?: return@RelayDeviceRebinder null
            ReboundDevice(repl.deviceSid, repl.name, repl.version)
        }
        transport.onDeviceRebound = { rebound ->
            vault.updateDeviceSid(rebound.deviceSid, rebound.desktopName, rebound.desktopAppVersion)?.let { updated ->
                if (_pairedEndpoint.value != null) _pairedEndpoint.value = toView(updated)
            }
        }
    }

    private suspend fun connect(raw: PairingLink): PairingPort.ConnectOutcome {
        log.info("pairing.connect.begin", "sid=${raw.deviceSid.take(8)}… relay=${raw.relayVersion} origin=${raw.endpointOrigin.take(40)}")
        val isV2 = raw.relayVersion == RelayProtocolVersion.V2
        val signer = if (isV2) {
            if (vault.loadAccountJwtSource() == null) {
                return mapError(ErrorMapping.accountSignInRequired("connect: no signed-in V2 account"))
            }
            bindV2Transport(raw.endpointOrigin)
            null
        } else {
            vault.loadSigner()
                ?: return failure("No sealed credential — pair again", rePair = true, retryable = false)
        }
        val endpoint = EndpointDescriptor(
            id = vault.loadMetadata()?.endpointId ?: raw.deviceSid,
            kind = com.zcode.android.core.transport.EndpointKind.RELAY_ZAI,
            displayName = raw.desktopName,
            wsUrl = wsUrlForOrigin(raw.endpointOrigin, raw.relayVersion),
            deviceSid = raw.deviceSid,
            deviceMid = raw.deviceMid,
            desktopAppVersion = raw.appVersion,
            relayProtocolVersion = raw.relayVersion,
        )
        // F-PAIR (field 2026-10-26): one automatic retry for non-AUTH failures.
        var lastError: AppError? = null
        repeat(2) { attempt ->
            if (lastError?.retryable != AppError.Retryable.NO || attempt == 0) {
                try {
                    transport.connect(endpoint) { nonce, role, sid -> signer?.proof(nonce, role, sid) ?: "" }
                    val finalView = vault.loadMetadata()?.let(::toView) ?: toView(raw)
                    return PairingPort.ConnectOutcome.Success(finalView)
                } catch (e: TransportFailure) {
                    lastError = e.error
                } catch (e: Exception) {
                    lastError = ErrorMapping.internal("connect: ${e.javaClass.simpleName}: ${e.message}")
                }
                val err = lastError
                if (attempt == 0 && err != null && err.retryable != AppError.Retryable.NO) {
                    log.warn("pairing.connect.retry", "attempt=1 diag=${err.developerDiagnostic.take(100)}")
                    delay(1_500)
                }
            }
        }
        return mapError(lastError!!)
    }


    private fun mapError(error: AppError): PairingPort.ConnectOutcome {
        val rePair = error.category == com.zcode.android.core.common.error.ErrorCategory.AUTH
        if (error.category == com.zcode.android.core.common.error.ErrorCategory.SESSION &&
            error.autoRecovery == com.zcode.android.core.common.error.RecoveryAction.RECONNECT
        ) {
            // 4009/KICKED class (§15.3) — takeover UX.
            return PairingPort.ConnectOutcome.TakenOver
        }
        return PairingPort.ConnectOutcome.Failure(
            PairingFlow.ErrorView(
                userMessage = error.userMessage,
                diagnostic = error.developerDiagnostic,
                rePair = rePair,
                retryable = !rePair,
                messageKey = error.messageKey,
                messageArgs = error.messageArgs,
            ),
        )
    }

    private fun failure(message: String, rePair: Boolean, retryable: Boolean) = PairingPort.ConnectOutcome.Failure(
        PairingFlow.ErrorView(message, message, rePair, retryable),
    )

    /** (requireE7Consent, offerBiometricEnrollment) per the §3.3 policy, no consent yet. */
    private fun policyDecision(): Pair<Boolean, Boolean> = when (
        BiometricGatePolicy.decide(gate.capability(), BiometricGatePolicy.Consent.NONE)
    ) {
        BiometricGatePolicy.Decision.REQUIRE_GATE -> false to true
        BiometricGatePolicy.Decision.OFFER_OPT_IN -> false to true
        BiometricGatePolicy.Decision.REQUIRE_E7_CONSENT, BiometricGatePolicy.Decision.PROCEED_REDUCED_CONSENT -> true to false
        BiometricGatePolicy.Decision.FAIL_CLOSED -> true to false
    }

    private fun toView(link: PairingLink) = PairingFlow.LinkView(
        deviceSid = link.deviceSid,
        desktopName = link.desktopName,
        desktopAppVersion = link.appVersion,
        origin = link.endpointOrigin,
        issuedAtMs = link.issuedAtMs,
        requiresAccountAuth = link.relayVersion == RelayProtocolVersion.V2,
    )

    private fun toView(meta: com.zcode.android.core.security.vault.CredentialMetadata) = PairingFlow.LinkView(
        deviceSid = meta.deviceSid,
        desktopName = meta.desktopName,
        desktopAppVersion = meta.desktopAppVersion,
        origin = meta.endpointOrigin,
        issuedAtMs = meta.issuedAtMs,
        requiresAccountAuth = meta.relayVersion == RelayProtocolVersion.V2,
    )

    private fun toAccountView(meta: AccountMetadata) = PairingFlow.AccountView(
        displayName = meta.displayName,
        provider = meta.provider,
        origin = meta.endpointOrigin,
    )

    private fun rejectionCopy(reason: PairingLinkParser.Reason, detail: String): String = when (reason) {
        PairingLinkParser.Reason.NOT_A_URL -> detail
        PairingLinkParser.Reason.UNSUPPORTED_ORIGIN -> "The link does not point at a verified ZCode endpoint origin."
        PairingLinkParser.Reason.WRONG_ROUTE -> "The link is not a ZCode remote-control pairing route."
        // F-VC55-A: surface the safe non-secret parameter detail so field rejections are diagnosable.
        PairingLinkParser.Reason.MISSING_PARAM -> "The link is missing required pairing parameters ($detail)."
        PairingLinkParser.Reason.BAD_SID -> "The device id in the link is malformed."
        PairingLinkParser.Reason.BAD_HASH -> "The credential hash in the link is malformed."
        PairingLinkParser.Reason.FUTURE_TIMESTAMP -> "The link timestamp is in the future."
        PairingLinkParser.Reason.DUPLICATE_PARAM -> "The link contains duplicated parameters."
        PairingLinkParser.Reason.OVERSIZED_INPUT -> "The link is implausibly long."
        PairingLinkParser.Reason.BAD_APP_VERSION -> "The desktop version in the link is malformed."
    }
}
