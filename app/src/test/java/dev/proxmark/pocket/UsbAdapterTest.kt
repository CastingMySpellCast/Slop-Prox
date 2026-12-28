package dev.proxmark.pocket

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import android.os.Looper
import android.os.Parcelable
import dev.proxmark.pocket.nativebridge.Pm3Engine
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.nativebridge.Pm3Result
import dev.proxmark.pocket.nativebridge.Pm3SessionManager
import dev.proxmark.pocket.transport.SerialChannel
import dev.proxmark.pocket.transport.TransportKind
import dev.proxmark.pocket.transport.UsbAdapterChip
import dev.proxmark.pocket.transport.UsbAdapterLink
import dev.proxmark.pocket.transport.UsbAdapters
import dev.proxmark.pocket.transport.UsbSerialFinder
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowUsbDeviceConnection
import org.robolectric.shadows.ShadowUsbRequest

/**
 * A USB connection that records control requests, has no bulk data waiting and completes
 * the queued read requests with the packets a test provides.
 */
@Implements(UsbDeviceConnection::class)
class RecordingUsbConnection : ShadowUsbDeviceConnection() {
    class Control(val request: Int, val value: Int, val data: ByteArray)
    class Queued(val request: UsbRequest, val buffer: ByteBuffer, val length: Int)

    @Implementation
    override fun requestWait(): UsbRequest? {
        val packet = packets.poll() ?: return null
        val next = queued.removeAt(0)
        next.buffer.clear()
        next.buffer.put(packet)
        return next.request
    }

    @Implementation
    override fun controlTransfer(
        requestType: Int,
        request: Int,
        value: Int,
        index: Int,
        buffer: ByteArray?,
        length: Int,
        timeout: Int
    ): Int {
        controls += Control(request, value, buffer?.copyOf(length) ?: ByteArray(0))
        return length
    }

    @Implementation
    override fun bulkTransfer(endpoint: UsbEndpoint, buffer: ByteArray, length: Int, timeout: Int): Int = -1

    companion object {
        val controls = CopyOnWriteArrayList<Control>()
        val queued = CopyOnWriteArrayList<Queued>()
        val packets = ConcurrentLinkedQueue<ByteArray>()
    }
}

/** Holds a read request until [RecordingUsbConnection] has a packet for it. */
@Implements(UsbRequest::class)
class HeldUsbRequest : ShadowUsbRequest() {
    @RealObject private lateinit var held: UsbRequest

    @Implementation
    override fun queue(buffer: ByteBuffer, length: Int): Boolean {
        RecordingUsbConnection.queued += RecordingUsbConnection.Queued(held, buffer, length)
        return true
    }
}

private class UartEngine : Pm3Engine {
    var answers = true
    var overUart = false
    var flashes = 0
    @Volatile private var connected = false
    override val isNativeAvailable = true
    override fun ensureInitialized(homeDir: File) {}
    override fun open(port: String?, onChunk: (String) -> Unit): Pm3Result {
        connected = port != null && answers
        return if (port == null || answers) Pm3Result(0, "")
        else Pm3Result(-1, "", "ERROR: cannot communicate with the Proxmark3")
    }
    override fun close() {
        connected = false
    }
    override fun isConnected() = connected
    override fun isPm5() = false
    override fun viaFpc() = connected && overUart
    override fun clientVersion() = "test"
    override fun execute(command: String, onChunk: (String) -> Unit) = Pm3Result(0, "")
    override fun cancel() {}
    override fun sendInput(text: String) = false
    override fun vocabulary(onlyAvailable: Boolean) = emptyList<String>()
    override fun flash(
        port: String,
        imagePaths: List<String>,
        unlockBootloader: Boolean,
        force: Boolean,
        onChunk: (String) -> Unit
    ): Pm3Result {
        flashes++
        return Pm3Result(0, "")
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [RecordingUsbConnection::class, HeldUsbRequest::class])
class UsbAdapterTest {

