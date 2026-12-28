// SPDX-License-Identifier: GPL-3.0-or-later
package dev.proxmark.pocket.transport

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import com.hoho.android.usbserial.driver.Ch34xSerialDriver
import com.hoho.android.usbserial.driver.Cp21xxSerialDriver
import com.hoho.android.usbserial.driver.FtdiSerialDriver
import com.hoho.android.usbserial.driver.ProlificSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A USB to UART bridge chip. An adapter built on one reaches a Proxmark's UART, such as
 * the RDV4 FPC connector, like a serial port does on a desktop.
 */
enum class UsbAdapterChip(val label: String) {
    CP210X("CP210x"),
    FTDI("FTDI"),
    CH34X("CH34x"),
    PL2303("PL2303");

    private val ids: Map<Int, IntArray> by lazy {
        when (this) {
            CP210X -> Cp21xxSerialDriver.getSupportedDevices()
            FTDI -> FtdiSerialDriver.getSupportedDevices()
            CH34X -> Ch34xSerialDriver.getSupportedDevices()
            PL2303 -> ProlificSerialDriver.getSupportedDevices()
        }.entries.associate { it.key.toInt() to it.value }
    }

    private fun driver(device: UsbDevice): UsbSerialDriver = when (this) {
        CP210X -> Cp21xxSerialDriver(device)
        FTDI -> FtdiSerialDriver(device)
        CH34X -> Ch34xSerialDriver(device)
        PL2303 -> ProlificSerialDriver(device)
    }

    /** The serial ports of [device]; FT2232H, CP2105 and the like have more than one. */
    internal fun ports(device: UsbDevice): List<UsbSerialPort> =
        runCatching { driver(device).ports }.getOrDefault(emptyList())

    companion object {
        fun of(vendorId: Int, productId: Int): UsbAdapterChip? =
            entries.firstOrNull { chip -> chip.ids[vendorId]?.contains(productId) == true }
    }
}

/** Opening USB serial adapters, and what to tell the user about them. */
object UsbAdapters {
    /** The firmware's USART_BAUD_RATE. */
    const val DEFAULT_BAUD = 115200

    /** The rates the Blue Shark add-on and `usart btfactory` know. Others in range work too. */
    val BAUD_RATES = listOf(1200, 2400, 4800, 9600, 19200, 38400, 57600, DEFAULT_BAUD, 230400, 460800, 921600, 1382400)

    // what the four drivers and the firmware's USART can be asked for
    val BAUD_RANGE = 300..6_000_000

    // read requests kept waiting, so a busy phone does not overrun the few bytes an adapter holds
    private const val PENDING_READS = 16

    const val FLASH_REFUSED = "Firmware cannot be flashed through a serial adapter: the bootloader only answers " +
        "on the Proxmark's own USB port. Unplug the adapter, connect the Proxmark to the phone with a USB cable, " +
        "then flash."

    const val FLASH_REFUSED_UART = "This reader is connected over its UART, and the bootloader only answers on " +
        "the Proxmark's own USB port. Disconnect, plug the Proxmark into the phone with a USB cable, then flash."

    fun noAnswer(chip: UsbAdapterChip, baudRate: Int, clientSaid: String?): String =
        "Could not reach a Proxmark through the ${chip.label} serial adapter at $baudRate baud. Check that TX and RX " +
            "are crossed (on an RDV4 the adapter's TX goes to FPC pin 6 and its RX to pin 7), GND is connected and " +
            "the reader is powered, that this is the baud rate of its UART, and that its firmware has FPC UART " +
            "support (the Blue Shark build)." + clientSaid?.let { " The client said: $it" }.orEmpty()

    @Throws(IOException::class)
    fun open(context: Context, device: UsbDevice, chip: UsbAdapterChip, portIndex: Int, baudRate: Int): HardwareLink {
        if (baudRate !in BAUD_RANGE) {
            throw IOException("Choose a baud rate from ${BAUD_RANGE.first} to ${BAUD_RANGE.last}.")
        }
        val manager = context.getSystemService(UsbManager::class.java)
            ?: throw IOException("USB Host is unavailable on this device.")
        if (!manager.hasPermission(device)) {
            throw IOException("USB permission not granted for the ${chip.label} serial adapter.")
        }
        val ports = chip.ports(device)
        val port = ports.getOrNull(portIndex)
            ?: throw IOException("The ${chip.label} serial adapter has no port ${portIndex + 1}.")
        // throws, rather than returning null, when the adapter has just been unplugged
        val connection = runCatching { manager.openDevice(device) }.getOrNull()
            ?: throw IOException("Could not open the serial adapter. Unplug it and plug it in again.")
        configure(port, connection, chip, baudRate)
        val label = "${chip.label} serial adapter" + if (ports.size > 1) " port ${portIndex + 1}" else ""
        return UsbAdapterLink(label, baudRate, UsbPortChannel(port))
    }

