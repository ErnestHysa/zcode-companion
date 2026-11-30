package com.zcode.android.core.transport

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F-VC54-F: the AUTHENTICATING watchdog must EXCEED the worst legitimate in-state
 * sum — connect(10 s) + auth(2×15 s) + the F-PAIRSTATUS desktop-approval wait(60 s)
 * = 100 s. 90 s sat INSIDE that: a user taking the full approval window was
 * force-reset mid-wait. 150 s keeps ≥50 s headroom.
 */
class Pass0Vc54WatchdogWindowTest {

    @Test
    fun `F-VC54-F - the watchdog exceeds the worst legitimate acquisition sum`() {
        val connect = 10_000L
        val auth = 15_000L * 2
        val approvalWait = 60_000L
        val worstLegit = connect + auth + approvalWait
        assertTrue(
            "the watchdog default must exceed the legit sum $worstLegit",
            RelayTransport.Config().authWatchdogTimeoutMs > worstLegit,
        )
        assertTrue(
            "the watchdog keeps >=50s headroom over the legit sum",
            RelayTransport.Config().authWatchdogTimeoutMs - worstLegit >= 50_000L,
        )
    }
}