    private val context = RuntimeEnvironment.getApplication()
    private val manager = context.getSystemService(UsbManager::class.java)
    private val controllers = mutableListOf<SessionController>()

    @Before fun clearRecord() {
        RecordingUsbConnection.controls.clear()
        RecordingUsbConnection.queued.clear()
        RecordingUsbConnection.packets.clear()
    }

    @After fun shutDown() = controllers.forEach { it.shutdown() }

    // the framework has no public way to make a UsbDevice
    private fun usbDevice(
        id: Int,
        vendor: Int,
        product: Int,
        deviceClass: Int = 0,
        interfaces: Int = 1,
        interfaceClass: Int = UsbConstants.USB_CLASS_VENDOR_SPEC,
        productName: String? = null
    ): UsbDevice {
        val int = Int::class.javaPrimitiveType!!
        val parcelables = emptyArray<Parcelable>().javaClass
        fun construct(name: String, vararg values: Any?): Parcelable {
            val type = Class.forName("android.hardware.usb.$name")
            val constructor = type.declaredConstructors.first { it.parameterTypes.size == values.size }
            constructor.isAccessible = true
            return constructor.newInstance(*values) as Parcelable
        }
        fun endpoint(address: Int) = android.hardware.usb.UsbEndpoint::class.java
            .getDeclaredConstructor(int, int, int, int)
            .newInstance(address, UsbConstants.USB_ENDPOINT_XFER_BULK, 64, 0)
        val list = Array<Parcelable>(interfaces) { index ->
            construct("UsbInterface", index, 0, null, interfaceClass, 0, 0).also {
                val endpoints = arrayOf<Parcelable>(endpoint(0x81 + index), endpoint(0x02 + index))
                it.javaClass.getMethod("setEndpoints", parcelables).invoke(it, endpoints)
            }
        }
        val configuration = construct("UsbConfiguration", 1, null, 0x80, 50)
        configuration.javaClass.getMethod("setInterfaces", parcelables).invoke(configuration, list)
        val configurations = java.lang.reflect.Array.newInstance(configuration.javaClass, 1)
        java.lang.reflect.Array.set(configurations, 0, configuration)

        val builderType = Class.forName("android.hardware.usb.UsbDevice\$Builder")
        val builder = builderType.declaredConstructors.first { it.parameterTypes.size == 16 }.newInstance(
            "/dev/bus/usb/001/%03d".format(id), vendor, product, deviceClass, 0, 0, null, productName, "1.00",
            configurations, null, false, false, false, false, false
        )
        val readerType = Class.forName("android.hardware.usb.IUsbSerialReader")
        val reader = Proxy.newProxyInstance(readerType.classLoader, arrayOf(readerType)) { _, _, _ -> null }
        return builderType.getMethod("build", readerType).invoke(builder, reader) as UsbDevice
    }

    private fun plugIn(device: UsbDevice) = device.also { shadowOf(manager).addOrUpdateUsbDevice(it, true) }

    private fun proxmark() = plugIn(
        usbDevice(1, 0x9AC4, 0x4B8F, interfaces = 2, interfaceClass = UsbConstants.USB_CLASS_COMM, productName = "proxmark3")
    )

    private fun cp2102() = plugIn(usbDevice(2, 0x10C4, 0xEA60, productName = "CP2102 USB to UART Bridge Controller"))

    private fun cdcBridge() = plugIn(
        usbDevice(3, 0x1A86, 0x55D4, interfaces = 2, interfaceClass = UsbConstants.USB_CLASS_COMM, productName = "USB Single Serial")
    )

    private fun reader(device: UsbDevice) =
        UsbSerialFinder.connectedDevices(context).first { it.device.deviceName == device.deviceName }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            assertTrue("timed out", System.currentTimeMillis() < deadline)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    private fun controller(engine: Pm3Engine): SessionController {
        val session = Pm3SessionManager(
            context = context,
            nativeEngine = engine,
            resourceExtractor = { Pm3Resources.homeDir(it).apply { mkdirs() } },
            bridgeFactory = { link, _ -> "socket:test" to Closeable { link.close() } }
        )
        val controller = SessionController(context, session)
        controllers += controller
        waitFor { controller.resourcesReady }
        return controller
    }

