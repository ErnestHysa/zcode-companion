package com.zcode.android.features.pairing

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.zcode.android.core.common.error.UserMessageKey
import com.zcode.android.features.pairing.flow.PairingFlow
import com.zcode.android.features.pairing.port.PairingPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * F-VC55-B/C/D/E pins for `features:pairing`:
 *  - F-VC55-D: Welcome resume card's Unpair button opens UnpairConfirm and Cancel
 *    returns cleanly to Welcome(link) (and from Connected returns to Connected).
 *  - F-VC55-E: E7 no-lock consent + biometric offer + compatAboveTested survive
 *    through StaleWarning and CompatAboveTested (never silently dropped to false).
 *  - F-VC55-B/C: V2 link requiring account sign-in routes through AccountSignIn →
 *    SecuritySetup → Connected; direct Account Sign-In → DevicePicker → Connected;
 *    V2 account-rejected ConnectFailed surfaces the one-tap Switch account action.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Pass0Vc55PairingFlowAndUiTest {

    @get:Rule
    val compose = createComposeRule()

    private val v2Link = PairingFlow.LinkView(
        deviceSid = "d_V2DesktopSid0001",
        desktopName = "Ernest MacBook",
        desktopAppVersion = "3.18.1",
        origin = "https://zcode.z.ai",
        issuedAtMs = 0L,
        requiresAccountAuth = true,
    )

    private val mockAccount = PairingFlow.AccountView(
        displayName = "Ernest",
        provider = "zai",
        origin = "https://zcode.z.ai",
    )

    private class FakeV2Port : PairingPort {
        override val pairedEndpoint = MutableStateFlow<PairingFlow.LinkView?>(null)
        override val signedInAccount = MutableStateFlow<PairingFlow.AccountView?>(null)

        var validateResult: PairingPort.Validation = PairingPort.Validation.Invalid("NOT_A_URL", "not a url")
        var signInOutcome: PairingPort.SignInOutcome = PairingPort.SignInOutcome.Failed("not configured")
        var devicesOutcome: PairingPort.DeviceListOutcome = PairingPort.DeviceListOutcome.Loaded(emptyList())
        var selectDeviceResult: PairingPort.Validation = PairingPort.Validation.Invalid("UNSUPPORTED", "none")
        var connectOutcome: PairingPort.ConnectOutcome = PairingPort.ConnectOutcome.Failure(
            PairingFlow.ErrorView("err", "err", rePair = true, retryable = false),
        )
        var lastSignInRegion: PairingFlow.AuthRegion? = null

        override suspend fun validate(raw: String): PairingPort.Validation = validateResult
        override suspend fun completePairing(
            link: PairingFlow.LinkView,
            e7Required: Boolean,
            reducedSecurityConsent: Boolean,
        ): PairingPort.ConnectOutcome = connectOutcome

        override suspend fun retry(): PairingPort.ConnectOutcome = connectOutcome
        override suspend fun unpair() {
            pairedEndpoint.value = null
            signedInAccount.value = null
        }

        override suspend fun startAccountSignIn(
            origin: String,
            region: PairingFlow.AuthRegion,
        ): PairingPort.SignInOutcome {
            lastSignInRegion = region
            if (signInOutcome is PairingPort.SignInOutcome.SignedIn) {
                signedInAccount.value = (signInOutcome as PairingPort.SignInOutcome.SignedIn).account
            }
            return signInOutcome
        }

        override suspend fun signOutAccount() {
            signedInAccount.value = null
        }

        override suspend fun listRemoteDevices(origin: String): PairingPort.DeviceListOutcome = devicesOutcome

        override suspend fun selectRemoteDevice(
            origin: String,
            device: PairingFlow.RemoteDeviceView,
        ): PairingPort.Validation = selectDeviceResult
    }

    // ------------------------------------------------------------- F-VC55-D

    @Test
    fun `F-VC55-D - Unpair from Welcome resume card opens UnpairConfirm and Cancel returns to Welcome`() {
        val welcome = PairingFlow.State.Welcome(v2Link)
        val confirm = PairingFlow.reduce(welcome, PairingFlow.Event.UnpairRequested)
        assertTrue("Welcome(link) UnpairRequested must open UnpairConfirm, got $confirm", confirm is PairingFlow.State.UnpairConfirm)
        val cancelled = PairingFlow.reduce(confirm, PairingFlow.Event.UnpairCancelled)
        assertEquals("Cancel must return to Welcome(link)", PairingFlow.State.Welcome(v2Link), cancelled)

        val connected = PairingFlow.State.Connected(v2Link)
        val confirm2 = PairingFlow.reduce(connected, PairingFlow.Event.UnpairRequested)
        assertTrue(confirm2 is PairingFlow.State.UnpairConfirm)
        val cancelled2 = PairingFlow.reduce(confirm2, PairingFlow.Event.UnpairCancelled)
        assertEquals("Cancel from Connected must return to Connected(link)", connected, cancelled2)
    }

    // ------------------------------------------------------------- F-VC55-E

    @Test
    fun `F-VC55-E - E7 consent, biometric offer, compatAboveTested, and V2 sign-in survive StaleWarning and CompatAboveTested`() {
        var s: PairingFlow.State = PairingFlow.reduce(
            PairingFlow.initial(null),
            PairingFlow.Event.ValidationReady(
                link = v2Link,
                stale = true,
                compatAboveTested = true,
                requireE7Consent = true,
                offerBiometricEnrollment = true,
                maxTestedDesktop = "3.18.1",
                needsAccountSignIn = true,
            ),
        )
        assertTrue("first stops at StaleWarning", s is PairingFlow.State.StaleWarning)
        s = PairingFlow.reduce(s, PairingFlow.Event.StaleAccepted)
        assertTrue("then stops at CompatAboveTested (never skipped)", s is PairingFlow.State.CompatAboveTested)
        s = PairingFlow.reduce(s, PairingFlow.Event.CompatAccepted)
        val signIn = s as? PairingFlow.State.AccountSignIn
        assertTrue("then routes to AccountSignIn for unsigned V2 link", signIn != null)
        assertTrue("E7 consent preserved into AccountSignIn", signIn!!.requireE7Consent)
        assertTrue("biometric offer preserved into AccountSignIn", signIn.offerBiometricEnrollment)

        // Also test CompatAboveTested -> SecuritySetup directly (already signed in) preserves E7!
        var s2: PairingFlow.State = PairingFlow.reduce(
            PairingFlow.initial(null),
            PairingFlow.Event.ValidationReady(
                link = v2Link,
                stale = false,
                compatAboveTested = true,
                requireE7Consent = true,
                offerBiometricEnrollment = false,
                maxTestedDesktop = "3.18.1",
                needsAccountSignIn = false,
            ),
        )
        s2 = PairingFlow.reduce(s2, PairingFlow.Event.CompatAccepted)
        val setup = s2 as? PairingFlow.State.SecuritySetup
        assertTrue("expected SecuritySetup, got $s2", setup != null)
        assertTrue("E7 consent must NOT be dropped across CompatAboveTested", setup!!.requireE7Consent)
    }

    // ------------------------------------------------------------- F-VC55-B/C UI flows

    @Test
    fun `F-VC55-B - V2 link requiring account sign-in walks AccountSignIn to SecuritySetup to Connected`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val port = FakeV2Port().apply {
            validateResult = PairingPort.Validation.Ready(
                link = v2Link,
                stale = false,
                compatAboveTested = false,
                requireE7Consent = false,
                offerBiometricEnrollment = false,
                needsAccountSignIn = true,
            )
            signInOutcome = PairingPort.SignInOutcome.SignedIn(mockAccount)
            connectOutcome = PairingPort.ConnectOutcome.Success(v2Link)
        }
        val vm = PairingViewModel(port, scope)
        try {
            compose.setContent {
                androidx.compose.material3.MaterialTheme {
                    com.zcode.android.features.pairing.ui.PairingHost(vm, scannerContent = null)
                }
            }
            compose.onNodeWithTag("open-manual").performClick()
            compose.onNodeWithTag("manual-field").performTextInput("https://zcode.z.ai/remote/v4?sid=d_V2DesktopSid0001&app_version=3.18.1")
            compose.onNodeWithTag("manual-submit").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("oauth-start").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("region-zai_cn").performClick()
            compose.onNodeWithTag("oauth-start").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("setup-confirm").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(PairingFlow.AuthRegion.CHINA, port.lastSignInRegion)
            compose.onNodeWithTag("setup-confirm").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("connected-detail").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("connected-detail").assertIsDisplayed()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `F-VC55-C - direct Account Sign-In opens DevicePicker and connects to chosen online desktop`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val onlineDev = PairingFlow.RemoteDeviceView(
            deviceSid = v2Link.deviceSid,
            deviceMid = "mac-mid-1",
            name = "Ernest MacBook",
            platform = "darwin",
            version = "3.18.1",
            online = true,
        )
        val port = FakeV2Port().apply {
            signInOutcome = PairingPort.SignInOutcome.SignedIn(mockAccount)
            devicesOutcome = PairingPort.DeviceListOutcome.Loaded(listOf(onlineDev))
            selectDeviceResult = PairingPort.Validation.Ready(
                link = v2Link,
                stale = false,
                compatAboveTested = false,
                requireE7Consent = false,
                offerBiometricEnrollment = false,
                needsAccountSignIn = false,
            )
            connectOutcome = PairingPort.ConnectOutcome.Success(v2Link)
        }
        val vm = PairingViewModel(port, scope)
        try {
            compose.setContent {
                androidx.compose.material3.MaterialTheme {
                    com.zcode.android.features.pairing.ui.PairingHost(vm, scannerContent = null)
                }
            }
            compose.onNodeWithTag("account-signin").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("oauth-start").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("oauth-start").performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithTag("device-connect-${onlineDev.deviceSid}").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("device-connect-${onlineDev.deviceSid}").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("setup-confirm").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("setup-confirm").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("connected-detail").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("connected-detail").assertIsDisplayed()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `F-VC55-C - account ownership rejection surfaces one-tap Switch account button`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val port = FakeV2Port()
        val vm = PairingViewModel(port, scope)
        try {
            vm.dispatch(
                PairingFlow.Event.ConnectFailed(
                    PairingFlow.ErrorView(
                        userMessage = "wrong account",
                        diagnostic = "relay v2 AUTH_FAILED",
                        rePair = true,
                        retryable = false,
                        messageKey = UserMessageKey.ACCOUNT_DEVICE_NOT_OWNED,
                    ),
                    v2Link,
                ),
            )
            compose.setContent {
                androidx.compose.material3.MaterialTheme {
                    com.zcode.android.features.pairing.ui.PairingHost(vm, scannerContent = null)
                }
            }
            compose.onNodeWithTag("fail-switch-account").assertIsDisplayed()
        } finally {
            scope.cancel()
        }
    }
}