    // 8 data bits, no parity, 1 stop bit
    private fun configure(port: UsbSerialPort, connection: UsbDeviceConnection, chip: UsbAdapterChip, baudRate: Int) {
        fun abandon() {
            runCatching { port.close() }
            runCatching { connection.close() }
        }
        try {
            port.open(connection)
            port.setParameters(baudRate, UsbSerialPort.DATABITS_8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
        } catch (e: UnsupportedOperationException) {
            abandon()
            throw IOException("The ${chip.label} adapter cannot run at $baudRate baud. Pick another rate.", e)
        } catch (e: Exception) {
            abandon()
            throw IOException(
                "Could not set up the ${chip.label} serial adapter. Unplug it and plug it in again, " +
                    "and close other apps that use it.", e
            )
        }
        // a desktop serial port raises both when it is opened
        runCatching { port.setDTR(true) }
        runCatching { port.setRTS(true) }
        // bytes left over from an earlier session would garble the first reply
        val stale = ByteArray(512)
        runCatching {
            for (i in 0 until 4) if (port.read(stale, 15) <= 0) break
        }
        // One packet for each request. A longer request ends only with a short packet, so a
        // long download would arrive in bursts further apart than the client waits for the
        // rest of a frame.
        port.setReadQueue(PENDING_READS, port.readEndpoint.maxPacketSize)
    }
}

/** The part of an open serial port that [UsbAdapterLink] needs. */
internal interface SerialChannel {
    /** Waits for data and returns how much arrived, 0 for none. Throws once the port is closed or gone. */
    @Throws(IOException::class)
    fun read(into: ByteArray): Int

    @Throws(IOException::class)
    fun write(data: ByteArray, length: Int, timeoutMs: Int)

    fun close()
}

private class UsbPortChannel(private val port: UsbSerialPort) : SerialChannel {
    // the size of the queued requests
    private val packet = ByteArray(port.readEndpoint.maxPacketSize)

    // timeout 0 waits for a queued request, which cannot drop data as short bulk timeouts can
    override fun read(into: ByteArray): Int {
        val count = port.read(packet, 0)
        packet.copyInto(into, 0, 0, count)
        return count
    }

    override fun write(data: ByteArray, length: Int, timeoutMs: Int) = port.write(data, length, timeoutMs)
    override fun close() = port.close()
}

/** A serial adapter as the client's link to the reader. */
internal class UsbAdapterLink(
    override val label: String,
    private val baudRate: Int,
    private val channel: SerialChannel,
    private val idle: (Long) -> Unit = { Thread.sleep(it) }
) : HardwareLink {
    override val kind: TransportKind = TransportKind.USB_OTG
    private val closed = AtomicBoolean(false)

    // The library throws runtime exceptions when the port is closed under a running call,
    // and one of those on a bridge thread would end the app: everything becomes an end of
    // stream or an IOException here.
    override val input: InputStream = object : InputStream() {
        private val buffer = ByteArray(4096)
        private var position = 0
        private var limit = 0

        override fun read(): Int {
            val single = ByteArray(1)
            return if (read(single, 0, 1) <= 0) -1 else single[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (!closed.get()) {
                if (position < limit) {
                    val count = minOf(len, limit - position)
                    System.arraycopy(buffer, position, b, off, count)
                    position += count
                    return count
                }
                val read = try {
                    channel.read(buffer)
                } catch (_: Exception) {
                    return -1
                }
                if (read > 0) {
                    position = 0
                    limit = read
                } else {
                    runCatching { idle(2) }
                }
            }
            return -1
        }
    }

    override val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (closed.get()) throw IOException("The serial adapter is closed.")
            if (len == 0) return
            val data = if (off == 0) b else b.copyOfRange(off, off + len)
            // ten bits on the wire for each byte, on top of a margin
            val timeoutMs = WRITE_MARGIN_MS + (len * 10_000L / baudRate).toInt()
            try {
                channel.write(data, len, timeoutMs)
            } catch (e: IOException) {
                throw e
            } catch (e: RuntimeException) {
                throw IOException("The serial adapter was disconnected.", e)
            }
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) runCatching { channel.close() }
    }

    private companion object {
        const val WRITE_MARGIN_MS = 2_000
    }
}
