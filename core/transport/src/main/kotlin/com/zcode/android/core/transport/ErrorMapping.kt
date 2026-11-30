package com.zcode.android.core.transport

import com.zcode.android.core.common.error.AppError
import com.zcode.android.core.common.error.Correlation
import com.zcode.android.core.common.error.ErrorCategory
import com.zcode.android.core.common.error.RecoveryAction
import com.zcode.android.core.common.error.UserMessageKey

/**
 * §33 close-code / relay-error-code → AppError mapping (normative table, §33.1 rules +
 * §11.4 transport behaviors + §15.3 takeover UX). Distinct categories are never
 * conflated: unknown ≠ unsupported ≠ incompatible (§33 final rule).
 */
object ErrorMapping {

    // ---------------------------------------------------- WS close codes (§33)

    fun closeCode(code: Int, correlation: Correlation = Correlation()): AppError = when (code) {
        4000, 4004 -> AppError(
            category = ErrorCategory.TRANSPORT,
            userMessage = "Connection lost — reconnecting…",
            messageKey = UserMessageKey.CONNECTION_LOST_RECONNECTING,
            developerDiagnostic = "ws close code=$code (direct-server class)",
            retryable = AppError.Retryable.AUTO,
            recoverable = true,
            autoRecovery = RecoveryAction.RECONNECT,
            correlation = correlation,
        )
        4009 -> AppError(
            category = ErrorCategory.SESSION,
            // G97 (pass-0 Phase 10): the same typed face as the relay KICKED path —
            // names the takeover source and carries the single-page remedy.
            userMessage = "Another ZCode Remote page took over this connection — " +
                "close the other page (browser companion or another device), then reconnect",
            messageKey = UserMessageKey.SESSION_TAKEN_OVER,
            developerDiagnostic = "ws close 4009 SessionConflict (single-terminal rule, §15.3)",
            retryable = AppError.Retryable.USER,
            recoverable = true,
            autoRecovery = RecoveryAction.RECONNECT,
            correlation = correlation,
        )
        4010 -> AppError(
            category = ErrorCategory.TRANSPORT,
            userMessage = "Desktop unreachable — wake the Mac, relaunch ZCode",
            messageKey = UserMessageKey.DESKTOP_UNREACHABLE,
            developerDiagnostic = "ws close 4010 DesktopDisconnected",
            retryable = AppError.Retryable.AUTO,
            recoverable = true,
            autoRecovery = RecoveryAction.RECONNECT,
            correlation = correlation,
        )
        4011 -> AppError(
            category = ErrorCategory.AUTH,
            userMessage = "Pairing expired — scan the QR again",
            messageKey = UserMessageKey.PAIRING_EXPIRED,
            developerDiagnostic = "ws close 4011 SessionExpired",
            retryable = AppError.Retryable.NO,
            recoverable = true,
            autoRecovery = RecoveryAction.RE_PAIR,
            correlation = correlation,
        )
        4012 -> AppError(
            category = ErrorCategory.SESSION,
            userMessage = "This workspace was closed on the desktop",
            messageKey = UserMessageKey.WORKSPACE_CLOSED,
            developerDiagnostic = "ws close 4012 WorkspaceClosed",
            retryable = AppError.Retryable.NO,
            recoverable = true,
            autoRecovery = RecoveryAction.RECONCILE,
            correlation = correlation,
        )
        4013 -> AppError(
            category = ErrorCategory.AUTH,
            userMessage = "Pairing expired — scan the QR again",
            messageKey = UserMessageKey.PAIRING_EXPIRED,
            developerDiagnostic = "ws close 4013 InvalidMobileConnection",
            retryable = AppError.Retryable.NO,
            recoverable = true,
            autoRecovery = RecoveryAction.RE_PAIR,
            correlation = correlation,
        )
        else -> AppError(
            category = ErrorCategory.TRANSPORT,
            userMessage = "Connection lost — reconnecting…",
            messageKey = UserMessageKey.CONNECTION_LOST_RECONNECTING,
            developerDiagnostic = "ws close code=$code (unclassified close)",
            retryable = AppError.Retryable.AUTO,
            recoverable = true,
            autoRecovery = RecoveryAction.RECONNECT,
            correlation = correlation,
        )
    }

