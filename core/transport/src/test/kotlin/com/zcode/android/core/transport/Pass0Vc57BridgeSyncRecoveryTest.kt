package com.zcode.android.core.transport

import com.zcode.android.core.common.RelayProtocolVersion
import com.zcode.android.core.common.error.ErrorCategory
import com.zcode.android.core.common.log.ZLog
import com.zcode.android.tools.mockzcode.MockZCode
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import org.junit.After
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * F-VC57-A..H (field 2026-11-30, S23 Ultra on 1.4.3-vc57 against Desktop 3.18.1):
 * End-to-end protocol pins against Desktop 3.18.1's real bridge/relay state machine
 * (`out/main/index.js` `qe`/`Ke`/`Mt`/`H` + `AcknowledgedRelayProtocol`):
 *  1. F-VC57-A: Sticky stale `bridge-degraded` (`terminal-owner-ended` / `rpc-transport-fault`)
 *     re-sent twice by Desktop right after `auth_ack` for a PREVIOUS bridgeSessionId is
 *     ignored cleanly — zero channel poisoning, zero spurious reconnects, immediate CONNECTED.
 *  2. F-VC57-B: Reconnect after socket death or real active-bridge `bridge-degraded` rotates
 *     to a fresh `bridgeSessionId` so Desktop 3.18.1 creates a fresh `ChannelServer` (sends
 *     `Initialize`) & fresh `AcknowledgedRelayProtocol` (no 10 s `awaitInitialize` deadlock,
 *     no `remote.rpcFrame.conflictingDuplicate`, no "Degraded workspace bridge requires a new identity.").
 *  3. F-VC57-C: External RPCs fired mid-RECOVERING (before `bridge.open` completes) fail fast
 *     locally without touching `outSeq`/`outMessageSeq` or transmitting pre-bridge frames, so
 *     Desktop never observes `remote.rpcFrame.physicalGap` or `conflictingDuplicate`.
 *  4. F-VC57-E: Multi-fragment outbound sends (>750 KB) advance `outSeq` by `fragments.size`
 *     and concurrent outbound sends maintain strict +1 physical seq order with zero faults.
 *  5. F-VC57-G/F: `establish()` preserves `TransportFailure` `AppError` verbatim (never
 *     collapsed to `"connect failed: TransportFailure"` / R8 `jl5`), and `onConnectionLost`
 *     unblocks in-flight control requests immediately.
 */
class Pass0Vc57BridgeSyncRecoveryTest {

    private val passHash = Base64.getEncoder().encodeToString(ByteArray(32) { 57 })
    private val sid = "d_Vc57StrictBridge01"
    private var mock: MockZCode? = null

    @After
    fun tearDown() {
        mock?.stop()
    }

    private fun fastConfig() = RelayTransport.Config(
        connectTimeoutMs = 4_000,
        authTimeoutMs = 4_000,
        bridgeTimeoutMs = 4_000,
        channelInitTimeoutMs = 2_500,
        controlRequestTimeoutMs = 4_000,
        bootstrapTimeoutMs = 4_000,
        heartbeatIntervalMs = 250,
        heartbeatWatchdogMs = 2_000,
        ackResendMs = 300,
        v4CallTimeoutMs = 4_000,
    )

    private fun v2Endpoint(m: MockZCode) = EndpointDescriptor(
        id = "ep-vc57-v2",
        kind = EndpointKind.RELAY_ZAI,
        displayName = "Ernests-MacBook-Air.local",
        wsUrl = m.ws2Url,
        deviceSid = sid,
        deviceMid = m.desktopMid,
        desktopAppVersion = "3.18.1",
        relayProtocolVersion = RelayProtocolVersion.V2,
    )

    private fun v2Transport(m: MockZCode, events: MutableList<String> = mutableListOf()): RelayTransport {
        val log = ZLog(minLevel = ZLog.LogLevel.DEBUG, sink = { e ->
            synchronized(events) { events.add("${e.event} :: ${e.details.orEmpty()}") }
        })
        val v2Client = RelayV2Client(log = log)
        return RelayTransport(
            wsFactory = OkHttpWsFactory(),
            log = log,
            config = fastConfig(),
            reconnectPolicyOverride = ReconnectPolicy(baseDelayMs = 80, maxDelayMs = 250, budgetMs = 30_000),
        ).apply {
            v2TokenProvider = RelayTokenProvider {
                v2Client.fetchTerminalToken(m.httpOrigin, m.script.v2AccountJwt).token
            }
        }
    }

    private fun strictMock(configure: MockZCode.Script.() -> Unit = {}): MockZCode =
        MockZCode(passHash = passHash, expectedSid = sid).apply {
            script.strictDesktop3181 = true
            script.listAutomations = JsonArray(emptyList())
            script.offPeakTaskList = JsonArray(emptyList())
            script.botsList = buildJsonObject { put("bots", JsonArray(emptyList())) }
            script.configure()
        }

