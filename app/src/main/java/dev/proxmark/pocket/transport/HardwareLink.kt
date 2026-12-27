package dev.proxmark.pocket.transport

import android.net.LocalServerSocket
import android.net.LocalSocket
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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

/** Minimal stream endpoint abstraction so bridges can be unit-tested on JVM without Android LocalSocket. */
internal interface BridgeEndpoint : Closeable {
    val input: InputStream
    val output: OutputStream
    override fun close()
}

internal interface BridgeServer : Closeable {
    @Throws(IOException::class)
    fun accept(): BridgeEndpoint
    override fun close()
}

internal class AndroidLocalBridgeServer(name: String) : BridgeServer {
    private val server = LocalServerSocket(name)

    override fun accept(): BridgeEndpoint {
        val client: LocalSocket = server.accept()
        return object : BridgeEndpoint {
            override val input: InputStream = client.inputStream
            override val output: OutputStream = client.outputStream
            override fun close() {
                runCatching { client.close() }
            }
        }
    }

    override fun close() {
        runCatching { server.close() }
    }
}

/**
 * Bridges a single Android HardwareLink (Bluetooth Classic SPP, USB OTG CDC-ACM, or BLE GATT)
 * to an Android abstract-namespace Unix domain socket (`socket:<name>`), which upstream
 * RRG/Iceman `uart_posix.c` opens natively with zero TCP/network overhead.
 */
class AbstractSocketBridge internal constructor(
    private val link: HardwareLink,
    private val onDisconnect: () -> Unit = {},
    val socketName: String = defaultSocketName(link.kind),
    private val server: BridgeServer = AndroidLocalBridgeServer(socketName)
) : Closeable {
    constructor(link: HardwareLink, onDisconnect: () -> Unit = {}) : this(
        link = link,
        onDisconnect = onDisconnect,
        socketName = defaultSocketName(link.kind)
    )

    val pm3PortSpec: String get() = "socket:$socketName"

    companion object {
        internal fun defaultSocketName(kind: TransportKind): String {
            val prefix = when (kind) {
                TransportKind.USB_OTG -> "slop_prox_usb_"
                TransportKind.BLE -> "slop_prox_ble_"
                TransportKind.BLUETOOTH_CLASSIC -> "slop_prox_bt_"
                else -> "slop_prox_"
            }
            return prefix + UUID.randomUUID().toString().replace("-", "").take(16)
        }
    }

    private val closed = AtomicBoolean(false)
    @Volatile private var clientSocket: BridgeEndpoint? = null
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
                val localIn = client.input
                val localOut = client.output

                // Client (libpm3) -> Hardware link
                txThread = Thread({
                    relay(localIn, link.output)
                }, "pm3-bridge-tx").apply { isDaemon = true; start() }

                // Hardware link -> Client (libpm3)
                rxThread = Thread({
                    relay(link.input, localOut)
                }, "pm3-bridge-rx").apply { isDaemon = true; start() }
            } catch (_: IOException) {
                if (!closed.get()) closeInternal(notify = true)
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
            closeInternal(notify = true)
        }
    }

    private fun closeInternal(notify: Boolean) {
        if (!closed.compareAndSet(false, true)) return
        runCatching { clientSocket?.close() }
        runCatching { server.close() }
        runCatching { link.close() }
        if (notify) {
            onDisconnect()
        }
    }

    /** Explicit owner close: unblocks all I/O immediately without firing an unexpected-disconnect callback. */
    override fun close() {
        closeInternal(notify = false)
    }
}

/**
 * Multi-session abstract socket bridge for firmware flashing (`pm3_flash`).
 *
 * Upstream `enter_bootloader()` (`flash.c:627-664`) connects once in OS mode to send
 * `CMD_START_FLASH`, closes the socket, waits for the Proxmark to reboot its USB peripheral
 * into bootloader mode, and reconnects to the SAME `socket:<name>` path. This bridge keeps
 * listening across sequential sessions and asks [linkProvider] for a fresh [HardwareLink]
 * on each accepted connection until [close] is called.
 */
class ReconnectableSocketBridge internal constructor(
    private val linkProvider: (attempt: Int) -> HardwareLink?,
    val socketName: String = "slop_prox_flash_${UUID.randomUUID().toString().replace("-", "").take(16)}",
    private val server: BridgeServer = AndroidLocalBridgeServer(socketName)
) : Closeable {
    constructor(linkProvider: (attempt: Int) -> HardwareLink?) : this(
        linkProvider = linkProvider,
        socketName = "slop_prox_flash_${UUID.randomUUID().toString().replace("-", "").take(16)}"
    )

    val pm3PortSpec: String get() = "socket:$socketName"

    private val closed = AtomicBoolean(false)
    private val attempts = AtomicInteger(0)
    @Volatile private var activeClient: BridgeEndpoint? = null
    @Volatile private var activeLink: HardwareLink? = null
    private var acceptThread: Thread? = null

    fun start() {
        acceptThread = Thread({
            while (!closed.get()) {
                val client = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                if (closed.get()) {
                    runCatching { client.close() }
                    break
                }
                val attempt = attempts.getAndIncrement()
                val link = runCatching { linkProvider(attempt) }.getOrNull()
                if (link == null) {
                    runCatching { client.close() }
                    continue
                }
                activeClient = client
                activeLink = link
                val sessionDone = AtomicBoolean(false)
                fun endSession() {
                    if (!sessionDone.compareAndSet(false, true)) return
                    runCatching { client.close() }
                    runCatching { link.close() }
                }

                val tx = Thread({
                    relaySession(client.input, link.output, sessionDone, ::endSession)
                }, "pm3-flash-tx-$attempt").apply { isDaemon = true; start() }
                val rx = Thread({
                    relaySession(link.input, client.output, sessionDone, ::endSession)
                }, "pm3-flash-rx-$attempt").apply { isDaemon = true; start() }

                runCatching { tx.join() }
                runCatching { rx.join() }
                endSession()
                activeClient = null
                activeLink = null
            }
        }, "pm3-flash-accept").apply {
            isDaemon = true
            start()
        }
    }

    private fun relaySession(
        src: InputStream,
        dst: OutputStream,
        sessionDone: AtomicBoolean,
        endSession: () -> Unit
    ) {
        val buf = ByteArray(4096)
        try {
            while (!closed.get() && !sessionDone.get()) {
                val n = src.read(buf)
                if (n <= 0) break
                dst.write(buf, 0, n)
                dst.flush()
            }
        } catch (_: IOException) {
            // Session closed by either libpm3 (handover) or USB reset.
        } finally {
            endSession()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { activeClient?.close() }
        runCatching { activeLink?.close() }
        runCatching { server.close() }
    }
}
