package com.zcode.android.app

import android.app.Application
import android.content.Intent
import androidx.datastore.core.DataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.zcode.android.app.notifications.NotificationActionReceiver
import com.zcode.android.core.notifications.LiveConnectionService
import com.zcode.android.core.notifications.NotificationActions
import com.zcode.android.data.store.AppPreferencesSerializer
import com.zcode.android.data.store.PreferencesRepositoryImpl
import com.zcode.android.domain.model.AppPreferences
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * F-VC58-E regression pins:
 *  1. `AppPreferences.liveConnectionEnabled` defaults to `true` on fresh installs AND
 *     on existing `preferences.pb` files upgraded from vc58 where proto field 31 is unset.
 *  2. Explicit opt-out (`liveConnectionEnabled = false`) round-trips cleanly to DataStore.
 *  3. Tapping "Turn off" in the notification shade (`ACTION_STOP_LIVE_CONNECTION`) invokes
 *     the opt-out delegate AND stops `LiveConnectionService`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class Pass0Vc58LiveConnectionDefaultOnTest {

    @Test
    fun `liveConnectionEnabled defaults ON in domain model and unset proto upgrades`() = runBlocking {
        assertTrue("domain default must be true", AppPreferences().liveConnectionEnabled)

        val dir = File(System.getProperty("java.io.tmpdir"), "vc58-live-pref-${System.nanoTime()}").apply { mkdirs() }
        val file = File(dir, "prefs.pb")
        try {
            val store = DataStoreFactory.create(serializer = AppPreferencesSerializer) { file }
            val repo = PreferencesRepositoryImpl(store)

            // Fresh / upgraded file (field 31 absent) reads liveConnectionEnabled == true
            val initial = repo.observe().first()
            assertTrue("unset proto field 31 must default to true", initial.liveConnectionEnabled)

            // Explicit turn-off persists false
            repo.update { it.copy(liveConnectionEnabled = false) }
            val disabled = repo.observe().first()
            assertFalse("explicit false must persist", disabled.liveConnectionEnabled)

            // Re-enable persists true
            repo.update { it.copy(liveConnectionEnabled = true) }
            assertTrue(repo.observe().first().liveConnectionEnabled)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `shade Turn off broadcast persists opt-out via delegate and stops service`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        var persistedOptOut = false
        val prev = NotificationActionReceiver.stopLiveConnectionDelegate
        NotificationActionReceiver.stopLiveConnectionDelegate = { persistedOptOut = true }
        try {
            val receiver = NotificationActionReceiver()
            receiver.onReceive(app, Intent(NotificationActions.ACTION_STOP_LIVE_CONNECTION))
            assertTrue("shade Turn off must invoke stopLiveConnectionDelegate", persistedOptOut)
            val stopped = shadowOf(app).nextStoppedService
            assertEquals(LiveConnectionService::class.java.name, stopped?.component?.className)
        } finally {
            NotificationActionReceiver.stopLiveConnectionDelegate = prev
        }
    }
}