    @Test
    fun `F-VC57-A - sticky stale bridge-degraded after auth_ack is ignored and first connect reaches CONNECTED`(): Unit = runBlocking {
        val m = strictMock {
            pendingBridgeInvalidationId = "rrgpjvvwkyt5.pny"
            pendingBridgeInvalidationReason = "terminal-owner-ended"
        }
        mock = m
        m.start()
        val events = mutableListOf<String>()
        val t = v2Transport(m, events)
        try {
            withTimeout(15_000) {
                t.connect(v2Endpoint(m)) { _, _, _ -> "" }
                assertEquals(ConnectionStateMachine.ConnectionState.CONNECTED, t.states.value)
                assertNotNull(t.capabilities.value, "v4 hello must succeed on first attempt")
                // Zero recovery attempts and zero Desktop raw faults!
                assertEquals(0L, t.statsSnapshot()["recoveryAttempts"], "stale bridge-degraded must NOT trigger reconnect; logs=$events")
                assertTrue(m.script.observedRawFaultReasons.isEmpty(), "desktop raw faults: ${m.script.observedRawFaultReasons}")
                assertTrue(
                    events.any { it.contains("bridge.degraded.stale") },
                    "stale invalidation must be logged as bridge.degraded.stale; logs=$events",
                )
            }
        } finally {
            t.close("done")
        }
    }

    @Test
    fun `F-VC57-A and F-VC57-B - active bridge-degraded and socket abort rotate bridgeSessionId and recover without Initialize deadlock`(): Unit = runBlocking {
        val m = strictMock()
        mock = m
        m.start()
        val events = mutableListOf<String>()
        val t = v2Transport(m, events)
        try {
            withTimeout(25_000) {
                t.connect(v2Endpoint(m)) { _, _, _ -> "" }
                assertEquals(ConnectionStateMachine.ConnectionState.CONNECTED, t.states.value)
                val bridge1 = m.lastBridgeSessionId
                assertNotNull(bridge1)

                // 1) Active bridge degrades on Desktop (sets sticky pendingBridgeInvalidationId = bridge1)
                m.degradeActiveBridge("rpc-transport-fault")
                withTimeout(10_000) {
                    while (t.states.value == ConnectionStateMachine.ConnectionState.CONNECTED) delay(20)
                    while (t.states.value != ConnectionStateMachine.ConnectionState.CONNECTED) delay(20)
                }
                val bridge2 = m.lastBridgeSessionId
                assertNotNull(bridge2)
                assertNotEquals(bridge1, bridge2, "active bridge-degraded MUST rotate bridgeSessionId")
                assertTrue(m.script.observedRawFaultReasons.isEmpty(), "no raw faults after degraded recovery: ${m.script.observedRawFaultReasons}")

                // 2) Clean abrupt socket drop (no bridge-degraded): strict Desktop 3.18.1 would
                //    dedupe a reused bridgeSessionId without resending Initialize (10 s hang) —
                //    rotating bridgeSessionId recovers cleanly in < 3 s!
                t.abortConnectionForTest()
                withTimeout(10_000) {
                    while (t.states.value == ConnectionStateMachine.ConnectionState.CONNECTED) delay(20)
                    while (t.states.value != ConnectionStateMachine.ConnectionState.CONNECTED) delay(20)
                }
                val bridge3 = m.lastBridgeSessionId
                assertNotNull(bridge3)
                assertNotEquals(bridge2, bridge3, "socket-loss recovery MUST rotate bridgeSessionId for Desktop 3.18.1")
                // Verify RPC plane is live post-recovery.
                val autos = t.listAutomations(m.workspace.workspacePath, m.workspace.workspaceIdentity)
                assertNotNull(autos)
                assertTrue(m.script.observedRawFaultReasons.isEmpty(), "no raw faults after socket recovery: ${m.script.observedRawFaultReasons}")
            }
        } finally {
            t.close("done")
        }
    }

    @Test
    fun `F-VC57-C - RPCs fired during RECOVERING before bridge open never steal seq=1 or trigger physicalGap`(): Unit = runBlocking {
        val m = strictMock()
        mock = m
        m.start()
        val t = v2Transport(m)
        try {
            withTimeout(25_000) {
                t.connect(v2Endpoint(m)) { _, _, _ -> "" }
                assertEquals(ConnectionStateMachine.ConnectionState.CONNECTED, t.states.value)

                // Slow down control responses during recovery so UI calls land right between
                // auth_ack and workspace-bridge-ready (the exact relay-8 failure window).
                m.script.controlResponseDelayMs = 450
                t.abortConnectionForTest()
                withTimeout(5_000) {
                    while (t.states.value == ConnectionStateMachine.ConnectionState.CONNECTED) delay(15)
                }
                // Hammer listAutomations + offPeakTaskList while RECONNECTING/RECOVERING.
                val hammer = launch {
                    repeat(6) {
                        runCatching { t.listAutomations(m.workspace.workspacePath, m.workspace.workspaceIdentity) }
                        runCatching { t.offPeakTaskList() }
                        delay(80)
                    }
                }
                withTimeout(15_000) {
                    while (t.states.value != ConnectionStateMachine.ConnectionState.CONNECTED) delay(25)
                }
                hammer.join()
                m.script.controlResponseDelayMs = 0

                assertTrue(
                    m.script.observedRawFaultReasons.isEmpty(),
                    "pre-bridge UI calls must NEVER cause physicalGap/conflictingDuplicate; saw ${m.script.observedRawFaultReasons}",
                )
                // Channel works cleanly after recovery.
                val bots = t.botsList()
                assertNotNull(bots)
                Unit
            }
        } finally {
            t.close("done")
        }
    }