    // ---------------------------------------------------- direct transport (§11.4, Phase 10)

    /** Direct server answered the preflight/upgrade with an auth rejection (401/403). */
    fun directTokenRejected(status: Int?): AppError = AppError(
        category = ErrorCategory.AUTH,
        userMessage = "Direct endpoint rejected the token — check it in Settings → Endpoints",
        messageKey = UserMessageKey.DIRECT_TOKEN_REJECTED,
        developerDiagnostic = "direct auth rejected (http status=${status ?: "unknown"})",
        retryable = AppError.Retryable.NO,
        recoverable = true,
        autoRecovery = RecoveryAction.RECONCILE,
    )

    /**
     * Android 16 Local Network Protection class (§25.3.7): EPERM/ECONNABORTED on a
     * LAN-direct endpoint. Distinct user guidance; the failover loop may still try
     * the NEXT candidate (e.g. the tailnet URL) — autoRecovery RECONNECT marks that.
     */
    fun localNetworkBlocked(reason: String): AppError = AppError(
        category = ErrorCategory.ANDROID,
        userMessage = "Local network blocked — allow local network access or use the Tailscale/tunnel URL",
        messageKey = UserMessageKey.LOCAL_NETWORK_BLOCKED,
        developerDiagnostic = "local-network-blocked: $reason".take(180),
        retryable = AppError.Retryable.AUTO,
        recoverable = true,
        autoRecovery = RecoveryAction.RECONNECT,
    )

    /** TOFU pin mismatch — FAIL CLOSED (§26.2-T11, phase10-direct.md §8). */
    fun tofuPinMismatch(expectedPrefix: String, actualPrefix: String): AppError = AppError(
        category = ErrorCategory.TRANSPORT,
        userMessage = "Endpoint certificate changed — verify the server before reconnecting",
        messageKey = UserMessageKey.ENDPOINT_CERT_CHANGED,
        developerDiagnostic = "tofu-pin-mismatch expected=${expectedPrefix.take(12)}… actual=${actualPrefix.take(12)}… (fail-closed)",
        retryable = AppError.Retryable.USER,
        recoverable = true,
        autoRecovery = RecoveryAction.NONE,
    )

    /** Plain-HTTP/WS direct endpoint warning surface (transport-level, honest labeling). */
    fun insecureDirectTransport(url: String): AppError = AppError(
        category = ErrorCategory.TRANSPORT,
        userMessage = "Endpoint uses unencrypted transport (ws://) — anyone on the network can read this traffic",
        messageKey = UserMessageKey.ENDPOINT_UNENCRYPTED,
        developerDiagnostic = "direct endpoint not TLS: ${url.substringBefore("?").take(60)}",
        retryable = AppError.Retryable.NO,
        recoverable = false,
        autoRecovery = RecoveryAction.NONE,
    )

    /**
     * F-37-A: the platform's network-security policy refuses cleartext to this host (every
     * host on a release build; all but the loopback/emulator hosts on debug). Not a
     * Local-Network-Protection case and never retryable as-is — only a wss:// / tunnel URL
     * reaches the server. TRANSPORT so the candidate loop still advances to a TLS fallback.
     */
    fun cleartextRefused(url: String): AppError = AppError(
        category = ErrorCategory.TRANSPORT,
        userMessage = "Plain ws:// isn't allowed — use wss:// or a tunnel URL",
        messageKey = UserMessageKey.CLEARTEXT_NOT_ALLOWED,
        developerDiagnostic = "cleartext refused by network security policy: ${url.substringBefore("?").take(60)}",
        retryable = AppError.Retryable.NO,
        recoverable = true,
        autoRecovery = RecoveryAction.NONE,
    )

    // ---------------------------------------------------- relay error frames (§6.2)

