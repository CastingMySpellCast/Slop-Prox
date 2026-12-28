package dev.proxmark.pocket

import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Looper
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ForegroundServiceTest {
    private val context = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        Pm3ForegroundService.onAppForegrounded()
    }

    @After
    fun tearDown() {
        Pm3ForegroundService.onBackgroundTimeLimit = null
    }

    private fun request(preferConnectedDevice: Boolean = true): Intent? {
        Pm3ForegroundService.update(context, "Reader", "Running", busy = true, preferConnectedDevice)
        return shadowOf(context).nextStartedService
    }

    private fun start(intent: Intent) =
        Robolectric.buildService(Pm3ForegroundService::class.java, intent).create().startCommand(0, 1)

    @Test
    fun aLongJobKeepsItsWakeLockBeyondFifteenMinutes() {
        val service = start(request()!!)
        val lock = ShadowPowerManager.getLatestWakeLock()
        assertTrue(lock.isHeld)
        shadowOf(Looper.getMainLooper()).idleFor(3, TimeUnit.HOURS)
        assertTrue(lock.isHeld)
        service.destroy()
        assertFalse(lock.isHeld)
    }

    @Test
    fun theDailyDataSyncLimitStopsTheServiceUntilTheAppIsOpenedAgain() {
        var limits = 0
        Pm3ForegroundService.onBackgroundTimeLimit = { limits++ }
        val service = start(request(preferConnectedDevice = false)!!).get()
        val lock = ShadowPowerManager.getLatestWakeLock()

        service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertFalse(lock.isHeld)
        assertEquals(1, limits)
        // Android would refuse another dataSync start, and a refused start crashes the app
        assertNull(request(preferConnectedDevice = false))
        // a link to a reader runs as another type, which has no daily limit
        start(request(preferConnectedDevice = true)!!)

        Pm3ForegroundService.onAppForegrounded()
        val again = request(preferConnectedDevice = false)
        assertNotNull(again)
        start(again!!)
    }
}