    @Test
    fun `F-VC57-E - multi-fragment outbound send and concurrent sends preserve strict +1 physical seq without faults`(): Unit = runBlocking {
        val m = strictMock()
        mock = m
        m.start()
        val t = v2Transport(m)
        try {
            withTimeout(25_000) {
                t.connect(v2Endpoint(m)) { _, _, _ -> "" }
                assertEquals(ConnectionStateMachine.ConnectionState.CONNECTED, t.states.value)

                // 1) Multi-fragment outbound frame (~900 KB > 750 KB single-fragment limit → 2 fragments).
                val bigPayload = ByteArray(900_000) { (it and 0x7F).toByte() }
                t.send(OutboundFrame.Channel(bigPayload))

                // 2) Concurrent RPC calls immediately after the multi-fragment send.
                val results = (1..4).map {
                    async { t.offPeakTaskList() }
                }.awaitAll()
                assertEquals(4, results.size)

                // Every observed physical seq on this bridge must be strictly 1, 2, 3, ..., N!
                val seqs = m.script.observedClientPhysicalSeqs.toList()
                assertTrue(seqs.size >= 8, "expected multi-fragment + concurrent seqs, saw $seqs")
                for (i in 1 until seqs.size) {
                    assertEquals(
                        seqs[i - 1] + 1L,
                        seqs[i],
                        "physical seq must advance by exactly +1 across multi-fragment & concurrent sends; saw $seqs",
                    )
                }
                assertTrue(
                    m.script.observedRawFaultReasons.isEmpty(),
                    "multi-fragment + concurrent sends must never trigger raw faults: ${m.script.observedRawFaultReasons}",
                )
            }
        } finally {
            t.close("done")
        }
    }

    @Test
    fun `F-VC57-G - channel initialize timeout preserves real TIMEOUT AppError instead of obfuscated class name`() = runBlocking {
        val m = MockZCode(passHash = passHash, expectedSid = sid).apply {
            script.sendInitializeAfterBridge = false
        }
        mock = m
        m.start()
        val events = mutableListOf<String>()
        val t = v2Transport(m, events)
        try {
            val err = withTimeout(15_000) {
                runCatching { t.connect(v2Endpoint(m)) { _, _, _ -> "" } }.exceptionOrNull()
            }
            assertTrue(err is TransportFailure, "expected TransportFailure, got $err")
            val appErr = (err as TransportFailure).error
            assertEquals(ErrorCategory.TIMEOUT, appErr.category, "must preserve real TIMEOUT category, got ${appErr.category}")
            assertTrue(
                appErr.developerDiagnostic.contains("channel initialize"),
                "must preserve real diagnostic (not 'connect failed: jl5'), got: ${appErr.developerDiagnostic}",
            )
            assertFalse(
                events.any { it.contains("connect failed: TransportFailure") },
                "must never swallow TransportFailure into generic Exception catch; logs=$events",
            )
        } finally {
            t.close("done")
        }
    }

    @Test
    fun `F-VC57-F - socket loss fails pending control request fast instead of hanging 25s across later connections`(): Unit = runBlocking {
        val m = strictMock()
        mock = m
        m.start()
        val t = v2Transport(m)
        try {
            withTimeout(15_000) {
                t.connect(v2Endpoint(m)) { _, _, _ -> "" }
                assertEquals(ConnectionStateMachine.ConnectionState.CONNECTED, t.states.value)

                // Delay the next control response beyond the test window, issue bootstrap(),
                // then abort the socket: bootstrap() must fail IMMEDIATELY (< 2 s), not wait
                // out the full 4 s control timeout.
                m.script.controlResponseDelayMs = 10_000
                val t0 = System.currentTimeMillis()
                val req = async { runCatching { t.bootstrap() } }
                delay(150)
                t.abortConnectionForTest()
                val outcome = req.await()
                val elapsed = System.currentTimeMillis() - t0
                assertTrue(outcome.isFailure, "pending control request must fail on socket loss")
                assertTrue(elapsed < 2_500, "pending control request must fail fast (took ${elapsed}ms)")
                m.script.controlResponseDelayMs = 0
                // And recovery completes cleanly to CONNECTED.
                withTimeout(10_000) {
                    while (t.states.value != ConnectionStateMachine.ConnectionState.CONNECTED) delay(25)
                }
            }
        } finally {
            t.close("done")
        }
    }
}
