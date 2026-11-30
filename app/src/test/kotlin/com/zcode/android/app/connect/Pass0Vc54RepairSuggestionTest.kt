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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * F-VC54-A (field 2026-11-29, S918B on vc54): the DEAD-CREDENTIAL WEDGE. The desktop
 * re-registers its relay session whenever ZCode.app restarts or refreshes its QR; any
 * credential sealed from an older QR is then rejected by the RELAY itself with
 * AUTH_FAILED before the desktop is ever contacted (the desktop log shows nothing —
 * there is nothing to log). The vc54 cold start lands FAILED with a bare
 * "Connection failed" line, records NO error, and offers no re-pair affordance: the
 * connection center's only action is "Retry connection" (which re-runs the same
 * handshake with the same rejected credential and can never succeed), the existing
 * Re-pair strip is gated to DEGRADED+desktop-disconnected+old-seal (never this state),
 * and the only unpair control is buried at the very bottom of Settings.
 *
 * The contract this pin holds (the fix): a relay-AUTH-rejected credential must be
 * RECORDED (the Connection center can name it) and suggestRepair must fire REGARDLESS
 * of the seal age and the DEGRADED/FAILED phase — re-pairing is the only remedy, the
 * relay itself says so. The DESKTOP_APPROVAL_TIMEOUT class is explicitly excluded
 * (the link was accepted; the desktop was merely not attached — its own copy already
 * directs the user, unpairing there would be wrong).
 */
class Pass0Vc54RepairSuggestionTest {

    private val knownPassHash = Base64.getEncoder().encodeToString(ByteArray(32) { 7 })
    private val knownSid = "d_Phase6SyntheticSid1"

    /** The relay-rejected pairing: a vault sealed for a sid the desktop does not know. */
    @Test
    fun `F-VC54-A - relay-rejected credential is RECORDED and suggests repair (any seal age, FAILED phase)`() = runBlocking {
        val mock = MockZCode(passHash = knownPassHash, expectedSid = knownSid)
        mock.start()
        val strangerSid = "d_StrangerSid00000001"
        val vault = CredentialVault(InMemoryCredentialStore(), IdentityKeyWrap(), ZLog(sink = {}))
        vault.seal(
            PairingLink(
                endpointOrigin = mock.url.removeSuffix("/ws").replaceFirst("ws://", "http://"),
                route = "/remote/v4",
                deviceSid = strangerSid, // the relay answers AUTH_FAILED: unknown device
                passHash = knownPassHash,
                issuedAtMs = System.currentTimeMillis(),
                deviceMid = "mock-desktop-mid",
                desktopName = "StaleBook",
                appVersion = "3.14.3",
            ),
        )
        val hub = ConnectionHub(
            transport = RelayTransport(wsFactory = com.zcode.android.core.transport.OkHttpWsFactory(), log = ZLog(sink = {})),
            directTransport = testDirectTransport(),
            preferences = FakePreferencesRepository(),
            vault = vault,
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
            withTimeout(40_000) { hub.phase.first { it == ConnectionPhase.FAILED } }

            assertTrue(
                "the relay rejection must be RECORDED (pre-fix the user saw a bare 'Connection failed' with no error surface)",
                hub.lastError.value != null &&
                    hub.lastError.value?.category == com.zcode.android.core.common.error.ErrorCategory.AUTH,
            )
            assertTrue(
                "a relay-rejected credential MUST suggest repair regardless of seal age and phase",
                hub.suggestRepair.value,
            )
            assertTrue(
                "the rejected credential must be the re-pair class",
                hub.lastError.value?.autoRecovery == com.zcode.android.core.common.error.RecoveryAction.RE_PAIR,
            )
        } finally {
            runCatching { runBlocking { hub.onUnpaired() } }
        }
    }

    /**
     * The exclusion arm: the desktop-approval TIMEOUT is AUTH-category but the link
     * itself was ACCEPTED — the remedy is the timeout copy (fresh QR once the desktop
     * is attached), never an unpair. The machine reaching FAILED with that error must
     * NOT suggest repair. (Drives the same real transport against the mock's pending
     * arm: initialPairStatus="pending" = auth_ack carries "pending" and never flips.)
     */
    @Test
    fun `F-VC54-A - the desktop-approval timeout does NOT suggest repair`() = runBlocking {
        val mock = MockZCode(passHash = knownPassHash, expectedSid = knownSid)
        mock.start()
        mock.script.initialPairStatus = "pending" // the desktop holds the (re)pairing unapproved
        val vault = CredentialVault(InMemoryCredentialStore(), IdentityKeyWrap(), ZLog(sink = {}))
        vault.seal(
            PairingLink(
                endpointOrigin = mock.url.removeSuffix("/ws").replaceFirst("ws://", "http://"),
                route = "/remote/v4",
                deviceSid = knownSid,
                passHash = knownPassHash,
                issuedAtMs = System.currentTimeMillis(),
                deviceMid = "mock-desktop-mid",
                desktopName = "PendingBook",
                appVersion = "3.14.3",
            ),
        )
        val hub = ConnectionHub(
            transport = RelayTransport(
                wsFactory = com.zcode.android.core.transport.OkHttpWsFactory(),
                log = ZLog(sink = {}),
                // A short approval wait: the cold start exhausts it in seconds.
                config = RelayTransport.Config(pairStatusWaitMs = 4_000),
            ),
            directTransport = testDirectTransport(),
            preferences = FakePreferencesRepository(),
            vault = vault,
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
            // The approval wait (60 s) exhausts inside establish() on the cold start.
            withTimeout(90_000) { hub.phase.first { it == ConnectionPhase.FAILED } }
            assertTrue(
                "the approval timeout must NOT suggest repair (its own copy directs the user; unpairing would be wrong)",
                !hub.suggestRepair.value,
            )
        } finally {
            runCatching { runBlocking { hub.onUnpaired() } }
        }
    }

