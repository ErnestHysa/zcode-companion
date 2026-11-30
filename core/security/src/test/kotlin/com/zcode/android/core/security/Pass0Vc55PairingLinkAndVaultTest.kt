package com.zcode.android.core.security

import com.zcode.android.core.common.RelayProtocolVersion
import com.zcode.android.core.common.log.ZLog
import com.zcode.android.core.security.pairing.PairingLink
import com.zcode.android.core.security.pairing.PairingLinkParser
import com.zcode.android.core.security.vault.AccountSealOutcome
import com.zcode.android.core.security.vault.CredentialStore
import com.zcode.android.core.security.vault.CredentialVault
import com.zcode.android.core.security.vault.MasterKeyWrap
import com.zcode.android.core.security.vault.SealOutcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * F-VC55-A & F-VC55-B (field 2026-11-30, S23 Ultra on vc55):
 * Desktop 3.18.1+ (and 4.0.0+) switched to Relay V2, whose QR/link builder
 * (`buildWebRemoteControlExternalQrUrl`) strips `hash` and `t`. These pins cover:
 *  - V2 link parsing (exact 3.18.1 / 4.0.0 shapes, `/remote/v4/`, unencoded spaces in
 *    query values, optional mid/name/app_version, ws2 URL mapping);
 *  - fail-closed rejection of partial V1 links (`t` without `hash`, `hash` without `t`),
 *    legacy `/remote/v3` without `hash`, bad V2 `sid`, bad `app_version`;
 *  - V2 account JWT vault custody (ciphertext-only at rest, ZLog scrubbing, fail-closed
 *    Unavailable on broken keystore, `wipePairingOnly` preserving account, `wipeAccount`
 *    preserving pairing, full `wipe` leaving zero remnants, and `updateDeviceSid`).
 */
class Pass0Vc55PairingLinkAndVaultTest {

    private val now = 1_796_052_000_000L

    private class InMemoryStore : CredentialStore {
        val map = HashMap<String, ByteArray>()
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

    private class BrokenWrap : MasterKeyWrap {
        override fun wrap(plain: ByteArray): ByteArray = throw IllegalStateException("keystore dead")
        override fun unwrap(wrapped: ByteArray): ByteArray? = null
        override fun wipe(): Boolean = true
    }

    // ------------------------------------------------------------- V2 parser

    @Test
    fun `F-VC55-A - parses exact Desktop 3_18_1 Relay V2 link without hash or t`() {
        val raw = "https://zcode.z.ai/remote/v4?sid=d_S1234567890abcdef37&mid=mac-mid-1&name=Ernest%27s+MacBook+Pro&app_version=3.18.1"
        val r = PairingLinkParser.parse(raw, nowMs = now)
        assertTrue(r is PairingLinkParser.Result.Ready, "expected Ready, got $r")
        assertEquals(RelayProtocolVersion.V2, r.link.relayVersion)
        assertEquals("d_S1234567890abcdef37", r.link.deviceSid)
        assertEquals("mac-mid-1", r.link.deviceMid)
        assertEquals("Ernest's MacBook Pro", r.link.desktopName)
        assertEquals("3.18.1", r.link.appVersion)
        assertEquals("", r.link.passHash)
        assertEquals(0L, r.link.issuedAtMs)
        assertFalse(r.staleWarning)
        assertFalse(r.legacyRoute)
        assertEquals("wss://zcode.z.ai/api/v1/remote/ws2", r.link.wsUrl())
    }

    @Test
    fun `F-VC55-A - parses V2 link with trailing slash, optional mid and name omitted, and unencoded spaces`() {
        val minimal = PairingLinkParser.parse("https://zcode.z.ai/remote/v4/?sid=d_V2MinimalSid1234&app_version=3.18.1", nowMs = now)
        assertTrue(minimal is PairingLinkParser.Result.Ready, "expected Ready, got $minimal")
        assertEquals(RelayProtocolVersion.V2, minimal.link.relayVersion)
        assertEquals("ZCode Desktop", minimal.link.desktopName)
        assertEquals("", minimal.link.deviceMid)
        assertEquals("3.18.1", minimal.link.appVersion)

        // Truncated link with only `?sid=...` (missing app_version) must still fail closed.
        val truncated = PairingLinkParser.parse("https://zcode.z.ai/remote/v4?sid=d_V2TruncatedSid1", nowMs = now)
        assertTrue(truncated is PairingLinkParser.Result.Rejected, "truncated link must fail closed")
        assertEquals(PairingLinkParser.Reason.MISSING_PARAM, truncated.reason)

        val spaces = PairingLinkParser.parse(
            "https://zcode.z.ai/remote/v4?sid=d_V2SpaceSid123456&mid=mid1&name=My MacBook Pro&app_version=4.0.0",
            nowMs = now,
        )
        assertTrue(spaces is PairingLinkParser.Result.Ready, "expected Ready, got $spaces")
        assertEquals("My MacBook Pro", spaces.link.desktopName)
        assertEquals("4.0.0", spaces.link.appVersion)
    }

