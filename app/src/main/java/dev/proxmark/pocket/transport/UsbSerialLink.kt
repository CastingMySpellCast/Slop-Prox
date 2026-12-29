package dev.proxmark.pocket.transport

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

data class UsbReaderDevice(
    val device: UsbDevice,
    val name: String,
    val vidPid: String,
    val isKnownProxmark: Boolean,
    /** Set for a USB to UART bridge, which leads to a Proxmark's UART and is not one itself. */
    val adapter: UsbAdapterChip? = null,
    /** Which of the adapter's serial ports this entry stands for, from 0. */
    val port: Int = 0,
    val portCount: Int = 1
) {
    /** What the device is, for the line under its name. */
    val description: String
        get() = when {
            adapter != null -> "Serial adapter (${adapter.label})" +
                if (portCount > 1) " · port ${port + 1} of $portCount" else ""
            isKnownProxmark -> "Proxmark"
            else -> "CDC-ACM"
        }
}

/**
 * The USB devices a Proxmark can be reached through: the reader itself over CDC-ACM
 * (Proxmark3 RDV4, PM3 Easy, Generic Proxmark3 and Proxmark5, driven here without a
 * serial library), or a CP210x, FTDI, CH34x or PL2303 adapter wired to its UART.
 */
object UsbSerialFinder {
    const val ACTION_USB_PERMISSION = "dev.proxmark.pocket.USB_PERMISSION"

    internal val KNOWN_PROXMARK_IDS = setOf(
        0x9AC4 to 0x4B8F, // Official Proxmark3 / Proxmark5
        0x2D2D to 0x504D, // Legacy Proxmark3
        0x502D to 0x502D  // Alternate Proxmark3 VID/PID (upstream udev rules)
    )

    private fun isKnownProxmark(device: UsbDevice) =
        (device.vendorId to device.productId) in KNOWN_PROXMARK_IDS

    /** The bridge chip [device] is, or null for a Proxmark or anything else. */
    fun adapterOf(device: UsbDevice): UsbAdapterChip? =
        if (isKnownProxmark(device)) null else UsbAdapterChip.of(device.vendorId, device.productId)

