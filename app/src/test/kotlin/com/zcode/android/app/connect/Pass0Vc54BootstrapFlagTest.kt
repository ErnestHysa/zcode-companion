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
 * terminal path — a CancellationException rethrow from the attempt loop's own
 * catches (line 796/805) SKIPPED `bootstrapInFlight.set(false)`, leaving the flag
 * TRUE for the rest of the process: every later refresh silently returned "already
 * in flight" and the app stuck on cached tasks.
 *
 * Deterministic shape: the hub's own CONNECTED-transition refresh completes first
 * (short delay), then MY cancellable call becomes the flag holder — its attempt 0
 * fails FAST on the mock's one-shot scripted control error and parks in the
 * inter-attempt delay(2 s), where an external cancel rethrows properly.
 *
 * FIELD TRUTH (probe receipt): cancelling the holder through the relay plane does
 * NOT stick the flag today — the plane converts the external cancel into a
 * TransportFailure (a swallowed cancellation; retry-class) and the refresh runs its
 * attempts to completion. The pin therefore asserts the OBSERVABLE contract (a
 * refresh after a cancelled one still fetches and applies) and the try/finally
 * fix keeps it true for the shapes where the cancellation DOES propagate.
 */
class Pass0Vc54BootstrapFlagTest {

    private val passHash = Base64.getEncoder().encodeToString(ByteArray(32) { 7 })
    private val sid = "d_Phase6SyntheticSid1"
    private val tasks = FakeTaskRepository()
    private val conversations = FakeConversationRepository()
    private val endpoints = FakeEndpointRepository()

    @Test
    fun `F-VC54-D - a refresh after a cancelled in-flight one still fetches and applies`() = runBlocking {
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
            // PHASE 1 — the hub's own CONNECTED-transition refresh completes normally.
            mock.script.controlResponseDelayMs = 300
            hub.start()
            withTimeout(30_000) { hub.phase.first { it == ConnectionPhase.CONNECTED } }
            withTimeout(15_000) { tasks.snapshot.first { it.isNotEmpty() } }

            // PHASE 2 — MY cancellable refresh: attempt 0 fails FAST (the one-shot
            // scripted error), then parks in the inter-attempt delay(2 s) — cancelled
            // there (the production shape: connectJob / a VM scope dying mid-refresh).
            mock.script.errorFirstControlRequest = "INTERNAL"
            val myScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val job = myScope.launch { hub.refreshTasks() }
            delay(700)
            job.cancel()
            myScope.coroutineContext.cancelChildren()

            // PHASE 3 — the contract: a refresh after the cancelled one still fetches
            // and applies (the stuck-flag shape would return "already in flight").
            mock.script.controlResponseDelayMs = 0
            mock.script.bootstrapTasks = listOf(
                MockZCode.MockTask(
                    taskId = "synth-flag-second",
                    title = "Second bootstrap",
                    displayStatus = "running",
                    workspacePath = "/synthetic/ws",
                    workspaceLabel = "demo-api",
                ),
            )
            val t0 = System.currentTimeMillis()
            val refreshed = withTimeout(10_000) { hub.refreshTasks() }
            val elapsed = System.currentTimeMillis() - t0
            println("PROBE refreshed=$refreshed elapsed=${elapsed}ms snapshot=${tasks.snapshot.first().map { it.taskId }}")
            withTimeout(8_000) {
                tasks.snapshot.first { list -> list.any { it.taskId == "synth-flag-second" } }
            }
            assertTrue(
                "the post-cancel refresh APPLIED the new bootstrap; snapshot=" +
                    tasks.snapshot.first().map { it.taskId },
                tasks.snapshot.first().any { it.taskId == "synth-flag-second" },
            )
        } finally {
            runCatching { runBlocking { hub.onUnpaired() } }
        }
    }
}
