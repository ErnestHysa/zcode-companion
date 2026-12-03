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
import com.zcode.android.domain.model.ConversationRow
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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64

/**
 * F-VC59-A regression pins (the vc59 field round: EVERY in-chat photo preview died with
 * "couldn't load, retry" while the agent itself answered fine — Desktop 3.18.1's
 * `conversationAttachmentReadV4`/`StatV4` schemas REQUIRE `target` + `attachmentIndex`,
 * and the phone sent neither).
 *
 *  1. Against strict Desktop 3.18.1 (`strictDesktop3181` enforcing the J2/X2 schemas),
 *     an upload → preview round-trip carries `target {rowId, entityId}` + `attachmentIndex`
 *     on the wire and returns the bytes.
 *  2. A malformed target (negative rowId) answers the EXACT Zod fault from the field
 *     diagnostics — proving the gate bites.
 *  3. The row decoder stamps each attachment with its position (`attachmentIndex`).
 */
class Pass0Vc59AttachmentTargetTest {

    private val passHash = Base64.getEncoder().encodeToString(ByteArray(32) { 60 })
    private val sid = "d_Vc59AttachSid0001"
    private var mock: MockZCode? = null

    @After
    fun tearDown() {
        mock?.stop()
    }

    @Test
    fun `F-VC59-A - attachment preview carries target plus attachmentIndex on the wire`() = runBlocking {
        val wsPath = "/Users/ernest/.zcode/workspace/55fce75f-33e2-4ae1-83ac-5a22ec3ddb12"
        val taskId = "sess_vc59_attach_1"
        val rowId = 42L
        val entityId = "row-entity-42"

        val m = MockZCode(passHash = passHash, expectedSid = sid).apply {
            script.strictDesktop3181 = true
            script.sessionWorkspaceByTaskId[taskId] = wsPath
            script.snapshotRowCount = 10
            script.snapshotRowIdBase = 1L
            script.projectTree = buildJsonObject {
                put("projects", JsonArray(emptyList()))
                put("tasks", JsonArray(emptyList()))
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
        val transport = RelayTransport(
            wsFactory = OkHttpWsFactory(),
            log = log,
            reconnectPolicyOverride = ReconnectPolicy(baseDelayMs = 80, maxDelayMs = 200, budgetMs = 20_000),
        )
        val hub = ConnectionHub(
            transport = transport,
            directTransport = testDirectTransport(),
            vault = vault,
            taskRepo = FakeTaskRepository(),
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
        val conversationRepo = FakeConversationRepository()
        val convPort = DefaultConversationPort(
            hub = hub,
            conversationRepo = conversationRepo,
            vault = vault,
            attachmentCacheDir = File(System.getProperty("java.io.tmpdir"), "vc59-att-cache"),
        )
        try {
            hub.start()
            withTimeout(20_000) { hub.phase.first { it == ConnectionPhase.CONNECTED } }

            // 1. Upload a small PNG through the FULL transaction (begin→chunks→commit) —
            //    the committed ref is what a real conversation's chip previews.
            val png = byteArrayOf(
                0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(),
                0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4, 5, 6, 7, 8,
            )
            val upload = convPort.uploadAttachment(
                taskId, "photo.png", "image/png", png,
                uploadId = "vc59-up-1",
                onProgress = { _, _ -> },
            )
            assertTrue("upload failed: $upload", upload is com.zcode.android.features.conversation.port.ConversationPort.UploadResult.Committed)
            val ref = (upload as com.zcode.android.features.conversation.port.ConversationPort.UploadResult.Committed).ref

            // 2. Preview THROUGH the new target path — strict mock enforces J2.
            // VC61-L1: the read waits for the conversation anchor — seed it (a real
            // session has it from the post-subscribe snapshot).
            conversationRepo.seedEpoch(taskId, "vc59-epoch-1")
            val bytes = convPort.fetchAttachmentPreview(taskId, ref, rowId, entityId, attachmentIndex = 0)
            assertNotNull("preview returned null under strict target schema!", bytes)
            assertEquals(png.size, bytes!!.size)

            val calls = synchronized(m.script.observedAttachmentTargetCalls) { m.script.observedAttachmentTargetCalls.toList() }
            val read = calls.firstOrNull { it["ref"]?.toString() == "\"$ref\"" }
            assertNotNull("no conversationAttachmentRead/Stat observed", read)
            val target = read!!["target"] as? kotlinx.serialization.json.JsonObject
            assertNotNull("wire call missing target", target)
            assertEquals(rowId.toString(), (target!!["rowId"] as JsonPrimitive).content)
            assertEquals(entityId, (target["entityId"] as JsonPrimitive).content)
            assertEquals("0", (read["attachmentIndex"] as JsonPrimitive).content)

            // 3. The gate BITES: a malformed target answers the exact Zod fault.
            val fault = runCatching {
                transport.conversationAttachmentRead(taskId, ref, 0, 512, targetRowId = -1, targetEntityId = "e", attachmentIndex = 0)
            }.exceptionOrNull()
            assertNotNull("malformed target must be refused under strict 3.18.1", fault)
            assertTrue(
                "unexpected fault: ${fault?.message}",
                fault!!.message.orEmpty().contains("invalid_type") && fault.message.orEmpty().contains("target"),
            )

            // 4. The row decoder stamps each attachment with its list position.
            val raw = buildJsonObject {
                put("rowId", JsonPrimitive(7L))
                put("turnId", JsonPrimitive("t7"))
                put("kind", JsonPrimitive("userInput"))
                put("text", JsonPrimitive("look"))
                put("origin", JsonPrimitive("user"))
                put("createdAt", JsonPrimitive(1_796_153_000_000.0))
                put("createdAtSeq", JsonPrimitive(7L))
                put(
                    "attachments",
                    JsonArray(
                        listOf(
                            buildJsonObject {
                                put("ref", JsonPrimitive("a1"))
                                put("fileName", JsonPrimitive("one.png"))
                                put("mime", JsonPrimitive("image/png"))
                                put("bytes", JsonPrimitive(10L))
                            },
                            buildJsonObject {
                                put("ref", JsonPrimitive("a2"))
                                put("fileName", JsonPrimitive("two.png"))
                                put("mime", JsonPrimitive("image/png"))
                                put("bytes", JsonPrimitive(20L))
                            },
                        ),
                    ),
                )
            }
            val decoded = com.zcode.android.domain.model.ConversationRow.Decoder.decode(raw) as ConversationRow.UserInput
            assertEquals(0, decoded.attachments[0].attachmentIndex)
            assertEquals(1, decoded.attachments[1].attachmentIndex)
        } finally {
            runCatching { hub.onUnpaired() }
        }
    }
}