    fun isSupported(device: UsbDevice): Boolean {
        if (isKnownProxmark(device) || adapterOf(device) != null) return true
        if (device.deviceClass == UsbConstants.USB_CLASS_COMM) return true
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_COMM ||
                iface.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA
            ) {
                return true
            }
        }
        return false
    }

    fun connectedDevices(context: Context): List<UsbReaderDevice> {
        val manager = context.getSystemService(UsbManager::class.java) ?: return emptyList()
        return manager.deviceList.values
            .filter { isSupported(it) }
            .flatMap { dev ->
                val known = isKnownProxmark(dev)
                val adapter = adapterOf(dev)
                val prod = dev.productName?.trim().orEmpty()
                val label = when {
                    prod.isNotEmpty() -> prod
                    known -> "Proxmark (USB)"
                    adapter != null -> "${adapter.label} serial adapter"
                    else -> "USB Serial (${"%04X:%04X".format(dev.vendorId, dev.productId)})"
                }
                // one entry for each serial port of an adapter, as a desktop lists them
                val ports = adapter?.ports(dev)?.size?.coerceAtLeast(1) ?: 1
                List(ports) { port ->
                    UsbReaderDevice(
                        device = dev,
                        name = label,
                        vidPid = "%04X:%04X".format(dev.vendorId, dev.productId),
                        isKnownProxmark = known,
                        adapter = adapter,
                        port = port,
                        portCount = ports
                    )
                }
            }
            .sortedWith(
                compareBy<UsbReaderDevice>({ !it.isKnownProxmark }, { it.adapter != null }, { it.name.lowercase() })
                    // keeps the ports of one adapter together when two share a name
                    .thenBy { it.device.deviceName }
                    .thenBy { it.port }
            )
    }

    fun hasPermission(context: Context, device: UsbDevice): Boolean {
        val manager = context.getSystemService(UsbManager::class.java) ?: return false
        return manager.hasPermission(device)
    }

    /** [baudRate] and [port] matter for adapters; a Proxmark's own port ignores the rate. */
    fun open(
        context: Context,
        device: UsbDevice,
        baudRate: Int = UsbAdapters.DEFAULT_BAUD,
        port: Int = 0
    ): HardwareLink {
        adapterOf(device)?.let { return UsbAdapters.open(context, device, it, port, baudRate) }
        val manager = context.getSystemService(UsbManager::class.java)
            ?: throw IOException("USB Host is unavailable on this device.")
        if (!manager.hasPermission(device)) {
            throw IOException("USB permission not granted for ${device.productName ?: "reader"}.")
        }
        // throws, rather than returning null, when the reader has just been unplugged
        val conn = runCatching { manager.openDevice(device) }.getOrNull()
            ?: throw IOException("Could not open USB device. Unplug and reconnect the cable.")

        var controlIface: UsbInterface? = null
        var dataIface: UsbInterface? = null
        var inEp: UsbEndpoint? = null
        var outEp: UsbEndpoint? = null

        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_COMM && controlIface == null) {
                controlIface = iface
            }
            var foundIn: UsbEndpoint? = null
            var foundOut: UsbEndpoint? = null
            for (e in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(e)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN && foundIn == null) foundIn = ep
                    if (ep.direction == UsbConstants.USB_DIR_OUT && foundOut == null) foundOut = ep
                }
            }
            if (foundIn != null && foundOut != null) {
                dataIface = iface
                inEp = foundIn
                outEp = foundOut
                if (iface.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA) break
            }
        }

        if (dataIface == null || inEp == null || outEp == null) {
            conn.close()
            throw IOException("No USB CDC-ACM serial endpoints found on this device.")
        }

        if (controlIface != null && controlIface != dataIface) {
            conn.claimInterface(controlIface, true)
        }
        if (!conn.claimInterface(dataIface, true)) {
            controlIface?.let { conn.releaseInterface(it) }
            conn.close()
            throw IOException("Could not claim USB serial interface. Close other USB apps.")
        }

        // Standard USB CDC-ACM SET_LINE_CODING (115200, 1 stop bit, no parity, 8 data bits)
        val ctrlIndex = controlIface?.id ?: dataIface.id
        val lineCoding = byteArrayOf(
            (baudRate and 0xff).toByte(),
            ((baudRate shr 8) and 0xff).toByte(),
            ((baudRate shr 16) and 0xff).toByte(),
            ((baudRate shr 24) and 0xff).toByte(),
            0x00, // 1 stop bit
            0x00, // no parity
            0x08  // 8 data bits
        )
        conn.controlTransfer(0x21, 0x20, 0, ctrlIndex, lineCoding, lineCoding.size, 1000)
        // SET_CONTROL_LINE_STATE: DTR (0x01) | RTS (0x02)
        conn.controlTransfer(0x21, 0x22, 0x03, ctrlIndex, null, 0, 1000)

        // Drain any stale RX bytes lingering in the Proxmark USB FIFO from a prior session
        // so the initial TestProxmark CMD_PING handshake starts cleanly on frame boundary.
        val drainBuf = ByteArray(maxOf(inEp.maxPacketSize, 512))
        for (i in 0 until 4) {
            val drained = conn.bulkTransfer(inEp, drainBuf, drainBuf.size, 15)
            if (drained <= 0) break
        }

        val name = device.productName?.trim().orEmpty().ifEmpty { "Proxmark USB" }
        return UsbSerialLink(name, conn, controlIface, dataIface, inEp, outEp)
    }
}

/**
 * Bulk-IN InputStream that distinguishes normal 120 ms idle read timeouts from immediate
 * `-1` ENODEV/stall failures (which return in < 30 ms) so unplugging USB exits cleanly
 * with EOF instead of burning 100% CPU in a tight loop.
 */
