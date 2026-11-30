package com.zcode.android.app.pairing

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.zcode.android.app.connect.ConnectionHub
import com.zcode.android.app.connect.FakeConversationRepository
import com.zcode.android.app.connect.FakeEndpointRepository
import com.zcode.android.app.connect.FakeInteractionRepository
import com.zcode.android.app.connect.FakeJournalRepository
import com.zcode.android.app.connect.FakePreferencesRepository
import com.zcode.android.app.connect.FakeTaskRepository
import com.zcode.android.app.connect.InMemoryCredentialStore
import com.zcode.android.app.connect.InMemoryDraftRepository
import com.zcode.android.app.connect.InMemoryOutboxRepository
import com.zcode.android.app.connect.IdentityKeyWrap
import com.zcode.android.app.connect.testDirectTransport
import com.zcode.android.core.common.log.ZLog
import com.zcode.android.core.security.biometric.AndroidBiometricGate
import com.zcode.android.core.security.pairing.PairingLinkParser
import com.zcode.android.core.security.vault.CredentialVault
import com.zcode.android.core.transport.OkHttpWsFactory
import com.zcode.android.core.transport.RelayTransport
import com.zcode.android.core.transport.RelayV2Client
import com.zcode.android.core.transport.ZCodeAccountAuthClient
import com.zcode.android.domain.state.ConnectionPhase
import com.zcode.android.features.pairing.flow.PairingFlow
import com.zcode.android.features.pairing.port.PairingPort
import com.zcode.android.tools.mockzcode.MockZCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.Base64

