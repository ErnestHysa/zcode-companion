package com.zcode.android.app

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.zcode.android.app.connect.BootstrapParser
import com.zcode.android.app.connect.ConnectionHub
import com.zcode.android.app.connect.DefaultBotsPort
import com.zcode.android.app.connect.DefaultFilesPort
import com.zcode.android.app.connect.DefaultMemoryPort
import com.zcode.android.app.connect.DefaultTasksPort
import com.zcode.android.app.connect.DefaultUsagePort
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
import com.zcode.android.app.notifications.NotificationActionReceiver
import com.zcode.android.core.common.log.ZLog
import com.zcode.android.core.notifications.LiveConnectionService
import com.zcode.android.core.notifications.NotificationActions
import com.zcode.android.core.security.pairing.PairingLink
import com.zcode.android.core.security.vault.CredentialVault
import com.zcode.android.core.security.vault.SealOutcome
import com.zcode.android.core.transport.CredentialSigner
import com.zcode.android.core.transport.EndpointDescriptor
import com.zcode.android.core.transport.EndpointKind
import com.zcode.android.core.transport.OkHttpWsFactory
import com.zcode.android.core.transport.RelayTransport
import com.zcode.android.data.session.Phase9Tools
import com.zcode.android.data.session.TaskServiceClient
import com.zcode.android.tools.mockzcode.MockZCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.Base64