    private fun sent(request: Int) = RecordingUsbConnection.controls.filter { it.request == request }

    @Test fun adaptersAreKnownByTheirIdsAndProxmarksStayProxmarks() {
        assertEquals(UsbAdapterChip.CP210X, UsbAdapterChip.of(0x10C4, 0xEA60))
        assertEquals(UsbAdapterChip.FTDI, UsbAdapterChip.of(0x0403, 0x6001))
        assertEquals(UsbAdapterChip.FTDI, UsbAdapterChip.of(0x0403, 0x6015))
        assertEquals(UsbAdapterChip.CH34X, UsbAdapterChip.of(0x1A86, 0x7523))
        assertEquals(UsbAdapterChip.PL2303, UsbAdapterChip.of(0x067B, 0x2303))
        assertNull(UsbAdapterChip.of(0x9AC4, 0x4B8F))
        assertNull(UsbAdapterChip.of(0x046D, 0xC31C))
        UsbSerialFinder.KNOWN_PROXMARK_IDS.forEach { (vendor, product) ->
            assertNull(UsbSerialFinder.adapterOf(usbDevice(9, vendor, product)))
        }
        // a CDC-ACM bridge is opened as before, through the app's own driver
        val cdc = usbDevice(4, 0x1A86, 0x55D4, interfaceClass = UsbConstants.USB_CLASS_COMM)
        assertNull(UsbSerialFinder.adapterOf(cdc))
        assertTrue(UsbSerialFinder.isSupported(cdc))
        assertFalse(UsbSerialFinder.isSupported(usbDevice(5, 0x046D, 0xC31C, interfaceClass = 3)))
    }

    @Test fun theDeviceListLabelsAdaptersAndListsEachPort() {
        plugIn(usbDevice(4, 0x0403, 0x6010, interfaces = 2))
        cp2102()
        // old PL2303 chips report the communications class and are still adapters
        plugIn(usbDevice(5, 0x067B, 0x2303, deviceClass = UsbConstants.USB_CLASS_COMM))
        plugIn(usbDevice(6, 0x046D, 0xC31C, interfaceClass = 3))
        proxmark()

        val devices = UsbSerialFinder.connectedDevices(context)
        assertEquals(
            listOf(
                "proxmark3" to "Proxmark",
                "CP2102 USB to UART Bridge Controller" to "Serial adapter (CP210x)",
                "FTDI serial adapter" to "Serial adapter (FTDI) · port 1 of 2",
                "FTDI serial adapter" to "Serial adapter (FTDI) · port 2 of 2",
                "PL2303 serial adapter" to "Serial adapter (PL2303)"
            ),
            devices.map { it.name to it.description }
        )
        assertTrue(devices.first().isKnownProxmark)
        assertNull(devices.first().adapter)
        assertEquals(listOf(0, 1), devices.filter { it.adapter == UsbAdapterChip.FTDI }.map { it.port })
    }

    @Test fun anAdapterOpensAtEightNoneOneWithTheChosenBaudRate() {
        val link = UsbSerialFinder.open(context, cp2102(), 230400)
        assertEquals(TransportKind.USB_OTG, link.kind)
        assertEquals("CP210x serial adapter", link.label)
        // CP210x: SET_BAUDRATE is little endian, SET_LINE_CTL 0x0800 is 8 data bits, no parity, 1 stop bit
        assertArrayEquals(byteArrayOf(0x00, 0x84.toByte(), 0x03, 0x00), sent(0x1E).single().data)
        assertEquals(0x0800, sent(0x03).single().value)
        // DTR and RTS are raised, as a desktop serial port does
        assertTrue(sent(0x07).map { it.value }.containsAll(listOf(0x101, 0x202)))
        link.close()
        try {
            link.output.write(1)
            fail("a closed link accepted data")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("closed"))
        }
        assertEquals(-1, link.input.read(ByteArray(16)))
    }

