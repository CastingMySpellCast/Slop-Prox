package dev.proxmark.pocket.transport

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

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

/**
 * Accepts until the peer belongs to [uid]. Any app that learns an abstract socket's
 * name can connect to it, and only our own client may reach the reader.
 */
internal fun <T> acceptFromUid(uid: Int, accept: () -> T, uidOf: (T) -> Int, reject: (T) -> Unit): T {
    while (true) {
        val peer = accept()
        if (runCatching { uidOf(peer) }.getOrNull() == uid) return peer
        reject(peer)
    }
}

internal class AndroidLocalBridgeServer(name: String) : BridgeServer {
    private val server = LocalServerSocket(name)

    override fun accept(): BridgeEndpoint {
        val client: LocalSocket = acceptFromUid(
            uid = android.os.Process.myUid(),
            accept = { server.accept() },
            uidOf = { it.peerCredentials.uid },
            reject = { runCatching { it.close() } }
        )
        return object : BridgeEndpoint {
            override val input: InputStream = client.inputStream
            override val output: OutputStream = client.outputStream
            // close() alone leaves a thread blocked in read() blocked: shut the socket down first
            override fun close() {
                runCatching { client.shutdownInput() }
                runCatching { client.shutdownOutput() }
                runCatching { client.close() }
            }
        }
    }

    override fun close() {
        // likewise for accept(), which would otherwise keep its thread and the listening socket
        runCatching { Os.shutdown(server.fileDescriptor, OsConstants.SHUT_RDWR) }
        runCatching { server.close() }
    }
}

/**
 * Serves an Android HardwareLink (Bluetooth Classic SPP, USB OTG CDC-ACM or BLE GATT)
 * as an abstract-namespace Unix socket (`socket:<name>`), which upstream uart_posix.c
 * opens natively.
 *
 * The client may close the socket and connect again while the link stays up (`hw
 * disconnect` then `hw connect`, or its own reconnect), so the listener keeps running
 * until the link itself fails or the owner closes the bridge.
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

    fun start() {
        // Hardware link -> whoever is connected; runs for the life of the link
        thread(name = "pm3-bridge-rx", isDaemon = true) {
            val buffer = ByteArray(4096)
            try {
                while (!closed.get()) {
                    val n = link.input.read(buffer)
                    if (n <= 0) break
                    val client = clientSocket ?: continue // nobody to tell
                    try {
                        client.output.write(buffer, 0, n)
                        client.output.flush()
                    } catch (_: IOException) {
                        // the client went away, its thread cleans up
                    }
                }
            } catch (_: IOException) {
                // the link failed
            }
            closeInternal(notify = true)
        }
        // Client -> hardware link, one client at a time
        thread(name = "pm3-bridge-accept", isDaemon = true) {
            while (!closed.get()) {
                val client = try {
                    server.accept()
                } catch (_: IOException) {
                    closeInternal(notify = true)
                    break
                }
                if (closed.get()) {
                    runCatching { client.close() }
                    break
                }
                clientSocket = client
                try {
                    val buffer = ByteArray(4096)
                    while (!closed.get()) {
                        val n = try {
                            client.input.read(buffer)
                        } catch (_: IOException) {
                            -1
                        }
                        if (n <= 0) break
                        link.output.write(buffer, 0, n)
                        link.output.flush()
                    }
                } catch (_: IOException) {
                    closeInternal(notify = true)
                }
                clientSocket = null
                runCatching { client.close() }
            }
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
 * Socket bridge for firmware flashing.
 *
 * The flasher connects in OS mode, sends CMD_START_FLASH, closes the port, waits for the
 * reader to come back as a bootloader and opens the same port again (flash.c
 * enter_bootloader). [linkProvider] supplies the reader for each of those sessions.
 *
 * With [listenPerSession] the socket only listens while a link is ready, so the flasher
 * keeps retrying its connect while the reader reboots or the user answers the USB
 * permission prompt.
 */
class ReconnectableSocketBridge internal constructor(
    private val linkProvider: (attempt: Int) -> HardwareLink?,
    val socketName: String = flashSocketName(),
    private val openServer: (String) -> BridgeServer,
    private val listenPerSession: Boolean
) : Closeable {
    constructor(linkProvider: (attempt: Int) -> HardwareLink?) : this(
        linkProvider = linkProvider,
        socketName = flashSocketName(),
        openServer = { AndroidLocalBridgeServer(it) },
        listenPerSession = true
    )

    /** One server for every session, for tests. */
    internal constructor(
        linkProvider: (attempt: Int) -> HardwareLink?,
        socketName: String,
        server: BridgeServer
    ) : this(linkProvider, socketName, { server }, false)

    val pm3PortSpec: String get() = "socket:$socketName"

    private val closed = AtomicBoolean(false)
    private val attempts = AtomicInteger(0)
    @Volatile private var activeServer: BridgeServer? = null
    @Volatile private var activeClient: BridgeEndpoint? = null
    @Volatile private var activeLink: HardwareLink? = null

    fun start() {
        thread(name = "pm3-flash-accept", isDaemon = true) {
            var server: BridgeServer? = null
            while (!closed.get()) {
                var link: HardwareLink? = null
                var client: BridgeEndpoint? = null
                try {
                    if (listenPerSession) {
                        // the reader first, then the socket
                        link = runCatching { linkProvider(attempts.get()) }.getOrNull()
                        if (link == null) {
                            Thread.sleep(500)
                            continue
                        }
                        activeLink = link
                    }
                    server = server ?: openServer(socketName)
                    activeServer = server
                    if (closed.get()) break
                    client = server.accept()
                    if (closed.get()) break
                    val attempt = attempts.getAndIncrement()
                    if (!listenPerSession) link = runCatching { linkProvider(attempt) }.getOrNull()
                    if (link == null) continue
                    activeClient = client
                    activeLink = link
                    if (listenPerSession) {
                        server.close()
                        server = null
                    }
                    relaySession(client, link, attempt)
                } catch (_: IOException) {
                    if (!listenPerSession) break
                    Thread.sleep(200)
                } finally {
                    runCatching { client?.close() }
                    runCatching { link?.close() }
                    activeClient = null
                    activeLink = null
                }
            }
            runCatching { server?.close() }
        }
    }

    private fun relaySession(client: BridgeEndpoint, link: HardwareLink, attempt: Int) {
        val done = AtomicBoolean(false)
        fun end() {
            if (!done.compareAndSet(false, true)) return
            runCatching { client.close() }
            runCatching { link.close() }
        }
        val tx = thread(name = "pm3-flash-tx-$attempt", isDaemon = true) {
            try {
                // one write per command: the bootloader drops whatever follows a
                // command inside the same USB packet
                Pm3Frames.relay(client.input, link.output) { !closed.get() && !done.get() }
            } catch (_: IOException) {
                // closed by the flasher or by a USB reset
            } finally {
                end()
            }
        }
        val rx = thread(name = "pm3-flash-rx-$attempt", isDaemon = true) {
            val buffer = ByteArray(4096)
            try {
                while (!closed.get() && !done.get()) {
                    val n = link.input.read(buffer)
                    if (n <= 0) break
                    client.output.write(buffer, 0, n)
                    client.output.flush()
                }
            } catch (_: IOException) {
                // same
            } finally {
                end()
            }
        }
        tx.join()
        rx.join()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { activeClient?.close() }
        runCatching { activeLink?.close() }
        runCatching { activeServer?.close() }
    }

    private companion object {
        fun flashSocketName() = "slop_prox_flash_${UUID.randomUUID().toString().replace("-", "").take(16)}"
    }
}
