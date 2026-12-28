package dev.proxmark.pocket

import dev.proxmark.pocket.transport.BridgeEndpoint
import dev.proxmark.pocket.transport.BridgeServer
import dev.proxmark.pocket.transport.HardwareLink
import dev.proxmark.pocket.transport.TransportKind
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.InflaterInputStream
import kotlin.concurrent.thread
import org.json.JSONObject

private val repository get() = File(System.getProperty("pm3.repository") ?: "..").absoluteFile

/** native/test/fake_bootloader.py, a reader with its bootloader, "plugged in" on a TCP port. */
class FlashableReader(profile: String = "{}") : AutoCloseable {
    val port: Int = ServerSocket(0).use { it.localPort }
    val events = CopyOnWriteArrayList<JSONObject>()
    private val dumps = LinkedBlockingQueue<String>()
    /** Every write the app made to the reader, one array per USB transfer. */
    val writes = CopyOnWriteArrayList<ByteArray>()

    private val process = ProcessBuilder(
        "python3", File(repository, "native/test/fake_bootloader.py").path,
        "--tcp", port.toString(), "--profile", profile
    ).redirectErrorStream(true).start()

    init {
        thread(isDaemon = true) {
            process.inputStream.bufferedReader().forEachLine { line ->
                val event = runCatching { JSONObject(line) }.getOrNull()
                when (event?.optString("event")) {
                    null -> System.err.println("fake reader: $line")
                    "flash" -> dumps.add(event.getString("data"))
                    else -> events.add(event)
                }
            }
        }
        waitFor("present")
    }

    fun named(name: String) = events.filter { it.optString("event") == name }

    fun waitFor(name: String, count: Int = 1, seconds: Int = 20) {
        val deadline = System.nanoTime() + seconds * 1_000_000_000L
        while (named(name).size < count) {
            check(System.nanoTime() < deadline && process.isAlive) { "No '$name' from the fake reader: $events" }
            Thread.sleep(20)
        }
    }

    fun flash(): ByteArray {
        process.outputStream.write("dump\n".toByteArray())
        process.outputStream.flush()
        val data = checkNotNull(dumps.poll(20, TimeUnit.SECONDS)) { "No flash dump" }
        return InflaterInputStream(Base64.getDecoder().decode(data).inputStream()).readBytes()
    }

    /** The reader as it is now, or null while it is away, restarting or unplugged. */
    fun open(): HardwareLink? = try {
        Link(Socket(InetAddress.getLoopbackAddress(), port))
    } catch (_: IOException) {
        null
    }

    private inner class Link(private val socket: Socket) : HardwareLink {
        override val label = "Fake Proxmark"
        override val kind = TransportKind.USB_OTG
        override val input: InputStream = socket.getInputStream()
        override val output: OutputStream = object : OutputStream() {
            private val target = socket.getOutputStream()
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                writes.add(b.copyOfRange(off, off + len))
                target.write(b, off, len)
            }
        }

        override fun close() = socket.close()
    }

    override fun close() {
        process.destroy()
        process.waitFor(5, TimeUnit.SECONDS)
    }
}

/** A device that is already gone, as USB still lists for a moment while the reader restarts. */
class GoneLink : HardwareLink {
    override val label = "Gone"
    override val kind = TransportKind.USB_OTG
    override val input: InputStream = object : InputStream() {
        override fun read() = -1
    }
    override val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) = throw IOException("No such device")
    }

    override fun close() = Unit
}

/** The bridge's listening socket on the JVM, which has no abstract-namespace sockets of its own. */
internal class RelayBridgeServer(name: String) : BridgeServer {
    private val server = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
    private val relay = ProcessBuilder(
        "python3", "-I", File(repository, "native/test/abstract_relay.py").path, name, server.localPort.toString()
    ).redirectError(ProcessBuilder.Redirect.INHERIT).start()

    private val said = relay.inputStream.bufferedReader()
    private val closed = AtomicBoolean(false)

    init {
        // like AndroidLocalBridgeServer, fail with an IOException, which the bridge retries
        if (said.readLine() != "listening") {
            server.close()
            relay.destroy()
            throw IOException("The relay did not start")
        }
    }

    override fun accept(): BridgeEndpoint {
        val client = server.accept()
        return object : BridgeEndpoint {
            override val input: InputStream = client.getInputStream()
            override val output: OutputStream = client.getOutputStream()
            override fun close() = client.close()
        }
    }

    /** Returns once the name is free again, as closing a real socket does. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { relay.outputStream.close() }
        runCatching { said.readLine() }
        runCatching { server.close() }
    }
}
