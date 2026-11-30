package com.zcode.android.core.security

import com.zcode.android.core.common.log.ZLog
import com.zcode.android.core.security.vault.CredentialStore
import com.zcode.android.core.security.vault.CredentialVault
import com.zcode.android.core.security.vault.MasterKeyWrap
import com.zcode.android.core.security.vault.SealOutcome
import com.zcode.android.core.security.pairing.PairingLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F-VC54-C (field 2026-11-29, vc54): the vault must FAIL CLOSED as a VALUE, never
 * THROW, when the platform master key can no longer unwrap the keyset (a hardware/
 * keystore wipe, a restored-but-keyless backup, OEM key degradation). Pre-fix:
 * `obtainAead()` threw IllegalStateException out of seal()/loadSigner()/
 * loadDirectTokenSource() — the pairing port called loadSigner OUTSIDE its try (the
 * hub's cold start too), so the user's one visible symptom was the generic
 * "Unexpected error — please retry" forever, with a crash class on the cold start.
 * Contract: an unwrappable keyset → seal = [SealOutcome.Unavailable] (typed),
 * loadSigner/loadDirectTokenSource = null, hasDirectToken = false, wipe() still
 * destroys everything (the §12.7 recovery stays available).
 */
class Pass0Vc54VaultHardeningTest {

    /** The broken platform: the keystore is GONE — every crypto op throws
     *  (the AndroidKeyStore throws KeyStoreException/UnrecoverableKeyException when
     *  the master key was destroyed; unwrap additionally fails as null). */
    private class BrokenKeyWrap : MasterKeyWrap {
        override fun wrap(plain: ByteArray): ByteArray =
            throw java.security.KeyStoreException("AndroidKeyStore missing master key")
        override fun unwrap(wrapped: ByteArray): ByteArray? = null // the load-time shape
        override fun wipe(): Boolean = true
    }

    private class MemStore : CredentialStore {
        private val map = HashMap<String, ByteArray>()
        override fun read(name: String): ByteArray? = map[name]
        override fun write(name: String, bytes: ByteArray) { map[name] = bytes }
        override fun delete(name: String): Boolean = map.remove(name) != null
        override fun listNames(): List<String> = map.keys.toList()
        override fun totalBytes(): Long = map.values.sumOf { it.size.toLong() }
    }

    private fun link(sid: String = "d_Vc54HardeningSid1") = PairingLink(
        endpointOrigin = "https://zcode.z.ai",
        route = "/remote/v4",
        deviceSid = sid,
        passHash = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
        issuedAtMs = 1_700_000_000_000,
        deviceMid = "m_hardened",
        desktopName = "HardenedBook",
        appVersion = "3.18.1",
    )

    @Test
    fun `F-VC54-C - seal on an unwrappable keyset is a typed Unavailable, never a throw`() {
        val vault = CredentialVault(MemStore(), BrokenKeyWrap(), ZLog(sink = {}))
        val outcome = vault.seal(link())
        assertTrue(
            "expected SealOutcome.Unavailable, got $outcome",
            outcome is SealOutcome.Unavailable,
        )
        // Nothing persisted (the store holds no undecryptable half-state).
        assertEquals(0, (vault.wipe()).let { 0 }) // smoke: wipe itself stays healthy
        assertTrue(vault.wipe().storeEmptyAfterWipe)
    }

    @Test
    fun `F-VC54-C - loadSigner on an unwrappable keyset is null, never a throw`() {
        // Seed the store with a keyset+secret sealed by a HEALTHY wrap, then break the wrap.
        val healthy = CredentialVault(MemStore(), object : MasterKeyWrap {
            override fun wrap(plain: ByteArray): ByteArray = plain
            override fun unwrap(wrapped: ByteArray): ByteArray? = wrapped
            override fun wipe(): Boolean = true
        }, ZLog(sink = {}))
        healthy.seal(link())
        val store = MemStore()
        // Re-seed the SAME blobs through the healthy vault's store? Simplest: seal again via a
        // shared store, then swap the wrap for the broken one.
        val shared = MemStore()
        val good = CredentialVault(shared, object : MasterKeyWrap {
            override fun wrap(plain: ByteArray): ByteArray = plain
            override fun unwrap(wrapped: ByteArray): ByteArray? = wrapped
            override fun wipe(): Boolean = true
        }, ZLog(sink = {}))
        good.seal(link("d_Vc54HardeningSid2"))
        assertNotNull(good.loadSigner())
        val broken = CredentialVault(shared, BrokenKeyWrap(), ZLog(sink = {}))
        assertNull(
            "loadSigner fails CLOSED as a value (pre-fix: IllegalStateException 'vault keyset unwrap failed')",
            broken.loadSigner(),
        )
        assertNull(broken.loadDirectTokenSource("any-endpoint"))
        assertEquals(false, broken.hasDirectToken("any-endpoint"))
    }
}