    fun relayError(code: String, message: String?, correlation: Correlation = Correlation()): AppError = when (code) {
        "AUTH_FAILED" -> AppError(
            category = ErrorCategory.AUTH,
            userMessage = "Pairing expired — scan the QR again",
            messageKey = UserMessageKey.PAIRING_EXPIRED,
            developerDiagnostic = "relay AUTH_FAILED",
            retryable = AppError.Retryable.NO,
            recoverable = true,
            autoRecovery = RecoveryAction.RE_PAIR,
            correlation = correlation,
        )
        // Round-6 field finding: the relay pushes this when the DESKTOP's own relay
        // session died (observed alongside bridge desktop-disconnected storms; the
        // #328 class where terminal bridge attempts wedge the desktop's session).
        "DEVICE_OFFLINE" -> AppError(
            category = ErrorCategory.TRANSPORT,
            userMessage = "The desktop lost its relay connection — restart ZCode on your Mac, then retry",
            messageKey = UserMessageKey.DESKTOP_RELAY_LOST,
            developerDiagnostic = "relay DEVICE_OFFLINE (desktop relay session gone)",
            retryable = AppError.Retryable.USER,
            recoverable = true,
            autoRecovery = RecoveryAction.RECONCILE,
            correlation = correlation,
        )
        "KICKED" -> AppError(
            category = ErrorCategory.SESSION,
            // G97 (pass-0 Phase 10): the face names the takeover source AND carries
            // the remedy the desktop's own singlePageNote gives (a browser companion
            // page or another remote page holds the pairing — close it, reconnect).
            userMessage = "Another ZCode Remote page took over this connection — " +
                "close the other page (browser companion or another device), then reconnect",
            messageKey = UserMessageKey.SESSION_TAKEN_OVER,
            developerDiagnostic = "relay KICKED (takeover, §15.3)",
            retryable = AppError.Retryable.USER,
            recoverable = true,
            autoRecovery = RecoveryAction.RECONNECT,
            correlation = correlation,
        )
        "INTERNAL" -> AppError(
            category = ErrorCategory.SERVER,
            userMessage = "ZCode relay error — retrying",
            messageKey = UserMessageKey.RELAY_ERROR_RETRYING,
            developerDiagnostic = "relay INTERNAL (observed in the wild, §33)",
            retryable = AppError.Retryable.AUTO,
            recoverable = true,
            autoRecovery = RecoveryAction.RECONNECT,
            correlation = correlation,
        )
        "WRONG_PARAM" -> AppError(
            // F-VC54-G (field 2026-11-29): the OFFICIAL client classes WRONG_PARAM the
            // same as AUTH_FAILED — `invalid-mobile-connection`, a rejected pairing —
            // and its remedy is a fresh QR. The old INTERNAL/UNEXPECTED_ERROR_CODE
            // mapping rendered the literal "Unexpected error (code)" for what is an
            // authoritative pairing rejection. AUTH + RE_PAIR puts it in the
            // F-VC54-A repair class (and the pairing flow's re-scan path).
            category = ErrorCategory.AUTH,
            userMessage = "The desktop rejected the pairing — generate a fresh QR code on the desktop and scan it again",
            messageKey = UserMessageKey.DESKTOP_REJECTED_PAIRING,
            developerDiagnostic = "relay WRONG_PARAM — client-constructed request rejected (client bug class)",
            retryable = AppError.Retryable.NO,
            recoverable = false,
            autoRecovery = RecoveryAction.RE_PAIR,
            correlation = correlation,
        )
        else -> AppError(
            category = ErrorCategory.INTERNAL,
            userMessage = "Something went wrong",
            messageKey = UserMessageKey.SOMETHING_WENT_WRONG,
            developerDiagnostic = "relay error code=$code (unclassified)",
            retryable = AppError.Retryable.NO,
            recoverable = false,
            autoRecovery = null,
            correlation = correlation,
        )
    }

    // ---------------------------------------------------- transport-local sources

    fun protocolFault(diagnostic: String, correlation: Correlation = Correlation()): AppError = AppError(
        category = ErrorCategory.PROTOCOL,
        userMessage = "Sync problem — refreshing",
        messageKey = UserMessageKey.SYNC_PROBLEM_REFRESHING,
        developerDiagnostic = diagnostic,
        retryable = AppError.Retryable.AUTO,
        recoverable = true,
        autoRecovery = RecoveryAction.SNAPSHOT_REPLACE,
        correlation = correlation,
    )

