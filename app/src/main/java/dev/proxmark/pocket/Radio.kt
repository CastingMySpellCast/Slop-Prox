package dev.proxmark.pocket

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import dev.proxmark.pocket.diagnostics.Diagnostics
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull

data class Peer(val name: String, val address: String)

private val serialPort = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
private val likelyReader = Regex("pm3|proxmark|blue[ _-]?shark", RegexOption.IGNORE_CASE)

/** The caller checks BLUETOOTH_CONNECT and runs one check at a time. */
@SuppressLint("MissingPermission")
class Radio(context: Context) {
    private val appContext = context.applicationContext
    private val adapter get() = appContext.getSystemService(BluetoothManager::class.java)?.adapter
    private val current = AtomicReference<Session?>()

    private class Session {
        @Volatile var socket: BluetoothSocket? = null
        @Volatile var diagnostics: Diagnostics? = null

        fun close() {
            try {
                socket?.close()
            } catch (_: IOException) {
                // The link may already be gone. Keep the original failure.
            }
        }
    }

    fun available(): Boolean = adapter != null
    fun enabled(): Boolean = adapter?.isEnabled == true

    private fun bonded() = adapter?.bondedDevices.orEmpty()
        .filter { it.type != BluetoothDevice.DEVICE_TYPE_LE }

    fun paired(): List<Peer> = bonded()
        .map { Peer(it.name?.trim().orEmpty().ifEmpty { "Unnamed device" }, it.address) }
        .sortedWith(compareBy<Peer>({ !likelyReader.containsMatchIn(it.name) }, { it.name.lowercase() }, { it.address }))

    suspend fun connect(peer: Peer): Int {
        val session = Session()
        current.getAndSet(session)?.close()
        val diagnostics = session.runIo("Bluetooth connection", 15_000) {
            if (!enabled()) throw IOException("Turn on Bluetooth and try again.")
            val device = bonded().firstOrNull { it.address == peer.address }
                ?: throw IOException("Pair your Proxmark3 in Bluetooth settings first.")
            val socket = device.createRfcommSocketToServiceRecord(serialPort)
            session.socket = socket
            // A disconnect can win the race while Android creates the socket.
            if (current.get() !== session) {
                session.close()
                throw IOException("Connection cancelled.")
            }
            try {
                socket.connect()
            } catch (e: IOException) {
                throw IOException("Check the adapter power and close other Bluetooth clients.", e)
            }
            Diagnostics(socket.inputStream, socket.outputStream)
        }
        val latency = session.runIo("Proxmark3 handshake", 10_000) { diagnostics.ping() }
        session.diagnostics = diagnostics
        return latency
    }

    suspend fun ping(): Int = check("Ping", 10_000) { ping() }
    suspend fun firmware(): Diagnostics.Firmware = check("Firmware query", 10_000) { firmware() }
    suspend fun antenna(): Diagnostics.Antenna = check("Antenna test", 15_000) { antenna() }

    private suspend fun <T : Any> check(name: String, ms: Long, block: Diagnostics.() -> T): T {
        val session = current.get()
        val diagnostics = session?.diagnostics ?: throw IOException("Connect to a Proxmark3 first.")
        return session.runIo(name, ms) { diagnostics.block() }
    }

    private suspend fun <T : Any> Session.runIo(name: String, ms: Long, block: () -> T): T =
        socketCall(name, ms, onAbort = {
            if (current.compareAndSet(this, null)) close()
        }) {
            val result = block()
            if (current.get() !== this) throw IOException("Bluetooth disconnected.")
            result
        }

    suspend fun openClassicLink(peer: Peer): dev.proxmark.pocket.transport.HardwareLink {
        val session = Session()
        current.getAndSet(session)?.close()
        val socket = session.runIo("Bluetooth connection", 15_000) {
            if (!enabled()) throw IOException("Turn on Bluetooth and try again.")
            val device = bonded().firstOrNull { it.address == peer.address }
                ?: throw IOException("Pair your Proxmark3 in Bluetooth settings first.")
            val rfcomm = device.createRfcommSocketToServiceRecord(serialPort)
            session.socket = rfcomm
            if (current.get() !== session) {
                session.close()
                throw IOException("Connection cancelled.")
            }
            try {
                rfcomm.connect()
            } catch (e: IOException) {
                throw IOException("Check the adapter power and close other Bluetooth clients.", e)
            }
            rfcomm
        }
        return object : dev.proxmark.pocket.transport.HardwareLink {
            override val label: String = peer.name
            override val kind = dev.proxmark.pocket.transport.TransportKind.BLUETOOTH_CLASSIC
            override val input = socket.inputStream
            override val output = socket.outputStream
            override fun close() {
                session.close()
                current.compareAndSet(session, null)
            }
        }
    }

    fun close() {
        current.getAndSet(null)?.close()
    }
}

internal suspend fun <T : Any> socketCall(
    name: String,
    timeoutMs: Long,
    onAbort: () -> Unit,
    block: () -> T
): T = supervisorScope {
    // Only time out the wait. Cancelling a coroutine cannot interrupt a socket read,
    // so close the socket before the scope waits for the worker to finish.
    val worker = async(Dispatchers.IO) { block() }
    try {
        withTimeoutOrNull(timeoutMs) { worker.await() }
            ?: throw IOException("$name timed out. Check the adapter and reconnect.")
    } catch (e: Exception) {
        onAbort()
        throw e
    }
}
