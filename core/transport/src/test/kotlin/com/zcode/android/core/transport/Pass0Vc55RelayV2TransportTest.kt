package com.zcode.android.core.transport

import com.zcode.android.core.common.RelayProtocolVersion
import com.zcode.android.core.common.error.ErrorCategory
import com.zcode.android.core.common.error.UserMessageKey
import com.zcode.android.core.common.log.ZLog
import com.zcode.android.tools.mockzcode.MockZCode
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * F-VC55-B / F-VC55-F / F-VC55-G (field 2026-11-30):
 * Strict Relay V2 protocol pins against [MockZCode] (which enforces `.strictObject()`
 * V2 rules: forbids `role` in V2 `auth_init`, forbids `device_sid` in V2
 * `pair_status_query`, rejects ms timestamps > 253402300799, and validates ws2 tokens):
 *  1. Polling OAuth client (`initFlow` → `Pending` → approve → `Ready` + secret scrub).
 *  2. Relay V2 HTTP client (`/api/v1/remote/token`, `/api/v1/remote/device`, 401 mapping).
 *  3. Full V2 `RelayTransport.connect()` + waiting→matched poll → `CONNECTED`.
 *  4. V2 automatic lost-target re-bind when desktop restarts with a new `device_sid`.
 *  5. F-VC55-F: HTTP 401 on ws2 upgrade fails IMMEDIATELY (< 3 s, not 10 s timeout).
 *  6. F-VC55-G: `WRONG_PARAM` during auth handshake fails IMMEDIATELY (< 3 s, not 15 s timeout).
 */
class Pass0Vc55RelayV2TransportTest {

    private val passHash = Base64.getEncoder().encodeToString(ByteArray(32) { 9 })
    private val sid = "d_V2StrictSid0000001"

    private fun startMock(): MockZCode = MockZCode(passHash = passHash, expectedSid = sid).also { it.start() }

    @Test
    fun `F-VC55-B - polling OAuth init and poll complete cleanly and scrub secrets`() = runBlocking {
        val mock = startMock()
        try {
            val logged = mutableListOf<String>()
            val log = ZLog(sink = { logged.add("${it.event} ${it.details}") })
            val auth = ZCodeAccountAuthClient(log = log)

            val flow = withTimeout(10_000) { auth.initFlow(mock.httpOrigin, ZCodeAccountAuthClient.OAuthProvider.ZAI) }
            assertTrue(flow.flowId.isNotBlank())
            assertTrue(flow.authorizeUrl.contains("mock-oauth-approve"))

            // Pending before user approves in browser.
            val pending = withTimeout(10_000) { auth.pollOnce(flow) }
            assertEquals(ZCodeAccountAuthClient.PollOutcome.Pending, pending)

            // User finishes login in browser → server marks flow ready.
            mock.approveOAuthFlow(flow.flowId)
            val ready = withTimeout(10_000) { auth.pollOnce(flow) }
            assertTrue(ready is ZCodeAccountAuthClient.PollOutcome.Ready, "expected Ready, got $ready")
            assertEquals(mock.script.v2AccountJwt, ready.account.zcodeJwtToken)
            assertEquals("Ernest Mock", ready.account.displayName)
            assertEquals("mock-user-1", ready.account.userId)

            // INV-3: both pollToken and returned JWT are registered with the log scrubber.
            log.info("probe", "poll=${flow.pollToken} jwt=${ready.account.zcodeJwtToken}")
            assertTrue(logged.none { it.contains(flow.pollToken) }, "pollToken must be scrubbed")
            assertTrue(logged.none { it.contains(ready.account.zcodeJwtToken) }, "JWT must be scrubbed")
        } finally {
            mock.stop()
        }
    }

