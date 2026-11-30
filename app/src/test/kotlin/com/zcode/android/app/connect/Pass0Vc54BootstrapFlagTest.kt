package com.zcode.android.app.connect

import com.zcode.android.core.common.log.ZLog
import com.zcode.android.core.security.pairing.PairingLink
import com.zcode.android.core.security.vault.CredentialVault
import com.zcode.android.core.transport.ConnectionStateMachine
import com.zcode.android.core.transport.RelayTransport
import com.zcode.android.domain.state.ConnectionPhase
import com.zcode.android.tools.mockzcode.MockZCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * F-VC54-D (found by reading during the 2026-11-29 pairing investigation):
 * `ConnectionHub.refreshTasks`'s in-flight guard released its flag only on the
 * success/terminal path — a CANCELLATION (endpoint switch tearing down connectJob,
 * a ViewModel scope dying mid-refresh) rethrew before `bootstrapInFlight.set(false)`,
 * so the flag stayed TRUE for the rest of the process and every later refresh
 * silently returned "already in flight": the app stuck on cached tasks forever.
 * Contract: a cancelled in-flight bootstrap RELEASES the guard — the next refresh
 * performs a real fetch.
 */
class Pass0Vc54BootstrapFlagTest {

    @Test
    fun `F-VC54-D - a cancelled in-flight bootstrap releases the guard for the next refresh`() = runBlocking {
        val passHash = Base64.getEncoder().encodeToString(ByteArray(32) { 7 })
        val sid = "d_Phase6SyntheticSid1"
        val mock = MockZCode(passHash = passHash, expectedSid = sid)
        mock.start()
        mock.script.bootstrapTasks = listOf(
            MockZCode.MockTask(
                taskId = "synth-flag-first",
                title = "First bootstrap",
                displayStatus = "running",
                workspacePath = "/synthetic/ws",
                workspaceLabel = "demo-api",
            ),
        )
        // HOLD the first bootstrap's answer in flight (the F-VC54-D mock arm).
        mock.script.controlResponseDelayMs = 6_000
        val vault = CredentialVault(InMemoryCredentialStore(), IdentityKeyWrap(), ZLog(sink = {}))
        vault.seal(
            PairingLink(
                endpointOrigin = mock.url.removeSuffix("/ws").replaceFirst("ws://", "http://"),
                route = "/remote/v4",
                deviceSid = sid,
                passHash = passHash,
                issuedAtMs = System.currentTimeMillis(),
                deviceMid = "mock-desktop-mid",
                desktopName = "FlagBook",
                appVersion = "3.14.3",
            ),
        )
        val hub = ConnectionHub(
            transport = RelayTransport(wsFactory = com.zcode.android.core.transport.OkHttpWsFactory(), log = ZLog(sink = {})),
            directTransport = testDirectTransport(),
            preferences = FakePreferencesRepository(),
            vault = vault,
            taskRepo = tasks,
            conversationRepo = conversations,
            journalRepo = FakeJournalRepository(),
            interactions = FakeInteractionRepository(),
            endpointRepo = endpoints,
            outbox = InMemoryOutboxRepository(),
            drafts = InMemoryDraftRepository(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            log = ZLog(sink = {}),
        )
        try {
            hub.start()
            withTimeout(30_000) { hub.phase.first { it == ConnectionPhase.CONNECTED } }

            // An in-flight bootstrap in a CANCELLABLE scope (the production shape:
            // connectJob / a ViewModel scope dying mid-refresh).
            val myScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val job = myScope.launch { hub.refreshTasks() }
            delay(700) // inside the 6 s in-flight window (the request is out, no answer yet)
            job.cancel()
            myScope.cancelChildren()

            // The guard MUST be released now: a direct refresh fetches and applies.
            mock.script.controlResponseDelayMs = 0 // the retry is not held
            mock.script.bootstrapTasks = listOf(
                MockZCode.MockTask(
                    taskId = "synth-flag-second",
                    title = "Second bootstrap",
                    displayStatus = "running",
                    workspacePath = "/synthetic/ws",
                    workspaceLabel = "demo-api",
                ),
            )
            val refreshed = withTimeout(10_000) { hub.refreshTasks() }
            assertTrue(
                "pre-fix the stuck flag returned 'already in flight' (true, no fetch); post-fix a real refresh runs",
                refreshed,
            )
            withTimeout(5_000) {
                tasks.snapshot.first { list -> list.any { it.taskId == "synth-flag-second" } }
            }
            assertTrue(
                "the second bootstrap APPLIED (the guard was released by the cancelled first)",
                tasks.snapshot.first().any { it.taskId == "synth-flag-second" },
            )
        } finally {
            runCatching { runBlocking { hub.onUnpaired() } }
        }
    }
}