    fun serializationFault(diagnostic: String, correlation: Correlation = Correlation()): AppError = AppError(
        category = ErrorCategory.SERIALIZATION,
        userMessage = "Something went wrong",
        messageKey = UserMessageKey.SOMETHING_WENT_WRONG,
        developerDiagnostic = diagnostic,
        retryable = AppError.Retryable.NO,
        recoverable = true,
        autoRecovery = RecoveryAction.SNAPSHOT_REPLACE,
        correlation = correlation,
    )

    fun networkUnreachable(diagnostic: String, correlation: Correlation = Correlation()): AppError = AppError(
        category = ErrorCategory.NETWORK,
        userMessage = "Network unavailable — check your connection",
        messageKey = UserMessageKey.NETWORK_UNAVAILABLE,
        developerDiagnostic = diagnostic,
        retryable = AppError.Retryable.AUTO,
        recoverable = true,
        autoRecovery = RecoveryAction.RECONNECT,
        correlation = correlation,
    )

    fun timeout(what: String, timeoutMs: Long, correlation: Correlation = Correlation()): AppError = AppError(
        category = ErrorCategory.TIMEOUT,
        userMessage = "Taking too long — retrying",
        messageKey = UserMessageKey.TAKING_TOO_LONG,
        developerDiagnostic = "$what timed out after ${timeoutMs}ms",
        retryable = AppError.Retryable.AUTO,
        recoverable = true,
        autoRecovery = RecoveryAction.RECONNECT,
        correlation = correlation,
    )

    /** Wire-version / app_version gate (§39): hard compat screen, never silent retry. */
    fun versionIncompatible(diagnostic: String, correlation: Correlation = Correlation()): AppError = AppError(
        category = ErrorCategory.VERSION_INCOMPAT,
        userMessage = "Update ZCode desktop to a compatible version",
        messageKey = UserMessageKey.UPDATE_DESKTOP,
        developerDiagnostic = diagnostic,
        retryable = AppError.Retryable.NO,
        recoverable = false,
        autoRecovery = RecoveryAction.COMPAT_SCREEN,
        correlation = correlation,
    )

    fun degradedBudget(diagnostic: String, correlation: Correlation = Correlation()): AppError = AppError(
        category = ErrorCategory.TRANSPORT,
        userMessage = "Still offline — showing cached state",
        messageKey = UserMessageKey.STILL_OFFLINE_CACHED,
        developerDiagnostic = diagnostic,
        retryable = AppError.Retryable.USER,
        recoverable = true,
        autoRecovery = RecoveryAction.RECONNECT,
        correlation = correlation,
    )

    /** Representative constructors for categories whose sources land in later phases. */
    fun sessionUnavailable(correlation: Correlation = Correlation()) = AppError(
        category = ErrorCategory.SESSION,
        userMessage = "This session is no longer available",
        messageKey = UserMessageKey.SESSION_UNAVAILABLE,
        developerDiagnostic = "sessionUnavailable -32004",
        retryable = AppError.Retryable.NO,
        recoverable = true,
        autoRecovery = RecoveryAction.RECONCILE,
        correlation = correlation,
    )

