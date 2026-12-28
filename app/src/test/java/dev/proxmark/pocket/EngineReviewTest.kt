package dev.proxmark.pocket

import android.os.Looper
import dev.proxmark.pocket.nativebridge.Pm3Client
import dev.proxmark.pocket.nativebridge.Pm3Engine
import dev.proxmark.pocket.nativebridge.Pm3Event
import dev.proxmark.pocket.nativebridge.Pm3Launcher
import dev.proxmark.pocket.nativebridge.Pm3Observer
import dev.proxmark.pocket.nativebridge.Pm3OutputParser
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.nativebridge.Pm3Result
import dev.proxmark.pocket.nativebridge.Pm3SessionManager
import dev.proxmark.pocket.nativebridge.ProcessPm3Engine
import dev.proxmark.pocket.nativebridge.StreamingUtf8Collector
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A client process whose output the test writes and whose input it reads. */
private class FakeProcess : Process() {
    private val chunks = LinkedBlockingQueue<ByteArray>()
    val written = LinkedBlockingQueue<String>()
    @Volatile private var dead = false

    fun emit(text: String) = chunks.put(text.toByteArray())
    fun prompt(status: Int? = null) {
        if (status != null) emit("\u001B]5113;status;$status\u0007")
        emit("\u001B]5113;prompt\u0007[offline] pm3 --> ")
    }

    fun finish() {
        dead = true
        chunks.put(ByteArray(0))
    }

    private val input = object : InputStream() {
        private var current = ByteArray(0)
        private var offset = 0
        override fun read(): Int = throw UnsupportedOperationException()
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (offset == current.size) {
                current = chunks.take()
                offset = 0
                if (current.isEmpty()) {
                    chunks.put(current)
                    return -1
                }
            }
            val n = minOf(len, current.size - offset)
            current.copyInto(b, off, offset, offset + n)
            offset += n
            return n
        }
    }

    private val output = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            written.put(String(b, off, len))
        }
    }

    override fun getOutputStream(): OutputStream = output
    override fun getInputStream(): InputStream = input
    override fun getErrorStream(): InputStream = input
    override fun waitFor(): Int {
        while (!dead) Thread.sleep(5)
        return 0
    }

    override fun exitValue(): Int = if (dead) 0 else throw IllegalThreadStateException()
    override fun destroy() = finish()
}

private class FakeLauncher(private val tools: () -> FakeProcess = { FakeProcess() }) : Pm3Launcher {
    val client = FakeProcess()
    override val unavailableReason: String? = null
    override val version = "fake"
    override val guiDir = File("unused")
    override val homeDir = File("unused")
    override val shareDir = File("unused")
    override val commandsFile = File("unused")
    override fun prepare(onProgress: ((Int) -> Unit)?) {}
    override fun start(columns: Int): Process = client.also { it.prompt() }
    override fun startTool(name: String, args: List<String>, columns: Int, extra: Map<String, String>): Process = tools()
    override fun toolNames() = listOf("mfkey32")
}

private open class StubEngine : Pm3Engine {
    @Volatile var online = false
    val executed = CopyOnWriteArrayList<String>()
    val ports = CopyOnWriteArrayList<String?>()
    override val isNativeAvailable = true
    override fun ensureInitialized(homeDir: File) {}
    override fun open(port: String?, onChunk: (String) -> Unit): Pm3Result {
        ports.add(port)
        online = port != null
        return Pm3Result(0, "")
    }

    override fun close() {
        online = false
    }

    override fun isConnected() = online
    override fun isPm5() = false
    override fun clientVersion() = "stub"
    override fun execute(command: String, onChunk: (String) -> Unit): Pm3Result {
        executed.add(command)
        return Pm3Result(0, "")
    }

    override fun cancel() {}
    override fun sendInput(text: String) = true
    override fun vocabulary(onlyAvailable: Boolean): List<String> = emptyList()
    override fun flash(
        port: String,
        imagePaths: List<String>,
        unlockBootloader: Boolean,
        force: Boolean,
        onChunk: (String) -> Unit
    ) = Pm3Result(0, "")
}

private fun eventually(what: String, seconds: Long = 10, condition: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
    while (!condition()) {
        check(System.nanoTime() < deadline) { "Timed out waiting for $what" }
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(5)
    }
}

