package com.zcode.android.app

import com.zcode.android.app.connect.ConnectionHub
import com.zcode.android.app.connect.DefaultConversationPort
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64

/**
 * F-VC58-C regression pins:
 * Verifies against Desktop 3.18.1 strict session-lineage enforcement
 * (`project.session-lineage-invalid` whenever a session-scoped RPC passes a workspacePath
 * other than the session's own workspace) that:
 *  1. `conversationRowsRangeV4` ("Load earlier messages") routes to the task's workspace.
 *  2. `conversationWorkflowRunsV4`, `conversationPlansV4`, `backgroundBashOutputV4`,
 *     `setThoughtLevel`, and `getTaskTokenUsage` all route to the task's workspace.
 *  3. Abrupt reconnect preserves `subscriptionWorkspaces` / `topicWorkspaces` across
 *     `ChannelV4Plane` rotation and re-subscribes non-default conversations under their
 *     own workspace without triggering `project.session-lineage-invalid`.
 */
class Pass0Vc58SessionWorkspaceRoutingTest {

    private val passHash = Base64.getEncoder().encodeToString(ByteArray(32) { 59 })
    private val sid = "d_Vc58LineageSid001"
    private var mock: MockZCode? = null

    @After
    fun tearDown() {
        mock?.stop()
    }

    @Test
    fun `F-VC58-C - loadOlder, facade reads, and reconnect resubscribe route non-default session to its own workspace`(): Unit = runBlocking {
        val bridgeWs = "/Users/ernest/.zcode/workspace/55fce75f-33e2-4ae1-83ac-5a22ec3ddb12"
        val androidWs = "/Users/ernest/Desktop/DEVPROJECTS/zcode/android-native"
        val taskId = "sess_android_vc58_1"

        val m = MockZCode(passHash = passHash, expectedSid = sid).apply {
            script.strictDesktop3181 = true
            script.snapshotRowCount = 20
            script.snapshotRowIdBase = 100L
            script.sessionWorkspaceByTaskId[taskId] = androidWs
            script.plansState = buildJsonObject { put("plans", JsonArray(emptyList())) }
            script.taskTokenUsage = buildJsonObject {
                put("sessionId", JsonPrimitive(taskId))
                put("totalTokens", JsonPrimitive(150))
                put("inputTokens", JsonPrimitive(100))
                put("outputTokens", JsonPrimitive(50))
            }
            script.projectTree = buildJsonObject {
                put(
                    "projects",
                    JsonArray(
                        listOf(
                            buildJsonObject {
                                put("id", JsonPrimitive("proj-bridge"))
                                put("hostId", JsonPrimitive("local"))
                                put("name", JsonPrimitive("PokemonFAN"))
                                put("position", JsonPrimitive(0))
                                put("deleted", JsonPrimitive(false))
                                put(
                                    "roots",
                                    JsonArray(
                                        listOf(
                                            buildJsonObject {
                                                put("rootPath", JsonPrimitive(bridgeWs))
                                                put("position", JsonPrimitive(0))
                                                put("isPrimary", JsonPrimitive(true))
                                            },
                                        ),
                                    ),
                                )
                            },
                            buildJsonObject {
                                put("id", JsonPrimitive("proj-android"))
                                put("hostId", JsonPrimitive("local"))
                                put("name", JsonPrimitive("android-native"))
                                put("position", JsonPrimitive(1))
                                put("deleted", JsonPrimitive(false))
                                put(
                                    "roots",
                                    JsonArray(
                                        listOf(
                                            buildJsonObject {
                                                put("rootPath", JsonPrimitive(androidWs))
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
                                put("taskId", JsonPrimitive(taskId))
                                put("projectId", JsonPrimitive("proj-android"))
                                put("title", JsonPrimitive("Android task"))
                                put("status", JsonPrimitive("idle"))
                                put("workspacePath", JsonPrimitive(androidWs))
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

        val log = ZLog(minLevel = ZLog.LogLevel.DEBUG, sink = {})
        val vault = CredentialVault(InMemoryCredentialStore(), IdentityKeyWrap(), log)
        vault.sealAccount(
            endpointOrigin = m.httpOrigin,
            provider = "zai",
            userId = "mock-user-1",
            displayName = "Ernest",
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
        val convRepo = FakeConversationRepository()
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
            conversationRepo = convRepo,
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
        val convPort = DefaultConversationPort(
            hub = hub,
            conversationRepo = convRepo,
            vault = vault,
            attachmentCacheDir = File(System.getProperty("java.io.tmpdir"), "vc58-att-cache"),
        )
        try {
            hub.start()
            withTimeout(20_000) { hub.phase.first { it == ConnectionPhase.CONNECTED } }
            val task = withTimeout(10_000) { tasksRepo.snapshot.first { it.any { t -> t.taskId == taskId } } }
                .first { it.taskId == taskId }

            hub.openConversation(task)
            withTimeout(10_000) { convRepo.observeRows(com.zcode.android.domain.ids.SessionId(taskId)).first { it.isNotEmpty() } }

            // 1. Load earlier messages MUST succeed with androidWs (not bridgeWs)
            val older = convPort.loadOlder(taskId, beforeRowId = 100L)
            assertNull("loadOlder must not fail with session-lineage-invalid: ${older.error}", older.error)
            assertTrue("loadOlder should return older rows", older.rowsAdded > 0)

            // 2. Session-scoped reads MUST all succeed with androidWs
            assertNotNull("workflowRuns must succeed", convPort.fetchWorkflowRuns(taskId))
            assertNotNull("plans must succeed", convPort.fetchPlans(taskId))
            assertNotNull("backgroundBashOutput must succeed", convPort.fetchBackgroundWorkOutput(taskId, "work-1"))
            assertEquals(
                com.zcode.android.features.conversation.port.ConversationPort.SendOutcome.ACCEPTED,
                convPort.setThoughtLevel(taskId, "high"),
            )
            assertNotNull(
                "taskTokenUsage must succeed",
                hub.agentFacade().taskTokenUsage(taskId, androidWs, null),
            )

            // 3. Abrupt reconnect MUST preserve androidWs for the open conversation
            m.script.observedSessionWorkspaceCalls.clear()
            transport.abortConnectionForTest()
            withTimeout(20_000) { hub.phase.first { it != ConnectionPhase.CONNECTED } }
            withTimeout(20_000) { hub.phase.first { it == ConnectionPhase.CONNECTED } }

            val resubCalls = m.script.observedSessionWorkspaceCalls
                .filter { it.first == "subscribeConversationV4" && it.second == taskId }
            assertTrue("expected reconnect subscribeConversationV4 for $taskId", resubCalls.isNotEmpty())
            assertTrue(
                "every reconnect subscribeConversationV4 must target $androidWs; got $resubCalls",
                resubCalls.all { it.third == androidWs },
            )
        } finally {
            runCatching { hub.onUnpaired() }
        }
    }
}