    /**
     * `workspace-bridge-error {reason}` (Phase 6 field finding — the reason was
     * previously DISCARDED, blinding field diagnostics). Reason → category per the
     * §33 table and the verified bridge-failure enum (relay-control-plane.md):
     *
     *  - session-conflict            → SESSION + autoRecovery RECONNECT — the takeover
     *                                  marker (§15.3; the pairing port maps this to
     *                                  TakenOver and the recovery loop STOPS).
     *  - session-not-found/-expired,
     *    workspace-closed            → SESSION, transient (desktop may re-hydrate) —
     *                                  the recovery loop RETRIES within budget.
     *  - invalid-mobile-connection   → AUTH (4013 class → re-pair).
     *  - desktop-disconnected,
     *    desktop-bootstrap-timeout,
     *    connection-recovery-timeout,
     *    relay-unavailable           → TRANSPORT (retryable).
     *  - anything else               → PROTOCOL (surface, never guess).
     */
    /**
     * G67 (vc52 Phase 11): the disconnected-REMOTE-workspace face of a bridge error.
     * The desktop's own copy names it ("The remote workspace {path} is not connected.
     * Send /reconnect first…") — the phone previously misreported it as a retrying
     * connection problem. SESSION-class: the auto-recovery loop must NOT mask it; the
     * remedy is the typed Reconnect (workspace-reconnect-request → retry the bridge).
     */
    fun remoteWorkspaceDisconnected(errorText: String?, correlation: Correlation = Correlation()) = AppError(
        category = ErrorCategory.SESSION,
        userMessage = "This remote workspace is disconnected — reconnect it, then retry",
        messageKey = UserMessageKey.REMOTE_WORKSPACE_DISCONNECTED,
        developerDiagnostic = "workspace-bridge-error: remote-disconnected (errorText=" + (errorText?.take(120) ?: "") + ")",
        retryable = AppError.Retryable.USER,
        recoverable = true,
        autoRecovery = RecoveryAction.RECONCILE,
        correlation = correlation,
    )

    /** G67: the desktop's disconnected-remote vocabulary, matched on the bridge error TEXT. */
    fun isRemoteWorkspaceDisconnectedText(errorText: String?): Boolean {
        if (errorText == null) return false
        val lower = errorText.lowercase()
        return "not connected" in lower && ("reconnect" in lower || "send /reconnect" in lower)
    }

    fun bridgeError(reason: String, correlation: Correlation = Correlation()) = AppError(
        category = when (reason) {
            "session-conflict" -> ErrorCategory.SESSION
            "session-not-found", "session-expired", "workspace-closed" -> ErrorCategory.SESSION
            "invalid-mobile-connection" -> ErrorCategory.AUTH
            "desktop-disconnected", "desktop-bootstrap-timeout",
            "connection-recovery-timeout", "relay-unavailable" -> ErrorCategory.TRANSPORT
            else -> ErrorCategory.PROTOCOL
        },
        userMessage = when (reason) {
            "session-conflict" -> "Another ZCode Remote page took over this connection"
            "session-not-found", "session-expired" -> "The desktop workspace is not ready yet — reconnecting…"
            "workspace-closed" -> "That workspace was closed on the desktop"
            "invalid-mobile-connection" -> "Pairing expired — scan the QR again"
            "desktop-disconnected" -> "Desktop unreachable — wake the Mac, relaunch ZCode"
            else -> "Connection problem — retrying"
        },
        messageKey = when (reason) {
            "session-conflict" -> UserMessageKey.SESSION_TAKEN_OVER
            "session-not-found", "session-expired" -> UserMessageKey.WORKSPACE_NOT_READY
            "workspace-closed" -> UserMessageKey.WORKSPACE_CLOSED
            "invalid-mobile-connection" -> UserMessageKey.PAIRING_EXPIRED
            "desktop-disconnected" -> UserMessageKey.DESKTOP_UNREACHABLE
            else -> UserMessageKey.CONNECTION_PROBLEM_RETRYING
        },
        developerDiagnostic = "workspace-bridge-error: $reason",
        retryable = AppError.Retryable.AUTO,
        recoverable = true,
        autoRecovery = when (reason) {
            // The RECONNECT marker is the TAKEOVER marker (§15.3) — it must be UNIQUE
            // to session-conflict: the recovery loop stops only on it; every transient
            // reason keeps retrying within the budget.
            "session-conflict" -> RecoveryAction.RECONNECT
            "invalid-mobile-connection" -> RecoveryAction.RE_PAIR
            else -> RecoveryAction.RECONCILE
        },
        correlation = correlation,
    )