/** Regressions found reviewing the engine layer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EngineReviewTest {
    private fun manager(engine: Pm3Engine) = Pm3SessionManager(
        context = RuntimeEnvironment.getApplication(),
        nativeEngine = engine,
        resourceExtractor = { Pm3Resources.homeDir(it).apply { mkdirs() } }
    )

    @Test
    fun outputArrivingAfterTheResultWasTakenIsIgnored() {
        val seen = StringBuilder()
        val collector = StreamingUtf8Collector { seen.append(it) }
        collector.onOutputBytes("a".toByteArray(), 1)
        assertEquals("a", collector.finish())
        collector.onOutputBytes("late".toByteArray(), 4)
        assertEquals("a", seen.toString())
    }

    @Test
    fun aBrokenMarkerDoesNotSwallowTheNextOne() {
        val events = mutableListOf<Pm3Event>()
        val text = StringBuilder()
        val parser = Pm3OutputParser({ d, s, l -> text.append(String(d, s, l)) }, { events.add(it) })
        val data = "tag says \u001B]5113;cut off\nmore\u001B]5113;prompt\u0007ok".toByteArray()
        parser.feed(data, data.size)
        assertEquals(listOf<Pm3Event>(Pm3Event.Prompt), events)
        assertTrue(text.toString(), text.endsWith("more" + "ok"))
    }

    @Test
    fun outputInTheSameReadAsThePromptIsNotLost() {
        val launcher = FakeLauncher()
        val client = Pm3Client(launcher)
        val idle = StringBuffer()
        client.listener = object : Pm3Client.Listener {
            override fun onIdleOutput(data: ByteArray) {
                idle.append(String(data))
            }
        }
        client.ensureStarted()
        launcher.client.emit("\u001B]5113;prompt\u0007[offline] pm3 --> \n[!!] link lost\n")
        eventually("the message after the prompt") { "[!!] link lost" in idle }
        client.kill()
    }

    @Test
    fun cancelAlsoDropsTheCommandQueuedBehindTheRunningOne() {
        val launcher = FakeLauncher()
        val client = Pm3Client(launcher)
        client.ensureStarted()
        val first = thread { client.execute("hw version", {}) }
        assertEquals("hw version\n", launcher.client.written.poll(5, TimeUnit.SECONDS))
        var queued: Pm3Client.Exec? = null
        val second = thread { queued = client.execute("hf 14a sniff", {}) }
        eventually("the second command to wait") { second.state == Thread.State.WAITING }

        client.cancel()
        assertEquals("\n", launcher.client.written.poll(5, TimeUnit.SECONDS))
        launcher.client.prompt(status = 0)

        first.join(5000)
        second.join(2000)
        assertNull("the cancelled command was still sent", launcher.client.written.poll())
        assertEquals(Pm3Client.ABORTED, queued?.status)
        client.kill()
    }

    @Test
    fun aSemicolonInQuotesCannotSmuggleASecondCommand() {
        val root = Files.createTempDirectory("pm3-review-").toFile()
        val engine = ProcessPm3Engine(HostPm3Launcher(root))
        try {
            val result = engine.execute("rem \"card; hw version\"")
            assertFalse(result.output, "Iceman/pocket" in result.output)
            assertFalse(result.ok)
            assertTrue(result.error.orEmpty(), ";" in result.error.orEmpty())
            // unquoted separators still chain, and apostrophes are not quotes
            assertTrue(engine.execute("rem it's; hw version").output.contains("Iceman/pocket"))
        } finally {
            engine.kill()
            root.deleteRecursively()
        }
    }

    @Test
    fun aTcpHostCannotCarryCommands() = runBlocking {
        val engine = StubEngine()
        val session = manager(engine)
        for (host in listOf("x;hw wipe", "x\nhw wipe", "10.0.0.1 --incognito", "a\"b")) {
            val failure = runCatching { session.openTcp(host, 18888) {} }.exceptionOrNull()
            assertTrue("$host was accepted", failure is IOException)
        }
        assertTrue(engine.ports.toString(), engine.ports.isEmpty())
        session.openTcp(" fe80::1%wlan0 ", 18888) {}
        assertEquals("tcp:fe80::1%wlan0:18888", engine.ports.single())
    }

    @Test
    fun disconnectingWhileAConnectIsInFlightStaysDisconnected() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val engine = object : StubEngine() {
            override fun open(port: String?, onChunk: (String) -> Unit): Pm3Result {
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
                return super.open(port, onChunk)
            }
        }
        val session = manager(engine)
        val connect = async(Dispatchers.IO) { runCatching { session.openTcp("reader", 18888) {} } }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val close = launch(Dispatchers.IO) { session.closeAsync() }
        Thread.sleep(200)
        release.countDown()
        close.join()
        assertTrue("the abandoned connect reported success", connect.await().isFailure)
        assertFalse(engine.online)
        assertEquals("OFFLINE", session.currentTransport.name)
    }

    @Test
    fun closeStopsTheClientsBackgroundReconnect() {
        val root = Files.createTempDirectory("pm3-review-").toFile()
        val engine = ProcessPm3Engine(HostPm3Launcher(root))
        var reader = FakeReader()
        val port = reader.port
        try {
            assertTrue(engine.open("tcp:127.0.0.1:$port").ok)
            reader.close()
            // the client notices while running these, goes offline and keeps retrying
            repeat(2) { engine.execute("hw ping") }
            assertFalse(engine.isConnected())
            engine.close()
            reader = FakeReader(port)
            Thread.sleep(3000)
            assertEquals("", reader.requests.lines().drop(1).joinToString("\n").trim())
        } finally {
            engine.kill()
            reader.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun aConfirmationPromptSplitAcrossReadsCanStillBeCancelled() {
        val flasher = FakeProcess()
        val engine = ProcessPm3Engine(FakeLauncher { flasher })
        val output = StringBuffer()
        var result: Pm3Result? = null
        val run = thread {
            result = engine.flash("tcp:reader:1", listOf("a.elf"), false, false) { output.append(it) }
        }
        flasher.emit("[=] Press ENTER to continue or CTRL-C to")
        flasher.emit(" cancel...\n")
        eventually("the question") { "cancel..." in output }
        engine.cancel()
        run.join(3000)
        val ended = result != null
        flasher.finish()
        run.join(3000)
        assertTrue("cancel was ignored while the flasher asked", ended)
    }

    @Test
    fun aSecondToolRunDoesNotTakeOverTheFirst() {
        val started = CopyOnWriteArrayList<FakeProcess>()
        val engine = ProcessPm3Engine(FakeLauncher { FakeProcess().also { started.add(it) } })
        val first = thread { engine.runTool("mfkey32", emptyList()) }
        eventually("the first tool") { started.size == 1 }
        var second: Pm3Result? = null
        val other = thread { second = engine.runTool("mfkey32", emptyList()) }
        other.join(3000)
        val refused = second?.ok == false && started.size == 1
        engine.cancel()
        first.join(3000)
        val stopped = !first.isAlive
        started.forEach { it.finish() }
        other.join(3000)
        assertTrue("two tools ran at once", refused)
        assertTrue("cancel no longer reached the first tool", stopped)
    }

    @Test
    fun aCancelledCommandDoesNotResetTheNextOne() {
        val releaseFirst = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        val engine = object : StubEngine() {
            override fun execute(command: String, onChunk: (String) -> Unit): Pm3Result {
                super.execute(command, onChunk)
                if (command == "first") releaseFirst.await(10, TimeUnit.SECONDS)
                if (command == "second") releaseSecond.await(10, TimeUnit.SECONDS)
                return Pm3Result(0, "")
            }
        }
        val controller = SessionController(RuntimeEnvironment.getApplication(), manager(engine))
        try {
            eventually("startup") { controller.resourcesReady }
            controller.executeCommand("first")
            eventually("the first command") { "first" in engine.executed }
            controller.disconnect()
            controller.executeCommand("second")
            releaseFirst.countDown()
            eventually("the second command") { "second" in engine.executed }
            repeat(20) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertEquals("second", controller.activeCommandLabel)
        } finally {
            releaseFirst.countDown()
            releaseSecond.countDown()
            controller.shutdown()
        }
    }

    @Test
    fun cancelBeforeTheCommandReachedTheClientStopsIt() {
        val engine = StubEngine()
        val controller = SessionController(RuntimeEnvironment.getApplication(), manager(engine))
        try {
            eventually("startup") { controller.resourcesReady }
            // the smart keyring is built first, off the main thread
            controller.executeCommand("hf mf chk -f ${dev.proxmark.pocket.tools.SmartKeyring.SMART_DICT_NAME}")
            controller.cancel()
            eventually("the end of the command") { controller.activeCommandLabel == null }
            assertTrue(engine.executed.toString(), engine.executed.none { it.startsWith("hf mf") })
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun theLastOutputOfACrashedClientIsKept() {
        val release = CountDownLatch(1)
        lateinit var observer: Pm3Observer
        val printed = CountDownLatch(1)
        val engine = object : StubEngine() {
            override fun observe(o: Pm3Observer?) {
                observer = o!!
            }

            override fun execute(command: String, onChunk: (String) -> Unit): Pm3Result {
                if (command != "crash") return Pm3Result(0, "")
                onChunk("segmentation fault ahead\n")
                printed.countDown()
                observer.onClientExit(139)
                release.await(10, TimeUnit.SECONDS)
                return Pm3Result(-1000, "")
            }
        }
        val controller = SessionController(RuntimeEnvironment.getApplication(), manager(engine))
        try {
            eventually("startup") { controller.resourcesReady }
            controller.connectTcp("reader", 18888)
            eventually("the connection") { controller.hardwareConnected && !controller.busy }
            controller.executeCommand("crash")
            assertTrue(printed.await(5, TimeUnit.SECONDS))
            eventually("the disconnect") { !controller.hardwareConnected }
            assertTrue(controller.output, "segmentation fault ahead" in controller.output)
        } finally {
            release.countDown()
            controller.shutdown()
        }
    }

    @Test
    fun inputNobodyReadsDoesNotStallTheOutput() {
        val pty = File(System.getProperty("pm3.host") ?: "build/pm3-host", "pm3pty").absolutePath
        val program = "stty -icanon; sleep 1; head -c 300000 /dev/zero | tr '\\0' x; echo end"
        val process = ProcessBuilder(pty, "-n", "--", "/bin/sh", "-c", program).start()
        val output = StringBuffer()
        val reader = thread(isDaemon = true) {
            process.inputStream.bufferedReader().forEachLine { output.append(it) }
        }
        val writer = thread(isDaemon = true) {
            runCatching {
                process.outputStream.write(ByteArray(200_000) { 'y'.code.toByte() })
                process.outputStream.flush()
            }
        }
        try {
            reader.join(10_000)
            assertTrue("relayed ${output.length} bytes, then stalled", output.endsWith("end"))
        } finally {
            process.destroyForcibly()
            writer.join(2000)
        }
    }
}
