package dev.proxmark.pocket

import java.io.File
import java.net.DatagramSocket
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** native/test/fake_link.py: a reader over [protocol] ("tcp", "udp" or "ws"), with chosen faults. */
class FakeLink(
    private val protocol: String = "tcp",
    vararg faults: String
) : AutoCloseable {
    val port: Int = if (protocol == "udp") DatagramSocket(0).use { it.localPort } else ServerSocket(0).use { it.localPort }
    private val process: Process
    private val log = StringBuffer()

    init {
        val repository = File(System.getProperty("pm3.repository") ?: "..").absoluteFile
        process = ProcessBuilder(
            listOf(
                "python3", "-I", File(repository, "native/test/fake_link.py").path, "--$protocol", port.toString()
            ) + faults
        ).redirectErrorStream(true).start()
        val listening = CountDownLatch(1)
        thread(isDaemon = true) {
            process.inputStream.bufferedReader().forEachLine {
                log.appendLine(it)
                if ("listening" in it) listening.countDown()
            }
        }
        check(listening.await(10, TimeUnit.SECONDS)) { "The fake reader did not start: $log" }
    }

    val requests: String get() = log.toString()

    /** Stops answering, the connection stays open. */
    fun goSilent() {
        process.outputStream.apply {
            write("silent\n".toByteArray())
            flush()
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while ("silent now" !in requests) {
            check(System.nanoTime() < deadline) { "The fake reader did not go silent: $log" }
            Thread.sleep(10)
        }
    }

    override fun close() {
        process.destroy()
        process.waitFor(5, TimeUnit.SECONDS)
    }
}