    /**
     * G79 (vc52 Phase 13): a channel/v4 REFUSAL with a typed `fault.<code>` —
     * a KNOWN code maps to its family copy (the RAW code rides messageArgs for
     * support); an unknown fault or a non-fault detail keeps the generic
     * not-allowed face with the raw detail preserved for diagnostics.
     */
    fun faultRefusal(detail: String, correlation: Correlation = Correlation()): AppError {
        val code = FaultVocabulary.codeFromRefusal(detail)
        val family = code?.let { FaultVocabulary.familyOf(it) }
        return if (code != null && family != null) {
            val key = when (family) {
                com.zcode.android.core.transport.FaultVocabulary.Family.SUBSCRIPTION -> UserMessageKey.FAULT_SUBSCRIPTION
                com.zcode.android.core.transport.FaultVocabulary.Family.ATTACHMENT -> UserMessageKey.FAULT_ATTACHMENT
                com.zcode.android.core.transport.FaultVocabulary.Family.CONNECTION -> UserMessageKey.FAULT_CONNECTION
                com.zcode.android.core.transport.FaultVocabulary.Family.COMMAND -> UserMessageKey.FAULT_COMMAND
                com.zcode.android.core.transport.FaultVocabulary.Family.RUNTIME -> UserMessageKey.FAULT_RUNTIME
                com.zcode.android.core.transport.FaultVocabulary.Family.UNTRUSTED -> UserMessageKey.FAULT_UNTRUSTED
                com.zcode.android.core.transport.FaultVocabulary.Family.TERMINAL -> UserMessageKey.FAULT_TERMINAL
            }
            AppError(
                category = ErrorCategory.AUTHZ,
                userMessage = "The desktop refused this request ($code)",
                messageKey = key,
                messageArgs = listOf(code),
                developerDiagnostic = detail,
                retryable = AppError.Retryable.USER,
                recoverable = true,
                correlation = correlation,
            )
        } else {
            AppError(
                category = ErrorCategory.AUTHZ,
                userMessage = "The desktop refused this request",
                messageKey = UserMessageKey.NOT_ALLOWED,
                developerDiagnostic = detail,
                retryable = AppError.Retryable.USER,
                recoverable = true,
                correlation = correlation,
            )
        }
    }

    fun taskRejected(message: String, correlation: Correlation = Correlation()) = AppError(
        category = ErrorCategory.TASK,
        userMessage = "Conversation changed — please try again",
        messageKey = UserMessageKey.CONVERSATION_CHANGED,
        developerDiagnostic = message,
        retryable = AppError.Retryable.USER,
        recoverable = true,
        autoRecovery = RecoveryAction.RECONCILE,
        correlation = correlation,
    )

    fun permissionStale(correlation: Correlation = Correlation()) = AppError(
        category = ErrorCategory.PERMISSION,
        userMessage = "This request was already handled",
        messageKey = UserMessageKey.REQUEST_ALREADY_HANDLED,
        developerDiagnostic = "interaction resolved/expired elsewhere",
        retryable = AppError.Retryable.NO,
        recoverable = true,
        autoRecovery = RecoveryAction.STALE_MARK,
        correlation = correlation,
    )

    fun storageQuarantine(correlation: Correlation = Correlation()) = AppError(
        category = ErrorCategory.STORAGE,
        userMessage = "Local data problem — cache reset",
        messageKey = UserMessageKey.LOCAL_DATA_RESET,
        developerDiagnostic = "store corruption; quarantine+reinit (§32.3)",
        retryable = AppError.Retryable.NO,
        recoverable = true,
        autoRecovery = RecoveryAction.QUARANTINE_REINIT,
        correlation = correlation,
    )

    fun androidPermission(what: String, correlation: Correlation = Correlation()) = AppError(
        category = ErrorCategory.ANDROID,
        userMessage = "Permission needed — open Settings",
        messageKey = UserMessageKey.PERMISSION_NEEDED,
        developerDiagnostic = what,
        retryable = AppError.Retryable.USER,
        recoverable = true,
        autoRecovery = RecoveryAction.SETTINGS_DEEP_LINK,
        correlation = correlation,
    )

    fun notificationBlocked(correlation: Correlation = Correlation()) = AppError(
        category = ErrorCategory.NOTIFICATION,
        userMessage = "Notifications are blocked — enable them in Settings",
        messageKey = UserMessageKey.NOTIFICATIONS_BLOCKED,
        developerDiagnostic = "channel blocked",
        retryable = AppError.Retryable.NO,
        recoverable = true,
        autoRecovery = RecoveryAction.IN_APP_BANNER,
        correlation = correlation,
    )

