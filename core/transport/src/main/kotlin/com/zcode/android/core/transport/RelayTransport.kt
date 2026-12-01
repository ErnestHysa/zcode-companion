package com.zcode.android.core.transport

import com.zcode.android.core.common.error.AppError
import com.zcode.android.core.common.error.ErrorCategory
import com.zcode.android.core.common.log.ZLog
import com.zcode.android.core.protocol.bytes.ProtocolException
import com.zcode.android.core.protocol.bytes.RpcSerialization.RpcValue
import com.zcode.android.core.protocol.channel.ChannelSession
import com.zcode.android.core.protocol.relay.RelayFrameCodec
import com.zcode.android.core.protocol.relay.RelayLimits
import com.zcode.android.core.protocol.v4.ClientHello
import com.zcode.android.core.protocol.v4.CommandAck
import com.zcode.android.core.protocol.v4.CommandEnvelope
import com.zcode.android.core.protocol.v4.ConnectionFlowState
import com.zcode.android.core.protocol.v4.Hello
import com.zcode.android.core.protocol.v4.LogicalFrameAssembler
import com.zcode.android.core.protocol.v4.RowsRangeParams
import com.zcode.android.core.protocol.v4.RowsRangeResult
import com.zcode.android.core.protocol.v4.SubscribeAck
import com.zcode.android.core.protocol.v4.TopicFrame
import com.zcode.android.core.protocol.v4.TopicWireFrame
import com.zcode.android.core.protocol.v4.V4Methods
import com.zcode.android.core.protocol.v4.V4Topics
import com.zcode.android.core.protocol.v4.V4WireVersionException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random

/**
 * RelayTransport — production-grade Option A transport (§11.4): JSON-text WS to the
 * relay, terminal-role HMAC auth via the injected signer capability (never secret
 * custody — INV-3/INV-10), data-envelope dispatch, rpc-frame fragmentation with the
 * mandatory ack schedule (Q1, live-verified 2026-09-28), 10 s heartbeat + 30 s
 * watchdog (desktop cadence), bounded queues (INV-5), bridge/Channel/v4 plane with the
 * LIVE-PROVEN call shapes (Phase 1 spike: Promise args wrapped in arrays, workspace-
 * target subscribe), reconnect with full-jitter backoff (§11.5).
 *
 * Recovery (§11.2 recover): re-auth → bridge re-open with the SAME recoveryId (Phase 1
 * live-proven replay path) → re-subscribe; snapshot replacement (§15.5) happens only
 * when the server acks mode=snapshot or the epoch moved.
 */