/**
 * F-VC56 end-to-end Desktop 3.18.1 strict wire parity suite (field 2026-11-30, S23 Ultra):
 * exercises the REAL RelayTransport + ConnectionHub + Default*Ports + Phase9Tools against
 * MockZCode armed with `strictDesktop3181 = true` (omits `tasks[]` from bootstrap-response,
 * rejects `bots.list` and `zcode-agent.createScratchWorkspace` with `Method not found`,
 * requires `preferredProviderId` on `getCodingPlanUsageSnapshot`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class Pass0Vc56Desktop3181ParityTest {

    private val passHash = Base64.getEncoder().encodeToString(ByteArray(32) { 7 })
    private val sid = "d_vc56_strict_1"
    private var mock: MockZCode? = null
    private var transport: RelayTransport? = null
    private var scope: CoroutineScope? = null

    @After
    fun tearDown() {
        runBlocking { runCatching { transport?.close("test end") } }
        scope?.cancel()
        runCatching { mock?.stop() }
    }

    private fun buildStrict3181Harness(): Triple<ConnectionHub, MockZCode, CredentialVault> {
        val now = System.currentTimeMillis()
        val m = MockZCode(
            passHash = passHash,
            expectedSid = sid,
            workspace = MockZCode.MockWorkspace(
                workspaceKey = "/Users/ernest/.zcode/workspace/55fce75f-33e2-4ae1-83ac-5a22ec3ddb12",
                workspacePath = "/Users/ernest/.zcode/workspace/55fce75f-33e2-4ae1-83ac-5a22ec3ddb12",
                desktopAppVersion = "3.18.1",
            ),
        )
        m.script.strictDesktop3181 = true
        m.script.commandEffects = true
        m.script.projectTree = buildJsonObject {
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
                        buildJsonObject {
                            put("id", JsonPrimitive("proj-pragma"))
                            put("hostId", JsonPrimitive("local"))
                            put("name", JsonPrimitive("pragma"))
                            put("position", JsonPrimitive(1))
                            put("deleted", JsonPrimitive(false))
                            put(
                                "roots",
                                JsonArray(
                                    listOf(
                                        buildJsonObject {
                                            put("rootPath", JsonPrimitive("/Users/ernest/Desktop/pragma"))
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
                            put("taskId", JsonPrimitive("task-poke-1"))
                            put("workspacePath", JsonPrimitive("/Users/ernest/.zcode/workspace/55fce75f-33e2-4ae1-83ac-5a22ec3ddb12"))
                            put("title", JsonPrimitive("Build Pokedex"))
                            put("status", JsonPrimitive("completed"))
                            put("createdAt", JsonPrimitive(now - 300_000L))
                            put("updatedAt", JsonPrimitive(now - 10_000L))
                            put("pinned", JsonPrimitive(false))
                            put("archived", JsonPrimitive(false))
                            put("projectId", JsonPrimitive("55fce75f-33e2-4ae1-83ac-5a22ec3ddb12"))
                            put("hostId", JsonPrimitive("local"))
                        },
                        buildJsonObject {
                            put("taskId", JsonPrimitive("task-pragma-1"))
                            put("workspacePath", JsonPrimitive("/Users/ernest/Desktop/pragma"))
                            put("title", JsonPrimitive("Audit sandbox guard"))
                            put("status", JsonPrimitive("completed"))
                            put("createdAt", JsonPrimitive(now - 200_000L))
                            put("updatedAt", JsonPrimitive(now - 5_000L))
                            put("pinned", JsonPrimitive(true))
                            put("archived", JsonPrimitive(false))
                            put("projectId", JsonPrimitive("proj-pragma"))
                            put("hostId", JsonPrimitive("local"))
                        },
                        buildJsonObject {
                            put("taskId", JsonPrimitive("task-archived-1"))
                            put("workspacePath", JsonPrimitive("/Users/ernest/Desktop/pragma"))
                            put("title", JsonPrimitive("Old archived task"))
                            put("status", JsonPrimitive("completed"))
                            put("createdAt", JsonPrimitive(now - 900_000L))
                            put("updatedAt", JsonPrimitive(now - 800_000L))
                            put("pinned", JsonPrimitive(false))
                            put("archived", JsonPrimitive(true))
                            put("projectId", JsonPrimitive("proj-pragma"))
                            put("hostId", JsonPrimitive("local"))
                        },
                    ),
                ),
            )
        }
        m.script.botsList = buildJsonObject {
            put(
                "bots",
                JsonArray(
                    listOf(
                        buildJsonObject {
                            put("id", JsonPrimitive("bot-tg-1"))
                            put("name", JsonPrimitive("Ernest Telegram Bot"))
                            put("provider", JsonPrimitive("telegram"))
                            put("replyMode", JsonPrimitive("assistant_toolcalls_changes"))
                            put("enabled", JsonPrimitive(true))
                            put("allowedWorkspaces", JsonArray(listOf(JsonPrimitive("/Users/ernest/Desktop/pragma"))))
                        },
                    ),
                ),
            )
        }
        m.script.memoryWorkspaces = JsonArray(
            listOf(
                buildJsonObject {
                    put("id", JsonPrimitive("android-native-dd1ada1f8a909007"))
                    put("label", JsonPrimitive("android-native"))
                    put("updatedAt", JsonPrimitive(now))
                    put(
                        "files",
                        JsonArray(
                            listOf(
                                buildJsonObject {
                                    put("name", JsonPrimitive("MEMORY.md"))
                                    put("path", JsonPrimitive("/Users/ernest/.zcode/cli/memories/projects/android-native-dd1ada1f8a909007/memory/MEMORY.md"))
                                    put("kind", JsonPrimitive("index"))
                                    put("size", JsonPrimitive(42L))
                                    put("updatedAt", JsonPrimitive(now))
                                },
                            ),
                        ),
                    )
                },
            ),
        )
        m.script.memoryFiles["android-native-dd1ada1f8a909007/MEMORY.md"] = "# Project Memory\nVerified."
        m.script.codingPlanUsageSnapshot = buildJsonObject {
            put("range", JsonPrimitive("7d"))
            put("rangeStartDate", JsonPrimitive("2026-11-24"))
            put("rangeEndDate", JsonPrimitive("2026-11-30"))
            put(
                "modelUsage",
                buildJsonObject {
                    put("xTime", JsonArray(listOf(JsonPrimitive("11-29"), JsonPrimitive("11-30"))))
                    put(
                        "modelDataList",
                        JsonArray(
                            listOf(
                                buildJsonObject {
                                    put("modelName", JsonPrimitive("GLM-5.3-Flash"))
                                    put("tokensUsage", JsonArray(listOf(JsonPrimitive(1200), JsonPrimitive(3400))))
                                    put("totalTokens", JsonPrimitive(4600L))
                                },
                            ),
                        ),
                    )
                },
            )
        }
        m.script.modelSelection = buildJsonObject {
            put(
                "providers",
                JsonArray(
                    listOf(
                        buildJsonObject {
                            put("providerId", JsonPrimitive("account:zai-individual-coding-plan"))
                            put("providerName", JsonPrimitive("Z.ai"))
                            put(
                                "models",
                                JsonArray(
                                    listOf(
                                        buildJsonObject {
                                            put("modelId", JsonPrimitive("glm-5.3-flash"))
                                            put(
                                                "config",
                                                buildJsonObject {
                                                    put("enabled", JsonPrimitive(true))
                                                    put(
                                                        "optionSpecs",
                                                        buildJsonObject {
                                                            put(
                                                                "reasoningLevel",
                                                                buildJsonObject {
                                                                    put(
                                                                        "values",
                                                                        JsonArray(
                                                                            listOf("off", "low", "medium", "high", "max")
                                                                                .map { JsonPrimitive(it) },
                                                                        ),
                                                                    )
                                                                },
                                                            )
                                                        },
                                                    )
                                                },
                                            )
                                        },
                                    ),
                                ),
                            )
                        },
                    ),
                ),
            )
        }

        val url = m.start()
        mock = m
        val log = ZLog(sink = {})
        val vault = CredentialVault(InMemoryCredentialStore(), IdentityKeyWrap(), log)
        val sealed = vault.seal(
            PairingLink(
                endpointOrigin = "https://zcode.z.ai",
                deviceSid = sid,
                deviceMid = "mock-mid",
                desktopName = "Ernests-MacBook-Air.local",
                passHash = passHash,
                issuedAtMs = now,
                appVersion = "3.18.1",
                route = "/remote/v4",
            ),
        )
        assertTrue(sealed is SealOutcome.Created || sealed is SealOutcome.Rotated)

        val relay = RelayTransport(wsFactory = OkHttpWsFactory(), log = log)
        transport = relay
        val sc = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        scope = sc

        val taskRepo = FakeTaskRepository()
        val hub = ConnectionHub(
            transport = relay,
            directTransport = testDirectTransport(),
            vault = vault,
            taskRepo = taskRepo,
            conversationRepo = FakeConversationRepository(),
            journalRepo = FakeJournalRepository(),
            interactions = FakeInteractionRepository(),
            endpointRepo = FakeEndpointRepository(),
            preferences = FakePreferencesRepository(),
            outbox = InMemoryOutboxRepository(),
            drafts = InMemoryDraftRepository(),
            scope = sc,
            log = log,
        )

        runBlocking {
            withTimeout(30_000) {
                relay.connect(
                    EndpointDescriptor(
                        id = vault.loadMetadata()!!.endpointId,
                        kind = EndpointKind.RELAY_ZAI,
                        displayName = "Ernests-MacBook-Air.local",
                        wsUrl = url,
                        deviceSid = sid,
                        deviceMid = "mock-mid",
                        desktopAppVersion = "3.18.1",
                    ),
                    CredentialSigner { nonce, role, s -> MockZCode.hmacProof(passHash, nonce, role, s) },
                )
                hub.onPairingCompleted()
                hub.refreshTasks()
            }
        }
        return Triple(hub, m, vault)
    }

    @Test
    fun `F-VC56-A - Desktop 3_18_1 tasks-less bootstrap hydrates all projects and human names from project_readTree`() {
        val (hub, _, vault) = buildStrict3181Harness()
        val tasks = runBlocking { hub.currentTasks() }
        // Archived task excluded; both active tasks across both projects loaded!
        assertEquals(2, tasks.size)
        val poke = tasks.first { it.taskId == "task-poke-1" }
        val pragma = tasks.first { it.taskId == "task-pragma-1" }
        assertEquals("PokemonFAN", poke.workspaceLabel)
        assertEquals("pragma", pragma.workspaceLabel)
        assertTrue(pragma.pinned)

        // Workspaces menu shows real project name "PokemonFAN" (not raw UUID) + projectId!
        val workspaces = hub.workspaces.value
        val pokeWs = workspaces.firstOrNull { it.path?.endsWith("55fce75f-33e2-4ae1-83ac-5a22ec3ddb12") == true }
        assertNotNull(pokeWs)
        assertEquals("PokemonFAN", pokeWs!!.label)
        assertEquals("55fce75f-33e2-4ae1-83ac-5a22ec3ddb12", pokeWs.projectId)

        // Unowned draft/UUID workspaces humanize cleanly.
        assertEquals(
            "Quick chat",
            BootstrapParser.humanizeWorkspaceLabel(
                "draft-9c91bbd9-6175-449e-8d18-2f29f4e5891a",
                "/Users/ernest/.zcode/workspace/draft-9c91bbd9-6175-449e-8d18-2f29f4e5891a",
                "/Users/ernest/.zcode/workspace/draft-9c91bbd9-6175-449e-8d18-2f29f4e5891a",
            ),
        )
        assertEquals(
            "Scratch workspace",
            BootstrapParser.humanizeWorkspaceLabel(
                "55fce75f-33e2-4ae1-83ac-5a22ec3ddb12",
                "/Users/ernest/.zcode/workspace/55fce75f-33e2-4ae1-83ac-5a22ec3ddb12",
                "/Users/ernest/.zcode/workspace/55fce75f-33e2-4ae1-83ac-5a22ec3ddb12",
            ),
        )
        assertNotNull(vault.loadMetadata())
    }

    @Test
    fun `F-VC56-B and C - file createScratchWorkspace + project saveProject + createSession with reasoningLevel and projectId`() {
        val (hub, m, vault) = buildStrict3181Harness()
        val tasksPort = DefaultTasksPort(hub, vault, hub.taskStore())

        // 1. Model options decode Desktop 3.18.1 reasoningLevel.values.
        val providers = runBlocking { Phase9Tools(hub.activeTransport()).modelOptions() }
        val flash = providers.flatMap { it.models }.first { it.id == "glm-5.3-flash" }
        assertEquals(listOf("off", "low", "medium", "high", "max"), flash.reasoningLevels)

        // 2. Scratch workspace uses `file.createScratchWorkspace` (not `zcode-agent`) + `project.saveProject`.
        val scratchPath = runBlocking { tasksPort.createScratchWorkspace("zcodetests") }
        assertNotNull("file.createScratchWorkspace must succeed under strictDesktop3181", scratchPath)
        assertEquals(listOf("zcodetests"), m.script.scratchWorkspacesCreated.toList())
        assertEquals(1, m.script.savedProjects.size)
        val savedProjId = (m.script.savedProjects.first()["id"] as JsonPrimitive).content

        // 3. Creating task sends top-level projectId + offPeakToolEnabled + modelSelection.options.reasoningLevel.
        val sessionId = runBlocking {
            tasksPort.createTaskReturningId(
                workspaceKey = scratchPath!!,
                firstText = "Verify Desktop 3.18.1 task creation",
                provider = "account:zai-individual-coding-plan",
                model = "glm-5.3-flash",
                thought = "high",
            )
        }
        assertNotNull(sessionId)
        assertTrue(sessionId!!.isNotBlank())

        val cmdArg = m.lastV4CallParamsForTest("sendConversationCommandV4")!!
        assertEquals(savedProjId, (cmdArg["projectId"] as? JsonPrimitive)?.content)
        val env = cmdArg["envelope"] as JsonObject
        val payload = env["payload"] as JsonObject
        assertEquals("true", (payload["offPeakToolEnabled"] as? JsonPrimitive)?.content)
        val firstInputSel = (payload["firstInput"] as JsonObject)["modelSelection"] as JsonObject
        assertEquals("glm-5.3-flash", (firstInputSel["modelId"] as JsonPrimitive).content)
        assertEquals("high", ((firstInputSel["options"] as JsonObject)["reasoningLevel"] as JsonPrimitive).content)
        val cfg = payload["config"] as JsonObject
        assertEquals("high", (cfg["thought"] as JsonPrimitive).content)
        assertNull("offPeakToolEnabled belongs at top level, not inside config", cfg["offPeakToolEnabled"])
    }

    @Test
    fun `F-VC56-D - Bots listBots, Memory channel + HOME fallback, CodingPlanUsage preferredProviderId, and Feedback arr wrap`() {
        val (hub, m, _) = buildStrict3181Harness()

        // 1. Bots: calls bots.listBots and decodes 3.18.1 BotConfig shape.
        val botsRes = runBlocking { DefaultBotsPort(hub).bots() }
        assertNull("bots.listBots must not error under strictDesktop3181: ${botsRes.error}", botsRes.error)
        val bots = botsRes.bots!!
        assertEquals(1, bots.size)
        assertEquals("bot-tg-1", bots.first().botId)
        assertEquals("Ernest Telegram Bot", bots.first().displayName)
        assertEquals("telegram", bots.first().provider)
        assertEquals("assistant_toolcalls_changes", bots.first().mode)
        assertEquals("/Users/ernest/Desktop/pragma", bots.first().workspacePath)

        // 2. Memory: calls memory.listProjectMemories + memory.readProjectMemoryFile.
        val filesPort = DefaultFilesPort(hub, File.createTempFile("zcode-mem", "").apply { delete(); mkdirs() })
        val memPort = DefaultMemoryPort(hub, filesPort)
        val snap = runBlocking { memPort.snapshot() }
        assertNull("memory channel snapshot must not error: ${snap.error}", snap.error)
        assertEquals(1, snap.workspaces!!.size)
        assertEquals("android-native", snap.workspaces!!.first().label)
        val memFile = snap.workspaces!!.first().files.first()
        val page = runBlocking { memPort.readText(memFile.path) }
        assertNull(page.error)
        assertEquals("# Project Memory\nVerified.", page.content)

        // Legacy $HOME derivation fallback never yields ~/.zcode/workspace!
        assertEquals(
            "/Users/ernest",
            DefaultMemoryPort.deriveHomeDirectory("/Users/ernest/.zcode/workspace/55fce75f-33e2-4ae1-83ac-5a22ec3ddb12"),
        )
        assertEquals(
            "/Users/ernest",
            DefaultMemoryPort.deriveHomeDirectory("/Users/ernest/Desktop/DEVPROJECTS/zcode/android-native"),
        )

        // 3. Coding Plan Usage: passes preferredProviderId so strictDesktop3181 succeeds (no no_bigmodel_api_key).
        val planUsage = runBlocking { DefaultUsagePort(hub).codingPlanUsage("7d", "UTC") }
        assertNotNull("codingPlanUsage must pass preferredProviderId under strictDesktop3181", planUsage)
        assertEquals(1, planUsage!!.models.size)
        assertEquals("GLM-5.3-Flash", planUsage.models.first().modelName)
        assertTrue(
            m.script.usageStatsCalls.any { (method, _, params) ->
                method == "getCodingPlanUsageSnapshot" &&
                    (params["preferredProviderId"] as? JsonPrimitive)?.content == "account:zai-individual-coding-plan"
            },
        )

        // 4. Feedback create/list round-trip with ProxyChannel array-wrapped args.
        val fbCreate = runBlocking { TaskServiceClient(hub.activeTransport()).feedbackCreate("bug", "test body", null, "test", "en-US") }
        assertNotNull(fbCreate)
        val fbList = runBlocking { TaskServiceClient(hub.activeTransport()).feedbackList() }
        assertNotNull(fbList)
    }

    @Test
    fun `F-VC56-E - NotificationActionReceiver stops LiveConnectionService even while device is locked`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val receiver = NotificationActionReceiver(deviceLocked = { true })
        receiver.onReceive(
            app,
            Intent(NotificationActions.ACTION_STOP_LIVE_CONNECTION).setPackage(app.packageName),
        )
        val stopped = shadowOf(app).nextStoppedService
        assertNotNull("STOP_LIVE_CONNECTION broadcast must call stopService on LiveConnectionService", stopped)
        assertEquals(LiveConnectionService::class.java.name, stopped.component?.className)
    }
}
