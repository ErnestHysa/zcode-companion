package com.zcode.android.app

import com.zcode.android.app.connect.ConnectionHub
import com.zcode.android.app.connect.FakeConversationRepository
import com.zcode.android.app.connect.FakeEndpointRepository
import com.zcode.android.app.connect.FakeInteractionRepository
import com.zcode.android.app.connect.FakeJournalRepository
import com.zcode.android.app.connect.FakePreferencesRepository
import com.zcode.android.app.connect.FakeTaskRepository
import com.zcode.android.app.connect.IdentityKeyWrap
import com.zcode.android.app.connect.InMemoryCredentialStore
import com.zcode.android.app.connect.InMemoryDraftRepository
import com.zcode.android.app.connect.InMemoryOutboxRepository
import com.zcode.android.app.connect.testDirectTransport
import com.zcode.android.core.common.RelayProtocolVersion
import com.zcode.android.core.common.log.ZLog
import com.zcode.android.core.security.pairing.PairingLink
import com.zcode.android.core.security.vault.CredentialVault
import com.zcode.android.core.transport.OkHttpWsFactory
import com.zcode.android.core.transport.ReconnectPolicy
import com.zcode.android.core.transport.RelayTransport
import com.zcode.android.core.transport.RelayV2Client
import com.zcode.android.domain.state.ConnectionPhase
import com.zcode.android.tools.mockzcode.MockZCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * F-VC57-I: Hub sync guards against DEGRADED / sticky-invalidation sessions:
 *  1. `refreshTasks()` returns false cleanly without touching the wire or wiping cached
 *     tasks when the transport is DEGRADED/RECONNECTING.
 *  2. Full cold-start V2 `ConnectionHub` connect against strict Desktop 3.18.1 armed with
 *     a sticky `pendingBridgeInvalidation` reaches CONNECTED on attempt 1 and hydrates
 *     real project names + tasks from `project.readTree`.
 */
class Pass0Vc57HubSyncGuardTest {

    private val passHash = Base64.getEncoder().encodeToString(ByteArray(32) { 58 })
    private val sid = "d_Vc57HubGuardSid001"
    private var mock: MockZCode? = null

    @After
    fun tearDown() {
        mock?.stop()
    }