/**
 * End-to-end app-layer integration pins for Relay V2 pairing, OAuth sign-in,
 * cold-start reconnect, automatic desktop-restart re-bind, and pairing rollback
 * (F-VC55-A / F-VC55-B / F-VC55-C).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class Pass0Vc55AppV2PairingTest {

    private val passHash = Base64.getEncoder().encodeToString(ByteArray(32) { 5 })
    private val sid = "d_AppV2DesktopSid001"

    @Test
    fun `F-VC55-B - V2 link validates, completes OAuth sign-in, connects over ws2, and cold-starts with auto-rebind`() = runBlocking {
        val mock = MockZCode(passHash = passHash, expectedSid = sid)
        mock.start()
        mock.script.v2AutoApproveOAuth = true
        mock.script.bootstrapTasks = listOf(
            MockZCode.MockTask(
                taskId = "v2-task-1",
                title = "Relay V2 Task",
                displayStatus = "running",
                workspacePath = "/synthetic/ws",
                workspaceLabel = "zcode-v2",
            ),
        )
        val store = InMemoryCredentialStore()
        val log = ZLog(sink = {})
        val vault = CredentialVault(store, IdentityKeyWrap(), log)
        val gate = AndroidBiometricGate(ApplicationProvider.getApplicationContext(), hostActivity = { null })
        val authScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val transport1 = RelayTransport(wsFactory = OkHttpWsFactory(), log = log)
        var launchedAuthorizeUrl: String? = null
        val port = DefaultPairingPort(
            parser = PairingLinkParser,
            vault = vault,
            gate = gate,
            transport = transport1,
            log = log,
            authClient = ZCodeAccountAuthClient(log = log),
            v2Client = RelayV2Client(log = log),
            openBrowser = { url -> launchedAuthorizeUrl = url; true },
            authScope = authScope,
        )
        try {
            // 1. Validate exact Desktop 3.18.1 V2 link (no hash, no t) while signed out.
            val v2Url = "${mock.httpOrigin}/remote/v4?sid=$sid&mid=${mock.desktopMid}&name=Ernest%27s+MacBook&app_version=3.18.1"
            val v1 = port.validate(v2Url) as? PairingPort.Validation.Ready
                ?: throw AssertionError("expected Ready for V2 link, got ${port.validate(v2Url)}")
            assertTrue("V2 link while signed out must ask for account sign-in", v1.needsAccountSignIn)
            assertTrue("LinkView carries requiresAccountAuth", v1.link.requiresAccountAuth)

            // 2. Complete browser OAuth polling flow.
            val signIn = withTimeout(15_000) {
                port.startAccountSignIn(mock.httpOrigin, PairingFlow.AuthRegion.GLOBAL)
            }
            assertTrue("expected SignedIn, got $signIn", signIn is PairingPort.SignInOutcome.SignedIn)
            assertNotNull("browser was opened with authorize_url", launchedAuthorizeUrl)
            assertEquals("Ernest Mock", port.signedInAccount.value?.displayName)

            // 3. Re-validate now that account is sealed → needsAccountSignIn == false.
            val v2 = port.validate(v2Url) as PairingPort.Validation.Ready
            assertFalse("already signed in for this origin", v2.needsAccountSignIn)

            // 4. Complete pairing → seals V2 metadata + connects strictly over /api/v1/remote/ws2.
            val outcome = withTimeout(30_000) {
                port.completePairing(v2.link, e7Required = true, reducedSecurityConsent = true)
            }
            assertTrue("expected Success over ws2, got $outcome", outcome is PairingPort.ConnectOutcome.Success)
            assertNotNull(port.pairedEndpoint.value)
            transport1.close("simulate app restart")

            // 5. Simulate desktop restart with a NEW device_sid under the same device_mid!
            val newSid = "d_AppV2RestartedSid2"
            mock.script.v2ExpectedSidOverride = newSid
            mock.script.v2Devices = listOf(
                MockZCode.MockV2Device(deviceSid = sid, deviceMid = mock.desktopMid, online = false, name = "Ernest's MacBook"),
                MockZCode.MockV2Device(deviceSid = newSid, deviceMid = mock.desktopMid, online = true, name = "Ernest's MacBook", version = "3.18.1"),
            )

            // 6. Cold-start ConnectionHub on the SAME vault → auto-rebinds to newSid and loads tasks!
            val hubScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val tasks = FakeTaskRepository()
            val hub = ConnectionHub(
                transport = RelayTransport(wsFactory = OkHttpWsFactory(), log = log),
                directTransport = testDirectTransport(),
                vault = vault,
                taskRepo = tasks,
                conversationRepo = FakeConversationRepository(),
                journalRepo = FakeJournalRepository(),
                interactions = FakeInteractionRepository(),
                endpointRepo = FakeEndpointRepository(),
                preferences = FakePreferencesRepository(),
                outbox = InMemoryOutboxRepository(),
                drafts = InMemoryDraftRepository(),
                scope = hubScope,
                log = log,
                v2Client = RelayV2Client(log = log),
            )
            try {
                hub.start()
                withTimeout(30_000) { hub.phase.first { it == ConnectionPhase.CONNECTED } }
                withTimeout(15_000) { tasks.snapshot.first { list -> list.any { it.taskId == "v2-task-1" } } }
                assertEquals("vault updated to rebound sid", newSid, vault.loadMetadata()?.deviceSid)
            } finally {
                runCatching { hub.onUnpaired() }
                hubScope.cancel()
            }
        } finally {
            authScope.cancel()
            mock.stop()
        }
    }

    @Test
    fun `F-VC55-B - rejected fresh V2 pairing rolls back pairing only while keeping signed-in account`() = runBlocking {
        val mock = MockZCode(passHash = passHash, expectedSid = sid)
        mock.start()
        mock.script.v2AutoApproveOAuth = true
        val log = ZLog(sink = {})
        val vault = CredentialVault(InMemoryCredentialStore(), IdentityKeyWrap(), log)
        val gate = AndroidBiometricGate(ApplicationProvider.getApplicationContext(), hostActivity = { null })
        val authScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val port = DefaultPairingPort(
            parser = PairingLinkParser,
            vault = vault,
            gate = gate,
            transport = RelayTransport(wsFactory = OkHttpWsFactory(), log = log),
            log = log,
            authClient = ZCodeAccountAuthClient(log = log),
            v2Client = RelayV2Client(log = log),
            openBrowser = { true },
            authScope = authScope,
        )
        try {
            val signedIn = withTimeout(15_000) {
                port.startAccountSignIn(mock.httpOrigin, PairingFlow.AuthRegion.GLOBAL)
            }
            assertTrue(signedIn is PairingPort.SignInOutcome.SignedIn)

            // Scan a V2 link for a stranger desktop sid not owned by this account.
            val wrongUrl = "${mock.httpOrigin}/remote/v4?sid=d_WrongAccountSid99&mid=other-mid&name=OtherMac&app_version=3.18.1"
            val ready = port.validate(wrongUrl) as PairingPort.Validation.Ready
            val outcome = withTimeout(30_000) {
                port.completePairing(ready.link, e7Required = true, reducedSecurityConsent = true)
            }
            val failure = outcome as? PairingPort.ConnectOutcome.Failure
                ?: throw AssertionError("expected Failure, got $outcome")
            assertTrue(failure.error.rePair)
            assertNull("rejected V2 pairing must roll back pairing metadata", vault.loadMetadata())
            assertNotNull("signed-in account must survive V2 pairing rollback", vault.loadAccountMetadata())
            assertNotNull("signed-in JWT must survive V2 pairing rollback", vault.loadAccountJwtSource())
        } finally {
            authScope.cancel()
            mock.stop()
        }
    }
}