internal class UsbBulkInputStream(
    packetBufferSize: Int,
    private val closed: AtomicBoolean,
    private val readBulk: (buf: ByteArray, len: Int, timeoutMs: Int) -> Int,
    private val nanoClock: () -> Long = System::nanoTime,
    private val sleepMs: (Long) -> Unit = { Thread.sleep(it) }
) : InputStream() {
    // One packet for each transfer. usbfs throws away what a transfer had received when it times
    // out, so a longer request loses the start of a reply whenever the reader pauses inside it.
    private val packetBuf = ByteArray(packetBufferSize.coerceAtLeast(1))
    private var pos = 0
    private var limit = 0
    private var consecutiveImmediateErrors = 0

    override fun read(): Int {
        val single = ByteArray(1)
        val n = read(single, 0, 1)
        return if (n <= 0) -1 else single[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (!closed.get()) {
            if (pos < limit) {
                val count = minOf(len, limit - pos)
                System.arraycopy(packetBuf, pos, b, off, count)
                pos += count
                return count
            }
            val t0 = nanoClock()
            val n = readBulk(packetBuf, packetBuf.size, READ_TIMEOUT_MS)
            val elapsedMs = (nanoClock() - t0) / 1_000_000L
            when {
                n > 0 -> {
                    consecutiveImmediateErrors = 0
                    pos = 0
                    limit = n
                }
                closed.get() -> return -1
                n < 0 && elapsedMs < IMMEDIATE_ERROR_THRESHOLD_MS -> {
                    consecutiveImmediateErrors++
                    if (consecutiveImmediateErrors >= MAX_IMMEDIATE_ERRORS) {
                        return -1
                    }
                    runCatching { sleepMs(5L) }
                }
                else -> {
                    // Normal idle timeout (elapsed >= threshold) or zero-length USB packet.
                    consecutiveImmediateErrors = 0
                }
            }
        }
        return -1
    }

    companion object {
        private const val READ_TIMEOUT_MS = 120
        private const val IMMEDIATE_ERROR_THRESHOLD_MS = 30L
        private const val MAX_IMMEDIATE_ERRORS = 3
    }
}

/**
 * Hands every write to USB in one transfer where Android allows it. A released Proxmark3 bootloader
 * does not put a command back together: split one and a pause of a few milliseconds makes it
 * program a truncated block.
 */
internal class UsbBulkOutputStream(
    private val closed: AtomicBoolean,
    private val transfer: (buf: ByteArray, len: Int) -> Int
) : OutputStream() {
    override fun write(b: Int) {
        write(byteArrayOf(b.toByte()), 0, 1)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (closed.get()) throw IOException("USB serial closed")
        var written = 0
        while (written < len) {
            if (closed.get()) throw IOException("USB serial closed")
            val chunkSize = minOf(len - written, MAX_TRANSFER)
            val slice = if (off + written == 0 && chunkSize == b.size) b
            else b.copyOfRange(off + written, off + written + chunkSize)
            val sent = transfer(slice, slice.size)
            if (sent < 0) throw IOException("USB bulk write failed ($sent)")
            if (sent == 0) throw IOException("USB bulk write timed out")
            written += sent
        }
    }

    companion object {
        /** The most `bulkTransfer` takes before Android 9. */
        const val MAX_TRANSFER = 16 * 1024
    }
}

private const val WRITE_TIMEOUT_MS = 2000

class UsbSerialLink(
    override val label: String,
    private val connection: UsbDeviceConnection,
    private val controlInterface: UsbInterface?,
    private val dataInterface: UsbInterface,
    private val inEndpoint: UsbEndpoint,
    private val outEndpoint: UsbEndpoint
) : HardwareLink {
    override val kind: TransportKind = TransportKind.USB_OTG
    private val closed = AtomicBoolean(false)

    override val input: InputStream = UsbBulkInputStream(
        packetBufferSize = inEndpoint.maxPacketSize,
        closed = closed,
        readBulk = { buf, len, timeout -> connection.bulkTransfer(inEndpoint, buf, len, timeout) }
    )

    override val output: OutputStream = UsbBulkOutputStream(closed) { buf, len ->
        connection.bulkTransfer(outEndpoint, buf, len, WRITE_TIMEOUT_MS)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching {
            val ctrlIndex = controlInterface?.id ?: dataInterface.id
            connection.controlTransfer(0x21, 0x22, 0x00, ctrlIndex, null, 0, 200)
        }
        runCatching { connection.releaseInterface(dataInterface) }
        controlInterface?.let { iface ->
            if (iface != dataInterface) runCatching { connection.releaseInterface(iface) }
        }
        runCatching { connection.close() }
    }
}
