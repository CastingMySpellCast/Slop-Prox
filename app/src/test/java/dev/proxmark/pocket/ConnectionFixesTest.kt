package dev.proxmark.pocket

import android.bluetooth.BluetoothGatt
import android.content.Intent
import android.hardware.usb.UsbDevice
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
    fun aUsbPermissionThatArrivedDuringARotationStillConnects() {
        val model = PocketModel(RuntimeEnvironment.getApplication())
        val reader = UsbReaderDevice(Shadow.newInstanceOf(UsbDevice::class.java), "Proxmark3", "9AC4:4B8F", true)
        model.pendingUsbReader = reader

        // still waiting for Android's dialog
        model.resumePendingUsb { false }
        assertNotNull(model.pendingUsbReader)
        assertFalse(model.connecting)

        model.resumePendingUsb { true }
        assertNull(model.pendingUsbReader)
        assertTrue(model.connecting)
        assertEquals(TransportKind.USB_OTG, model.transport)
        model.disconnect()
    }
}