    @Test
    fun `F-VC55-B - RelayV2Client fetches terminal token, lists devices, and maps 401 to ACCOUNT_SIGN_IN_REQUIRED`() = runBlocking {
        val mock = startMock()
        try {
            val client = RelayV2Client(log = ZLog(sink = {}))
            val tok = withTimeout(10_000) { client.fetchTerminalToken(mock.httpOrigin, mock.script.v2AccountJwt) }
            assertTrue(tok.token.length >= 16)
            assertTrue(tok.expiresInSec > 0)

            val devices = withTimeout(10_000) { client.listDevices(mock.httpOrigin, mock.script.v2AccountJwt) }
            assertEquals(1, devices.size)
            assertEquals(sid, devices[0].deviceSid)
            assertTrue(devices[0].online)

            // Expired/revoked JWT → HTTP 401 → AUTH / ACCOUNT_SIGN_IN_REQUIRED.
            mock.script.v2RejectAccountJwt = true
            val err = runCatching {
                withTimeout(10_000) { client.fetchTerminalToken(mock.httpOrigin, mock.script.v2AccountJwt) }
            }.exceptionOrNull() as? TransportFailure
            assertNotNull(err, "expected TransportFailure on 401")
            assertEquals(ErrorCategory.AUTH, err.error.category)
            assertEquals(UserMessageKey.ACCOUNT_SIGN_IN_REQUIRED, err.error.messageKey)
        } finally {
            mock.stop()
        }
    }

    @Test
    fun `F-VC55-B - RelayTransport V2 connects strictly via ws2, polls waiting to matched, and reaches CONNECTED`() = runBlocking {
        val mock = startMock()
        mock.script.initialPairStatus = "waiting"
        mock.script.pairStatusMatchAfterMs = 400
        try {
            val v2Client = RelayV2Client(log = ZLog(sink = {}))
            val transport = RelayTransport(wsFactory = OkHttpWsFactory(), log = ZLog(sink = {}))
            transport.v2TokenProvider = RelayTokenProvider {
                v2Client.fetchTerminalToken(mock.httpOrigin, mock.script.v2AccountJwt).token
            }
            val ep = EndpointDescriptor(
                id = "ep-v2-happy",
                kind = EndpointKind.RELAY_ZAI,
                displayName = "MockBook",
                wsUrl = mock.ws2Url,
                deviceSid = sid,
                deviceMid = mock.desktopMid,
                desktopAppVersion = "3.18.1",
                relayProtocolVersion = RelayProtocolVersion.V2,
            )
            withTimeout(20_000) {
                transport.connect(ep) { _, _, _ -> "" }
            }
            assertEquals(ConnectionStateMachine.ConnectionState.CONNECTED, transport.states.value)
            assertNotNull(transport.capabilities.value)
            transport.close("test done")
        } finally {
            mock.stop()
        }
    }

    @Test
    fun `F-VC55-B - V2 auto-rebind recovers transparently when desktop restarts with a new device_sid`() = runBlocking {
        val mock = startMock()
        val oldSid = "d_StaleOldSid000001"
        val freshSid = "d_FreshReboundSid02"
        mock.script.v2ExpectedSidOverride = freshSid
        mock.script.v2Devices = listOf(
            MockZCode.MockV2Device(deviceSid = oldSid, deviceMid = mock.desktopMid, online = false, name = "MockBook"),
            MockZCode.MockV2Device(deviceSid = freshSid, deviceMid = mock.desktopMid, online = true, name = "MockBook Pro", version = "3.18.1"),
        )
        try {
            val v2Client = RelayV2Client(log = ZLog(sink = {}))
            val transport = RelayTransport(wsFactory = OkHttpWsFactory(), log = ZLog(sink = {}))
            transport.v2TokenProvider = RelayTokenProvider {
                v2Client.fetchTerminalToken(mock.httpOrigin, mock.script.v2AccountJwt).token
            }
            transport.v2DeviceRebinder = RelayDeviceRebinder { curSid, mid ->
                val list = v2Client.listDevices(mock.httpOrigin, mock.script.v2AccountJwt)
                val repl = RelayV2Client.findReplacementDevice(list, curSid, mid) ?: return@RelayDeviceRebinder null
                ReboundDevice(repl.deviceSid, repl.name, repl.version)
            }
            var observedRebind: ReboundDevice? = null
            transport.onDeviceRebound = { observedRebind = it }

            val ep = EndpointDescriptor(
                id = "ep-v2-rebind",
                kind = EndpointKind.RELAY_ZAI,
                displayName = "MockBook",
                wsUrl = mock.ws2Url,
                deviceSid = oldSid,
                deviceMid = mock.desktopMid,
                desktopAppVersion = "3.18.1",
                relayProtocolVersion = RelayProtocolVersion.V2,
            )
            withTimeout(20_000) {
                transport.connect(ep) { _, _, _ -> "" }
            }
            assertEquals(ConnectionStateMachine.ConnectionState.CONNECTED, transport.states.value)
            assertEquals(freshSid, observedRebind?.deviceSid)
            assertEquals("MockBook Pro", observedRebind?.desktopName)
            transport.close("test done")
        } finally {
            mock.stop()
        }
    }