    fun unsupportedFeature(feature: String, correlation: Correlation = Correlation()) = AppError(
        category = ErrorCategory.UNSUPPORTED_FEATURE,
        userMessage = "",
        messageKey = UserMessageKey.NONE,
        developerDiagnostic = "capability absent: $feature — hide quietly, never error",
        retryable = AppError.Retryable.NO,
        recoverable = true,
        autoRecovery = RecoveryAction.FEATURE_DISABLE,
        correlation = correlation,
    )

    fun cancelled(correlation: Correlation = Correlation()) = AppError(
        category = ErrorCategory.CANCELLED,
        userMessage = "",
        messageKey = UserMessageKey.NONE,
        developerDiagnostic = "cancelled by user/scope",
        retryable = AppError.Retryable.NO,
        recoverable = false,
        autoRecovery = RecoveryAction.SILENT,
        correlation = correlation,
    )

    fun authzRefusal(what: String, correlation: Correlation = Correlation()) = AppError(
        category = ErrorCategory.AUTHZ,
        userMessage = "This connection doesn't allow that",
        messageKey = UserMessageKey.NOT_ALLOWED,
        developerDiagnostic = what,
        retryable = AppError.Retryable.NO,
        recoverable = true,
        autoRecovery = RecoveryAction.FEATURE_DISABLE,
        correlation = correlation,
    )

    /** F-VC54-C: the sealed credential exists but this device cannot read it anymore
     *  (the keystore/master key was wiped or lost). USER ACTION REQUIRED — unpair and
     *  pair again; every retry re-reads the same unreadable envelope. */
    fun credentialUnreadable(correlation: Correlation = Correlation()) = AppError(
        category = ErrorCategory.AUTH,
        userMessage = "This device can't read its pairing credential — unpair (Settings → bottom of the list) and pair again",
        messageKey = UserMessageKey.CREDENTIAL_UNREADABLE,
        developerDiagnostic = "vault keyset/secret unreadable on this device (fail-closed unpaired)",
        retryable = AppError.Retryable.NO,
        recoverable = false,
        autoRecovery = RecoveryAction.RE_PAIR,
        correlation = correlation,
    )

    /** F-VC55-B: Relay V2 ZCode account JWT is missing, expired, or rejected (HTTP 401). */
    fun accountSignInRequired(diagnostic: String, correlation: Correlation = Correlation()) = AppError(
        category = ErrorCategory.AUTH,
        userMessage = "Your ZCode account session expired — sign in again to reconnect",
        messageKey = UserMessageKey.ACCOUNT_SIGN_IN_REQUIRED,
        developerDiagnostic = diagnostic,
        retryable = AppError.Retryable.NO,
        recoverable = true,
        autoRecovery = RecoveryAction.RE_PAIR,
        correlation = correlation,
    )

    /** F-VC55-B: Relay V2 AUTH_FAILED — desktop belongs to another account or was unregistered. */
    fun accountDeviceNotOwned(diagnostic: String, correlation: Correlation = Correlation()) = AppError(
        category = ErrorCategory.AUTH,
        userMessage = "This desktop isn't linked to your signed-in ZCode account — sign in with the same account as on your computer, or refresh the QR code",
        messageKey = UserMessageKey.ACCOUNT_DEVICE_NOT_OWNED,
        developerDiagnostic = diagnostic,
        retryable = AppError.Retryable.NO,
        recoverable = true,
        autoRecovery = RecoveryAction.RE_PAIR,
        correlation = correlation,
    )

    fun internal(diagnostic: String, correlation: Correlation = Correlation()) = AppError(
        category = ErrorCategory.INTERNAL,
        userMessage = "Something went wrong on this device — restart the app and try again",
        messageKey = UserMessageKey.UNEXPECTED_ERROR_CODE,
        developerDiagnostic = diagnostic,
        retryable = AppError.Retryable.NO,
        recoverable = false,
        autoRecovery = RecoveryAction.LOCAL_REPORT,
        correlation = correlation,
    )
}