    @Test fun anAdapterIsReadOnePacketAtATimeWithRequestsKeptWaiting() {
        val link = UsbSerialFinder.open(context, cp2102(), 115200)
        // a request for more than a packet would hold a long download back until it is full
        assertEquals(List(16) { 64 }, RecordingUsbConnection.queued.map { it.length })
        RecordingUsbConnection.packets += byteArrayOf(1, 2, 3)
        RecordingUsbConnection.packets += ByteArray(64) { it.toByte() }

        val buffer = ByteArray(4096)
        assertEquals(3, link.input.read(buffer))
        assertArrayEquals(byteArrayOf(1, 2, 3), buffer.copyOf(3))
        // the completed request waits again
        assertEquals(16, RecordingUsbConnection.queued.size)
        assertEquals(64, link.input.read(buffer))
        assertArrayEquals(ByteArray(64) { it.toByte() }, buffer.copyOf(64))
        // no request completes any more, as when the adapter is pulled out
        assertEquals(-1, link.input.read(buffer))
        link.close()
    }

    @Test fun openingAnAdapterExplainsWhatWentWrong() {
        fun message(block: () -> Unit) = try {
            block()
            fail("expected a failure")
            ""
        } catch (expected: IOException) {
            expected.message!!
        }
        assertTrue(message { UsbSerialFinder.open(context, cp2102(), 0) }.contains("Choose a baud rate"))
        assertTrue(message { UsbSerialFinder.open(context, cp2102(), 115200, 1) }.contains("no port 2"))
        // the FTDI driver needs descriptors, which this fake connection does not give
        val ftdi = plugIn(usbDevice(4, 0x0403, 0x6001))
        assertTrue(message { UsbSerialFinder.open(context, ftdi) }.contains("Could not set up the FTDI serial adapter"))
        val denied = usbDevice(7, 0x1A86, 0x7523).also { shadowOf(manager).addOrUpdateUsbDevice(it, false) }
        assertTrue(message { UsbSerialFinder.open(context, denied) }.contains("permission"))
    }