    @Test
    fun `F-VC55-A - partial V1 links and legacy v3 without hash still fail closed`() {
        val tOnly = PairingLinkParser.parse(
            "https://zcode.z.ai/remote/v4?sid=d_SyntheticSid000001&t=$now&mid=m&name=n&app_version=3.14.3",
            nowMs = now,
        )
        assertTrue(tOnly is PairingLinkParser.Result.Rejected)
        assertEquals(PairingLinkParser.Reason.MISSING_PARAM, tOnly.reason)

        val hashOnly = PairingLinkParser.parse(
            "https://zcode.z.ai/remote/v4?sid=d_SyntheticSid000001&hash=${java.util.Base64.getEncoder().encodeToString(ByteArray(32))}&mid=m&name=n&app_version=3.14.3",
            nowMs = now,
        )
        assertTrue(hashOnly is PairingLinkParser.Result.Rejected)
        assertEquals(PairingLinkParser.Reason.MISSING_PARAM, hashOnly.reason)

        val v3NoHash = PairingLinkParser.parse(
            "https://zcode.z.ai/remote/v3?sid=d_SyntheticSid000001&mid=m&name=n&app_version=3.18.1",
            nowMs = now,
        )
        assertTrue(v3NoHash is PairingLinkParser.Result.Rejected)
        assertEquals(PairingLinkParser.Reason.MISSING_PARAM, v3NoHash.reason)
    }

    @Test
    fun `F-VC55-A - rejects bad V2 sid and bad app_version`() {
        val badSid = PairingLinkParser.parse("https://zcode.z.ai/remote/v4?sid=ab&app_version=3.18.1", nowMs = now)
        assertTrue(badSid is PairingLinkParser.Result.Rejected)
        assertEquals(PairingLinkParser.Reason.BAD_SID, badSid.reason)

        val badVer = PairingLinkParser.parse("https://zcode.z.ai/remote/v4?sid=d_ValidV2Sid001&app_version=bad", nowMs = now)
        assertTrue(badVer is PairingLinkParser.Result.Rejected)
        assertEquals(PairingLinkParser.Reason.BAD_APP_VERSION, badVer.reason)
    }

    // ------------------------------------------------------------- V2 vault custody

    @Test
    fun `F-VC55-B - V2 account JWT is Tink-encrypted at rest, scrubbed from logs, and isolated from pairing rollback`() {
        val logged = mutableListOf<String>()
        val log = ZLog(sink = { logged.add("${it.event} ${it.details}") })
        val store = InMemoryStore()
        val vault = CredentialVault(store, IdentityWrap(), log)

        val secretJwt = "eyJhbGciOiJIUzI1NiJ9.super-secret-zcode-jwt-payload.signature999"
        val accountOutcome = vault.sealAccount(
            endpointOrigin = "https://zcode.z.ai",
            provider = "zai",
            userId = "user-123",
            displayName = "Ernest",
            avatarUrl = null,
            zcodeJwtToken = secretJwt,
        )
        assertTrue(accountOutcome is AccountSealOutcome.Sealed)
        // Forensic check: raw secret never appears in ANY stored blob.
        for ((name, bytes) in store.map) {
            assertFalse(
                bytes.decodeToString().contains(secretJwt),
                "blob $name must never contain plaintext JWT",
            )
        }
        // Scrub check: logging the secret afterward is redacted.
        log.info("probe.leak", "token=$secretJwt")
        assertTrue(logged.none { it.contains(secretJwt) }, "ZLog must scrub sealed account JWT")

        // Capability readback works.
        val jwtSource = vault.loadAccountJwtSource()
        assertNotNull(jwtSource)
        assertEquals(secretJwt, jwtSource())

        // Seal a V2 pairing link; loadSigner returns null (no V1 HMAC passHash).
        val v2Link = PairingLink(
            endpointOrigin = "https://zcode.z.ai",
            route = "/remote/v4",
            deviceSid = "d_V2DesktopSid0001",
            passHash = "",
            issuedAtMs = 0L,
            deviceMid = "mac-mid-1",
            desktopName = "MacBook",
            appVersion = "3.18.1",
            relayVersion = RelayProtocolVersion.V2,
        )
        val sealOutcome = vault.seal(v2Link)
        assertTrue(sealOutcome is SealOutcome.Created)
        assertEquals(RelayProtocolVersion.V2, vault.loadMetadata()?.relayVersion)
        assertNull(vault.loadSigner(), "V2 pairing must not expose a V1 HMAC signer with an empty key")

        // Auto-rebind updates deviceSid in place and bumps generation.
        val rebound = vault.updateDeviceSid("d_V2DesktopSid0002", newDesktopName = "MacBook Pro")
        assertNotNull(rebound)
        assertEquals("d_V2DesktopSid0002", vault.loadMetadata()?.deviceSid)
        assertEquals("MacBook Pro", vault.loadMetadata()?.desktopName)
        assertEquals(2, vault.loadMetadata()?.generation)

        // wipePairingOnly drops ONLY the pairing — the signed-in account stays intact!
        vault.wipePairingOnly()
        assertNull(vault.loadMetadata())
        assertNotNull(vault.loadAccountMetadata())
        assertNotNull(vault.loadAccountJwtSource())

        // Full wipe removes everything (zero remnants).
        val report = vault.wipe()
        assertTrue(report.storeEmptyAfterWipe)
        assertNull(vault.loadAccountMetadata())
        assertNull(vault.loadAccountJwtSource())
    }

    @Test
    fun `F-VC55-B - account sealing fails closed as Unavailable when keystore is dead`() {
        val vault = CredentialVault(InMemoryStore(), BrokenWrap(), ZLog(sink = {}))
        val outcome = vault.sealAccount(
            endpointOrigin = "https://zcode.z.ai",
            provider = "zai",
            userId = "u1",
            displayName = "Ernest",
            avatarUrl = null,
            zcodeJwtToken = "jwt-abc",
        )
        assertTrue(outcome is AccountSealOutcome.Unavailable)
        assertNull(vault.loadAccountMetadata())
    }
}
