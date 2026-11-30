package com.zcode.android.core.transport

import com.zcode.android.core.common.error.AppError
import com.zcode.android.core.protocol.v4.ConnectionFlowState
import com.zcode.android.core.protocol.v4.DeliveryKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Transport contract — architectural.md §11.2 (conceptual contract made concrete for
 * Phase 2; the API freezes here for Phase 3–5 consumers per §43.2-2.1).
 *
 * Boundary rules (hard, §11.2 "Does NOT belong in transport"): no domain models, no
 * conversation reducers, no permission logic, no persistence, no notification logic,
 * no UI state, no credential custody (the transport holds ONLY a [CredentialSigner]
 * capability that answers challenges), no command retry policy, no payload logging.
 *
 * INV-6: features branch on [capabilities], never on transport kind. INV-2: nothing
 * above core:transport touches sockets.
 */
interface Transport {
    /**
     * G68 (vc52 Phase 12): the OPT-IN self-report control frame (mobile-view-state-
     * update / mobile-diagnostic) — fire-and-forget, silently dropped when not
     * connected. Default NO-OP (the frames are a relay-plane message; the direct
     * transport has no such receiver yet).
     */
    fun sendMobileSelfReport(payload: kotlinx.serialization.json.JsonObject) {}


    /** Connection state machine (§14.4.1) — in-memory truth for the current endpoint. */
    val states: StateFlow<ConnectionStateMachine.ConnectionState>

    /**
     * Negotiated capability snapshot (hello HostCapabilities + endpoint metadata) —
     * the ONLY variability source features may read (INV-6). Null before hello.
     */
    val capabilities: StateFlow<CapabilitySnapshot?>

    /**
     * v4/connection/flow backpressure signal (saturated/drained/closed, §28.4).
     * Production desktops (3.14.x) never expose this event on the bridge channel —
     * subscribing CRASHES their host process — so this stays DRAINED on real
     * connections; §28 budget-based coalescing governs backpressure instead.
     */
    val flowPressure: StateFlow<ConnectionFlowState>

    /** Ordered per-connection inbound frames after parse (§11.2 receive). */
    val inbound: SharedFlow<InboundFrame>

    /** Classified errors surfaced to higher layers (§33 model; never raw exceptions). */
    val appErrors: SharedFlow<AppError>

    /**
     * Connect + authenticate (§11.2 connect/authenticate): TLS WebSocket, transport-
     * specific handshake via the injected signer capability, bridge/channel open, v4
     * hello. Emits [CapabilitySnapshot] and moves the machine to Connected. The
     * transport NEVER holds secret material — only the signer capability.
     */
    suspend fun connect(endpoint: EndpointDescriptor, signer: CredentialSigner)

    /** Send one outbound unit through the bounded send queue (§11.2 send, INV-5). */
    suspend fun send(frame: OutboundFrame)

    /**
     * Recover after a connection loss (§11.2 recover / §15.1): re-auth + resync; the
     * ONLY path that may issue snapshot replacement.
     */
    suspend fun recover()

    /** Graceful close; releases the socket; idempotent (§11.2 close). */
    suspend fun close(reason: String)

    /**
     * F-PAIR (field 2026-10-25): unpair/wipe — close AND transition the state
     * machine to the terminal CLOSED (identity destroyed, §14.4.1), so the next
     * sealed-credential connect() takes the fresh-identity re-seed path. The
     * plain [close] leaves the machine untouched (a post-unpair connect() would
     * then be refused by its own state guard).
     */
    suspend fun wipe() = close("unpair")

    /** Immediate reconnect attempt (app foreground / manual retry, §11.5). */
    fun reconnectNow()

    /** Network-change trigger (ConnectivityManager callback wired by the app layer). */
    fun notifyNetworkAvailable()

    /** G64 (vc52 Phase 11): the CUA permission observations (the 4th notify method). */
    val cuaPermissionObservations: kotlinx.coroutines.flow.Flow<com.zcode.android.core.protocol.v4.CuaPermissionObservation>

    /**
     * §11.6 endpoint switch: the OLD endpoint's connection was closed — the §14.4.1
     * machine is reset so the next [connect] is the first-connection path again.
     * ("Closed → any" is illegal by design; a switch is a NEW logical identity on
     * the same transport instance, so the machine is re-seeded to Unpaired.)
     */
    fun resetForEndpointSwitch()
}

