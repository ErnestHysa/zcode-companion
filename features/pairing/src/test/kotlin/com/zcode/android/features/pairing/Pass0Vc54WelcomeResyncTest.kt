package com.zcode.android.features.pairing

import com.zcode.android.features.pairing.flow.PairingFlow
import com.zcode.android.features.pairing.port.PairingPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F-VC54-H (field 2026-11-29, vc54): the pairing screen's state was a SNAPSHOT at
 * VM construction — an unpair that happens OUTSIDE the pairing flow (Settings'
 * "Unpair this device" calls pairingPort.unpair() + hub.onUnpaired()) flipped the
 * port's pairedEndpoint to null while the screen kept rendering the stale
 * "Paired with X" resume card (its Connect button drove a port with no credential
 * → error). Contract: the VM MIRRORS the port's flow for the resume-shaped states
 * (Welcome/Connected) — null → the honest Welcome(null); a new link on
 * Welcome(null) → the resume card. An in-flight journey is never yanked.
 */
class Pass0Vc54WelcomeResyncTest {

    private class FakePort : PairingPort {
        val flow = MutableStateFlow<PairingFlow.LinkView?>(null)
        override val pairedEndpoint: StateFlow<PairingFlow.LinkView?> = flow
        override suspend fun validate(raw: String): PairingPort.Validation =
            PairingPort.Validation.Invalid("not-a-url", "fake")
        override suspend fun completePairing(
            link: PairingFlow.LinkView,
            e7Required: Boolean,
            reducedSecurityConsent: Boolean,
        ): PairingPort.ConnectOutcome =
            PairingPort.ConnectOutcome.Failure(
                PairingFlow.ErrorView("fake", "fake", rePair = true, retryable = false),
            )
        override suspend fun retry(): PairingPort.ConnectOutcome =
            PairingPort.ConnectOutcome.Failure(
                PairingFlow.ErrorView("fake", "fake", rePair = true, retryable = false),
            )
        override suspend fun unpair() { flow.value = null }
    }

    private fun link(name: String) = PairingFlow.LinkView(
        deviceSid = "d_$name",
        desktopName = name,
        desktopAppVersion = "3.18.1",
        origin = "",
        issuedAtMs = 1,
    )

    @Test
    fun `F-VC54-H - an external unpair clears the stale resume card to Welcome(null)`() = runTest {
        val port = FakePort()
        port.flow.value = link("Probe") // constructed "paired"
        val vm = PairingViewModel(port, CoroutineScope(SupervisorJob() + Dispatchers.Default))
        assertEquals(
            "sanity: the resume card renders at construction",
            "Probe",
            (vm.state.value as PairingFlow.State.Welcome).link?.desktopName,
        )
        // THE EXTERNAL UNPAIR (Settings path — it never dispatches through this VM).
        port.flow.value = null
        delay(300) // the mirror collector runs on another dispatcher
        val state = vm.state.value as? PairingFlow.State.Welcome
        assertTrue("the state is Welcome", state is PairingFlow.State.Welcome)
        assertEquals(
            "the stale resume card is GONE (pre-fix it still rendered Paired with Probe)",
            null,
            state?.link,
        )
    }

    @Test
    fun `F-VC54-H - a fresh pairing surfacing later still populates the resume card`() = runTest {
        val port = FakePort()
        val vm = PairingViewModel(port, CoroutineScope(SupervisorJob() + Dispatchers.Default))
        assertEquals(null, (vm.state.value as PairingFlow.State.Welcome).link)
        port.flow.value = link("FreshBook")
        delay(300)
        assertEquals(
            "the resume card populates from the port flow",
            "FreshBook",
            (vm.state.value as PairingFlow.State.Welcome).link?.desktopName,
        )
    }

    @Test
    fun `an in-flight journey is never yanked by the mirror`() = runTest {
        val port = FakePort()
        port.flow.value = link("Probe")
        val vm = PairingViewModel(port, CoroutineScope(SupervisorJob() + Dispatchers.Default))
        vm.dispatch(PairingFlow.Event.OpenManualEntry) // ManualEntry has link == null
        port.flow.value = null // external unpair mid-journey
        delay(300)
        assertEquals(
            "the mirror leaves a link-less journey state alone (ManualEntry)",
            PairingFlow.State.ManualEntry::class,
            vm.state.value::class,
        )
    }
}
