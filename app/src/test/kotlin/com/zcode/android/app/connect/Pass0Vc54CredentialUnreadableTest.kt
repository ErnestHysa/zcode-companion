package com.zcode.android.app.connect

import com.zcode.android.core.common.error.UserMessageKey
import com.zcode.android.core.common.log.ZLog
import com.zcode.android.core.security.pairing.PairingLink
import com.zcode.android.core.security.vault.CredentialVault
import com.zcode.android.core.security.vault.MasterKeyWrap
import com.zcode.android.core.transport.ConnectionStateMachine
import com.zcode.android.core.transport.RelayTransport
import com.zcode.android.domain.state.ConnectionPhase
import com.zcode.android.tools.mockzcode.MockZCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * F-VC54-C (field 2026-11-29, vc54): a paired device whose keystore/master key was
 * wiped (a restore, OEM key loss) still reads METADATA (plain JSON in the store) but
 * NOT the secret (the keyset can no longer be unwrapped). Pre-fix the cold start set
 * FAILED with NO recorded error — the bare "Connection failed" forever, the repair
 * suggestion starved, and the only trace was one log line. Contract: the hub lands
 * FAILED with the typed CREDENTIAL_UNREADABLE error (autoRecovery RE_PAIR → the
 * F-VC54-A repair affordances light up).
 */
class Pass0Vc54CredentialUnreadableTest {

    private val passHash = Base64.getEncoder().encodeToString(ByteArray(32) { 7 })
    private val sid = "d_Phase6SyntheticSid1"

    private fun link() = PairingLink(
        endpointOrigin = "http://localhost", // rewritten to the mock origin below
        route = "/remote/v4",
        deviceSid = sid,
        passHash = passHash,
        issuedAtMs = System.currentTimeMillis(),
        deviceMid = "mock-desktop-mid",
        desktopName = "KeylessBook",
        appVersion = "3.14.3",
    )

    @Test
    fun `F-VC54-C - an unreadable secret records the typed error and lands FAILED`() = runBlocking {
        val mock = MockZCode(passHash = passHash, expectedSid = sid)
        mock.start()

        /** The wiped-keystore platform: every key-store op throws / unwraps to null. */
        class BrokenWrap : MasterKeyWrap {
            override fun wrap(plain: ByteArray): ByteArray =
                throw java.security.KeyStoreException("AndroidKeyStore missing master key")
            override fun unwrap(wrapped: ByteArray): ByteArray? = null
            override fun wipe(): Boolean = true
        }

        // One store; a HEALTHY wrap writes the field-shaped blobs (metadata + keyset +
        // sealed secret), then the hub reads them through the BROKEN wrap.
        val store = InMemoryCredentialStore()
        val healthy = CredentialVault(store, IdentityKeyWrap(), ZLog(sink = {}))
        healthy.seal(link().copy(endpointOrigin = mock.url.removeSuffix("/ws").replaceFirst("ws://", "http://")))
        val broken = CredentialVault(store, BrokenWrap(), ZLog(sink = {}))
        assertNotNull("sanity: the metadata survives the key loss (plain JSON)", broken.loadMetadata())
        assertNull("sanity: the secret is unreadable through the broken wrap", broken.loadSigner())

        val hub = ConnectionHub(
            transport = RelayTransport(wsFactory = com.zcode.android.core.transport.OkHttpWsFactory(), log = ZLog(sink = {})),
            directTransport = testDirectTransport(),
            preferences = FakePreferencesRepository(),
            vault = broken,
            taskRepo = FakeTaskRepository(),
            conversationRepo = FakeConversationRepository(),
            journalRepo = FakeJournalRepository(),
            interactions = FakeInteractionRepository(),
            endpointRepo = FakeEndpointRepository(),
            outbox = InMemoryOutboxRepository(),
            drafts = InMemoryDraftRepository(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            log = ZLog(sink = {}),
        )
        try {
            hub.start()
            withTimeout(30_000) { hub.phase.first { it == ConnectionPhase.FAILED } }
            // The phase and the error are two sequential writes resumed on another
            // dispatcher — await the error flow instead of reading it race-y.
            val err = withTimeout(5_000) { hub.lastError.first { it != null } }
            assertNotNull("the unreadable-credential failure must be RECORDED (pre-fix: a bare Connection failed)", err)
            assertEquals("the typed CREDENTIAL_UNREADABLE key", UserMessageKey.CREDENTIAL_UNREADABLE, err?.messageKey)
            assertTrue("the repair affordances light up (RE_PAIR)", hub.suggestRepair.value)
        } finally {
            runCatching { runBlocking { hub.onUnpaired() } }
        }
    }

    private fun assertNull(message: String, value: Any?) {
        org.junit.Assert.assertNull(message, value)
    }
}