    @Test fun theLinkCarriesBytesBothWaysAndEndsCleanlyWhenTheAdapterGoes() {
        val incoming = ArrayDeque(listOf(byteArrayOf(1, 2, 3), ByteArray(0), byteArrayOf(4)))
        val written = mutableListOf<Pair<List<Byte>, Int>>()
        var closes = 0
        var writeFailure: RuntimeException? = null
        val channel = object : SerialChannel {
            override fun read(into: ByteArray): Int {
                val next = incoming.removeFirstOrNull() ?: throw IOException("unplugged")
                next.copyInto(into)
                return next.size
            }

            override fun write(data: ByteArray, length: Int, timeoutMs: Int) {
                writeFailure?.let { throw it }
                written += data.copyOf(length).toList() to timeoutMs
            }

            override fun close() {
                closes++
            }
        }
        var idles = 0
        val link = UsbAdapterLink("test", 1200, channel) { idles++ }

        val buffer = ByteArray(2)
        assertEquals(2, link.input.read(buffer))
        assertArrayEquals(byteArrayOf(1, 2), buffer)
        assertEquals(1, link.input.read(buffer))
        assertEquals(3, buffer[0].toInt())
        // a read without data waits instead of reporting the end of the stream
        assertEquals(4, link.input.read())
        assertEquals(1, idles)
        assertEquals(-1, link.input.read(buffer))

        link.output.write(byteArrayOf(9, 8, 7), 1, 2)
        // at 1200 baud 120 bytes take a second, which the timeout allows for
        link.output.write(ByteArray(600))
        assertEquals(listOf<Byte>(8, 7), written[0].first)
        assertTrue(written[1].second >= 5_000 + 2_000)

        // the driver throws a runtime exception when closed under a running call
        writeFailure = NullPointerException()
        try {
            link.output.write(1)
            fail("expected a failure")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("disconnected"))
        }
        link.close()
        link.close()
        assertEquals(1, closes)
    }

    @Test fun aFailedConnectionThroughAnAdapterSaysWhatToCheck() {
        val engine = UartEngine().apply { answers = false }
        val controller = controller(engine)
        controller.connectUsb(reader(cp2102()), baudRate = 57600)
        waitFor { controller.error != null && !controller.connecting }
        val error = controller.error!!
        assertTrue(error, error.contains("CP210x serial adapter at 57600 baud"))
        assertTrue(error, error.contains("TX and RX are crossed"))
        assertTrue(error, error.contains("cannot communicate with the Proxmark3"))
        assertNull(controller.activeAdapter)
        assertFalse(controller.hardwareConnected)
    }

    @Test fun nothingIsFlashedThroughAnAdapter() {
        val engine = UartEngine().apply { overUart = true }
        val controller = controller(engine)
        controller.connectUsb(reader(cp2102()), baudRate = 9600)
        waitFor { controller.hardwareConnected }
        assertEquals(ActiveAdapter(UsbAdapterChip.CP210X, 0, 9600), controller.activeAdapter)
        assertArrayEquals(byteArrayOf(0x80.toByte(), 0x25, 0x00, 0x00), sent(0x1E).single().data)
        assertEquals(UsbAdapters.FLASH_REFUSED, controller.flashRefusal())

        controller.flashFirmware(listOf("/tmp/fullimage.elf"), false, false, "", 0)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(UsbAdapters.FLASH_REFUSED, controller.error)
        assertFalse(controller.flashing)
        assertTrue(controller.hardwareConnected)
        assertEquals(0, engine.flashes)

        controller.disconnect()
        assertNull(controller.activeAdapter)
        assertNull(controller.flashRefusal())
    }

    @Test fun aReaderAnsweringOverItsUartIsNotFlashedOverUsbEither() {
        val engine = UartEngine().apply { overUart = true }
        val controller = controller(engine)
        controller.connectUsb(reader(cdcBridge()))
        waitFor { controller.hardwareConnected }
        assertNull(controller.activeAdapter)
        assertEquals(UsbAdapters.FLASH_REFUSED_UART, controller.flashRefusal())
        engine.overUart = false
        assertNull(controller.flashRefusal())
    }

    @Test fun flashingWithOnlyAnAdapterPluggedInExplainsWhy() {
        val engine = UartEngine()
        val controller = controller(engine)
        cp2102()
        controller.flashFirmware(listOf("/tmp/fullimage.elf"), false, false, "", 0)
        waitFor { !controller.flashing }
        assertEquals(UsbAdapters.FLASH_REFUSED, controller.error)
        assertEquals(0, engine.flashes)
    }

    @Test fun theFlasherNeverOpensAnAdapterAsTheBootloader() {
        val controller = controller(UartEngine())
        val adapter = cp2102()
        assertNull(controller.openBootloaderUsbLink(adapter, 0, mutableSetOf(), emptySet()))

        proxmark()
        controller.flashing = true
        val link = controller.openBootloaderUsbLink(adapter, 1, mutableSetOf(), emptySet())
        controller.flashing = false
        assertNotNull(link)
        assertEquals("proxmark3", link!!.label)
        assertTrue(sent(0x1E).isEmpty())
    }

    @Test fun theChosenAdapterSpeedIsRemembered() {
        val model = PocketModel(context)
        assertEquals(115200, model.adapterBaud)
        model.selectAdapterBaud(460800)
        model.selectAdapterBaud(12)
        assertEquals(460800, model.adapterBaud)
        assertEquals(460800, PocketModel(context).adapterBaud)
    }
}