/** §11.3 endpoint model — descriptors only; credential material stays behind refs. */
data class EndpointDescriptor(
    val id: String,
    val kind: EndpointKind,
    val displayName: String,
    val wsUrl: String,
    /** Relay terminal-role target workspace for the bridge (relay-specific wiring). */
    val workspaceKey: String? = null,
    /** Workspace path/identity targets for the v4 conversation plane (live-proven shape). */
    val workspacePath: String? = null,
    val workspaceIdentity: String? = null,
    val taskId: String? = null,
    /** QR deviceSid (relay); token endpoints carry no deviceSid. */
    val deviceSid: String? = null,
    /** QR deviceMid — REQUIRED in the relay URL (Q4 live finding, Phase 1). */
    val deviceMid: String? = null,
    val desktopAppVersion: String? = null,
    val candidates: List<String> = emptyList(),
    /** Client identity sent in v4 clientHello (Q6 decision: mobileRemote default). */
    val clientKind: String = CLIENT_KIND_DEFAULT,
    val appVersion: String = "0.1.0-phase2",
    /** Relay wire generation (V1 legacy `/ws` vs V2 account-backed `/api/v1/remote/ws2`). */
    val relayProtocolVersion: com.zcode.android.core.common.RelayProtocolVersion =
        com.zcode.android.core.common.RelayProtocolVersion.V1,
) {
    companion object {
        /** Q6 fallback (§46): declare the observed phone-client class. */
        const val CLIENT_KIND_DEFAULT = "mobileRemote"
        const val CLIENT_MODE_PHONE = "web-remote-replayable"
    }
}

enum class EndpointKind { RELAY_ZAI, DIRECT_SERVER }

/**
 * Proof capability (§12.4/§26.3): answers a challenge WITHOUT exposing material.
 * Implementations live in core:security (Phase 3); tests use fakes. The transport
 * consumes proofs only — it can never read, cache, or log the secret (INV-3/INV-10).
 */
fun interface CredentialSigner {
    /** proof = base64url(HMAC-SHA256(key=passHash, "${nonce}|${role}|${sid}")) — §7.6 exact. */
    fun proof(nonce: String, role: String, sid: String): String
}

/**
 * F-VC55-B: Relay V2 short-lived WS token capability — fetches a fresh `/api/v1/remote/token`
 * token before every WS2 connect/reconnect without ever exposing the long-lived ZCode JWT
 * to the transport layer (INV-3/INV-10 custody/capability split).
 */
fun interface RelayTokenProvider {
    suspend fun fetchToken(): String
}

/** Target desktop returned by [RelayDeviceRebinder] when the desktop restarted with a new sid. */
data class ReboundDevice(
    val deviceSid: String,
    val desktopName: String?,
    val desktopAppVersion: String?,
)

/**
 * F-VC55-B: Relay V2 lost-target auto-rebind capability (`mxr.resolveLostTarget` parity).
 * Queries `/api/v1/remote/device` when a paired desktop's `device_sid` is rejected or goes
 * offline, returning an online replacement `device_sid` for the same `device_mid` if unique.
 */
fun interface RelayDeviceRebinder {
    suspend fun resolveOnlineDevice(currentSid: String, deviceMid: String?): ReboundDevice?
}

/** Direct-endpoint token capability (§11.4; used by DirectTransport in Phase 10). */
fun interface TokenProvider {
    fun token(): String
}

/** Capability snapshot emitted at hello (INV-6 variability source). */
data class CapabilitySnapshot(
    val connectionId: String,
    val serverTimeMs: Double,
    val host: com.zcode.android.core.protocol.v4.HostCapabilities,
    val desktopAppVersion: String?,
    val endpointKind: EndpointKind,
    /** G97 (pass-0 Phase 10): the desktop's declared client posture for THIS
     *  connection (the hello's clientMode/deliveryProfile — e.g.
     *  "web-remote-replayable"/"replayable"); the companion-state mirror's data. */
    val clientMode: String? = null,
    val deliveryProfile: String? = null,
)

/** Ordered inbound frames (§11.2 receive). */
sealed class InboundFrame {
    /** Assembled v4 topic frame (snapshot or deltas) — deliveryKind preserved. */
    data class TopicFrameArrived(
        val topic: String,
        val subscriptionId: String,
        val deliveryKind: DeliveryKind,
        val fromSeq: Long,
        val toSeq: Long,
        val frame: com.zcode.android.core.protocol.v4.TopicFrame,
    ) : InboundFrame()

    /** Relay control-plane payload (bootstrap-response, workspace-list-response, …). */
    data class ControlPayload(val zcodeType: String, val payload: kotlinx.serialization.json.JsonObject) : InboundFrame()

    /**
     * v4/connection/flow signal (§28.4). Never produced by current production
     * desktops (the event does not exist on the bridge channel); retained for
     * forward compatibility if a future desktop pushes flow frames unsolicited.
     */
    data class FlowControl(val state: ConnectionFlowState, val connectionId: String) : InboundFrame()

    /** Non-v4 channel event (future surfaces; decoded, never silently dropped — INV-8). */
    data class ChannelEvent(val event: String, val args: com.zcode.android.core.protocol.bytes.RpcSerialization.RpcValue) : InboundFrame()
}

/** Outbound units (§11.2 send). */
sealed class OutboundFrame {
    /** Raw binary Channel frame — wrapped per transport (relay: rpc-frame envelope). */
    class Channel(val bytes: ByteArray) : OutboundFrame()

    /** Relay control-plane request (bootstrap/workspace-list/bridge-open …). */
    class RelayControl(val json: String) : OutboundFrame()
}
