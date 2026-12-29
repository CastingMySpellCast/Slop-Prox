package dev.proxmark.pocket

import android.bluetooth.BluetoothManager
import android.os.Looper
import dev.proxmark.pocket.firmware.ElfImage
import dev.proxmark.pocket.firmware.StagedImage
import dev.proxmark.pocket.transport.BleDeviceInfo
import dev.proxmark.pocket.transport.TransportKind
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Connections and confirmations under things going away at the wrong moment. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChaosLifecycleTest {
    private val app = RuntimeEnvironment.getApplication()

    @Test
    fun switchingBluetoothOffEndsABleConnection() {
        val model = PocketModel(app)
        val adapter = app.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setEnabled(false)
        model.controller.activeDeviceLabel = "PM5 BWM"
        model.controller.transport = TransportKind.BLE

        model.refresh()

        assertFalse(model.hardwareConnected)
        assertNotNull(model.error)
    }

    @Test
    fun aFlashConfirmedAfterTheReaderChangedWritesNothing() {
        val model = PocketModel(app)
        val image = StagedImage(File(app.cacheDir, "my.elf"), ElfImage(ElfImage.Chip.AT91, false))
        assertNull(model.offerFlash(listOf(image), false, false))
        assertNotNull(model.quickFlash)

        model.controller.activeDeviceLabel = "Another reader"
        model.confirmQuickFlash()

        assertNull(model.quickFlash)
        assertFalse(model.flashing)
        assertNull(model.controller.firmware.outcome)
    }

    @Test
    fun aFlashFromToolsIsFollowedOnTheFirmwarePage() {
        val model = PocketModel(app)
        val image = StagedImage(File(app.cacheDir, "my.elf"), ElfImage(ElfImage.Chip.AT91, false))
        assertNull(model.offerFlash(listOf(image), false, false))
        model.confirmQuickFlash()
        assertTrue(model.firmwareScreen)
    }

    @Test
    fun aBluetoothCallThatThrowsFailsTheConnectInsteadOfEndingTheApp() {
        val model = PocketModel(app)
        val controller = model.controller
        controller.openBleLink = { throw IllegalStateException("adapter went away") }

        controller.connectBle(BleDeviceInfo("PM5 BWM", "00:11:22:33:44:66", -40))
        val deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(20)
        while (controller.busy || controller.connectError == null) {
            shadowOf(Looper.getMainLooper()).idle()
            check(System.currentTimeMillis() < deadline) { "The connect did not fail" }
            Thread.sleep(5)
        }

        assertFalse(controller.connected)
        assertEquals("The reader could not be reached. Reconnect it and try again.", controller.connectError)
    }
}