    @Test
    fun `F-VC55-F - HTTP 401 on ws2 upgrade fails fast with ACCOUNT_SIGN_IN_REQUIRED instead of 10s timeout`() = runBlocking {
        val mock = startMock()
        try {
            val transport = RelayTransport(wsFactory = OkHttpWsFactory(), log = ZLog(sink = {}))
            // Supply a bogus token that the mock rejects with HTTP 401 on upgrade.
            transport.v2TokenProvider = RelayTokenProvider { "invalid_bogus_token_00" }
            val ep = EndpointDescriptor(
                id = "ep-v2-401",
                kind = EndpointKind.RELAY_ZAI,
                displayName = "MockBook",
                wsUrl = mock.ws2Url,
                deviceSid = sid,
                deviceMid = mock.desktopMid,
                desktopAppVersion = "3.18.1",
                relayProtocolVersion = RelayProtocolVersion.V2,
            )
            val t0 = System.currentTimeMillis()
            val ex = runCatching {
                withTimeout(8_000) { transport.connect(ep) { _, _, _ -> "" } }
            }.exceptionOrNull() as? TransportFailure
            val elapsedMs = System.currentTimeMillis() - t0
            assertNotNull(ex, "expected TransportFailure on HTTP 401")
            assertEquals(ErrorCategory.AUTH, ex.error.category)
            assertEquals(UserMessageKey.ACCOUNT_SIGN_IN_REQUIRED, ex.error.messageKey)
            assertTrue(elapsedMs < 5_000, "401 must fail immediately (was ${elapsedMs}ms, pre-fix hung 10s)")
        } finally {
            mock.stop()
        }
    }

    @Test
    fun `F-VC55-G - WRONG_PARAM during auth handshake fails immediately instead of 15s auth timeout`() = runBlocking {
        val mock = startMock()
        mock.script.authInitErrorCode = "WRONG_PARAM"
        try {
            val v2Client = RelayV2Client(log = ZLog(sink = {}))
            val transport = RelayTransport(wsFactory = OkHttpWsFactory(), log = ZLog(sink = {}))
            transport.v2TokenProvider = RelayTokenProvider {
                v2Client.fetchTerminalToken(mock.httpOrigin, mock.script.v2AccountJwt).token
            }
            val ep = EndpointDescriptor(
                id = "ep-v2-wrongparam",
                kind = EndpointKind.RELAY_ZAI,
                displayName = "MockBook",
                wsUrl = mock.ws2Url,
                deviceSid = sid,
                deviceMid = mock.desktopMid,
                desktopAppVersion = "3.18.1",
                relayProtocolVersion = RelayProtocolVersion.V2,
            )
            val t0 = System.currentTimeMillis()
            val ex = runCatching {
                withTimeout(8_000) { transport.connect(ep) { _, _, _ -> "" } }
            }.exceptionOrNull() as? TransportFailure
            val elapsedMs = System.currentTimeMillis() - t0
            assertNotNull(ex, "expected TransportFailure on WRONG_PARAM")
            assertEquals(ErrorCategory.AUTH, ex.error.category)
            assertEquals(UserMessageKey.DESKTOP_REJECTED_PAIRING, ex.error.messageKey)
            assertTrue(elapsedMs < 5_000, "WRONG_PARAM must fail immediately (was ${elapsedMs}ms, pre-fix hung 15s)")
        } finally {
            mock.stop()
        }
    }
}