    @Test
    fun `F-VC57-A and F-VC57-I - cold-start V2 hub ignores stale bridge-degraded, hydrates projectTree, and guards refreshTasks when disconnected`() = runBlocking {
        val m = MockZCode(passHash = passHash, expectedSid = sid).apply {
            script.strictDesktop3181 = true
            script.pendingBridgeInvalidationId = "stale-old-bridge-99"
            script.pendingBridgeInvalidationReason = "terminal-owner-ended"
            script.projectTree = buildJsonObject {
                put(
                    "projects",
                    JsonArray(
                        listOf(
                            buildJsonObject {
                                put("id", JsonPrimitive("55fce75f-33e2-4ae1-83ac-5a22ec3ddb12"))
                                put("hostId", JsonPrimitive("local"))
                                put("name", JsonPrimitive("PokemonFAN"))
                                put("position", JsonPrimitive(0))
                                put("deleted", JsonPrimitive(false))
                                put(
                                    "roots",
                                    JsonArray(
                                        listOf(
                                            buildJsonObject {
                                                put("rootPath", JsonPrimitive("/Users/ernest/.zcode/workspace/55fce75f-33e2-4ae1-83ac-5a22ec3ddb12"))
                                                put("position", JsonPrimitive(0))
                                                put("isPrimary", JsonPrimitive(true))
                                            },
                                        ),
                                    ),
                                )
                            },
                        ),
                    ),
                )
                put(
                    "tasks",
                    JsonArray(
                        listOf(
                            buildJsonObject {
                                put("taskId", JsonPrimitive("task-vc57-1"))
                                put("projectId", JsonPrimitive("55fce75f-33e2-4ae1-83ac-5a22ec3ddb12"))
                                put("title", JsonPrimitive("Live synced task"))
                                put("status", JsonPrimitive("idle"))
                                put("workspacePath", JsonPrimitive("/Users/ernest/.zcode/workspace/55fce75f-33e2-4ae1-83ac-5a22ec3ddb12"))
                                put("createdAt", JsonPrimitive(1_796_070_000_000L))
                                put("updatedAt", JsonPrimitive(1_796_078_000_000L))
                                put("pinned", JsonPrimitive(false))
                                put("archived", JsonPrimitive(false))
                            },
                        ),
                    ),
                )
            }
        }
        mock = m
        m.start()

        val logs = mutableListOf<String>()
        val log = ZLog(minLevel = ZLog.LogLevel.DEBUG, sink = { synchronized(logs) { logs.add("${it.event} ${it.details.orEmpty()}") } })
        val vault = CredentialVault(InMemoryCredentialStore(), IdentityKeyWrap(), log)
        vault.sealAccount(
            endpointOrigin = m.httpOrigin,
            provider = "zai",
            userId = "mock-user-1",
            displayName = "Ernest Mock",
            avatarUrl = null,
            zcodeJwtToken = m.script.v2AccountJwt,
        )
        vault.seal(
            PairingLink(
                endpointOrigin = m.httpOrigin,
                route = "/remote/v4",
                deviceSid = sid,
                passHash = "",
                issuedAtMs = System.currentTimeMillis(),
                deviceMid = m.desktopMid,
                desktopName = "Ernests-MacBook-Air.local",
                appVersion = "3.18.1",
                relayVersion = RelayProtocolVersion.V2,
            ),
        )
        val tasksRepo = FakeTaskRepository()
        val transport = RelayTransport(
            wsFactory = OkHttpWsFactory(),
            log = log,
            reconnectPolicyOverride = ReconnectPolicy(baseDelayMs = 80, maxDelayMs = 200, budgetMs = 20_000),
        )
        val hub = ConnectionHub(
            transport = transport,
            directTransport = testDirectTransport(),
            vault = vault,
            taskRepo = tasksRepo,
            conversationRepo = FakeConversationRepository(),
            journalRepo = FakeJournalRepository(),
            interactions = FakeInteractionRepository(),
            endpointRepo = FakeEndpointRepository(),
            preferences = FakePreferencesRepository(),
            outbox = InMemoryOutboxRepository(),
            drafts = InMemoryDraftRepository(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            log = log,
            v2Client = RelayV2Client(log = log),
        )
        try {
            hub.start()
            withTimeout(20_000) { hub.phase.first { it == ConnectionPhase.CONNECTED } }
            withTimeout(10_000) { tasksRepo.snapshot.first { it.any { t -> t.taskId == "task-vc57-1" } } }
            assertEquals("PokemonFAN", hub.workspaces.value.firstOrNull { it.path?.contains("55fce75f") == true }?.label)
            assertEquals(0L, transport.statsSnapshot()["recoveryAttempts"])

            // Close transport -> disconnected; refreshTasks() must fast-return false and preserve cached tasks!
            transport.close("simulate-offline")
            val controlCountBefore = transport.statsSnapshot()["controlRequests"] ?: 0L
            // Force phase non-CONNECTED by closing & verifying refreshTasks does not wipe cache or send bootstrap
            transport.resetForEndpointSwitch()
            val refreshed = hub.refreshTasks()
            assertFalse("refreshTasks while not CONNECTED must return false", refreshed)
            assertEquals(
                "refreshTasks while not CONNECTED must not send control requests",
                controlCountBefore,
                transport.statsSnapshot()["controlRequests"] ?: 0L,
            )
            assertTrue(
                "cached tasks must stay intact when refreshTasks skips offline",
                tasksRepo.snapshot.value.any { it.taskId == "task-vc57-1" },
            )
        } finally {
            runCatching { hub.onUnpaired() }
        }
    }
}