    /**
     * F-VC54-A: the pure rule, table-pinned (the fix seam; every row is a recorded
     * receipt class). CONNECTED never suggests; the relay-rejected classes
     * (relay AUTH_FAILED / ws 4011 / ws 4013 / relay WRONG_PARAM — all carry
     * autoRecovery=RE_PAIR post-fix) suggest at ANY phase and ANY seal age; the
     * desktop-approval TIMEOUT is the excluded AUTH class; the round-4
     * desktop-disconnected shape keeps its DEGRADED + stale-seal gate.
     */
    @Test
    fun `F-VC54-A - the repair rule table`() {
        fun err(
            category: com.zcode.android.core.common.error.ErrorCategory,
            diagnostic: String,
            key: com.zcode.android.core.common.error.UserMessageKey? = null,
            recovery: com.zcode.android.core.common.error.RecoveryAction? =
                com.zcode.android.core.common.error.RecoveryAction.RECONNECT,
        ) = com.zcode.android.core.common.error.AppError(
            category = category,
            userMessage = "x",
            messageKey = key,
            developerDiagnostic = diagnostic,
            retryable = com.zcode.android.core.common.error.AppError.Retryable.NO,
            recoverable = true,
            autoRecovery = recovery,
        )
        val relayAuth = err(
            com.zcode.android.core.common.error.ErrorCategory.AUTH,
            "relay AUTH_FAILED",
            com.zcode.android.core.common.error.UserMessageKey.PAIRING_EXPIRED,
            com.zcode.android.core.common.error.RecoveryAction.RE_PAIR,
        )
        val approvalTimeout = err(
            com.zcode.android.core.common.error.ErrorCategory.AUTH,
            "pair status stayed pending",
            com.zcode.android.core.common.error.UserMessageKey.DESKTOP_APPROVAL_TIMEOUT,
            com.zcode.android.core.common.error.RecoveryAction.RE_PAIR,
        )
        val wrongParam = err(
            com.zcode.android.core.common.error.ErrorCategory.AUTH,
            "relay WRONG_PARAM — client-constructed request rejected",
            com.zcode.android.core.common.error.UserMessageKey.DESKTOP_REJECTED_PAIRING,
            com.zcode.android.core.common.error.RecoveryAction.RE_PAIR,
        )
        val desktopGone = err(
            com.zcode.android.core.common.error.ErrorCategory.TRANSPORT,
            "workspace-bridge-error: desktop-disconnected",
        )
        assertTrue("relay AUTH_FAILED at FAILED suggests (any seal age)", repairSuggested(ConnectionPhase.FAILED, relayAuth, "now".length.toLong().let { System.currentTimeMillis() }, System.currentTimeMillis()))
        assertTrue("relay AUTH_FAILED at DEGRADED suggests", repairSuggested(ConnectionPhase.DEGRADED, relayAuth, null, System.currentTimeMillis()))
        assertTrue("relay AUTH_FAILED with a FRESH seal still suggests (the relay said no)", repairSuggested(ConnectionPhase.FAILED, relayAuth, System.currentTimeMillis(), System.currentTimeMillis()))
        assertTrue("WRONG_PARAM suggests (the desktop rejected the pairing)", repairSuggested(ConnectionPhase.FAILED, wrongParam, null, System.currentTimeMillis()))
        assertTrue("CONNECTED never suggests", !repairSuggested(ConnectionPhase.CONNECTED, relayAuth, null, System.currentTimeMillis()))
        assertTrue("the approval timeout does NOT suggest (the link was accepted)", !repairSuggested(ConnectionPhase.FAILED, approvalTimeout, null, System.currentTimeMillis()))
        assertTrue("desktop-disconnected + DEGRADED + stale seal suggests (round-4 contract)", repairSuggested(ConnectionPhase.DEGRADED, desktopGone, System.currentTimeMillis() - 11 * 60_000, System.currentTimeMillis()))
        assertTrue("desktop-disconnected + DEGRADED + FRESH seal does NOT (fresh keeps Retry)", !repairSuggested(ConnectionPhase.DEGRADED, desktopGone, System.currentTimeMillis(), System.currentTimeMillis()))
        assertTrue("no error never suggests", !repairSuggested(ConnectionPhase.FAILED, null, null, System.currentTimeMillis()))
    }
}
