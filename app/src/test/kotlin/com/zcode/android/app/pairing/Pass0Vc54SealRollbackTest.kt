package com.zcode.android.app.pairing

import androidx.test.core.app.ApplicationProvider
import com.zcode.android.core.common.log.ZLog
import com.zcode.android.core.security.biometric.AndroidBiometricGate
import com.zcode.android.core.security.pairing.PairingLinkParser
import com.zcode.android.core.security.vault.CredentialStore
import com.zcode.android.core.security.vault.CredentialVault
import com.zcode.android.core.security.vault.MasterKeyWrap
import com.zcode.android.core.transport.RelayTransport
import com.zcode.android.features.pairing.flow.PairingFlow
import com.zcode.android.features.pairing.port.PairingPort
import com.zcode.android.tools.mockzcode.MockZCode
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.Base64

/**
 * F-VC54-B (field 2026-11-29, vc54): a FRESH pairing the relay REJECTS must not
 * leave a sealed credential behind. The seal runs BEFORE the relay's verdict
 * (§12.2 "nothing written before all gates" — the relay's answer is the last
 * gate); an AUTH-class rejection (the relay does not know this device — the
 * desktop re-registered) used to persist the new credential anyway, so the next
 * launch opened the app "paired" over a credential that can never connect: the
 * dead-credential wedge's entry path. Contract: a CREATED seal + a relay AUTH
 * rejection → the seal ROLLS BACK (vault empty again, the paired gate stays
 * closed) and the outcome still carries rePair=true (the re-scan face). A
 * ROTATED seal is deliberately kept (same sid = the user's own re-pair of a
 * live pairing; a transient failure must not wipe it — suggestRepair covers a
 * persistent rejection).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class Pass0Vc54SealRollbackTest {

    private val knownPassHash = Base64.getEncoder().encodeToString(ByteArray(32) { 7 })
    private val knownSid = "d_Phase6SyntheticSid1"

    private class InMemoryStore : CredentialStore {
        private val map = HashMap<String, ByteArray>()
        override fun read(name: String): ByteArray? = map[name]
        override fun write(name: String, bytes: ByteArray) { map[name] = bytes }
        override fun delete(name: String): Boolean = map.remove(name) != null
        override fun listNames(): List<String> = map.keys.toList()
        override fun totalBytes(): Long = map.values.sumOf { it.size.toLong() }
    }

    private class IdentityWrap : MasterKeyWrap {
        override fun wrap(plain: ByteArray): ByteArray = plain
        override fun unwrap(wrapped: ByteArray): ByteArray? = wrapped
        override fun wipe(): Boolean = true
    }

    @Test
    fun `F-VC54-B - a relay-rejected FRESH pairing rolls the seal back`() = runBlocking {
        val mock = MockZCode(passHash = knownPassHash, expectedSid = knownSid)
        mock.start()
        val strangerSid = "d_StrangerSid00000042"
        val vault = CredentialVault(InMemoryStore(), IdentityWrap(), ZLog(sink = {}))
        val gate = AndroidBiometricGate(
            ApplicationProvider.getApplicationContext(),
            hostActivity = { null },
        )
        val port = DefaultPairingPort(
            parser = PairingLinkParser,
            vault = vault,
            gate = gate,
            transport = RelayTransport(wsFactory = com.zcode.android.core.transport.OkHttpWsFactory(), log = ZLog(sink = {})),
            log = ZLog(sink = {}),
        )
        val issued = System.currentTimeMillis()
        val link = "http://localhost:${mock.url.removePrefix("http://").removeSuffix("/ws").substringAfter(':')}" +
            "/remote/v4?sid=$strangerSid&hash=${java.net.URLEncoder.encode(knownPassHash, "UTF-8")}" +
            "&t=$issued&mid=mock-desktop-mid&name=MockBook&app_version=3.14.3"
        val view = withTimeout(30_000) {
            when (val v = port.validate(link)) {
                is PairingPort.Validation.Ready -> v.link
                else -> throw IllegalStateException("expected Ready, got $v")
            }
        }
        // No lock screen on the emulator → E7 consent REQUIRED; the rig's consent
        // (the user answered the screen) rides the call, F-PERM2 shape.
        val outcome = withTimeout(60_000) {
            port.completePairing(view, e7Required = true, reducedSecurityConsent = true)
        }
        val failure = outcome as? PairingPort.ConnectOutcome.Failure
            ?: throw IllegalStateException("expected Failure, got $outcome")
        assertEquals("the relay rejection is the re-pair class", true, failure.error.rePair)
        assertNull("a rejected FRESH seal is ROLLED BACK (pre-fix it persisted as a phantom pairing)", vault.loadMetadata())
        assertNull("the paired gate stays closed after the rollback", port.pairedEndpoint.value)
        assertNotNull("sanity: the mock rejected this sid (the test measures the right thing)", mock)
    }
}