class RelayTransport(
    private val wsFactory: WsFactory = OkHttpWsFactory(),
    private val log: ZLog,
    private val clock: () -> Long = System::currentTimeMillis,
    random: Random = Random.Default,
    private val config: Config = Config(),
    private val externalScope: CoroutineScope? = null,
    reconnectPolicyOverride: ReconnectPolicy? = null,
) : AppTransport {

    data class Config(
        val connectTimeoutMs: Long = 10_000,
        val authTimeoutMs: Long = 15_000,
        /** F-PAIRSTATUS: the desktop-approval wait (queries every 1.5 s inside). */
        val pairStatusWaitMs: Long = 60_000,
        /**
         * FIELD (2026-10-26, vc46 S918B on the real relay): the bridge-OPEN control
         * request timed out at 10 s while the desktop was mid-generation, tore down a
         * HEALTHY socket, and burned three extra full reconnect cycles (~68 s) before
         * a retry's bridge-open was answered in <1 s. Same class as the vc23 lesson
         * that widened the hello/initialize handshake: the bridge open rides the same
         * slow desktop window, so it gets the wider budget too.
         */
        val bridgeTimeoutMs: Long = 25_000,
        val channelInitTimeoutMs: Long = 10_000,
        val controlRequestTimeoutMs: Long = 10_000,
        /**
         * FIELD (2026-10-26, vc46 S918B): the bootstrap control request is the
         * desktop's slowest answer (183 KB payload; observed 13 s against a busy
         * desktop) — the hub's refreshTasks timed out, discarded the late response,
         * and the task list stayed EMPTY on a CONNECTED transport. 25 s covers the
         * observed worst case without turning a dead desktop into a long hang.
         */
        val bootstrapTimeoutMs: Long = 25_000,
        val heartbeatIntervalMs: Long = RelayLimits.HEARTBEAT_INTERVAL_MS,
        val heartbeatWatchdogMs: Long = RelayLimits.HEARTBEAT_ACK_WATCHDOG_MS,
        /** Client-side resend policy for unacked rpc-frames (desktop grace observed 45 s). */
        val ackResendMs: Long = 5_000,
        val maxResendsPerMessage: Int = 3,
        val sendQueueCapacity: Int = 1_024,
        val parseBufferCapacity: Int = 1_024,
        /**
         * FIELD (2026-10-26, vc46 S918B): the desktop answered listAutomations at
         * ~11.8 s against a busy relay window — the 10 s budget fired first, the
         * automations list rendered empty, and the retry re-paid the full round trip.
         * Viewer/agent-class reads get the wider budget; the conversation-plane
         * subscribe/resync cadence keeps its own (RelayLimits) shape.
         */
        val v4CallTimeoutMs: Long = 20_000,
        /**
         * FIELD (2026-10-01, vc23 device log): while the desktop is mid-generation its
         * bridge worker answers the handshake SLOWLY (initialize took >10 s twice —
         * each timeout tore down a HEALTHY socket and restarted the recovery, leaving
         * the projection stale for minutes). The bridge handshake gets a dedicated,
         * wider window; queries keep the verified 10 s budget.
         */
        val bridgeHandshakeTimeoutMs: Long = 30_000,
        /**
         * F-P9-A (pass-9 Part L.A2): the AUTHENTICATING watchdog. The handshake state
         * has NO ladder of its own — every wedge class the live receipts caught (relay
         * killed MID-AUTHENTICATION: 8 min 6 s of zero sockets, zero retries, zero logs,
         * surviving foreground/unlock; relay ABSENT at the cold-start connect: a 10 s
         * timeout → silent wedge) left the machine parked in AUTHENTICATING forever,
         * and the ONLY escape was a cross-endpoint switch. Must exceed the legitimate
         * in-state windows (connect 10 s + auth 2×15 s + the F-PAIRSTATUS desktop-
         * approval wait 60 s — an approval wait is USER-driven): the watchdog rescues
         * only the hang/cancellation classes that never resolve on their own.
         * F-VC54-F: 90 s sat INSIDE the worst legit sum (10+15+15+60 = 100 s) — a
         * user taking the full approval window could be force-reset mid-wait. 150 s
         * keeps ≥50 s of headroom above the worst legitimate path.
         */
        val authWatchdogTimeoutMs: Long = 150_000,
    )

    private val scope = externalScope ?: CoroutineScope(Dispatchers.IO)
    private val machine = ConnectionStateMachine()
    private val reconnect = reconnectPolicyOverride ?: ReconnectPolicy(clock = clock, random = random)

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val encodeJson = Json { encodeDefaults = true; explicitNulls = false }

    private val _states = MutableStateFlow(machine.state)
    override val states: StateFlow<ConnectionStateMachine.ConnectionState> = _states.asStateFlow()

    private val _capabilities = MutableStateFlow<CapabilitySnapshot?>(null)
    override val capabilities: StateFlow<CapabilitySnapshot?> = _capabilities.asStateFlow()

    private val _flowPressure = MutableStateFlow(ConnectionFlowState.DRAINED)
    override val flowPressure: StateFlow<ConnectionFlowState> = _flowPressure.asStateFlow()

    private val _inbound = MutableSharedFlow<InboundFrame>(extraBufferCapacity = 256)
    override val inbound: SharedFlow<InboundFrame> = _inbound.asSharedFlow()

    private val _appErrors = MutableSharedFlow<AppError>(extraBufferCapacity = 64)
    override val appErrors: SharedFlow<AppError> = _appErrors.asSharedFlow()

    // ------------------------------------------------------------- connection state

    private var endpoint: EndpointDescriptor? = null
    private var signer: CredentialSigner? = null
    /** F-VC55-B: Relay V2 short-lived WS2 token capability (injected by app layer; never JWT custody). */
    @Volatile var v2TokenProvider: RelayTokenProvider? = null
    /** F-VC55-B: Relay V2 automatic device re-bind capability (lost-target recovery). */
    @Volatile var v2DeviceRebinder: RelayDeviceRebinder? = null
    /** Callback invoked whenever [v2DeviceRebinder] switches the active desktop `deviceSid`. */
    @Volatile var onDeviceRebound: ((ReboundDevice) -> Unit)? = null
    @Volatile private var ws: Ws? = null
    private val assembler = RelayFrameCodec.Assembler()

    /**
     * The shared Channel/v4 plane (Phase 10 extraction — docs/protocol/v4-wire.md,
     * §8.3.1 "both transports share ~90% of the stack"). Recreated per connection
     * with a fresh [ChannelSession]; all V4Plane methods delegate to it.
     */
    private var plane: ChannelV4Plane = newPlane()

    private fun newPlane(channel: ChannelSession = ChannelSession()): ChannelV4Plane = ChannelV4Plane(
        channel = channel,
        host = object : ChannelV4Plane.Host {
            override fun endpointId(): String? = endpoint?.id
            override fun workspaceTarget(): Pair<String?, String?>? =
                endpoint?.let { it.workspacePath to it.workspaceIdentity }
            override fun emitInbound(frame: InboundFrame) {
                scope.launch { this@RelayTransport.emitInbound(frame) }
            }
            override fun onWireVersionMismatch(message: String?) {
                scope.launch { _appErrors.emit(ErrorMapping.versionIncompatible(message ?: "wire version")) }
                onConnectionLost("wire version mismatch")
            }
            override fun onCountedFault(reason: String) {
                malformedChannelFrames.incrementAndGet()
                scope.launch { _appErrors.emit(ErrorMapping.serializationFault(reason)) }
            }
            override fun onCuaPermissionObservation(o: com.zcode.android.core.protocol.v4.CuaPermissionObservation) {
                scope.launch {
                    _cuaPermissionObservations.emit(o)
                    boundLog().info("cua.permission", "sessionId=${o.sessionId.take(16)} a11y=${o.accessibility} screen=${o.screenRecording}")
                }
            }
            override fun onSerializationFault(reason: String) {
                scope.launch { _appErrors.emit(ErrorMapping.serializationFault(reason)) }
            }
            override fun onV4Call() { cV4Calls.incrementAndGet() }
            override fun connectionId(): String? = plane.connectionId
            override fun boundLog(): ZLog.Bound = bound()
        },
        log = log,
        clock = clock,
        timeouts = ChannelV4Plane.Timeouts(
            channelInitTimeoutMs = config.channelInitTimeoutMs,
            v4CallTimeoutMs = config.v4CallTimeoutMs,
            bridgeHandshakeTimeoutMs = config.bridgeHandshakeTimeoutMs,
            controlRequestTimeoutMs = config.controlRequestTimeoutMs,
            authTimeoutMs = config.authTimeoutMs,
        ),
    )

    /** Per-direction counters start at EXACTLY 1 (live-verified: gap codes otherwise). */
    private val outSeq = AtomicLong(0)
    private val outMessageSeq = AtomicLong(0)
    @Volatile private var lastDeliveredMessageSeq: Long = 0

    /**
     * Bridge identity. Rotated on EVERY fresh connection in
     * [resetWireStateForNewConnection] (F-VC57-B): Desktop 3.18.1 deduplicates
     * `workspace-bridge-open` on `(bridgeSessionId, bridgeGeneration)` and reuses the
     * old `ChannelServer` (never resending `Initialize` → 10 s deadlock) and old
     * `AcknowledgedRelayProtocol` (seq=1 → `remote.rpcFrame.conflictingDuplicate`) if
     * the same identity is sent again, and rejects degraded identities outright.
     */
    @Volatile private var bridgeSessionId: String = RelayFrameCodec.newBridgeSessionId()
    @Volatile private var bridgeGeneration: Int? = null
    @Volatile private var recoveryId: String? = null
    /** F-VC57-A/D: true only while `workspace-bridge-open` for [bridgeSessionId] is in flight or active. */
    @Volatile private var bridgeOpenActive: Boolean = false
    /** F-VC57-C: private plane used during handshake until helloAndInitialize succeeds. */
    @Volatile private var handshakePlane: ChannelV4Plane? = null
    /** F-VC57-E: serializes multi-fragment outSeq/outMessageSeq reservation + FIFO sendBuffer enqueue. */
    private val outboundSeqLock = Any()

    private fun rotateBridgeIdentity() {
        bridgeSessionId = RelayFrameCodec.newBridgeSessionId()
        bridgeGeneration = null
        recoveryId = null
    }

    private fun failInFlightRequests(reason: String) {
        val failure = Failure(transportLoss(reason))
        val drained = synchronized(pendingControl) {
            val all = pendingControl.values.toList()
            pendingControl.clear()
            all
        }
        drained.forEach { it.completeExceptionally(failure) }
        authSignal?.let { signal ->
            authSignal = null
            signal.completeExceptionally(failure)
        }
        runCatching { handshakePlane?.channel?.close(reason) }
        runCatching { plane.channel.close(reason) }
    }

    private fun closeActiveSocket(code: Int, reason: String) {
        val oldJobs = ioJobs
        ioJobs = emptyList()
        val currentWs = ws
        ws = null
        currentWs?.let { runCatching { it.close(code, reason.take(60)) } }
        for (j in oldJobs) j.cancel()
    }

    private var heartbeatJob: Job? = null
    private var ackWatcherJob: Job? = null
    /** F-P9-A: the AUTHENTICATING watchdog (armed on entry, cancelled on leave). */
    @Volatile private var authWatchdogJob: Job? = null

    /** Per-connection I/O loops (sender, parser, reader) — cancelled on replacement. */
    @Volatile private var ioJobs: List<Job> = emptyList()
    @Volatile private var kicked: Boolean = false
    @Volatile private var closedByUs: Boolean = false
    @Volatile private var lastHeartbeatAckAt: Long = 0
    @Volatile private var lastPairStatus: String? = null

    private val sendBuffer = Channel<String>(config.sendQueueCapacity)

    /** Unacked outbound logical messages: messageSeq → record (bounded by human rate; INV-5). */
    private val unacked = LinkedHashMap<Long, Unacked>()

    private class Unacked(val fragments: List<String>, var sentAtMs: Long, var resends: Int = 0)

    /** Control-plane request matching: requestId → deferred. */
    private val pendingControl = HashMap<String, CompletableDeferred<JsonObject>>()

    /**
     * F-BOOTSTRAP-REPLAY (field 2026-10-26, vc46 S918B): the in-connect bootstrap
     * (openBridgeInternal's discovery step) carries the FULL desktop view — the field
     * captured BOTH the in-connect response and the hub's post-CONNECTED re-fetch at
     * an identical 183,755 bytes. Re-paying that round trip doubles the slowest call
     * on every connect and (when the desktop is busy) is exactly the fetch that times
     * out and leaves the task list empty. The payload is stashed here and consumed
     * once by the hub's first refreshTasks; cleared per connection in
     * [resetWireStateForNewConnection].
     */
    @Volatile
    var inConnectBootstrap: JsonObject? = null
        private set

    @Volatile
    private var inConnectBootstrapAt: Long = 0

    private val controlRequestCounter = AtomicLong(0)
    /**
     * §28.5 "reconnect/recovery takes a per-endpoint mutex; no double resync" —
     * SINGLE-FLIGHT guard for [recover]. Two loss signals can legitimately race
     * (watchdog + a late close frame from the dead generation); without this, two
     * recover loops race establish()/re-subscribe and corrupt the recovery.
     */
    private val recovering = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * The RUNNING recovery loop's job (when one exists). F-PAIR2's connect() takeover
     * must OWN the transport: a fire-and-forget loop kept running THROUGH the fresh
     * connect (its budget outlives the 20 s settle wait), re-entered establish() from
     * the takeover's AUTHENTICATING seed, and raced the fresh handshake for the socket
     * and the machine. connect() cancels this job first; the cancellation unwinds the
     * loop at its next suspension and the finally clears [recovering].
     */
    private var recoveryJob: Job? = null
    /**
     * Consecutive `desktop-disconnected` bridge rejections (round-4 field finding).
     * Unlike transient session errors, the desktop does NOT come back on its own
     * inside the retry budget — the pairing points at a desktop session the relay
     * no longer holds (stale QR/link, or the desktop's relay connection died).
     * After [DESKTOP_DISCONNECTED_DEGRADED_THRESHOLD] consecutive rejections the
     * transport goes Degraded IMMEDIATELY with actionable copy instead of grinding
     * "Reconnecting…" for the whole 2-minute budget.
     */
    @Volatile private var consecutiveDesktopDisconnected = 0

    /**
     * Round-7e: cumulative wire counters for the field diagnostics report
     * (frames, calls, bridge attempts, heartbeats, retries — all AtomicLong).
     */
    private val cFramesSent = java.util.concurrent.atomic.AtomicLong()
    private val cFramesRecv = java.util.concurrent.atomic.AtomicLong()
    private val cV4Calls = java.util.concurrent.atomic.AtomicLong()
    private val cV4CallTimeouts = java.util.concurrent.atomic.AtomicLong()
    private val cControlRequests = java.util.concurrent.atomic.AtomicLong()
    private val cBridgeOpens = java.util.concurrent.atomic.AtomicLong()
    private val cBridgeErrors = java.util.concurrent.atomic.AtomicLong()
    private val cHeartbeatsSent = java.util.concurrent.atomic.AtomicLong()
    private val cPairStatusAcks = java.util.concurrent.atomic.AtomicLong()
    private val cResends = java.util.concurrent.atomic.AtomicLong()
    private val cRecoveryAttempts = java.util.concurrent.atomic.AtomicLong()
    private val connectionCounter = AtomicLong(0)
    private val malformedChannelFrames = AtomicLong(0)

    /** INV-8 observability for tests/diagnostics. */
    fun malformedChannelFrameCount(): Long = malformedChannelFrames.get()

    /** Round-7e: cumulative wire counters for the export report. */
    fun statsSnapshot(): Map<String, Long> = sortedMapOf(
        "framesSent" to cFramesSent.get(),
        "framesRecv" to cFramesRecv.get(),
        "v4Calls" to cV4Calls.get(),
        "v4CallTimeouts" to cV4CallTimeouts.get(),
        "controlRequests" to cControlRequests.get(),
        "bridgeOpens" to cBridgeOpens.get(),
        "bridgeErrors" to cBridgeErrors.get(),
        "heartbeatsSent" to cHeartbeatsSent.get(),
        "pairStatusAcks" to cPairStatusAcks.get(),
        "frameResends" to cResends.get(),
        "recoveryAttempts" to cRecoveryAttempts.get(),
        "desktopDisconnectedConsecutive" to consecutiveDesktopDisconnected.toLong(),
    )

    /**
     * TEST-ONLY seam: abrupt socket death (EOF/RST class) without a graceful close.
     * Never call from production paths — it bypasses the send queue and the close
     * handshake by design (that is exactly the failure class it simulates).
     */
    fun abortConnectionForTest() {
        ws?.cancel()
    }

    /**
     * Test/diagnostics seam: feed one raw wire text through the EXACT inbound pipeline
     * (handleMessage → envelope dispatch → rpc-frame decode → channel/topic handlers).
     * Corpus replay (§43.2-2.2) and future diagnostic replay use it; never on the
     * production path.
     */
    internal fun ingestForTest(text: String) {
        try {
            handleMessage(text)
        } catch (e: Exception) {
            scope.launch { _appErrors.emit(ErrorMapping.serializationFault("ingest fault: ${e.javaClass.simpleName}")) }
        }
    }

    /** Test seam: park the machine in CONNECTED for replay/ingest scenarios. */
    internal fun seedForTest() {
        machine.seed(ConnectionStateMachine.ConnectionState.CONNECTED)
        publishState()
    }

    /** INV-5 observability: outbound logical messages awaiting their mandatory ack. */
    fun pendingAckCountForTest(): Int = synchronized(unacked) { unacked.size }
    @Volatile private var authSignal: CompletableDeferred<JsonObject>? = null

    private fun bound() = log.with(
        ZLog.LogContext(endpointId = endpoint?.id, connectionId = "relay-" + connectionCounter.get()),
    )

    // ------------------------------------------------------------------ connect

    override suspend fun connect(endpoint: EndpointDescriptor, signer: CredentialSigner) {
        // F-PAIR2 (field 2026-10-26): a fresh pairing connect always carries the NEW
        // sealed endpoint and TAKES THE TRANSPORT OVER from any state — including a
        // recovery/reconnect loop in flight, which after a mid-pairing 1006 loss owns
        // the transport and used to dead-end every re-pairing with
        // "use recover() (state=RECONNECTING)" → "restart the app and try again"
        // (field diagnostics: pairing.connect.retry attempt=1 → ISE at state=RECONNE).
        // The in-flight recovery loop is CANCELLED (not just waited on — its budget
        // outlives any bounded wait and it would re-enter establish() racing this
        // handshake), then the live session tears down, the machine re-seeds to the
        // first-connection path, and connect proceeds — the relay auth of the fresh
        // identity is the real gate.
        recoveryJob?.cancel()
        val settleDeadline = clock() + 20_000
        while (recovering.get() && clock() < settleDeadline) delay(50)
        heartbeatJob?.cancel()
        ackWatcherJob?.cancel()
        ioJobs.forEach { it.cancel() }
        ioJobs = emptyList()
        ws?.let { runCatching { it.close(1000, "fresh pairing takeover") } }
        ws = null
        machine.seed(ConnectionStateMachine.ConnectionState.AUTHENTICATING)
        this.endpoint = endpoint
        this.signer = signer
        closedByUs = false
        kicked = false
        publishState()
        try {
            establish()
        } catch (e: Failure) {
            // §14.4.1: auth-class failures land the machine in FAILED (re-scan path).
            if (e.error.category == com.zcode.android.core.common.error.ErrorCategory.AUTH) {
                safeMachine(ConnectionStateMachine.ConnectionEvent.AUTH_FAILED)
            }
            throw e
        }
    }

    private suspend fun establish(rebindAttempted: Boolean = false) {
        val currentEndpoint = endpoint ?: error("connect() before endpoint")
        val isV2 = currentEndpoint.relayProtocolVersion == com.zcode.android.core.common.RelayProtocolVersion.V2
        val signer = signer ?: if (isV2) CredentialSigner { _, _, _ -> "" } else error("connect() before signer")
        val myGen = connectionCounter.incrementAndGet()
        val ctx = bound()
        resetWireStateForNewConnection(ctx)
        var attemptPlane: ChannelV4Plane? = null
        try {
            // ---- V2 token fetch (fresh short-lived token per socket; never logged — INV-3)
            val v2Token: String? = if (isV2) {
                val provider = v2TokenProvider
                    ?: throw Failure(ErrorMapping.accountSignInRequired("V2 token provider not bound"))
                try {
                    provider.fetchToken()
                } catch (e: TransportFailure) {
                    throw Failure(e.error)
                }
            } else {
                null
            }

            // ---- WS connect (§11.5: 10 s connect timeout; F-VC55-F: immediate fail on upgrade error)
            val wsUrl = buildWsUrl(currentEndpoint, v2Token)
            ctx.info(
                "relay.connect",
                "url=${wsUrl.substringBefore("?")} v=${currentEndpoint.relayProtocolVersion} midAppended=${wsUrl.contains("mid=")}",
            )
            val socket = wsFactory.create()
            try {
                socket.connect(wsUrl, config.connectTimeoutMs)
            } catch (e: WsConnectException) {
                if (e.httpCode == 401 || e.httpCode == 403) {
                    throw Failure(
                        if (isV2) ErrorMapping.accountSignInRequired("ws2 upgrade rejected (HTTP ${e.httpCode})")
                        else ErrorMapping.relayError("AUTH_FAILED", "HTTP ${e.httpCode}"),
                    )
                }
                throw Failure(transportLoss("ws connect failed: ${e.message?.take(100)}"))
            }
            ws = socket

            // reader + parser + sender for THIS socket (per-generation parse buffer)
            startIoLoops(socket, myGen)

            // ---- terminal-role auth (§6.2 V1 / F-VC55-B V2; §11.5 auth timeout 15 s).
            // Signals are registered BEFORE the triggering send so early frames cannot race us.
            val deviceSid = currentEndpoint.deviceSid
                ?: throw Failure(ErrorMapping.internal("relay endpoint needs deviceSid"))
            val ack: JsonObject = try {
                if (isV2) {
                    // Relay V2 (Desktop 3.18.1+ / 4.0.0+): strict auth_init WITHOUT `role`,
                    // Unix SECONDS `client_ts`, direct `auth_ack` (no auth_challenge/response).
                    val ackSignal = CompletableDeferred<JsonObject>()
                    authSignal = ackSignal
                    sendNow(
                        encodeJson.encodeToString(
                            com.zcode.android.core.protocol.relay.AuthInitV2(
                                deviceSid = deviceSid,
                                meta = com.zcode.android.core.protocol.relay.AuthMeta(
                                    platform = "android",
                                    version = currentEndpoint.appVersion,
                                    name = currentEndpoint.displayName,
                                ),
                                clientTs = clock() / 1_000L,
                            ),
                        ),
                    )
                    withTimeoutOrNull(config.authTimeoutMs) { ackSignal.await() }
                        ?: throw Failure(ErrorMapping.timeout("auth_ack", config.authTimeoutMs))
                } else {
                    // Relay V1 (legacy desktop <= 3.17.x): auth_init(role="terminal") →
                    // auth_challenge → HMAC auth_response → auth_ack.
                    val challengeSignal = CompletableDeferred<JsonObject>()
                    authSignal = challengeSignal
                    sendNow(
                        encodeJson.encodeToString(
                            com.zcode.android.core.protocol.relay.AuthInit(
                                role = "terminal",
                                deviceSid = deviceSid,
                                meta = com.zcode.android.core.protocol.relay.AuthMeta(
                                    platform = "android",
                                    version = currentEndpoint.appVersion,
                                    name = currentEndpoint.displayName,
                                ),
                                clientTs = clock(),
                            ),
                        ),
                    )
                    val challenge = withTimeoutOrNull(config.authTimeoutMs) { challengeSignal.await() }
                        ?: throw Failure(ErrorMapping.timeout("auth_challenge", config.authTimeoutMs))
                    if ((challenge["type"] as? JsonPrimitive)?.content == "error") throw authErrorFrom(challenge, isV2 = false)
                    val nonce = (challenge["nonce"] as? JsonPrimitive)?.content
                        ?: throw Failure(ErrorMapping.protocolFault("auth_challenge without nonce"))
                    ctx.info("auth.challenge", "nonce len=${nonce.length}") // INV-3: length only
                    val proof = signer.proof(nonce, "terminal", deviceSid)
                    val ackSignal = CompletableDeferred<JsonObject>()
                    authSignal = ackSignal
                    sendNow(
                        encodeJson.encodeToString(
                            com.zcode.android.core.protocol.relay.AuthResponse(
                                deviceSid = deviceSid,
                                proof = proof,
                                clientTs = clock(),
                            ),
                        ),
                    )
                    withTimeoutOrNull(config.authTimeoutMs) { ackSignal.await() }
                        ?: throw Failure(ErrorMapping.timeout("auth_ack", config.authTimeoutMs))
                }
            } finally {
                // F-VC55-G: never leak a completed/abandoned handshake signal past auth.
                authSignal = null
            }

            if ((ack["type"] as? JsonPrimitive)?.content == "error") {
                val code = (ack["code"] as? JsonPrimitive)?.content ?: "AUTH_FAILED"
                // F-VC55-B: V2 lost-target auto-rebind (`mxr.resolveLostTarget` parity) —
                // when the desktop restarted and registered a new device_sid under the same
                // account/device_mid, re-bind once automatically before failing.
                if (isV2 && code == "AUTH_FAILED" && !rebindAttempted) {
                    val rebound = tryRebindV2Device(currentEndpoint)
                    if (rebound != null) {
                        runCatching { socket.close(1000, "v2 rebind") }
                        ws = null
                        establish(rebindAttempted = true)
                        return
                    }
                }
                throw authErrorFrom(ack, isV2 = isV2)
            }
            if (isV2) {
                val ackSid = (ack["device_sid"] as? JsonPrimitive)?.content
                if (ackSid != null && ackSid != deviceSid) {
                    throw Failure(ErrorMapping.protocolFault("v2 auth_ack device_sid mismatch"))
                }
            }

            val pairStatus = (ack["pair_status"] as? JsonPrimitive)?.content
            if (pairStatus != null && pairStatus != "matched") {
                // F-PAIRSTATUS (field 2026-10-26, S918B on the real relay): the relay
                // holds the device in pair_status "pending"/"waiting" until the DESKTOP
                // matches/approves the pairing. Poll every 1.5 s up to pairStatusWaitMs.
                val deadline = clock() + config.pairStatusWaitMs
                var matched = false
                var lastAsk = 0L
                while (clock() < deadline) {
                    if (lastPairStatus == "matched") { matched = true; break }
                    if (clock() - lastAsk >= 1_500) {
                        lastAsk = clock()
                        sendNow(encodePairStatusQuery(isV2, deviceSid))
                    }
                    delay(50)
                }
                if (!matched) {
                    throw Failure(
                        com.zcode.android.core.common.error.AppError(
                            category = com.zcode.android.core.common.error.ErrorCategory.AUTH,
                            userMessage = "Waiting for your desktop to approve the pairing timed out — open the Remote Control window on your desktop, generate a fresh QR code and pair again",
                            messageKey = com.zcode.android.core.common.error.UserMessageKey.DESKTOP_APPROVAL_TIMEOUT,
                            developerDiagnostic = "pair status stayed $pairStatus for ${config.pairStatusWaitMs / 1000} s (queries sent)",
                            retryable = AppError.Retryable.USER,
                            recoverable = true,
                            autoRecovery = com.zcode.android.core.common.error.RecoveryAction.RE_PAIR,
                        ),
                    )
                }
            }
            lastHeartbeatAckAt = clock()
            ctx.info("auth.matched")

            when (machine.state) {
                ConnectionStateMachine.ConnectionState.RECONNECTING ->
                    machine.on(ConnectionStateMachine.ConnectionEvent.WS_AUTH_OK) // → RECOVERING
                ConnectionStateMachine.ConnectionState.AUTHENTICATING ->
                    machine.on(ConnectionStateMachine.ConnectionEvent.AUTH_MATCHED) // → CONNECTING
                ConnectionStateMachine.ConnectionState.RECOVERING -> Unit // stays; resync completes it
                else -> throw Failure(ErrorMapping.internal("machine in ${machine.state} at auth ok"))
            }
            publishState()

            // ---- Private handshake plane (F-VC57-C + 2026-10-03 race fix):
            // Inbound rpc-frames for THIS attemptBridgeId route to `handshakePlane` as
            // soon as `workspace-bridge-open` is sent, so Desktop's immediate `Initialize`
            // frame lands on it without racing. Meanwhile the public `plane` stays closed
            // until helloAndInitialize completes so background UI RPCs (e.g. Automations,
            // Settings) can NEVER steal seq=1 before `bridge.open` finishes and trigger
            // `remote.rpcFrame.physicalGap` / `conflictingDuplicate` on Desktop 3.18.1.
            val freshPlane = newPlane()
            // F-VC58-C: carry subscription records + per-topic resolved workspace targets
            // so recovery re-subscribes sessions into THEIR OWN workspaces (not the new
            // bridge's default).
            freshPlane.copySubscriptionsFrom(plane)
            val attemptBridgeId = bridgeSessionId
            freshPlane.channel.onOutbound = { bytes -> enqueueChannelFrame(bytes, attemptBridgeId) }
            attemptPlane = freshPlane
            handshakePlane = freshPlane
            // ---- bridge + v4 hello (first connect: → CONNECTED here; recovery
            // path completes via RESYNC_* in recover() — RECOVERING must not exit via HELLO).
            val bridgeInfo = openBridgeInternal()
            // Field fix (production routing): the discovered workspace is the ROUTING
            // SCOPE for every later v4 call (subscribe/rowsRange/resync/command send
            // {workspacePath, workspaceIdentity?} — live-proven param shape). The
            // endpoint descriptor arrives WITHOUT workspace fields on first pair;
            // without this write-back every subsequent call sends an empty workspace.
            applyDiscoveredWorkspace(bridgeInfo)
            val activeEp = endpoint ?: currentEndpoint
            val hello = freshPlane.helloAndInitialize(activeEp.id, activeEp.appVersion)
            // Atomically publish the initialized plane before moving to CONNECTED / resync.
            plane = freshPlane
            handshakePlane = null
            _capabilities.value = CapabilitySnapshot(
                connectionId = hello.connectionId,
                serverTimeMs = hello.serverTime,
                host = hello.capabilities,
                desktopAppVersion = activeEp.desktopAppVersion,
                endpointKind = EndpointKind.RELAY_ZAI,
                clientMode = hello.clientMode,
                deliveryProfile = hello.deliveryProfile,
            )
            val skewMs = (hello.serverTime - clock()).toLong()
            bound().info("clock.skew", "serverAheadByMs=" + skewMs + " deviceNow=" + clock())
            if (machine.state == ConnectionStateMachine.ConnectionState.CONNECTING) {
                machine.on(ConnectionStateMachine.ConnectionEvent.HELLO_RECEIVED) // → CONNECTED
            }
            publishState()
            reconnect.reset()
            consecutiveDesktopDisconnected = 0
            // NOTE: wire counters (outSeq/outMessageSeq/lastDeliveredMessageSeq/unacked)
            // are NOT reset here. FIELD-KILLER (2026-09-30): this reset ran MID-
            // connection — the next send reused messageSeq=1 with different bytes and
            // the desktop's acknowledged relay protocol degraded the bridge
            // (remote.rpcFrame.conflictingDuplicate → bridge-degraded). Counters reset
            // once per FRESH CONNECTION in resetWireStateForNewConnection() instead.

            heartbeatJob?.cancel()
            heartbeatJob = scope.launch { heartbeatLoop(myGen) }
            ackWatcherJob?.cancel()
            ackWatcherJob = scope.launch { ackWatchLoop(myGen) }
            ctx.info("relay.connected", "connectionId=${hello.connectionId.take(8)}…")
        } catch (e: TransportFailure) {
            // F-VC57-G: catch BASE TransportFailure (not only RelayTransport.Failure) so
            // ChannelV4Plane errors (channel initialize timeout, wire version mismatch,
            // channel closed) preserve their real AppError + diagnostic instead of
            // collapsing into "connect failed: jl5" under R8.
            val failure = if (e is Failure) e else Failure(e.error)
            handleEstablishFailure(failure, myGen, attemptPlane)
            throw failure
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            // F-P9-A: a timeout IS socket loss during ACQUISITION (§15-S1: "connection
            // loss during the Connecting/Authenticating acquisition states routes to
            // Reconnecting"). The old catch converted + rethrew WITHOUT the machine
            // handling below — the machine stayed parked in AUTHENTICATING with no
            // ladder and no face (the pass-15 third variant: relay absent at the
            // cold-start connect → 10 s timeout → silent wedge, force-stop escape).
            val failure = Failure(ErrorMapping.timeout("connect", config.connectTimeoutMs))
            handleEstablishFailure(failure, myGen, attemptPlane)
            throw failure
        } catch (e: CancellationException) {
            runCatching { attemptPlane?.channel?.close("cancelled") }
            if (handshakePlane === attemptPlane) handshakePlane = null
            if (connectionCounter.get() == myGen) {
                bridgeOpenActive = false
                inConnectBootstrap = null
            }
            throw e
        } catch (e: Exception) {
            val detail = e.message?.take(100)?.let { ": $it" } ?: ""
            val failure = Failure(transportLoss("connect failed: ${e.javaClass.simpleName}$detail"))
            handleEstablishFailure(failure, myGen, attemptPlane)
            throw failure
        }
    }

    private suspend fun tryRebindV2Device(current: EndpointDescriptor): ReboundDevice? {
        val currentSid = current.deviceSid ?: return null
        val rebinder = v2DeviceRebinder ?: return null
        val rebound = runCatching { rebinder.resolveOnlineDevice(currentSid, current.deviceMid) }.getOrNull()
            ?: return null
        if (rebound.deviceSid == currentSid || rebound.deviceSid.isBlank()) return null
        bound().info("relay.v2.rebound", "oldSid=${currentSid.take(8)}… newSid=${rebound.deviceSid.take(8)}…")
        endpoint = current.copy(
            deviceSid = rebound.deviceSid,
            displayName = rebound.desktopName?.takeIf { it.isNotBlank() } ?: current.displayName,
            desktopAppVersion = rebound.desktopAppVersion?.takeIf { it.isNotBlank() } ?: current.desktopAppVersion,
        )
        runCatching { onDeviceRebound?.invoke(rebound) }
        return rebound
    }

    private fun encodePairStatusQuery(isV2: Boolean, deviceSid: String): String = if (isV2) {
        encodeJson.encodeToString(
            com.zcode.android.core.protocol.relay.PairStatusQueryV2(clientTs = clock() / 1_000L),
        )
    } else {
        encodeJson.encodeToString(
            com.zcode.android.core.protocol.relay.PairStatusQuery(deviceSid = deviceSid, clientTs = clock()),
        )
    }

    /**
     * F-P9-A + F-VC57-F: establish() failure machine-handling, shared by TransportFailure,
     * timeout, and generic catches — generation-guarded so an orphaned establish() from a
     * superseded connection can never sabotage a live recovery attempt.
     */
    private suspend fun handleEstablishFailure(
        e: Failure,
        myGen: Long,
        attemptPlane: ChannelV4Plane?,
    ) {
        runCatching { attemptPlane?.channel?.close("establish failed") }
        if (handshakePlane === attemptPlane) handshakePlane = null
        // F-VC57-F: if a newer connection generation already took over, do NOT touch
        // ws, machine, inConnectBootstrap, or recoveryJob (field: relay-1 req-1 timed
        // out 25 s later inside relay-4 and blew away relay-4's handshake).
        if (connectionCounter.get() != myGen) {
            bound().debug("relay.establish.superseded", "gen=$myGen superseded by ${connectionCounter.get()}")
            return
        }
        bridgeOpenActive = false
        inConnectBootstrap = null
        closeActiveSocket(1000, "establish failed")
        // §14.4.1 honest terminal state on a failed connect — NEVER rest in
        // CONNECTING: auth-class → FAILED (re-scan); retryable classes →
        // RECONNECTING (the recovery loop may retry; budget → Degraded).
        bound().warn("relay.connectFailed", "${e.error.category} ${e.error.developerDiagnostic.take(140)}")
        // G67 (vc52 Phase 11): the typed disconnected-REMOTE error must SURFACE —
        // the ladder swallows connect failures (the live exit-gate leg: the typed
        // error carried in the wire log but hub.lastError stayed null, so the
        // Connection Center rendered no Reconnect card). Emit it once per attempt;
        // the ladder keeps retrying underneath the card.
        if (e.error.messageKey == com.zcode.android.core.common.error.UserMessageKey.REMOTE_WORKSPACE_DISCONNECTED) {
            _appErrors.emit(e.error)
        }
        if (e.error.developerDiagnostic.contains("workspace-bridge-error")) {
            // The desktop refused THIS bridge (dead/wedged) — rotate the identity
            // so the retry opens a FRESH bridge instead of replaying into the
            // corpse forever (field: desktop-disconnected loop).
            rotateBridgeIdentity()
            bound().warn("bridge.rotated", "fresh bridgeSessionId for the next attempt")
        }
        if (e.error.category == com.zcode.android.core.common.error.ErrorCategory.AUTH) {
            safeMachine(ConnectionStateMachine.ConnectionEvent.AUTH_FAILED)
        } else if (machine.state in setOf(
                ConnectionStateMachine.ConnectionState.CONNECTING,
                ConnectionStateMachine.ConnectionState.AUTHENTICATING,
                ConnectionStateMachine.ConnectionState.RECOVERING,
            )
        ) {
            safeMachine(ConnectionStateMachine.ConnectionEvent.SOCKET_LOST)
            // "Reconnecting" must mean a loop IS running (§14.4.1): self-heal here
            // ONLY when no recovery loop already owns the transport.
            if (!recovering.get() && recoveryJob?.isActive != true) {
                recoveryJob = scope.launch { runCatching { recover() } }
            }
        }
        publishState()
    }

    private fun authErrorFrom(frame: JsonObject, isV2: Boolean = false): Failure {
        val code = (frame["code"] as? JsonPrimitive)?.content ?: "AUTH_FAILED"
        if (isV2 && code == "AUTH_FAILED") {
            return Failure(ErrorMapping.accountDeviceNotOwned("relay v2 AUTH_FAILED"))
        }
        return Failure(ErrorMapping.relayError(code, null))
    }

    // ------------------------------------------------------------------ recovery

    override suspend fun recover() {
        if (closedByUs) return
        if (!recovering.compareAndSet(false, true)) return // single-flight (§28.5)
        try {
            recoverLocked()
        } finally {
            recovering.set(false)
        }
    }

    /**
     * FIELD-KILLER (2026-09-30): wire counters are PER-CONNECTION. The desktop's
     * AcknowledgedRelayProtocol (createAcknowledgedWebRemoteControlRelayProtocol) starts
     * a fresh assembler per bridge-open; a frame carrying a physical/message seq from a
     * PREVIOUS connection lands as remote.rpcFrame.physicalGap (every recovery attempt
     * degraded within ~400 ms → endless RECOVERING↔RECONNECTING), and a mid-connection
     * re-zero produced remote.rpcFrame.conflictingDuplicate (first connection degraded
     * ~15 s in, at the first post-CONNECTED channel frame). Reset once here — before
     * auth, so no channel frame can ever carry a stale seq — and drop unacked resends
     * from the dead connection (their acks can never arrive; a resend would corrupt the
     * new bridge's seq space).
     */
    private fun resetWireStateForNewConnection(ctx: ZLog.Bound) {
        // F-VC57-F: tear down any lingering previous socket/loops and fail stale
        // control/channel waits BEFORE opening a new connection so frames from the old
        // socket can never bleed into the new generation.
        closeActiveSocket(1000, "new connection")
        failInFlightRequests("reconnecting")
        handshakePlane = null
        bridgeOpenActive = false
        // F-VC57-B: ALWAYS rotate to a fresh bridgeSessionId whenever wire counters
        // reset to 0 (unless a test recovery drill explicitly pinned recoveryId).
        // Desktop 3.18.1 deduplicates workspace-bridge-open on (bridgeSessionId,
        // bridgeGeneration), reusing the old ChannelServer (no Initialize → 10 s hang)
        // and old AcknowledgedRelayProtocol (seq=1 → conflictingDuplicate) if reused.
        if (recoveryId == null) {
            bridgeSessionId = RelayFrameCodec.newBridgeSessionId()
            bridgeGeneration = null
        }
        assembler.clear()
        lastDeliveredMessageSeq = 0
        synchronized(outboundSeqLock) {
            outSeq.set(0)
            outMessageSeq.set(0)
            synchronized(unacked) { unacked.clear() }
            // Frames still queued for the DEAD socket must never reach the fresh one.
            while (sendBuffer.tryReceive().isSuccess) { /* drop stale frame */ }
        }
        // Pair status is PER-CONNECTION desktop state: a stale "matched" from the
        // previous connection would satisfy the F-PAIRSTATUS approval wait INSTANTLY
        // on a re-pairing whose desktop approval hasn't happened yet.
        lastPairStatus = null
        inConnectBootstrap = null
        // Stale watch loops from the previous connection must not fire against the new
        // socket; they are relaunched at CONNECTED.
        heartbeatJob?.cancel()
        ackWatcherJob?.cancel()
        ctx.debug("relay.wireReset", "per-connection seq state cleared bridge=${bridgeSessionId.take(16)}")
    }

    private suspend fun recoverLocked() {
        closeActiveSocket(1000, "reconnect")
        while (!closedByUs && !kicked) {
            if (machine.state == ConnectionStateMachine.ConnectionState.CONNECTED) return
            // Round-6 field fix: Degraded/FAILED/CLOSED mean USER ACTION REQUIRED —
            // the loop must go QUIET. Every extra attempt is a full relay handshake
            // that re-poisons the desktop's relay session (#328 class); the field
            // showed this storm freezing the macOS app until it was restarted.
            if (machine.state == ConnectionStateMachine.ConnectionState.DEGRADED ||
                machine.state == ConnectionStateMachine.ConnectionState.FAILED ||
                machine.state == ConnectionStateMachine.ConnectionState.CLOSED
            ) {
                closeActiveSocket(1000, "recovery quiesced")
                bound().warn("relay.recovery.quiesced", "machine=${machine.state} — user action required")
                return
            }
            cRecoveryAttempts.incrementAndGet()
            val delayMs = reconnect.nextDelayMs()
            if (delayMs == null) {
                // Attempt budget exhausted → Degraded (§14.4.1 table-verbatim path).
                closeActiveSocket(1000, "budget exhausted")
                safeMachine(ConnectionStateMachine.ConnectionEvent.RECONNECT_BUDGET_EXHAUSTED)
                _appErrors.emit(ErrorMapping.degradedBudget("reconnect budget exhausted"))
                return
            }
            if (delayMs > 0) delay(delayMs)
            try {
                ensureReconnectingState()
                establish()
                // Re-subscribe (the Phase-1 live-proven recovery path: bridge re-open with
                // the same recoveryId replays missed frames; subscribe re-anchors topics).
                // F-CHAT-FOCUS4: workspace-config records re-subscribe via the CONFIG
                // method — re-subscribing them as conversation sessions sent
                // sessionId="workspace-config/…" and the desktop refused (sessionNotFound).
                var replaced = false
                val subs = synchronized(plane.subscriptions) { plane.subscriptions.toList() }
                // F-VC58-C: recover all owned topics concurrently (cuts 8-workspace reconnect
                // from ~13s sequential RTTs to ~1-2s), attach the per-workspace scoped listen
                // on the fresh ChannelSession, and isolate per-topic TASK rejections (e.g. a
                // deleted session or an idle workspace whose runtime isn't running) so ONE
                // stale topic never aborts recovery of the entire connection.
                val outcomes = kotlinx.coroutines.coroutineScope {
                    subs.map { (topic, rec) ->
                        async {
                            // G43-P13 (vc52 Phase 11): the index/config families RESYNC FIRST —
                            // the desktop serves resyncSessionsIndexV4/resyncWorkspaceConfigV4 and
                            // a bridge replay that kept the subscription owned preserves it
                            // (no re-ownership churn); an unowned record falls back to the
                            // re-subscribe (the live-proven path below).
                            var ack: SubscribeAck? = null
                            var resynced = false
                            if (topic.startsWith(V4Topics.WORKSPACE_CONFIG_PREFIX) || topic.startsWith(V4Topics.SESSIONS_INDEX_PREFIX)) {
                                val key = topic.removePrefix(
                                    if (topic.startsWith(V4Topics.WORKSPACE_CONFIG_PREFIX)) V4Topics.WORKSPACE_CONFIG_PREFIX
                                    else V4Topics.SESSIONS_INDEX_PREFIX,
                                )
                                try {
                                    ack = if (topic.startsWith(V4Topics.WORKSPACE_CONFIG_PREFIX)) {
                                        plane.resyncWorkspaceConfig(key, forceSnapshot = false)
                                    } else {
                                        plane.resyncSessionsIndex(key, forceSnapshot = false)
                                    }
                                    resynced = ack != null
                                } catch (e: TransportFailure) {
                                    if (e.error.category != ErrorCategory.TASK) throw e
                                    bound().debug("relay.recovery.resyncFallback", "topic=${topic.take(48)}: ${e.error.developerDiagnostic.take(80)}")
                                }
                            }
                            if (!resynced) {
                                val savedWs = plane.topicWorkspace(topic)
                                ack = try {
                                    when {
                                        topic.startsWith(V4Topics.WORKSPACE_CONFIG_PREFIX) -> {
                                            val wsPath = savedWs?.first
                                                ?: topic.removePrefix(V4Topics.WORKSPACE_CONFIG_PREFIX)
                                            plane.ensureConversationListen(wsPath, savedWs?.second)
                                            plane.subscribeWorkspaceConfig(
                                                workspacePath = wsPath,
                                                workspaceIdentity = savedWs?.second,
                                            )
                                        }
                                        // G13: the index re-subscribes with ITS method (the old code sent
                                        // the whole topic as a sessionId — sessionNotFound guaranteed).
                                        topic.startsWith(V4Topics.SESSIONS_INDEX_PREFIX) -> {
                                            val wsPath = savedWs?.first
                                                ?: topic.removePrefix(V4Topics.SESSIONS_INDEX_PREFIX)
                                            plane.subscribeSessionsIndex(
                                                workspacePath = wsPath,
                                                workspaceIdentity = savedWs?.second,
                                            )
                                        }
                                        else -> {
                                            val session = topic.removePrefix(V4Topics.CONVERSATION_PREFIX)
                                            val ws = savedWs ?: plane.subscriptionWorkspace(session)
                                            plane.ensureConversationListen(ws?.first, ws?.second)
                                            subscribeSession(
                                                session,
                                                visibility = null,
                                                workspacePath = ws?.first,
                                                workspaceIdentity = ws?.second,
                                            )
                                        }
                                    }
                                } catch (e: TransportFailure) {
                                    // Per-topic server refusal (idle workspace runtime not running /
                                    // deleted or moved session): drop stale record and keep recovering
                                    // the connection instead of failing the entire reconnect loop.
                                    if (e.error.category == ErrorCategory.TASK) {
                                        synchronized(plane.subscriptions) { plane.subscriptions.remove(topic) }
                                        bound().warn(
                                            "relay.recovery.topicSkipped",
                                            "topic=${topic.take(48)}: ${e.error.developerDiagnostic.take(100)}",
                                        )
                                        null
                                    } else {
                                        throw e
                                    }
                                }
                            }
                            val resolved = ack ?: return@async false
                            // mode=snapshot (or a different epoch) means the projection must be
                            // atomically replaced (§15.5) — flagged for the recovery outcome.
                            resolved.mode == "snapshot" || resolved.logEpoch != rec.logEpoch
                        }
                    }.map { it.await() }
                }
                replaced = outcomes.any { it }
                if (machine.state == ConnectionStateMachine.ConnectionState.RECOVERING) {
                    machine.on(
                        if (replaced) ConnectionStateMachine.ConnectionEvent.RESYNC_SNAPSHOT_REPLACED
                        else ConnectionStateMachine.ConnectionEvent.RESYNC_GAP_FREE
                    )
                    publishState()
                }
                bound().info("relay.recovered", "subscriptions=${plane.subscriptions.size} snapshotReplace=$replaced")
                return
            } catch (e: TransportFailure) {
                // Round-4 field finding: repeated desktop-disconnected (a TRANSPORT-
                // class bridge rejection — NOT the SESSION branch below) is not
                // transient: the relay holds no live desktop for this pairing and it
                // does not return inside the budget. Fast-degrade with copy instead
                // of grinding "Reconnecting…" for the full 2 minutes.
                if (e.error.developerDiagnostic.contains("desktop-disconnected")) {
                    // F-VC55-B: on V2, if the desktop restarted with a new device_sid,
                    // re-bind automatically before fast-degrading!
                    val ep = endpoint
                    if (ep != null && ep.relayProtocolVersion == com.zcode.android.core.common.RelayProtocolVersion.V2) {
                        val rebound = tryRebindV2Device(ep)
                        if (rebound != null) {
                            consecutiveDesktopDisconnected = 0
                            continue
                        }
                    }
                    consecutiveDesktopDisconnected++
                    if (consecutiveDesktopDisconnected >= DESKTOP_DISCONNECTED_DEGRADED_THRESHOLD) {
                        closeActiveSocket(1000, "desktop-disconnected degraded")
                        safeMachine(ConnectionStateMachine.ConnectionEvent.RECONNECT_BUDGET_EXHAUSTED)
                        _appErrors.emit(ErrorMapping.bridgeError("desktop-disconnected"))
                        bound().warn(
                            "relay.desktopGone",
                            "consecutive=$consecutiveDesktopDisconnected → Degraded (stale pairing / desktop off)",
                        )
                        return
                    }
                    // Round-6 pacing (feedback #328 class): a bridge rejection leaves
                    // the desktop's relay session poisoned — retrying it at the
                    // normal 1 s backoff cadence re-wedges the desktop before it can
                    // recover. Floor every post-rejection retry at a calm interval.
                    delay(BRIDGE_REJECT_FLOOR_MS)
                }
                if (e.error.category == com.zcode.android.core.common.error.ErrorCategory.AUTH) {
                    // P1-GAP: lands FAILED (RECONNECTING --AUTH_FAILED--> FAILED) — the
                    // user action path, Retry-able via the F2 arm. Never loop auth
                    // failures (§12.6).
                    closeActiveSocket(1000, "auth failed")
                    safeMachine(ConnectionStateMachine.ConnectionEvent.AUTH_FAILED)
                    _appErrors.emit(e.error)
                    return
                }
                if (e.error.category == com.zcode.android.core.common.error.ErrorCategory.SESSION) {
                    safeMachine(ConnectionStateMachine.ConnectionEvent.SOCKET_LOST)
                    _appErrors.emit(e.error)
                    // §15.3: ONLY the takeover class (session-conflict / KICKED — the
                    // autoRecovery=RECONNECT marker) ends the loop for a user decision.
                    // TRANSIENT session errors (session-not-found while the desktop
                    // re-hydrates its workspace, workspace-closed during a restart)
                    // must KEEP RETRYING within the budget — returning here stranded
                    // the machine in RECONNECTING forever (Phase 6 field finding).
                    if (e.error.autoRecovery == com.zcode.android.core.common.error.RecoveryAction.RECONNECT) {
                        closeActiveSocket(1000, "session takeover")
                        return
                    }
                    bound().warn("relay.reconnectFailed", e.error.developerDiagnostic)
                    // G67: surface the typed disconnected-REMOTE error here too (the
                    // recovery ladder's own catch — the card rides hub.lastError).
                    if (e.error.messageKey == com.zcode.android.core.common.error.UserMessageKey.REMOTE_WORKSPACE_DISCONNECTED) {
                        _appErrors.emit(e.error)
                    }
                    continue
                }
                bound().warn("relay.reconnectFailed", e.error.developerDiagnostic)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                bound().warn("relay.reconnectFailed", "transport-class: ${e.javaClass.simpleName}: ${e.message?.take(100)}")
            }
        }
    }

    private fun ensureReconnectingState() {
        when (machine.state) {
            ConnectionStateMachine.ConnectionState.CONNECTED,
            ConnectionStateMachine.ConnectionState.CONNECTING,
            ConnectionStateMachine.ConnectionState.AUTHENTICATING,
            ConnectionStateMachine.ConnectionState.RECOVERING,
            -> safeMachine(ConnectionStateMachine.ConnectionEvent.SOCKET_LOST)
            else -> Unit
        }
    }

    /**
     * Socket-loss entry point (reader/watchdog/protocol/close-frame faults).
     *
     * SINGLE-FLIGHT (§28.5): multiple loss signals can race for one dead generation
     * (watchdog + late close frame, ack-grace + reader error). The FIRST one wins
     * and owns the whole recovery cycle; later signals for the same generation are
     * suppressed — their teardown (channel close, send-queue drain) would otherwise
     * sabotage the in-flight recovery.
     */
    private fun onConnectionLost(reason: String, generation: Long = connectionCounter.get()) {
        if (closedByUs) return
        // F-VC57-F: late loss signals from a SUPERSEDED socket generation must never
        // disturb or poison the live connection or recovery loop.
        if (generation != connectionCounter.get()) {
            bound().debug("relay.lost.staleGen", "ignored stale gen=$generation current=${connectionCounter.get()} ($reason)")
            return
        }
        if (!recovering.compareAndSet(false, true)) {
            // If THIS current-generation socket died while the recovery handshake is
            // awaiting auth/control/channel, fail those waits fast instead of letting
            // establish() hang until the 15-25 s timeout.
            if (machine.state != ConnectionStateMachine.ConnectionState.CONNECTED) {
                failInFlightRequests("$reason (handshake)")
            }
            bound().warn("relay.lost.suppressed", "recovery already in flight ($reason)")
            return
        }
        bound().warn("relay.lost", reason)
        bridgeOpenActive = false
        failInFlightRequests(reason)
        heartbeatJob?.cancel()
        ackWatcherJob?.cancel()
        // Drain unsent frames — they were never transmitted; higher layers own retries.
        synchronized(outboundSeqLock) {
            while (sendBuffer.tryReceive().isSuccess) { /* drain */ }
        }
        var transitioned = false
        when (machine.state) {
            ConnectionStateMachine.ConnectionState.CONNECTED,
            ConnectionStateMachine.ConnectionState.CONNECTING,
            ConnectionStateMachine.ConnectionState.AUTHENTICATING,
            ConnectionStateMachine.ConnectionState.RECOVERING,
            -> {
                runCatching { machine.on(ConnectionStateMachine.ConnectionEvent.SOCKET_LOST) }
                    .onFailure { bound().warn("state.anomaly", it.message?.take(80)) }
                transitioned = true
            }
            else -> Unit // RECONNECTING/DEGRADED/FAILED: already owned by the retry machinery
        }
        publishState()
        // Round-6 field fix: relaunch the recovery loop ONLY when this loss actually
        // moved the machine to RECONNECTING.
        if (!transitioned) {
            closeActiveSocket(1000, reason)
            recovering.set(false)
            return
        }
        recoveryJob = scope.launch {
            try {
                recoverLocked()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                bound().warn("recover.fault", "${e.javaClass.simpleName}: ${e.message?.take(80)}")
            } finally {
                recovering.set(false)
            }
        }
        closeActiveSocket(1000, reason)
    }

    private fun onKicked() {
        kicked = true
        bridgeOpenActive = false
        bound().warn("relay.kicked", "another terminal took over (§15.3)")
        failInFlightRequests("kicked")
        closeActiveSocket(1000, "kicked")
        heartbeatJob?.cancel()
        ackWatcherJob?.cancel()
        // Table-verbatim: live states → Reconnecting, then budget-exhausted → Degraded;
        // reconnectNow() is the user's "take over back" action.
        safeMachine(ConnectionStateMachine.ConnectionEvent.SOCKET_LOST)
        safeMachine(ConnectionStateMachine.ConnectionEvent.RECONNECT_BUDGET_EXHAUSTED)
        scope.launch { _appErrors.emit(ErrorMapping.relayError("KICKED", null)) }
    }

    override fun reconnectNow() {
        kicked = false
        // F-34-B: a foreground entry / explicit signal is a BUDGET event first — the
        // frozen-process wall-clock budget must never decide what happens in the
        // foreground. From RECONNECTING this re-arms the parked loop (fresh budget +
        // immediate attempt) instead of only poking single-flight recover() (whose
        // latch the frozen loop still owns — the poke was a no-op).
        reconnect.freshBudget()
        if (machine.state == ConnectionStateMachine.ConnectionState.DEGRADED ||
            machine.state == ConnectionStateMachine.ConnectionState.FAILED
        ) {
            // §14.4.1 Degraded/FAILED → (manual retry / network restored) → Reconnecting:
            // the attempt budget bounds AUTOMATIC retrying; an explicit user action opens
            // a fresh budget (otherwise the retry could never leave the state — §11.5
            // "attempt budget then degraded state (user action available)"). FAILED is
            // the F2 arm: an AUTH-class fault was a dead end for the user's Retry.
            reconnect.reset()
            runCatching { machine.on(ConnectionStateMachine.ConnectionEvent.RETRY_REQUESTED) }
            publishState()
        }
        reconnect.requestImmediate()
        if (machine.state == ConnectionStateMachine.ConnectionState.RECONNECTING) {
            // F-34-B: the parked loop may be mid-delay (up to the 60 s backoff cap) or
            // own `recovering` through a single-flight recover(); a bare scope.launch
            // single-flighted off it (the F-34-B receipt's dead poke). RESTART the loop
            // so the fresh budget + immediate latch are consumed NOW, in the foreground —
            // JOIN the parked one first: its finally releases `recovering`, and a
            // recover() racing that release would no-op and leave NO loop running.
            val parked = recoveryJob
            recoveryJob = scope.launch {
                parked?.cancelAndJoin()
                runCatching { recover() }
            }
        }
    }

    /** G64 (vc52 Phase 11): the CUA permission observations (extraBufferCapacity = replay-free, conflate not needed). */
    private val _cuaPermissionObservations =
        kotlinx.coroutines.flow.MutableSharedFlow<com.zcode.android.core.protocol.v4.CuaPermissionObservation>(
            replay = 0, extraBufferCapacity = 16,
        )
    override val cuaPermissionObservations: kotlinx.coroutines.flow.Flow<com.zcode.android.core.protocol.v4.CuaPermissionObservation> =
        _cuaPermissionObservations

    override fun notifyNetworkAvailable() {
        reconnect.requestImmediate()
        if (machine.state == ConnectionStateMachine.ConnectionState.DEGRADED) reconnectNow()
    }

    override fun resetForEndpointSwitch() {
        // Same ownership rule as connect()'s F-PAIR2 takeover: a recovery loop left
        // running through the switch would re-enter establish() racing the next
        // connect for the socket and the machine.
        recoveryJob?.cancel()
        bridgeOpenActive = false
        failInFlightRequests("endpoint switch")
        closeActiveSocket(1000, "endpoint switch")
        heartbeatJob?.cancel()
        ackWatcherJob?.cancel()
        machine.seed(ConnectionStateMachine.ConnectionState.UNPAIRED)
        publishState()
    }

    // ------------------------------------------------------------------ heartbeat

    private suspend fun heartbeatLoop(myGen: Long) {
        val ep = endpoint ?: return
        val deviceSid = ep.deviceSid ?: return
        val isV2 = ep.relayProtocolVersion == com.zcode.android.core.common.RelayProtocolVersion.V2
        // V2 official cadence is 5 s (vm=5000); V1 cadence is 10 s (config.heartbeatIntervalMs).
        val intervalMs = if (isV2) minOf(config.heartbeatIntervalMs, 5_000L) else config.heartbeatIntervalMs
        while (currentCoroutineContext().isActive && !closedByUs && !kicked && connectionCounter.get() == myGen) {
            delay(intervalMs)
            if (closedByUs || kicked || connectionCounter.get() != myGen) return
            if (clock() - lastHeartbeatAckAt > config.heartbeatWatchdogMs) {
                onConnectionLost("heartbeat watchdog (no ack for ${config.heartbeatWatchdogMs}ms)", myGen)
                return
            }
            cHeartbeatsSent.incrementAndGet()
            bound().debug("heartbeat.send", "pair_status_query")
            sendNow(encodePairStatusQuery(isV2, deviceSid))
        }
    }

    // ------------------------------------------------------------------ sending

    override suspend fun send(frame: OutboundFrame) {
        when (frame) {
            is OutboundFrame.Channel -> enqueueChannelFrame(frame.bytes)
            is OutboundFrame.RelayControl -> queueText(frame.json)
        }
    }

    /**
     * Channel-frame enqueue — NON-suspending (ChannelSession invokes onOutbound
     * synchronously inside caller coroutines): fragment, register for acks, trySend in
     * order. Overflow surfaces an error (INV-5) instead of blocking the caller.
     *
     * F-VC57-E: serialized under [outboundSeqLock] AND advances [outSeq] by
     * `fragments.size` (not 1!). Multi-fragment sends previously reused seq+1 on the
     * next frame (`remote.rpcFrame.conflictingDuplicate`), and unsynchronized concurrent
     * coroutines could enqueue seq=2 ahead of seq=1 (`remote.rpcFrame.physicalGap`).
     */
    private fun enqueueChannelFrame(bytes: ByteArray, targetBridgeId: String = bridgeSessionId) {
        val messageSeq: Long
        val fragmentCount: Int
        var saturated = false
        synchronized(outboundSeqLock) {
            // Compute fragments starting at next physical seq; advance outSeq by exact
            // fragment count so multi-fragment sends never overlap the next message's seq.
            val firstSeq = outSeq.get() + 1L
            messageSeq = outMessageSeq.incrementAndGet()
            val fragments = RelayFrameCodec.fragment(
                targetBridgeId, bridgeGeneration, recoveryId, bytes, firstSeq, messageSeq,
            )
            outSeq.set(firstSeq + fragments.size - 1L)
            fragmentCount = fragments.size
            val texts = fragments.map { it.envelopeJson }
            synchronized(unacked) { unacked[messageSeq] = Unacked(texts, clock()) }
            for (t in texts) if (!sendBuffer.trySend(t).isSuccess) saturated = true
        }
        if (saturated) scope.launch {
            _appErrors.emit(ErrorMapping.protocolFault("send queue saturated (INV-5 bound ${config.sendQueueCapacity})"))
        }
        cFramesSent.incrementAndGet()
        bound().debug("rpc.send", "messageSeq=$messageSeq fragments=$fragmentCount bytes=${bytes.size}")
    }

    private suspend fun queueText(text: String) {
        // Single ordered path into the socket (§10.2). Bounded: overflow means a wedged
        // socket — surface an error rather than grow (INV-5).
        val sent = withTimeoutOrNull(5_000) { sendBuffer.send(text) }
        if (sent == null) {
            _appErrors.emit(ErrorMapping.protocolFault("send queue saturated (INV-5 bound ${config.sendQueueCapacity})"))
        }
    }

    private fun sendNow(text: String) {
        ws?.sendText(text)
    }

    private suspend fun senderLoop(socket: Ws, myGen: Long) {
        for (text in sendBuffer) {
            if (closedByUs || ws !== socket || connectionCounter.get() != myGen) return
            if (!socket.sendText(text)) {
                // FIELD (2026-10-01, vc20 device log): when THIS (current-generation)
                // socket dies while the recovery handshake is using it, fail fast.
                if (socket === ws && connectionCounter.get() == myGen) {
                    if (recovering.get()) {
                        bound().warn("recovery.handshakeFastFail", "handshake socket send failed — failing in-flight calls")
                        failInFlightRequests("send failed (handshake socket)")
                    }
                    onConnectionLost("send failed", myGen)
                }
                return
            }
        }
    }

    private suspend fun ackWatchLoop(myGen: Long) {
        while (currentCoroutineContext().isActive && !closedByUs && !kicked && connectionCounter.get() == myGen) {
            delay(config.ackResendMs)
            if (closedByUs || kicked || connectionCounter.get() != myGen) return
            val now = clock()
            val resends: List<String> = synchronized(unacked) {
                val out = ArrayList<String>()
                val it = unacked.entries.iterator()
                while (it.hasNext()) {
                    val (messageSeq, un) = it.next()
                    if (now - un.sentAtMs >= config.ackResendMs) {
                        if (un.resends >= config.maxResendsPerMessage) {
                            it.remove()
                            scope.launch {
                                _appErrors.emit(
                                    ErrorMapping.protocolFault(
                                        "rpc messageSeq=$messageSeq unacked after ${un.resends} resends (replayGraceExceeded class)"
                                    )
                                )
                            }
                            onConnectionLost("ack grace exceeded", myGen)
                            return
                        }
                        cResends.incrementAndGet()
                        un.resends += 1
                        un.sentAtMs = now
                        out.addAll(un.fragments)
                    }
                }
                out
            }
            for (text in resends) sendNow(text)
        }
    }

    // ------------------------------------------------------------------ reading

    private fun startIoLoops(socket: Ws, myGen: Long) {
        // Cancel the PREVIOUS connection's loops: late frames from a dead generation
        // (e.g. a KICKED or stale bridge-degraded delivered on the half-closed old socket)
        // must never drive the transport state of the new generation.
        // F-VC57-F: each connection owns its OWN parseBuffer so queued frames from a dead
        // socket can mathematically never bleed into the next generation's parser.
        val connParseBuffer = Channel<String>(config.parseBufferCapacity)
        val old = ioJobs
        ioJobs = listOf(
            scope.launch { senderLoop(socket, myGen) },
            scope.launch {
                try {
                    for (text in connParseBuffer) {
                        if (ws !== socket || connectionCounter.get() != myGen) break
                        try {
                            handleMessage(text)
                        } catch (e: CancellationException) {
                            // closing
                        } catch (e: Exception) {
                            // INV-8: a fault in one message never kills the ordered parser
                            scope.launch { _appErrors.emit(ErrorMapping.serializationFault("handler fault: ${e.javaClass.simpleName}")) }
                        }
                    }
                } catch (e: CancellationException) {
                    // closing
                }
            },
            scope.launch {
                try {
                    socket.incoming.collect { text ->
                        if (ws !== socket || connectionCounter.get() != myGen) return@collect
                        // INV-5: bounded parse channel — on overflow drop + count + resync
                        // (correctness over completeness, §28.4).
                        if (!connParseBuffer.trySend(text).isSuccess) {
                            _appErrors.emit(ErrorMapping.protocolFault("parse buffer overflow → resync (INV-5)"))
                            onConnectionLost("parse buffer overflow", myGen)
                        }
                    }
                } catch (e: CancellationException) {
                    // closing
                } catch (e: Exception) {
                    onConnectionLost("reader error: ${e.javaClass.simpleName}", myGen)
                } finally {
                    connParseBuffer.close()
                }
            },
            // Server-initiated CLOSE detection (Phase 6 regression fix): a clean close
            // frame completes `incoming` silently, so without this collector the ONLY
            // loss signal was the 30 s heartbeat watchdog — relay close codes (4009
            // takeover, 4010 desktop-gone, 4011/4013 auth-expired) would surface a
            // full watchdog period late. §15.3 + §33 require immediate classification.
            scope.launch {
                val generation = socket
                socket.closed.collect { closed ->
                    // Late close events from a SUPERSEDED socket must never drive the
                    // transport state of the current generation (§ startIoLoops note).
                    if (ws !== generation || connectionCounter.get() != myGen) return@collect
                    if (closedByUs) return@collect
                    when {
                        !closed.expected -> onConnectionLost("abnormal close ${closed.code}: ${closed.reason.take(60)}", myGen)
                        closed.code == 4009 -> onKicked()
                        closed.code == 4011 || closed.code == 4013 -> {
                            scope.launch { _appErrors.emit(ErrorMapping.closeCode(closed.code)) }
                            onConnectionLost("auth-class close ${closed.code} (§12.6 re-scan)", myGen)
                        }
                        else -> onConnectionLost("server close ${closed.code}", myGen)
                    }
                }
            },
        )
        for (j in old) j.cancel()
    }

    private fun handleMessage(text: String) {
        cFramesRecv.incrementAndGet()
        bound().debug("rpc.recv", "bytes=${text.length} type=${text.take(40)}")
        val obj = try {
            json.parseToJsonElement(text).jsonObject
        } catch (e: Exception) {
            scope.launch { _appErrors.emit(ErrorMapping.serializationFault("non-JSON relay message dropped")) }
            return
        }
        when ((obj["type"] as? JsonPrimitive)?.content) {
            "auth_challenge" -> authSignal?.complete(obj)
            "auth_ack" -> {
                lastHeartbeatAckAt = clock()
                (obj["pair_status"] as? JsonPrimitive)?.content?.let { lastPairStatus = it }
                authSignal?.complete(obj)
            }
            "pair_status_ack" -> {
                cPairStatusAcks.incrementAndGet()
                lastHeartbeatAckAt = clock()
                (obj["pair_status"] as? JsonPrimitive)?.content?.let { lastPairStatus = it }
            }
            "error" -> {
                val code = (obj["code"] as? JsonPrimitive)?.content ?: "UNKNOWN"
                bound().warn("relay.error", "code=$code")
                // FIELD (2026-10-26, vc46 S918B, relay-4): the relay answered the
                // in-flight bootstrap with {"type":"error","code":"DEVICE_OFFLINE"} and
                // the pending control request NEVER completed — the branch below only
                // special-cased KICKED/AUTH_FAILED, so the caller hung for the full 10 s
                // timeout before tearing down a socket the relay had already condemned.
                // An error frame that names a requestId completes THAT request now; a
                // request-less DEVICE_OFFLINE condemns every pending one (they are all
                // bridge/bootstrap family — the desktop bridge is gone either way).
                val errorFailure = Failure(ErrorMapping.relayError(code, null))
                val requestId = (obj["requestId"] as? JsonPrimitive)?.content
                val completed = if (requestId != null) {
                    val deferred = synchronized(pendingControl) { pendingControl.remove(requestId) }
                    deferred?.completeExceptionally(errorFailure) != null
                } else {
                    if (code == "DEVICE_OFFLINE") {
                        val drained = synchronized(pendingControl) {
                            val all = pendingControl.values.toList()
                            pendingControl.clear()
                            all
                        }
                        drained.forEach { it.completeExceptionally(errorFailure) }
                        drained.isNotEmpty()
                    } else false
                }
                if (completed) return
                // F-VC55-G: ANY error frame received while the auth handshake is awaiting
                // challenge/ack (WRONG_PARAM, DEVICE_OFFLINE, INTERNAL, AUTH_FAILED, KICKED)
                // must complete authSignal immediately instead of hanging for 15 s and
                // misreporting a timeout!
                val pendingAuth = authSignal
                if (pendingAuth != null && code != "KICKED") {
                    pendingAuth.complete(obj)
                    return
                }
                when (code) {
                    "KICKED" -> {
                        pendingAuth?.complete(obj)
                        onKicked()
                    }
                    "AUTH_FAILED" -> {
                        // No handshake pending (replay/diagnostics context): surface it.
                        scope.launch { _appErrors.emit(ErrorMapping.relayError(code, null)) }
                    }
                    else -> scope.launch { _appErrors.emit(ErrorMapping.relayError(code, null)) }
                }
            }
            "data" -> handleDataEnvelope(obj)
            else -> {
                // INV-8: unknown top-level types counted (via diagnostics), never crash.
                scope.launch { _appErrors.emit(ErrorMapping.serializationFault("unknown relay frame type (counted)")) }
            }
        }
    }

    private fun handleDataEnvelope(envelope: JsonObject) {
        val results = try {
            assembler.handleEnvelope(envelope.toString())
        } catch (e: ProtocolException) {
            scope.launch { _appErrors.emit(ErrorMapping.protocolFault(e.message ?: "rpc-frame fault")) }
            onConnectionLost("protocol fault: ${e.message?.take(80)}")
            return
        }
        val isConnected = machine.state == ConnectionStateMachine.ConnectionState.CONNECTED
        val activeBridgeId = bridgeSessionId
        for (r in results) {
            when (r) {
                is RelayFrameCodec.Reassembled.Message -> {
                    // F-VC57-D: before CONNECTED, drop rpc-frames from stale/other bridges
                    // so a late frame from a dead bridge can never advance
                    // lastDeliveredMessageSeq=1 and swallow the new bridge's Initialize.
                    if (!isConnected && (!bridgeOpenActive || r.bridgeSessionId != activeBridgeId)) {
                        bound().debug(
                            "rpc.recv.staleBridge",
                            "ignored messageSeq=${r.messageSeq} frameBridge=${r.bridgeSessionId.take(16)} active=${activeBridgeId.take(16)} open=$bridgeOpenActive",
                        )
                        continue
                    }
                    if (r.messageSeq <= lastDeliveredMessageSeq) continue // peer resend: idempotent drop
                    lastDeliveredMessageSeq = r.messageSeq
                    sendNow(RelayFrameCodec.encodeAck(activeBridgeId, bridgeGeneration, recoveryId, r.messageSeq))
                    try {
                        (handshakePlane ?: plane).channel.onFrame(r.payload)
                    } catch (e: ProtocolException) {
                        // INV-8: geometry sound, payload not a decodable Channel frame —
                        // count + surface, never crash (corpus-replay path hits this by design).
                        malformedChannelFrames.incrementAndGet()
                        scope.launch { _appErrors.emit(ErrorMapping.serializationFault("channel payload undecodable (counted): ${e.message?.take(60)}")) }
                    }
                }
                is RelayFrameCodec.Reassembled.Ack -> {
                    if (r.bridgeSessionId != activeBridgeId) continue
                    synchronized(unacked) { unacked.remove(r.ackMessageSeq) }
                }
                is RelayFrameCodec.Reassembled.Poison -> {
                    if (!isConnected && (!bridgeOpenActive || r.bridgeSessionId != activeBridgeId)) continue
                    // FIELD-KILLER #9: ACK the corrupted message so the relay stops
                    // redelivering it on every reconnect; surface a counted fault; the
                    // connection STAYS UP (INV-14: content never merges).
                    sendNow(RelayFrameCodec.encodeAck(r.bridgeSessionId, bridgeGeneration, recoveryId, r.messageSeq))
                    malformedChannelFrames.incrementAndGet()
                    scope.launch { _appErrors.emit(ErrorMapping.serializationFault("dropped corrupted message (counted): ${r.reason}")) }
                }
                is RelayFrameCodec.Reassembled.Control -> handleControlPayload(r.zcodeType, r.payload)
            }
        }
    }

    private fun handleControlPayload(zcodeType: String?, payload: JsonObject) {
        val type = zcodeType ?: return
        when (type) {
            "bootstrap-response", "workspace-list-response", "workspace-bridge-ready",
            "workspace-bridge-error", "workspace-reconnect-response",
            -> {
                val requestId = (payload["requestId"] as? JsonPrimitive)?.content
                if (requestId != null) {
                    val deferred = synchronized(pendingControl) { pendingControl.remove(requestId) }
                    deferred?.complete(payload)
                }
                scope.launch { emitInbound(InboundFrame.ControlPayload(type, payload)) }
            }
            "bridge-degraded" -> {
                val reason = (payload["reason"] as? JsonPrimitive)?.content ?: ""
                val frameBridgeId = (payload["bridgeSessionId"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
                val frameBridgeGen = (payload["bridgeGeneration"] as? JsonPrimitive)?.content?.toIntOrNull()
                val activeBridgeId = bridgeSessionId
                val activeBridgeGen = bridgeGeneration
                // F-VC57-A: Desktop 3.18.1 keeps `pendingBridgeInvalidation` sticky across
                // disconnects (>3 s `terminal-owner-ended` or prior `rpc-transport-fault`)
                // and re-sends `bridge-degraded` TWICE on every `paired`/`onSendReady`
                // until a fresh `workspace-bridge-open` arrives with a new identity.
                // Never let a stale invalidation for an OLD bridge close our fresh
                // ChannelSession or kill our brand-new connection!
                val matchesActiveBridge = bridgeOpenActive &&
                    (frameBridgeId == null || frameBridgeId == activeBridgeId) &&
                    (frameBridgeGen == null || activeBridgeGen == null || frameBridgeGen == activeBridgeGen)
                if (!matchesActiveBridge) {
                    bound().debug(
                        "bridge.degraded.stale",
                        "ignored reason=$reason frameBridge=${frameBridgeId?.take(16)} activeBridge=${activeBridgeId.take(16)} open=$bridgeOpenActive",
                    )
                    return
                }
                bound().warn("bridge.degraded", "reason=$reason bridge=${activeBridgeId.take(16)}")
                bridgeOpenActive = false
                // Desktop already disposed this bridge and rejects reopening the same
                // identity ("Degraded workspace bridge requires a new identity.").
                rotateBridgeIdentity()
                runCatching { handshakePlane?.channel?.close("bridge-degraded ($reason)") }
                runCatching { plane.channel.close("bridge-degraded ($reason)") }
                scope.launch { _appErrors.emit(ErrorMapping.protocolFault("bridge-degraded: $reason")) }
                onConnectionLost("bridge-degraded: $reason")
            }
            else -> scope.launch { emitInbound(InboundFrame.ControlPayload(type, payload)) }
        }
    }

    private suspend fun emitInbound(frame: InboundFrame) {
        if (!_inbound.tryEmit(frame)) {
            _appErrors.emit(ErrorMapping.protocolFault("inbound flow overflow → resync (INV-5)"))
            onConnectionLost("inbound overflow")
        }
    }

    // ------------------------------------------------------------------ channel / v4
    // The shared Channel/v4 engine lives in ChannelV4Plane (Phase 10 extraction);
    // the transport owns the wire (rpc-frame envelopes) and delegates the plane.

    override val commandClientId: String?
        get() = endpoint?.id

    override val activeWorkspaceTarget: Pair<String?, String?>?
        get() = endpoint?.let { it.workspacePath to it.workspaceIdentity }

    override val v4ConnectionId: String?
        get() = plane.connectionId

    override fun ensureConversationListen(workspacePath: String?, workspaceIdentity: String?) =
        plane.ensureConversationListen(workspacePath, workspaceIdentity)

    override suspend fun subscribeSession(
        sessionId: String,
        visibility: String?,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): SubscribeAck = plane.subscribeSession(sessionId, visibility, workspacePath, workspaceIdentity)

    override suspend fun subscribeWorkspaceConfig(
        workspacePath: String?,
        workspaceIdentity: String?,
    ): SubscribeAck = plane.subscribeWorkspaceConfig(workspacePath, workspaceIdentity)

    override suspend fun rowsRange(sessionId: String, beforeRowId: Long?, limit: Int): RowsRangeResult =
        plane.rowsRange(sessionId, beforeRowId, limit)

    override suspend fun rowsRange(
        sessionId: String,
        beforeRowId: Long?,
        limit: Int,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): RowsRangeResult = plane.rowsRange(sessionId, beforeRowId, limit, workspacePath, workspaceIdentity)

    override suspend fun rowsRange(params: RowsRangeParams): RowsRangeResult =
        rowsRange(params.sessionId, params.beforeRowId, params.limit)

    override suspend fun resyncSession(
        sessionId: String,
        base: Pair<String, Long>?,
        forceSnapshot: Boolean,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): SubscribeAck = plane.resyncSession(sessionId, base, forceSnapshot, workspacePath, workspaceIdentity)

    override suspend fun sendConversationCommand(
        envelope: CommandEnvelope,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): CommandAck = plane.sendConversationCommand(envelope, workspacePath, workspaceIdentity)

    override suspend fun sendConversationCommandWithProject(
        envelope: CommandEnvelope,
        workspacePath: String?,
        workspaceIdentity: String?,
        projectId: String?,
    ): CommandAck = plane.sendConversationCommand(envelope, workspacePath, workspaceIdentity, projectId)

    override suspend fun unsubscribeConversation(
        sessionId: String,
        workspacePath: String?,
        workspaceIdentity: String?,
    ) = plane.unsubscribeConversation(sessionId, workspacePath, workspaceIdentity)

    override suspend fun subscribeSessionsIndex(
        workspacePath: String?,
        workspaceIdentity: String?,
    ): SubscribeAck = plane.subscribeSessionsIndex(workspacePath, workspaceIdentity)

    override suspend fun backgroundBashOutput(sessionId: String, workId: String): JsonObject =
        plane.backgroundBashOutput(sessionId, workId)

    override suspend fun backgroundBashOutput(
        sessionId: String,
        workId: String,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): JsonObject = plane.backgroundBashOutput(sessionId, workId, workspacePath, workspaceIdentity)

    override suspend fun codingPlanUsageSnapshot(range: String, timeZone: String?): JsonObject =
        plane.codingPlanUsageSnapshot(range, timeZone)

    override suspend fun codingPlanUsageSnapshot(
        range: String,
        timeZone: String?,
        preferredProviderId: String?,
        accountAccess: JsonObject?,
    ): JsonObject = plane.codingPlanUsageSnapshot(range, timeZone, preferredProviderId, accountAccess)

    override suspend fun projectReadTree(includeDeleted: Boolean, includeDeletedTasks: Boolean): JsonObject =
        plane.projectReadTree(includeDeleted, includeDeletedTasks)

    override suspend fun projectSave(name: String, roots: List<String>, primaryRoot: String?): JsonObject =
        plane.projectSave(name, roots, primaryRoot)

    override suspend fun projectRename(projectId: String, name: String): JsonObject =
        plane.projectRename(projectId, name)

    override suspend fun memoryListProjectMemories(): JsonObject =
        plane.memoryListProjectMemories()

    override suspend fun memoryReadProjectMemoryFile(workspaceId: String, fileName: String): JsonObject =
        plane.memoryReadProjectMemoryFile(workspaceId, fileName)

    override fun ensureSessionsIndexListen(workspacePath: String?, workspaceIdentity: String?) =
        plane.ensureSessionsIndexListen(workspacePath, workspaceIdentity)

    override suspend fun unsubscribeWorkspaceConfig(
        workspacePath: String?,
        workspaceIdentity: String?,
    ) = plane.unsubscribeWorkspaceConfig(workspacePath, workspaceIdentity)

    override fun subscriptionWorkspace(sessionId: String): Pair<String?, String?>? =
        plane.subscriptionWorkspace(sessionId)

    override suspend fun conversationFileChanges(
        sessionId: String,
        targetRowId: Long,
        targetEntityId: String,
        baseRevision: Long,
        baseLogEpoch: String,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): JsonObject = plane.conversationFileChanges(
        sessionId, targetRowId, targetEntityId, baseRevision, baseLogEpoch, workspacePath, workspaceIdentity,
    )

    override suspend fun attachmentBegin(
        uploadId: String,
        sessionId: String,
        fileName: String,
        mime: String,
        totalBytes: Long,
        totalChunks: Int,
        checksum: String,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): JsonObject = plane.attachmentBegin(
        uploadId, sessionId, fileName, mime, totalBytes, totalChunks, checksum, workspacePath, workspaceIdentity,
    )

    override suspend fun attachmentChunk(
        uploadId: String,
        sessionId: String,
        chunkIndex: Int,
        dataBase64: String,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): JsonObject = plane.attachmentChunk(uploadId, sessionId, chunkIndex, dataBase64, workspacePath, workspaceIdentity)

    override suspend fun attachmentCommit(uploadId: String, sessionId: String): JsonObject =
        plane.attachmentCommit(uploadId, sessionId)

    override suspend fun attachmentCommit(
        uploadId: String,
        sessionId: String,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): JsonObject = plane.attachmentCommit(uploadId, sessionId, workspacePath, workspaceIdentity)

    override suspend fun attachmentAbort(uploadId: String, sessionId: String): JsonObject =
        plane.attachmentAbort(uploadId, sessionId)

    override suspend fun attachmentAbort(
        uploadId: String,
        sessionId: String,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): JsonObject = plane.attachmentAbort(uploadId, sessionId, workspacePath, workspaceIdentity)

    override suspend fun attachmentRead(
        sessionId: String,
        ref: String,
        offset: Long,
        limit: Int,
        targetRowId: Long?,
        targetEntityId: String?,
        attachmentIndex: Int?,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): JsonObject = plane.attachmentRead(
        sessionId, ref, offset, limit, targetRowId, targetEntityId, attachmentIndex, workspacePath, workspaceIdentity,
    )

    override suspend fun terminalCreate(cols: Int, rows: Int, cwd: String?): JsonObject =
        plane.terminalCreate(cols, rows, cwd)

    override suspend fun terminalDispose(id: String) = plane.terminalDispose(id)

    override fun terminalListenData(id: String, handler: (String) -> Unit): Int =
        plane.terminalListenData(id, handler)

    override fun terminalListenExit(id: String, handler: (Int?) -> Unit): Int =
        plane.terminalListenExit(id, handler)

    override fun disposeListener(listenerId: Int) = plane.disposeListener(listenerId)

    override suspend fun gitRepositorySummary(workspacePath: String): JsonObject =
        plane.gitRepositorySummary(workspacePath)

    override suspend fun gitChanges(workspacePath: String, sourceId: String): JsonObject =
        plane.gitChanges(workspacePath, sourceId)

    override suspend fun gitDiff(workspacePath: String, path: String, staged: Boolean?): JsonObject =
        plane.gitDiff(workspacePath, path, staged)

    override suspend fun gitCommitGraph(workspacePath: String, maxCount: Int, skip: Int): JsonObject =
        plane.gitCommitGraph(workspacePath, maxCount, skip)

    override suspend fun gitBranchComparison(workspacePath: String): JsonObject =
        plane.gitBranchComparison(workspacePath)

    override suspend fun gitIgnoredPaths(workspacePath: String, paths: List<String>): JsonObject =
        plane.gitIgnoredPaths(workspacePath, paths)

    override suspend fun gitWorkspaceRepositoryInfo(workspacePath: String): JsonObject =
        plane.gitWorkspaceRepositoryInfo(workspacePath)

    override suspend fun fileReaddir(path: String, includeHidden: Boolean): RpcValue =
        plane.fileReaddir(path, includeHidden)

    override suspend fun fileStat(path: String): JsonObject = plane.fileStat(path)

    override suspend fun fileReadText(path: String, offset: Long?, length: Long?): JsonObject =
        plane.fileReadText(path, offset, length)

    override suspend fun fileReadBytes(path: String, offset: Long, length: Long): ByteArray =
        plane.fileReadBytes(path, offset, length)

    override suspend fun fileBinaryPreview(path: String, maxBytes: Long?): JsonObject =
        plane.fileBinaryPreview(path, maxBytes)

    override suspend fun fileSearch(rootPath: String, workspaceIdentity: String?, query: String, limit: Int, refresh: Boolean): RpcValue =
        plane.fileSearch(rootPath, workspaceIdentity, query, limit, refresh)

    override suspend fun appUsageStats(range: String, timeZone: String?): JsonObject =
        plane.appUsageStats(range, timeZone)

    override suspend fun listAutomations(workspacePath: String?, workspaceIdentity: String?): JsonObject =
        plane.listAutomations(workspacePath, workspaceIdentity)

    override suspend fun offPeakTaskList(): JsonObject = plane.offPeakTaskList()

    override suspend fun createAutomation(workspacePath: String?, workspaceIdentity: String?, request: JsonObject): JsonObject = plane.createAutomation(workspacePath, workspaceIdentity, request)
    override suspend fun updateAutomation(workspacePath: String?, workspaceIdentity: String?, automationId: String, request: JsonObject): JsonObject = plane.updateAutomation(workspacePath, workspaceIdentity, automationId, request)
    override suspend fun deleteAutomation(workspacePath: String?, workspaceIdentity: String?, automationId: String) = plane.deleteAutomation(workspacePath, workspaceIdentity, automationId)
    override suspend fun setAutomationEnabled(workspacePath: String?, workspaceIdentity: String?, automationId: String, enabled: Boolean) = plane.setAutomationEnabled(workspacePath, workspaceIdentity, automationId, enabled)
    override suspend fun runAutomationNow(workspacePath: String?, workspaceIdentity: String?, automationId: String): JsonObject = plane.runAutomationNow(workspacePath, workspaceIdentity, automationId)
    override suspend fun listAutomationRuns(workspacePath: String?, workspaceIdentity: String?, automationId: String): JsonObject = plane.listAutomationRuns(workspacePath, workspaceIdentity, automationId)
    override suspend fun deleteAutomationRun(workspacePath: String?, workspaceIdentity: String?, runId: String) = plane.deleteAutomationRun(workspacePath, workspaceIdentity, runId)
    override suspend fun restartAutomation(workspacePath: String?, workspaceIdentity: String?, automationId: String) = plane.restartAutomation(workspacePath, workspaceIdentity, automationId)
    override suspend fun commandsList(workspacePath: String?, workspaceIdentity: String?): JsonObject = plane.commandsList(workspacePath, workspaceIdentity)
    override suspend fun subagentsList(workspacePath: String?, workspaceIdentity: String?, provider: String?): JsonObject = plane.subagentsList(workspacePath, workspaceIdentity, provider)
    override suspend fun botsList(): JsonObject = plane.botsList()
    override suspend fun attachmentPreviewSource(
        sessionId: String,
        ref: String,
        attachmentIndex: Int?,
        targetRowId: Long?,
        targetEntityId: String?,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): JsonObject = plane.attachmentPreviewSource(sessionId, ref, attachmentIndex, targetRowId, targetEntityId, workspacePath, workspaceIdentity)

    override suspend fun conversationAttachmentStat(
        sessionId: String,
        ref: String,
        targetRowId: Long,
        targetEntityId: String,
        attachmentIndex: Int,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): JsonObject = plane.conversationAttachmentStat(sessionId, ref, targetRowId, targetEntityId, attachmentIndex, workspacePath, workspaceIdentity)

    override suspend fun conversationAttachmentRead(
        sessionId: String,
        ref: String,
        offset: Long,
        limit: Int,
        targetRowId: Long,
        targetEntityId: String,
        attachmentIndex: Int,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): JsonObject = plane.conversationAttachmentRead(sessionId, ref, offset, limit, targetRowId, targetEntityId, attachmentIndex, workspacePath, workspaceIdentity)
    override suspend fun setThoughtLevel(workspacePath: String?, workspaceIdentity: String?, sessionId: String, thoughtLevel: String, expectedRevision: Long?): JsonObject = plane.setThoughtLevel(workspacePath, workspaceIdentity, sessionId, thoughtLevel, expectedRevision)
    override suspend fun createScratchWorkspace(name: String): JsonObject = plane.createScratchWorkspace(name)
    override suspend fun channelCall(channelName: String, method: String, arg: RpcValue, timeoutMs: Long): RpcValue = plane.channelCall(channelName, method, arg, timeoutMs)
    override suspend fun usageEntitlementSnapshot(request: JsonObject): JsonObject = plane.usageEntitlementSnapshot(request)

    override suspend fun codingPlanResetStatus(preferredProviderId: String, accountAccess: JsonObject): JsonObject =
        plane.codingPlanResetStatus(preferredProviderId, accountAccess)

    override suspend fun codingPlanResetOpportunity(
        preferredProviderId: String,
        accountAccess: JsonObject,
        idempotencyKey: String,
    ): JsonObject = plane.codingPlanResetOpportunity(preferredProviderId, accountAccess, idempotencyKey)

    override suspend fun codingPlanResetUse(
        preferredProviderId: String,
        accountAccess: JsonObject,
        idempotencyKey: String,
        resetType: String,
    ): JsonObject = plane.codingPlanResetUse(preferredProviderId, accountAccess, idempotencyKey, resetType)

    override suspend fun codingPlanResetHistoryRead(preferredProviderId: String, accountAccess: JsonObject) =
        plane.codingPlanResetHistoryRead(preferredProviderId, accountAccess)

    override suspend fun listPlugins(workspacePath: String?, workspaceIdentity: String?): JsonObject =
        plane.listPlugins(workspacePath, workspaceIdentity)
    override suspend fun setPluginEnabled(workspacePath: String?, workspaceIdentity: String?, pluginId: String, enabled: Boolean): JsonObject =
        plane.setPluginEnabled(workspacePath, workspaceIdentity, pluginId, enabled)

    override suspend fun terminalWrite(id: String, data: String) = plane.terminalWrite(id, data)
    override suspend fun grantWorkspaceHookTrust(workspacePath: String?, workspaceIdentity: String?, bundleDigest: String, hookDeclarationDigest: String): JsonObject = plane.grantWorkspaceHookTrust(workspacePath, workspaceIdentity, bundleDigest, hookDeclarationDigest)
    override suspend fun terminalResize(id: String, cols: Int, rows: Int) = plane.terminalResize(id, cols, rows)

    override suspend fun gitStagePaths(workspacePath: String, paths: List<String>) = plane.gitStagePaths(workspacePath, paths)
    override suspend fun gitUnstagePaths(workspacePath: String, paths: List<String>) = plane.gitUnstagePaths(workspacePath, paths)
    override suspend fun gitDiscardPaths(workspacePath: String, paths: List<String>, staged: Boolean) = plane.gitDiscardPaths(workspacePath, paths, staged)
    override suspend fun gitCommit(workspacePath: String, message: String, paths: List<String>?, stagedOnly: Boolean): JsonObject = plane.gitCommit(workspacePath, message, paths, stagedOnly)
    override suspend fun gitGenerateCommitMessage(workspacePath: String, includeUnstaged: Boolean): JsonObject = plane.gitGenerateCommitMessage(workspacePath, includeUnstaged)
    override suspend fun gitPush(workspacePath: String): JsonObject = plane.gitPush(workspacePath)
    override suspend fun gitSwitchBranch(workspacePath: String, targetBranchName: String): JsonObject = plane.gitSwitchBranch(workspacePath, targetBranchName)
    override suspend fun gitCreateBranchAndSwitch(workspacePath: String, branchName: String, startPoint: String?): JsonObject = plane.gitCreateBranchAndSwitch(workspacePath, branchName, startPoint)
    override suspend fun gitLocalBranches(workspacePath: String): JsonObject = plane.gitLocalBranches(workspacePath)
    override suspend fun gitIdentity(workspacePath: String): JsonObject = plane.gitIdentity(workspacePath)

    override suspend fun skillReferenceCatalog(
        workspacePath: String?,
        workspaceIdentity: String?,
        sessionId: String?,
    ): JsonObject = plane.skillReferenceCatalog(workspacePath, workspaceIdentity, sessionId)

    override suspend fun mcpServerStatuses(workspacePath: String?, workspaceIdentity: String?): JsonObject =
        plane.mcpServerStatuses(workspacePath, workspaceIdentity)

    // ---- pass-0 Phase 10 parity mirrors (G83/G84/G101/G98; INV-9 read-only)
    override suspend fun clientScenesList(): JsonObject = plane.clientScenesList()
    override suspend fun outputStyleList(): JsonObject = plane.outputStyleList()
    override suspend fun outputStyleActive(): JsonObject = plane.outputStyleActive()
    override suspend fun cuaPermissionStatus(): JsonObject = plane.cuaPermissionStatus()
    override suspend fun sourceServerSnapshot(): JsonObject = plane.sourceServerSnapshot()

    override suspend fun modelSelectionView(): JsonObject = plane.modelSelectionView()
    override suspend fun taskSnapshotToolCallsSlice(taskId: String, toolCallIds: List<String>): JsonObject? =
        plane.taskSnapshotToolCallsSlice(taskId, toolCallIds)
    override suspend fun taskSnapshotToolCallsSlice(
        taskId: String,
        toolCallIds: List<String>,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): JsonObject? = plane.taskSnapshotToolCallsSlice(taskId, toolCallIds, workspacePath, workspaceIdentity)
    override suspend fun getTaskTokenUsage(sessionId: String): JsonObject? =
        plane.getTaskTokenUsage(sessionId)
    override suspend fun getTaskTokenUsage(
        sessionId: String,
        workspacePath: String?,
        workspaceIdentity: String?,
    ): JsonObject? = plane.getTaskTokenUsage(sessionId, workspacePath, workspaceIdentity)


    // ------------------------------------------------------------------ control plane

    private suspend fun controlRequest(requestId: String, payloadJson: String, timeoutMs: Long): JsonObject {
        cControlRequests.incrementAndGet()
        val deferred = CompletableDeferred<JsonObject>()
        synchronized(pendingControl) { pendingControl[requestId] = deferred }
        val startedAt = clock()
        try {
            sendNow(RelayFrameCodec.encodeEnvelope(payloadJson))
            val response = withTimeout(timeoutMs) { deferred.await() }
            bound().debug("control.ok", "req=$requestId took=" + (clock() - startedAt) + "ms")
            return response
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            bound().warn("control.timeout", "req=$requestId after ${timeoutMs}ms")
            throw Failure(ErrorMapping.timeout("control request", timeoutMs))
        } finally {
            synchronized(pendingControl) { pendingControl.remove(requestId) }
        }
    }

    private fun nextRequestId(): String = "req-${controlRequestCounter.incrementAndGet()}"

    suspend fun bootstrap(): JsonObject {
        val requestId = nextRequestId()
        return controlRequest(
            requestId,
            encodeJson.encodeToString(
                com.zcode.android.core.protocol.relay.BootstrapRequest(requestId = requestId)
            ),
            config.bootstrapTimeoutMs,
        )
    }

    suspend fun workspaceList(): JsonObject {
        val requestId = nextRequestId()
        return controlRequest(
            requestId,
            encodeJson.encodeToString(
                com.zcode.android.core.protocol.relay.WorkspaceListRequest(requestId = requestId)
            ),
            config.controlRequestTimeoutMs,
        )
    }

    /**
     * G68 (vc52 Phase 12): the OPT-IN self-report frames — fire-and-forget control
     * envelopes (NO requestId, NO response); silently dropped when not connected
     * (a self-report must never disturb the connection machine). The payload is
     * built by `MobileSelfReport` (the byte-verified desktop union shapes).
     */
    override fun sendMobileSelfReport(payload: JsonObject) {
        if (states.value != ConnectionStateMachine.ConnectionState.CONNECTED) return
        runCatching { sendNow(RelayFrameCodec.encodeEnvelope(encodeJson.encodeToString(payload))) }
    }

    /** G67 reconnect-response envelope fields. */
    data class WorkspaceReconnectResult(val success: Boolean, val error: String?)

    /**
     * G67 (vc52 Phase 11): `workspace-reconnect-request {requestId, workspaceKey}` →
     * `workspace-reconnect-response {requestId, workspaceKey, success, error?}` (the
     * desktop's respondToWorkspaceReconnectRequest, byte-verified asar `12a2fc93…`).
     * The Reconnect card's wire half; the caller retries the bridge on success.
     */
    suspend fun requestWorkspaceReconnect(workspaceKey: String): WorkspaceReconnectResult {
        val requestId = nextRequestId()
        val response = controlRequest(
            requestId,
            encodeJson.encodeToString(buildJsonObject {
                put("zcode_type", JsonPrimitive("workspace-reconnect-request"))
                put("requestId", JsonPrimitive(requestId))
                put("workspaceKey", JsonPrimitive(workspaceKey))
            }),
            config.controlRequestTimeoutMs,
        )
        val success = (response["success"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false
        return WorkspaceReconnectResult(
            success = success,
            error = (response["error"] as? JsonPrimitive)?.content,
        )
    }

    /**
     * F-BOOTSTRAP-REPLAY: take-and-clear the in-connect bootstrap payload (present
     * only when establish()'s bridge discovery already fetched the full view on THIS
     * connection, and only while it is still CONNECT-FRESH — a stale payload must
     * never serve a later pull-to-refresh as if it were new data). The hub's first
     * post-CONNECTED refresh applies it instead of re-paying the desktop's slowest
     * round trip.
     */
    fun takeInConnectBootstrap(): JsonObject? {
        val payload = inConnectBootstrap ?: return null
        if (clock() - inConnectBootstrapAt > 20_000) return null
        inConnectBootstrap = null
        return payload
    }

    companion object {
        /** Consecutive desktop-disconnected rejections before fast Degraded (round 4). */
        const val DESKTOP_DISCONNECTED_DEGRADED_THRESHOLD = 3

        /** Round-6: minimum wait after a bridge rejection before the next attempt (#328). */
        const val BRIDGE_REJECT_FLOOR_MS = 5_000L
    }

    data class BridgeInfo(
        val workspaceKey: String,
        val workspacePath: String,
        val workspaceIdentity: String?,
        val initialTaskId: String?,
    )

    private suspend fun openBridgeInternal(): BridgeInfo {
        val endpoint = endpoint ?: error("no endpoint")
        // §9.5 pairing completion + Phase 6 field fix: when no workspace is pinned on
        // the endpoint (the standard first-pair path), run the BOOTSTRAP discovery
        // FIRST — the verified production ordering (live corpus: bootstrap-request →
        // bootstrap-response → workspace-bridge-open WITH a resolved taskId). The
        // bootstrap-response carries workspaces[] AND initialViewState.activeTaskId;
        // opening the bridge WITHOUT a resolvable task was rejected by production
        // (workspace-bridge-error session-not-found) while the lenient mock passed.
            val cachedKey = endpoint.workspaceKey
            var workspacePath = endpoint.workspacePath
            val cachedTask = endpoint.taskId
            var workspaceKey: String
            var taskId: String?
            run {
                // Round-5 field fix: bootstrap on EVERY connection — the ACTIVE workspace/
                // task is connection-scoped desktop state (SPA behavior: bootstrap → bridge
                // per connect). Round 3's endpoint write-back accidentally made every
                // RE-connect skip discovery and bridge with the PREVIOUS connection's
                // cached (workspaceKey, taskId) — observed on a real phone as control
                // plane answering (482 tasks) while every bridge-open was rejected
                // desktop-disconnected. Cached/descriptor values remain FALLBACKS only.
                val response = bootstrap()
                inConnectBootstrap = response
                inConnectBootstrapAt = clock()
            val result = response["result"] as? JsonObject
                ?: throw Failure(ErrorMapping.protocolFault("bootstrap-response without result"))
            val workspaces = result["workspaces"] as? JsonArray ?: JsonArray(emptyList())
            val initialView = result["initialViewState"] as? JsonObject
            val activeKey = (initialView?.get("activeWorkspaceKey") as? JsonPrimitive)?.content
                ?: (result["activeWorkspaceKey"] as? JsonPrimitive)?.content // workspace-list shape fallback
            val activeTask = (initialView?.get("activeTaskId") as? JsonPrimitive)?.content
                ?: (result["activeTaskId"] as? JsonPrimitive)?.content
            // FIELD (2026-10-04, vc33 device — task duplication report): the desktop's
            // activeTaskId and activeWorkspaceKey are INDEPENDENT view-state fields —
            // the active task can live in a DIFFERENT workspace than the active
            // workspace key. Bridging (activeWorkspaceKey, activeTaskId) then asks the
            // desktop to open workspace W with a task from workspace V, and the
            // desktop's resume semantics FORK the task into W (field: a running task
            // "duplicated" from pragma into android-native and stopped; the original
            // kept running). §7.11 rule: the (workspaceKey, taskId) pair must be
            // CONSISTENT — the workspace is resolved FROM the bridged task.
            fun JsonObject?.strOrNull(key: String): String? =
                ((this?.get(key)) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.takeIf { it.isNotBlank() }
            val tasksArr = result["tasks"] as? JsonArray ?: JsonArray(emptyList())
            fun str(o: JsonObject?, key: String): String? =
                ((o?.get(key)) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.takeIf { it.isNotBlank() }
            fun taskRef(obj: JsonObject?): Triple<String, String?, String?>? {
                val id = str(obj, "taskId") ?: str(obj, "id") ?: return null
                val wsKey = str(obj, "workspaceIdentity") ?: str(obj, "workspaceKey") ?: str(obj, "workspacePath")
                return Triple(id, wsKey, str(obj, "workspacePath"))
            }
            val activeTaskRef = activeTask?.let { named ->
                tasksArr.firstOrNull { taskRef(it as? JsonObject)?.first == named }
                    ?.let { taskRef(it as? JsonObject) }
            }
            val firstTaskRef = taskRef(tasksArr.firstOrNull() as? JsonObject)
            fun workspaceFallback(): String? =
                ((workspaces.firstOrNull() as? JsonObject)?.get("workspaceKey") as? JsonPrimitive)?.content
                    ?: ((workspaces.firstOrNull() as? JsonObject)?.get("workspacePath") as? JsonPrimitive)?.content
            val pathFallback: String? =
                ((workspaces.firstOrNull() as? JsonObject)?.get("workspacePath") as? JsonPrimitive)?.content
                    ?: endpoint.workspacePath
            // Consistent-pair resolution (§7.11 — the vc33 field rule): when the
            // desktop's named active task IS in the bootstrap list, ITS workspace is
            // authoritative for the bridge (the two view-state fields are independent
            // and may disagree — bridging the mismatch forks the task). When the named
            // task is NOT listed, its workspace is unverifiable but the desktop NAMED
            // it (round-5 verified contract) — bridge the named pair as-is.
            val resolved: Triple<String, String?, String?> = when {
                activeTaskRef != null -> Triple(
                    activeTaskRef.second ?: activeKey ?: workspaceFallback() ?: cachedKey
                        ?: throw Failure(ErrorMapping.protocolFault("bootstrap has no workspaces")),
                    activeTaskRef.first,
                    activeTaskRef.third ?: pathFallback,
                )
                else -> Triple(
                    activeKey ?: workspaceFallback() ?: cachedKey
                        ?: throw Failure(ErrorMapping.protocolFault("bootstrap has no workspaces")),
                    activeTask ?: cachedTask,
                    pathFallback,
                )
            }
            workspaceKey = resolved.first
            taskId = resolved.second
            if (workspacePath == null) workspacePath = resolved.third
        }
        val requestId = nextRequestId()
        val open = com.zcode.android.core.protocol.relay.WorkspaceBridgeOpen(
            requestId = requestId,
            bridgeSessionId = bridgeSessionId,
            bridgeGeneration = bridgeGeneration,
            recoveryId = recoveryId,
            workspaceKey = workspaceKey,
            taskId = taskId,
        )
        // Mark bridge opening BEFORE transmitting workspace-bridge-open so Desktop's
        // immediate Initialize frame (arriving right behind workspace-bridge-ready on
        // the same socket) is accepted for this bridgeSessionId.
        bridgeOpenActive = true
        val response = try {
            controlRequest(requestId, encodeJson.encodeToString(open), config.bridgeTimeoutMs)
        } catch (e: Throwable) {
            bridgeOpenActive = false
            throw e
        }
        val zt = (response["zcode_type"] as? JsonPrimitive)?.content
        if (zt == "workspace-bridge-error") {
            bridgeOpenActive = false
            // The reason field is the ONLY diagnostic production gives — preserve it
            // verbatim in the error (and the log); never discard it again.
            val reason = (response["reason"] as? JsonPrimitive)?.content ?: "unspecified"
            cBridgeErrors.incrementAndGet()
            // G67 (vc52 Phase 11): the disconnected-REMOTE face — the desktop's own
            // error text names it ("The remote workspace … is not connected. Send
            // /reconnect first"). The phone misreported it as a retrying connection
            // problem; the typed SESSION error carries the Reconnect remedy instead.
            val errorText = (response["error"] as? JsonPrimitive)?.content
            if (ErrorMapping.isRemoteWorkspaceDisconnectedText(errorText)) {
                bound().warn("bridge.error", "reason=$reason remote-disconnected")
                throw Failure(ErrorMapping.remoteWorkspaceDisconnected(errorText))
            }
            bound().warn("bridge.error", "reason=$reason")
            throw Failure(ErrorMapping.bridgeError(reason))
        }
        val bridge = (response["bridge"] as? JsonObject)
            ?: throw Failure(ErrorMapping.protocolFault("bridge-ready without bridge object"))
        cBridgeOpens.incrementAndGet()
        bound().info("bridge.open", "ws=$workspaceKey task=$taskId bridge=${(bridge["bridgeSessionId"] as? JsonPrimitive)?.content?.take(16)}")
        (response["bridgeGeneration"] as? JsonPrimitive)?.content?.toIntOrNull()?.let { bridgeGeneration = it }
        return BridgeInfo(
            workspaceKey = workspaceKey,
            workspacePath = (bridge["workspacePath"] as? JsonPrimitive)?.content ?: workspacePath ?: "",
            workspaceIdentity = (bridge["workspaceIdentity"] as? JsonPrimitive)?.content,
            initialTaskId = (bridge["initialTaskId"] as? JsonPrimitive)?.content ?: taskId,
        )
    }

    // ------------------------------------------------------------------ close

    override suspend fun close(reason: String) {
        closedByUs = true
        bridgeOpenActive = false
        heartbeatJob?.cancel()
        ackWatcherJob?.cancel()
        failInFlightRequests(reason)
        handshakePlane = null
        closeActiveSocket(1000, reason)
        bound().info("relay.closed", reason)
    }

    /** Unpair/wipe: destroys the endpoint identity (§14.4.1 Closed — absorbing). */
    override suspend fun wipe() {
        close("unpair")
        runCatching { machine.on(ConnectionStateMachine.ConnectionEvent.UNPAIR_OR_WIPE) }
        publishState()
    }

    /** Recovery-id control for tests and Phase-3+ flows (bridge replay identity). */
    fun setRecoveryIdForRecoveryDrill(id: String) {
        recoveryId = id
    }

    /**
     * Server-acked logEpoch for a subscribed session — updated by EVERY subscribe
     * (including the internal recovery re-subscribe, whose ack carries a possibly
     * moved epoch, §15-S9). Read-only view for the projection gateway's frame stamping.
     */
    override fun subscriptionEpoch(sessionId: String): String? = plane.subscriptionEpoch(sessionId)

    private fun publishState() {
        _states.value = machine.state
        // F-P9-A: arm the AUTHENTICATING watchdog on entry, cancel on leave. A machine
        // parked in AUTHENTICATING past the window is wedged (no ladder arms from the
        // handshake state) — flip it through the socket-loss path so the recovery loop
        // takes over and the state change is LOGGED (never a silent state).
        if (machine.state == ConnectionStateMachine.ConnectionState.AUTHENTICATING) {
            if (authWatchdogJob?.isActive != true) {
                authWatchdogJob = scope.launch {
                    delay(config.authWatchdogTimeoutMs)
                    if (!closedByUs && machine.state == ConnectionStateMachine.ConnectionState.AUTHENTICATING) {
                        onConnectionLost(
                            "auth watchdog (AUTHENTICATING for ${config.authWatchdogTimeoutMs}ms — no ladder, no logs, no face)",
                        )
                    }
                }
            }
        } else {
            authWatchdogJob?.cancel()
            authWatchdogJob = null
        }
    }

    private fun safeMachine(event: ConnectionStateMachine.ConnectionEvent) {
        try {
            machine.on(event)
        } catch (e: ConnectionStateMachine.IllegalTransitionException) {
            bound().warn("state.anomaly", e.message?.take(100))
        }
        publishState()
    }

    /** Field fix: write the bridge-discovered workspace back onto the endpoint. */
    private fun applyDiscoveredWorkspace(bridge: BridgeInfo) {
        val current = endpoint ?: return
        endpoint = current.copy(
            workspaceKey = bridge.workspaceKey,
            workspacePath = bridge.workspacePath,
            workspaceIdentity = bridge.workspaceIdentity ?: current.workspaceIdentity,
            taskId = bridge.initialTaskId ?: current.taskId,
        )
    }

    private fun buildWsUrl(endpoint: EndpointDescriptor, v2Token: String? = null): String {
        val params = ArrayList<String>(2)
        if (!v2Token.isNullOrBlank()) {
            params.add("token=${java.net.URLEncoder.encode(v2Token, "UTF-8")}")
        }
        // Q4 live finding: the relay uses ?mid=<desktop deviceMid> for terminal classification.
        val mid = endpoint.deviceMid?.takeIf { it.isNotBlank() }
        if (mid != null) {
            params.add("mid=${java.net.URLEncoder.encode(mid, "UTF-8")}")
        }
        if (params.isEmpty()) return endpoint.wsUrl
        val sep = if (endpoint.wsUrl.contains("?")) "&" else "?"
        return endpoint.wsUrl + sep + params.joinToString("&")
    }

    /** AppError wrapper used inside the transport; surfaces at connect()/v4 boundaries. */
    class Failure(error: AppError) : TransportFailure(error)
}

/** transport-class loss (§33 transport category). */
fun transportLoss(reason: String): AppError = AppError(
    category = com.zcode.android.core.common.error.ErrorCategory.TRANSPORT,
    userMessage = "Connection lost — reconnecting…",
    developerDiagnostic = reason,
    retryable = AppError.Retryable.AUTO,
    recoverable = true,
    autoRecovery = com.zcode.android.core.common.error.RecoveryAction.RECONNECT,
)

