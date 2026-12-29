package dev.proxmark.pocket

import android.Manifest
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.os.Looper
import dev.proxmark.pocket.transport.BleWriteGate
import dev.proxmark.pocket.transport.TransportKind
import dev.proxmark.pocket.transport.UsbReaderDevice
import dev.proxmark.pocket.transport.acceptFromUid
import dev.proxmark.pocket.transport.isReplayedAttach
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConnectionFixesTest {
    @Test
    fun onlyOurOwnProcessMayUseTheBridge() {
        val peers = ArrayDeque(listOf("stranger" to 10_999, "unreadable" to -1, "client" to 10_123))
        val rejected = mutableListOf<String>()
        val accepted = acceptFromUid(
            uid = 10_123,
            accept = { peers.removeFirst() },
            uidOf = { (_, uid) -> if (uid < 0) throw IOException("no credentials") else uid },
            reject = { rejected += it.first }
        )
        assertEquals("client", accepted.first)
        assertEquals(listOf("stranger", "unreadable"), rejected)
    }

    @Test
    fun aFailedGattWriteIsAnErrorAndTheNextOneWorks() {
        val gate = BleWriteGate(timeoutMs = 2_000)
        fun answer(status: Int) = Thread {
            Thread.sleep(15)
            gate.onWriteComplete(status)
        }.apply { start() }

        val failing = answer(BluetoothGatt.GATT_FAILURE)
        try {
            gate.performWrite { true }
            fail("The write failed")
        } catch (e: IOException) {
            assertTrue(e.message, "GATT status ${BluetoothGatt.GATT_FAILURE}" in e.message.orEmpty())
        }
        failing.join()
        val working = answer(BluetoothGatt.GATT_SUCCESS)
        gate.performWrite { true }
        working.join()
    }

    @Test
    fun aReplayedUsbAttachIsRecognised() {
        assertFalse(isReplayedAttach(recreated = false, intentFlags = 0))
        assertTrue(isReplayedAttach(recreated = true, intentFlags = 0))
        assertTrue(isReplayedAttach(recreated = false, Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
    }

    @Test
    fun aBleScanThatFailsStopsTheSpinnerAndSaysWhy() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        val adapter = app.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setEnabled(true)
        val scanner = shadowOf(adapter.bluetoothLeScanner)
        val model = PocketModel(app)

        model.startBleScanning()
        val first = scanner.scanCallbacks.single()
        model.startBleScanning()
        // a report about the scan that was restarted changes nothing
        first.onScanFailed(ScanCallback.SCAN_FAILED_INTERNAL_ERROR)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(model.bleScanning)
        assertNull(model.bleError)

        scanner.scanCallbacks.single().onScanFailed(ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(model.bleScanning)
        assertTrue(model.bleError.orEmpty(), "Wait half a minute" in model.bleError.orEmpty())

        model.startBleScanning()
        assertNull(model.bleError)
        model.stopBleScanning()
    }

    @Test
    fun theBleScanStopsWhileTheAppIsAwayAndGoesOnAfter() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        val adapter = app.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setEnabled(true)
        val scanner = shadowOf(adapter.bluetoothLeScanner)
        val model = PocketModel(app)

        model.showDevices(PickerTab.BLE)
        assertTrue(model.bleScanning)
        model.onAppBackgrounded()
        assertFalse(model.bleScanning)
        assertTrue(scanner.scanCallbacks.isEmpty())
        model.onAppForegrounded()
        assertTrue(model.bleScanning)
        assertEquals(1, scanner.scanCallbacks.size)

        // a picker closed meanwhile does not scan again
        model.onAppBackgrounded()
        model.dismissPicker()
        model.onAppForegrounded()
        assertFalse(model.bleScanning)
    }

    @Test
    fun aUsbPermissionThatArrivedDuringARotationStillConnects() {
        val model = PocketModel(RuntimeEnvironment.getApplication())
        val reader = UsbReaderDevice(Shadow.newInstanceOf(UsbDevice::class.java), "Proxmark3", "9AC4:4B8F", true)
        model.pendingUsbReader = reader

        // still waiting for Android's dialog
        model.resumePendingUsb { false }
        assertNotNull(model.pendingUsbReader)
        assertFalse(model.connecting)

        assertNull(model.controller.connectError)

        model.resumePendingUsb { true }
        assertNull(model.pendingUsbReader)
        // under way, or already refused: opening this empty device can fail before the call returns
        val underWay = model.connecting && model.transport == TransportKind.USB_OTG
        assertTrue("no connect was started", underWay || model.controller.connectError != null)
        model.disconnect()
    }
}
