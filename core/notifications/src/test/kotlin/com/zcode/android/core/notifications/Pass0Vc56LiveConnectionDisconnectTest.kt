package com.zcode.android.core.notifications

import android.app.Application
import android.app.Notification
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.zcode.android.domain.state.ConnectionPhase
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * F-VC56-E (field 2026-11-30, S23 Ultra):
 *  - On CONNECTED ("Live connection active — tap to disconnect"), tapping the notification
 *    body MUST actually fire the stop broadcast (`ACTION_STOP_LIVE_CONNECTION`) instead of
 *    merely opening MainActivity without turning the service off.
 *  - Every status exposes a "Turn off" action button; DISCONNECTED keeps body tap → app retry.
 *  - Direct stop intent to `onStartCommand` stops the foreground service cleanly.
 *  - Updating `autoTimeoutMs` while running reschedules the active timer live.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class Pass0Vc56LiveConnectionDisconnectTest {

    private val phase = MutableStateFlow(ConnectionPhase.CONNECTED)

    @After
    fun tearDown() {
        LiveConnectionService.phaseSource = null
        LiveConnectionService.LAUNCHER_ACTIVITY = null
        LiveConnectionService.autoTimeoutMs = LiveConnectionService.AUTO_TIMEOUT_MS_DEFAULT
    }

    private fun settle(ms: Long = 50) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Test
    fun `F-VC56-E - connected notification tap and Turn off action both dispatch STOP_LIVE_CONNECTION broadcast`() {
        LiveConnectionService.phaseSource = phase
        LiveConnectionService.LAUNCHER_ACTIVITY = DummyActivity::class.java
        LiveConnectionService.endpointLabelProvider = { "MacBook" }

        val service = Robolectric.buildService(LiveConnectionService::class.java).create().startCommand(0, 1).get()
        settle()

        val notif = shadowOf(service).lastForegroundNotification
        assertNotNull(notif.contentIntent)
        val contentShadow = shadowOf(notif.contentIntent)
        assertTrue("connected tap must be a broadcast PendingIntent (safe on API 31-37)", contentShadow.isBroadcastIntent)
        assertEquals(NotificationActions.ACTION_STOP_LIVE_CONNECTION, contentShadow.savedIntent.action)
        assertEquals(service.packageName, contentShadow.savedIntent.`package`)

        val actions = notif.actions.orEmpty()
        assertTrue("must expose Turn off action", actions.any { it.title.toString() == "Turn off" })
        assertTrue("connected must also expose Open app action", actions.any { it.title.toString() == "Open app" })
        val turnOff = actions.first { it.title.toString() == "Turn off" }
        assertEquals(NotificationActions.ACTION_STOP_LIVE_CONNECTION, shadowOf(turnOff.actionIntent).savedIntent.action)

        // Transition to DISCONNECTED: body tap opens app ("Tap to retry"), Turn off action stays available.
        phase.value = ConnectionPhase.DEGRADED
        settle()
        val disc = shadowOf(service).lastForegroundNotification
        assertTrue("disconnected body tap opens activity to retry", shadowOf(disc.contentIntent).isActivityIntent)
        assertTrue("disconnected still offers Turn off action", disc.actions.orEmpty().any { it.title.toString() == "Turn off" })
    }

    @Test
    fun `F-VC56-E - STOP_LIVE_CONNECTION sent to onStartCommand stops foreground service`() {
        LiveConnectionService.phaseSource = phase
        val controller = Robolectric.buildService(LiveConnectionService::class.java).create().startCommand(0, 1)
        val service = controller.get()
        settle()
        assertTrue(LiveConnectionService.isRunning.value)

        val stopIntent = Intent(ApplicationProvider.getApplicationContext<Application>(), LiveConnectionService::class.java)
            .setAction(NotificationActions.ACTION_STOP_LIVE_CONNECTION)
        service.onStartCommand(stopIntent, 0, 2)
        settle()
        assertTrue("stopSelf must have been called", shadowOf(service).isStoppedBySelf)
        controller.destroy()
        assertFalse(LiveConnectionService.isRunning.value)
    }

    @Test
    fun `F-VC56-E - updating autoTimeoutMs while running reschedules the timer live`() {
        LiveConnectionService.autoTimeoutMs = 60L * 60_000L // 1 hour initially
        LiveConnectionService.phaseSource = phase
        val service = Robolectric.buildService(LiveConnectionService::class.java).create().startCommand(0, 1).get()
        settle(100)
        assertFalse(shadowOf(service).isStoppedBySelf)

        // User shortens window while running → fires on the new shorter deadline.
        LiveConnectionService.autoTimeoutMs = 500L
        settle(600)
        assertTrue("live window reduction must reschedule and stop the running service", shadowOf(service).isStoppedBySelf)
    }

    private class DummyActivity : android.app.Activity()
}
