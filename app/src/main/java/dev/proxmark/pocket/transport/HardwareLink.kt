package dev.proxmark.pocket.transport

import android.net.LocalServerSocket
import android.net.LocalSocket
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

enum class TransportKind(val label: String, val shortLabel: String) {
    BLUETOOTH_CLASSIC("Bluetooth Classic (Blue Shark)", "BT"),
    USB_OTG("USB OTG Serial", "USB"),
    BLE("Bluetooth LE (Proxmark5 BWM)", "BLE"),
    WIFI_TCP("Wi-Fi / TCP", "TCP"),
    OFFLINE("Offline Iceman Engine", "OFFLINE"),
    DEMO("Demo Mode", "DEMO")
}

interface HardwareLink : Closeable {
    val label: String
    val kind: TransportKind
    val input: InputStream
    val output: OutputStream
    override fun close()
}

/**
 * Bridges any Android HardwareLink (Bluetooth Classic SPP, USB OTG CDC-ACM, or BLE GATT)
 * to an Android abstract-namespace Unix domain socket (`socket:<name>`), which upstream
 * RRG/Iceman `uart_posix.c` opens natively with zero TCP/network overhead.
 */
class AbstractSocketBridge(
    private val link: HardwareLink,
    private val onDisconnect: () -> Unit = {}
) : Closeable {
    val socketName: String = "slop_prox_${UUID.randomUUID().toString().replace("-", "").take(16)}"
    val pm3PortSpec: String get() = "socket:$socketName"

    private val server: LocalServerSocket = LocalServerSocket(socketName)
    private val closed = AtomicBoolean(false)
    @Volatile private var clientSocket: LocalSocket? = null
    private var acceptThread: Thread? = null
    private var rxThread: Thread? = null
    private var txThread: Thread? = null

    fun start() {
        acceptThread = Thread({
            try {
                val client = server.accept()
                if (closed.get()) {
                    runCatching { client.close() }
                    return@Thread
                }
                clientSocket = client
                val localIn = client.inputStream
                val localOut = client.outputStream

                // Client (libpm3) -> Hardware link
                txThread = Thread({
                    relay(localIn, link.output)
                }, "pm3-bridge-tx").apply { isDaemon = true; start() }

                // Hardware link -> Client (libpm3)
                rxThread = Thread({
                    relay(link.input, localOut)
                }, "pm3-bridge-rx").apply { isDaemon = true; start() }
            } catch (_: IOException) {
                if (!closed.get()) close()
            }
        }, "pm3-bridge-accept").apply {
            isDaemon = true
            start()
        }
    }

    private fun relay(src: InputStream, dst: OutputStream) {
        val buf = ByteArray(4096)
        try {
            while (!closed.get()) {
                val n = src.read(buf)
                if (n <= 0) break
                dst.write(buf, 0, n)
                dst.flush()
            }
        } catch (_: IOException) {
            // Link or local socket closed.
        } finally {
            close()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { clientSocket?.close() }
        runCatching { server.close() }
        runCatching { link.close() }
        onDisconnect()
    }
}
