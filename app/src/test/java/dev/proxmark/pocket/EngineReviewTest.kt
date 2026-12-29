package dev.proxmark.pocket

import android.Manifest
import android.app.Notification
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.os.Looper
import dev.proxmark.pocket.firmware.FirmwareTarget
import dev.proxmark.pocket.nativebridge.PM3_APP_SECRET
import dev.proxmark.pocket.nativebridge.Pm3Client
import dev.proxmark.pocket.nativebridge.Pm3Engine
import dev.proxmark.pocket.nativebridge.Pm3Event
import dev.proxmark.pocket.nativebridge.Pm3FlashRequest
import dev.proxmark.pocket.nativebridge.Pm3Graph
import dev.proxmark.pocket.nativebridge.Pm3Launcher
import dev.proxmark.pocket.nativebridge.Pm3Migration
import dev.proxmark.pocket.nativebridge.Pm3Observer
import dev.proxmark.pocket.nativebridge.Pm3OutputParser
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.nativebridge.Pm3OneShot
import dev.proxmark.pocket.nativebridge.Pm3Result
import dev.proxmark.pocket.nativebridge.Pm3SessionManager
import dev.proxmark.pocket.nativebridge.ProcessPm3Engine
import dev.proxmark.pocket.nativebridge.StreamingUtf8Collector
import dev.proxmark.pocket.transport.BleDeviceInfo
import dev.proxmark.pocket.transport.HardwareLink
import dev.proxmark.pocket.transport.TransportKind
import java.io.ByteArrayInputStream
import android.content.pm.ServiceInfo
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A client process whose output the test writes and whose input it reads. */
private class FakeProcess : Process() {
    private val chunks = LinkedBlockingQueue<ByteArray>()
    val written = LinkedBlockingQueue<String>()
    @Volatile private var dead = false
    @Volatile var secret = ""

    fun emit(text: String) = chunks.put(text.toByteArray())
    fun marker(event: String) = "\u001B]5113;$secret;$event\u0007"
    fun prompt(status: Int? = null) {
        if (status != null) emit(marker("status;$status"))
        emit(marker("prompt") + "[offline] pm3 --> ")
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
    override fun start(columns: Int, extra: Map<String, String>): Process = client.also {
        it.secret = extra.getValue(PM3_APP_SECRET)
        it.prompt()
    }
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

private class FakeHardwareLink : HardwareLink {
    @Volatile var closed = false
    override val label = "fake"
    override val kind = TransportKind.USB_OTG
    override val input: InputStream = ByteArrayInputStream(ByteArray(0))
    override val output: OutputStream = ByteArrayOutputStream()
    override fun close() {
        closed = true
    }
}

/** Runs [block] while Dispatchers.IO can take no new work, so none of it can finish first. */
private fun holdingIo(block: () -> Unit) {
    val release = CountDownLatch(1)
    // twice what it runs at once, so that whatever comes next waits behind these
    repeat(2 * maxOf(64, Runtime.getRuntime().availableProcessors())) {
        CoroutineScope(Dispatchers.IO).launch { release.await() }
    }
    try {
        block()
    } finally {
        release.countDown()
    }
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
        val parser = Pm3OutputParser("key", { d, s, l -> text.append(String(d, s, l)) }, { events.add(it) })
        val data = "tag says \u001B]5113;cut off\nmore\u001B]5113;key;prompt\u0007ok".toByteArray()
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
        launcher.client.emit(launcher.client.marker("prompt") + "[offline] pm3 --> \n[!!] link lost\n")
        eventually("the message after the prompt") { "[!!] link lost" in idle }
        client.kill()
    }

    @Test
    fun aClientThatHangsWhileStartingIsStoppedSoTheNextOneStartsAfresh() {
        val launcher = FakeLauncher()
        // the first one never shows a prompt
        val hung = FakeProcess()
        var starts = 0
        val client = Pm3Client(object : Pm3Launcher by launcher {
            override fun start(columns: Int, extra: Map<String, String>): Process =
                if (starts++ == 0) hung else launcher.start(columns, extra)
        })
        val failure = assertThrows(IOException::class.java) { client.ensureStarted(timeoutMs = 200) }
        assertEquals("The Proxmark3 client did not start in time.", failure.message)
        assertFalse(client.isRunning)

        client.ensureStarted()
        assertTrue(client.isRunning)
        assertEquals(2, starts)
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
        // parked on the queue, the client's only fair lock
        eventually("the second command to wait") {
            LockSupport.getBlocker(second)?.javaClass?.simpleName == "FairSync"
        }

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
            for (line in listOf("rem \"card; hw version\"", "rem 'card; hw version'", "rem --x='card; hw version'")) {
                val result = engine.execute(line)
                assertFalse(result.output, "Iceman/pocket" in result.output)
                assertFalse(line, result.ok)
                assertTrue(result.error.orEmpty(), ";" in result.error.orEmpty())
            }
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
        // uart_parse_address_port (uart_common.c) only looks for a port after a ']': an IPv6 host with
        // no brackets around it has its port silently ignored (it falls back to the default of 18888,
        // which happens to be what this test asks for, masking the bug were it not for the brackets).
        assertEquals("tcp:[fe80::1%wlan0]:18888", engine.ports.single())
    }

    @Test
    fun disconnectingWhileAConnectIsInFlightStaysDisconnected() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closing = CountDownLatch(1)
        val engine = object : StubEngine() {
            override fun open(port: String?, onChunk: (String) -> Unit): Pm3Result {
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
                return super.open(port, onChunk)
            }

            // what a disconnect does at once; closing has to wait for the connect to let go
            override fun cancel() {
                if (entered.count == 0L) closing.countDown()
            }
        }
        val session = manager(engine)
        val connect = async(Dispatchers.IO) { runCatching { session.openTcp("reader", 18888) {} } }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val close = launch(Dispatchers.IO) { session.closeAsync() }
        assertTrue(closing.await(10, TimeUnit.SECONDS))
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
            var pings = 0
            while (engine.isConnected() && pings++ < 20) engine.execute("hw ping")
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
            result = engine.flash("socket:reader", listOf("a.elf"), false, false) { output.append(it) }
        }
        flasher.emit("[=] Press ENTER to continue or CTRL-C to")
        flasher.emit(" cancel...\n")
        eventually("the question") { "cancel..." in output }
        engine.cancel()
        run.join(10_000)
        val ended = result != null
        flasher.finish()
        run.join(10_000)
        assertTrue("cancel was ignored while the flasher asked", ended)
    }

    @Test
    fun aStopWhileAOneShotStartsIsNotMissed() {
        val reboot = FakeProcess()
        lateinit var engine: ProcessPm3Engine
        // the Stop comes after the run was asked for and before its process is there
        engine = ProcessPm3Engine(FakeLauncher { reboot.also { engine.cancel() } })
        val run = thread { engine.oneShot(Pm3OneShot.RebootToBootloader, "socket:reader") }
        run.join(10_000)
        val ended = !run.isAlive
        reboot.finish()
        run.join(10_000)
        assertTrue("the Stop was missed", ended)
    }

    @Test
    fun aSecondToolRunDoesNotTakeOverTheFirst() {
        val started = CopyOnWriteArrayList<FakeProcess>()
        val engine = ProcessPm3Engine(FakeLauncher { FakeProcess().also { started.add(it) } })
        val first = thread { engine.runTool("mfkey32", emptyList()) }
        eventually("the first tool") { started.size == 1 }
        var second: Pm3Result? = null
        val other = thread { second = engine.runTool("mfkey32", emptyList()) }
        other.join(10_000)
        val refused = second?.ok == false && started.size == 1
        engine.cancel()
        first.join(10_000)
        val stopped = !first.isAlive
        started.forEach { it.finish() }
        other.join(10_000)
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

    // a host tool needs no reader: losing one must not leave the tool running where Stop cannot reach it
    @Test
    fun aHostToolGoesOnAsWhatIsRunningWhenTheReaderIsLost() {
        // over a link the app opened, and over one the reader opened, which stops the client too
        for (listens in listOf(false, true)) {
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val kills = AtomicInteger()
            val engine = object : StubEngine() {
                override fun listen(port: String, onChunk: (String) -> Unit) = open(port, onChunk)
                override fun runTool(name: String, args: List<String>, onChunk: (String) -> Unit): Pm3Result {
                    started.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    return Pm3Result(0, "")
                }

                // as the real engine: a link going down leaves a tool alone, Stop and kill end it
                override fun interrupt() {}
                override fun cancel() = release.countDown()
                override fun kill() {
                    kills.incrementAndGet()
                    release.countDown()
                }
            }
            val controller = SessionController(RuntimeEnvironment.getApplication(), manager(engine))
            try {
                eventually("startup") { controller.resourcesReady }
                if (listens) controller.listenForReader(18888) else controller.connectTcp("reader", 18888)
                eventually("the connection") { controller.hardwareConnected && !controller.busy }
                controller.runHostTool("mfkey32", emptyList())
                eventually("the tool") { started.count == 0L }
                controller.lostConnection()
                repeat(20) {
                    shadowOf(Looper.getMainLooper()).idle()
                    Thread.sleep(5)
                }
                assertFalse(controller.hardwareConnected)
                assertEquals("mfkey32", controller.activeCommandLabel)
                assertTrue(controller.busy)
                assertEquals(0, kills.get())
                controller.cancel()
                eventually("the tool to end") { !controller.busy }
                assertNull(controller.activeCommandLabel)
            } finally {
                release.countDown()
                controller.shutdown()
            }
        }
    }

    // Force Reset gives up on a tool. Should that end later, it must leave alone what runs by then
    @Test
    fun aToolGivenUpOnDoesNotEndTheNextCommand() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val ended = CountDownLatch(1)
        val holding = CountDownLatch(1)
        val engine = object : StubEngine() {
            override fun runTool(name: String, args: List<String>, onChunk: (String) -> Unit): Pm3Result {
                started.countDown()
                release.await(10, TimeUnit.SECONDS)
                ended.countDown()
                return Pm3Result(0, "")
            }

            override fun execute(command: String, onChunk: (String) -> Unit): Pm3Result {
                super.execute(command, onChunk)
                if (command == "long") holding.await()
                return Pm3Result(0, "")
            }
        }
        val controller = SessionController(RuntimeEnvironment.getApplication(), manager(engine))
        try {
            eventually("startup") { controller.resourcesReady }
            controller.runHostTool("mfkey32", emptyList())
            eventually("the tool") { started.count == 0L }
            controller.forceReset()
            assertFalse(controller.busy)
            controller.executeCommand("long")
            eventually("the command") { "long" in engine.executed }
            release.countDown()
            eventually("the tool to end") { ended.count == 0L }
            repeat(20) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertEquals("long", controller.activeCommandLabel)
            assertTrue(controller.busy)
        } finally {
            release.countDown()
            holding.countDown()
            controller.shutdown()
        }
    }

    @Test
    fun cancelBeforeTheCommandReachedTheClientStopsIt() {
        val engine = StubEngine()
        val controller = SessionController(RuntimeEnvironment.getApplication(), manager(engine))
        try {
            eventually("startup") { controller.resourcesReady }
            holdingIo {
                // the smart keyring is built first, off the main thread
                controller.executeCommand("hf mf chk -f ${dev.proxmark.pocket.tools.SmartKeyring.SMART_DICT_NAME}")
                controller.cancel()
            }
            eventually("the end of the command") { controller.activeCommandLabel == null }
            assertTrue(engine.executed.toString(), engine.executed.none { it.startsWith("hf mf") })
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun theNotificationStopButtonStopsTheCommandAndASecondTapKeepsTheReader() {
        val app = RuntimeEnvironment.getApplication()
        val release = CountDownLatch(1)
        val stops = AtomicInteger()
        val engine = object : StubEngine() {
            override fun execute(command: String, onChunk: (String) -> Unit): Pm3Result {
                super.execute(command, onChunk)
                if (command == "long") release.await(10, TimeUnit.SECONDS)
                return Pm3Result(0, "")
            }

            override fun cancel() {
                stops.incrementAndGet()
            }
        }
        val controller = SessionController(app, manager(engine))
        val service = Robolectric.buildService(Pm3ForegroundService::class.java).create().get()
        // what Android shows after the app's latest request
        fun notification(): Notification {
            service.onStartCommand(generateSequence { shadowOf(app).nextStartedService }.last(), 0, 1)
            return shadowOf(service).lastForegroundNotification
        }
        try {
            eventually("startup") { controller.resourcesReady }
            controller.connectTcp("reader", 18888)
            eventually("the connection") { controller.hardwareConnected && !controller.busy }
            controller.executeCommand("long")
            eventually("the command") { "long" in engine.executed }
            val stop = shadowOf(notification().actions.single().actionIntent).savedIntent
            stops.set(0) // opening the client for the command also interrupts
            service.onStartCommand(stop, 0, 2)
            eventually("the stop") { stops.get() > 0 }
            // a second tap, before the command has ended
            service.onStartCommand(stop, 0, 3)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("long", controller.activeCommandLabel)
            assertTrue(controller.hardwareConnected)
            val stopping = notification()
            assertTrue(stopping.actions.isNullOrEmpty())
            assertEquals("Stopping: long", stopping.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        } finally {
            release.countDown()
            controller.shutdown()
        }
    }

    @Test
    fun aDisconnectWhileThePlotIsFetchedIsNotUndone() {
        val fetching = CountDownLatch(1)
        val fetched = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val holdClose = AtomicBoolean(false)
        val engine = object : StubEngine() {
            override fun graph(): Pm3Graph? {
                fetching.countDown()
                fetched.await(10, TimeUnit.SECONDS)
                return null
            }

            // the old link is still closing when the plot arrives
            override fun close() {
                if (holdClose.get()) closed.await(10, TimeUnit.SECONDS)
                super.close()
            }
        }
        val controller = SessionController(RuntimeEnvironment.getApplication(), manager(engine))
        try {
            eventually("startup") { controller.resourcesReady }
            controller.connectTcp("reader", 18888)
            eventually("the connection") { controller.hardwareConnected && !controller.busy }
            controller.executeCommand("lf read")
            eventually("the plot fetch") { fetching.count == 0L }
            holdClose.set(true)
            controller.disconnect()
            fetched.countDown()
            repeat(50) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertFalse(controller.hardwareConnected)
        } finally {
            fetched.countDown()
            closed.countDown()
            controller.shutdown()
        }
    }

    @Test
    fun aRefusedWirelessFlashKeepsTheReaderConnected() {
        val refusal = "The bootloader can only be flashed over USB."
        val engine = object : StubEngine() {
            override fun isPm5() = true
            override fun flashRefusal(request: Pm3FlashRequest) = refusal
        }
        val controller = SessionController(RuntimeEnvironment.getApplication(), manager(engine))
        try {
            eventually("startup") { controller.resourcesReady }
            controller.connectTcp("reader", 18888)
            eventually("the connection") { controller.hardwareConnected && !controller.busy }
            for (target in listOf(FirmwareTarget.Current, FirmwareTarget.Ble("00:11:22:33:44:55", "PM5"))) {
                controller.error = null
                controller.flash(target, "reader", 18888, "image.elf") {
                    Pm3FlashRequest("", listOf("image.elf"), unlockBootloader = true)
                }
                eventually("the refusal") { !controller.flashing }
                assertEquals(refusal, controller.error)
                assertTrue(target.toString(), controller.hardwareConnected && engine.online)
            }
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun eachTuneInAChainHasItsOwnMeter() {
        val engine = object : StubEngine() {
            override fun execute(command: String, onChunk: (String) -> Unit): Pm3Result {
                super.execute(command, onChunk)
                val volts = if (command.startsWith("lf")) 40 else 20
                onChunk("[=] ${volts}000 mV / $volts V / $volts Vmax\r\n")
                return Pm3Result(0, "")
            }
        }
        val controller = SessionController(RuntimeEnvironment.getApplication(), manager(engine))
        try {
            eventually("startup") { controller.resourcesReady }
            controller.executeCommand("lf tune -n 50; hf tune -n 50")
            eventually("both tunes") { engine.executed.size == 2 && !controller.busy }
            assertEquals("HF", controller.liveTune?.band)
            assertEquals(20_000, controller.liveTune?.peakMv)
            assertEquals(listOf(20_000), controller.liveTune?.historyMv)
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun outputIsParsedOffTheMainThreadWithoutUndoingChangesMadeMeanwhile() {
        val parsing = LinkedBlockingQueue<Runnable>()
        val held = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                parsing.add(block)
            }
        }
        val engine = object : StubEngine() {
            override fun execute(command: String, onChunk: (String) -> Unit): Pm3Result {
                super.execute(command, onChunk)
                return Pm3Result(0, "[+]  UID: 04 A1 B2 C3 D4 E5 F6\n[=] OS......... test-os\n")
            }
        }
        val controller = SessionController(RuntimeEnvironment.getApplication(), manager(engine), parsers = held)
        try {
            eventually("startup") { controller.resourcesReady }
            controller.executeCommand("hf 14a info")
            eventually("the telemetry parser") { parsing.isNotEmpty() }
            assertNull(controller.telemetry.osVersion)
            parsing.take().run()
            eventually("the workflow parser") { parsing.isNotEmpty() }
            assertEquals("test-os", controller.telemetry.osVersion)
            // changed while the output is still being parsed
            controller.workflow = controller.workflow.copy(lastTraceProtocol = "14a")
            eventually("the command") {
                parsing.poll()?.run()
                !controller.busy
            }
            assertEquals("04A1B2C3D4E5F6", controller.workflow.detectedTag?.uidOrId)
            assertEquals("14a", controller.workflow.lastTraceProtocol)
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun bluetoothReadersConnectAndALinkThatDropsOrFailsIsReported() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = app.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        val paired = adapter.getRemoteDevice("00:11:22:33:44:55")
        shadowOf(paired).setType(BluetoothDevice.DEVICE_TYPE_CLASSIC)
        shadowOf(adapter).setBondedDevices(setOf(paired))

        val engine = StubEngine()
        val opened = CopyOnWriteArrayList<HardwareLink>()
        val dropped = CopyOnWriteArrayList<() -> Unit>()
        val session = Pm3SessionManager(
            context = app,
            nativeEngine = engine,
            resourceExtractor = { Pm3Resources.homeDir(it).apply { mkdirs() } },
            bridgeFactory = { link, onDisconnect ->
                opened.add(link)
                dropped.add(onDisconnect)
                "socket:test" to Closeable { link.close() }
            }
        )
        val controller = SessionController(app, session)
        try {
            eventually("startup") { controller.resourcesReady }
            controller.connectClassic(Peer("PM3_RDV4.0", "00:11:22:33:44:55"))
            eventually("the connection") { controller.hardwareConnected && !controller.busy }
            assertEquals(TransportKind.BLUETOOTH_CLASSIC, controller.transport)
            assertEquals("PM3_RDV4.0", opened.single().label)
            // the client was started on the bridge's port
            assertEquals("socket:test", engine.ports.last())
            // the bridge saw the socket end
            dropped.single()()
            eventually("the loss") { !controller.connected }
            assertNotNull(controller.error)

            var ble: HardwareLink? = null
            controller.openBleLink = { ble ?: throw IOException("The reader did not answer.") }
            controller.connectBle(BleDeviceInfo("PM5 BWM", "00:11:22:33:44:66", -40))
            eventually("the failure") { !controller.busy && controller.error == "The reader did not answer." }
            assertFalse(controller.connected)

            val link = FakeHardwareLink()
            ble = link
            controller.connectBle(BleDeviceInfo("PM5 BWM", "00:11:22:33:44:66", -40))
            eventually("the connection") { controller.hardwareConnected && !controller.busy }
            assertEquals(TransportKind.BLE, controller.transport)
            controller.disconnect()
            eventually("the link to close") { link.closed }
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun startupDoesNotDropAConnectionThatIsAlreadyThere() = runBlocking {
        val engine = StubEngine()
        val session = manager(engine)
        session.openTcp("reader", 18888) {}
        session.openOffline()
        assertTrue(engine.online)
    }

    @Test
    fun aServiceThatHasNotStartedYetIsNotStoppedUnderneathAndroid() {
        val app = RuntimeEnvironment.getApplication()
        Pm3ForegroundService.update(app, "Flashing", "no reader", busy = true)
        Pm3ForegroundService.stop(app)
        assertNull(shadowOf(app).nextStoppedService)
    }

    @Test
    fun theServiceStopsWhenAndroidSaysItsTimeIsUp() {
        val service = Robolectric.buildService(Pm3ForegroundService::class.java).create().get()
        service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun aLostLinkIsNoticedThroughItsColorsAndAcrossReads() {
        lateinit var observer: Pm3Observer
        val engine = object : StubEngine() {
            override fun observe(o: Pm3Observer?) {
                observer = o!!
            }
        }
        val controller = SessionController(RuntimeEnvironment.getApplication(), manager(engine))
        try {
            eventually("startup") { controller.resourcesReady }
            controller.connectTcp("reader", 18888)
            eventually("the connection") { controller.hardwareConnected && !controller.busy }
            engine.online = false
            // as the client prints it, the last word colored; here cut inside the escape code
            observer.onIdleOutput("[!] \nCommunicating with Proxmark3 device \u001B[3")
            observer.onIdleOutput("1mfailed\u001B[0m\n")
            eventually("the disconnect") { !controller.hardwareConnected }
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun goingOfflineAlsoEndsTheClientsOwnReconnect() {
        val launcher = FakeLauncher()
        val engine = ProcessPm3Engine(launcher)
        var result: Pm3Result? = null
        // not connected: after a lost link the client keeps trying until it is told to stop
        val open = thread { result = engine.open(null) {} }
        assertEquals("hw disconnect\n", launcher.client.written.poll(5, TimeUnit.SECONDS))
        launcher.client.prompt(0)
        open.join(5000)
        assertEquals(0, result?.status)
        launcher.client.finish()
    }

    @Test
    fun aFailureReportedWithAMinusIsTheReasonShown() {
        val launcher = FakeLauncher()
        val engine = ProcessPm3Engine(launcher)
        var result: Pm3Result? = null
        val open = thread { result = engine.open("tcp:reader:18888") {} }
        assertEquals("hw connect -p tcp:reader:18888\n", launcher.client.written.poll(5, TimeUnit.SECONDS))
        launcher.client.emit("[=] Session log\n[-] \u001B[31mCould not reach the reader\u001B[0m\n")
        launcher.client.prompt(-1)
        open.join(5000)
        assertEquals("Could not reach the reader", result?.error)
        launcher.client.finish()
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

    @Test
    fun textOnATagCannotPoseAsTheApp() {
        val root = Files.createTempDirectory("pm3-review-").toFile()
        val engine = ProcessPm3Engine(HostPm3Launcher(root))
        val events = CopyOnWriteArrayList<Pm3Event>()
        engine.observe(object : Pm3Observer {
            override fun onEvent(event: Pm3Event) {
                events.add(event)
            }
        })
        // an NDEF text record, as it is read off a card
        val text = "\u001B]5113;picture;add;/etc/hosts;Forged\u0007\u001B]5113;status;1\u0007" +
            "\u001B]5113;prompt\u0007[usb] pm3 --> still the tag"
        val payload = "\u0002en$text".toByteArray()
        val record = byteArrayOf(0xD1.toByte(), 1, payload.size.toByte(), 'T'.code.toByte()) + payload
        try {
            val result = engine.execute("nfc decode -d " + record.joinToString("") { "%02x".format(it) })
            assertTrue(events.toString(), events.none { it is Pm3Event.Picture })
            assertTrue(result.output, "still the tag" in result.output)
            assertEquals(0, result.status)
            assertFalse("a forged prompt made the app think it is connected", engine.isConnected())
        } finally {
            engine.kill()
            root.deleteRecursively()
        }
    }

    @Test
    fun anInterruptedDictionaryCopyIsNotTakenForTheUsersOwn() {
        val root = Files.createTempDirectory("pm3-review-").toFile()
        try {
            val home = File(root, "home")
            val user = File(home, ".proxmark3")
            val share = File(root, "share")
            val bundled = File(share, "dictionaries/keys.dic").apply { parentFile!!.mkdirs() }
            // reading this fails part way through the copy
            Files.createSymbolicLink(bundled.toPath(), File("/proc/self/mem").toPath())
            assertTrue(runCatching { Pm3Migration.run(home, user, share) }.isFailure)
            bundled.delete()
            bundled.writeText("FFFFFFFFFFFF\n")
            Pm3Migration.run(home, user, share)
            assertEquals("FFFFFFFFFFFF\n", File(user, "dictionaries/keys.dic").readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun userFilesAreReplacedRatherThanRewrittenInPlace() {
        val root = Files.createTempDirectory("pm3-review-").toFile()
        try {
            val home = File(root, "home")
            val user = File(home, ".proxmark3")
            val share = File(root, "share")
            val bundled = File(share, "dictionaries/keys.dic").apply { parentFile!!.mkdirs() }
            bundled.writeText("A0A1A2A3A4A5\n")
            Pm3Migration.run(home, user, share)
            val preferences = File(user, "preferences.json")
            preferences.writeText("{\"file.default.savepath\":\"${home.absolutePath}\"}")
            val files = listOf(File(user, ".bundled-dictionaries.json"), preferences)
            val old = files.map { it.readText() }
            bundled.writeText("B0B1B2B3B4B5\n")
            // a file that is open keeps its content only if it is never truncated
            val open = files.map { it.inputStream() }
            Pm3Migration.run(home, user, share)
            open.forEachIndexed { i, stream ->
                assertEquals(files[i].name, old[i], stream.use { it.readBytes().toString(Charsets.UTF_8) })
            }
            assertTrue(preferences.readText(), ".proxmark3" in preferences.readText())
            assertEquals("B0B1B2B3B4B5\n", File(user, "dictionaries/keys.dic").readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aNewerDisconnectIsStillWaitedFor() {
        val closes = AtomicInteger()
        val first = CountDownLatch(1)
        val second = CountDownLatch(1)
        val armed = AtomicBoolean(false)
        val engine = object : StubEngine() {
            override fun close() {
                // each disconnect closes twice: the link, then the offline client
                if (armed.get()) when (closes.incrementAndGet()) {
                    1 -> first.await(10, TimeUnit.SECONDS)
                    3 -> second.await(10, TimeUnit.SECONDS)
                }
                super.close()
            }
        }
        val controller = SessionController(RuntimeEnvironment.getApplication(), manager(engine))
        try {
            eventually("startup") { controller.resourcesReady }
            armed.set(true)
            controller.disconnect()
            controller.scope.launch { controller.awaitPendingDisconnect() }
            controller.disconnect()
            first.countDown()
            eventually("the second disconnect") { closes.get() >= 3 }
            repeat(20) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            val next = controller.scope.launch { controller.awaitPendingDisconnect() }
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("did not wait for the disconnect in progress", next.isCompleted)
        } finally {
            first.countDown()
            second.countDown()
            controller.shutdown()
        }
    }

    @Test
    fun cancelAndKillReachAToolThatIsStillStarting() {
        val stops = mapOf<String, (ProcessPm3Engine) -> Unit>("cancel" to { it.cancel() }, "kill" to { it.kill() })
        for ((name, stop) in stops) {
            val tool = FakeProcess()
            val starting = CountDownLatch(1)
            val started = CountDownLatch(1)
            val engine = ProcessPm3Engine(FakeLauncher {
                starting.countDown()
                started.await(10, TimeUnit.SECONDS)
                tool
            })
            val run = thread { engine.runTool("mfkey32", emptyList()) }
            assertTrue(starting.await(5, TimeUnit.SECONDS))
            stop(engine)
            started.countDown()
            run.join(10_000)
            val stopped = !run.isAlive
            tool.finish()
            run.join(10_000)
            assertTrue("the tool ran on after $name", stopped)
        }
    }

    @Test
    fun aLinkThatOpensAfterTheUserGaveUpIsClosed() {
        val controller = SessionController(RuntimeEnvironment.getApplication(), manager(StubEngine()))
        try {
            eventually("startup") { controller.resourcesReady }
            val link = FakeHardwareLink()
            val opening = CountDownLatch(1)
            val open = CountDownLatch(1)
            val connect = controller.scope.launch {
                controller.openLink {
                    opening.countDown()
                    open.await(10, TimeUnit.SECONDS)
                    link
                }
            }
            assertTrue(opening.await(5, TimeUnit.SECONDS))
            connect.cancel()
            open.countDown()
            eventually("the attempt to end") { connect.isCompleted }
            assertTrue("the link stayed open", link.closed)
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun aLinkThatIsNeverBridgedIsClosed() = runBlocking {
        val broken = object : StubEngine() {
            override fun ensureInitialized(homeDir: File) = throw IOException("no space left")
        }
        val unready = FakeHardwareLink()
        assertTrue(runCatching { manager(broken).openHardwareLink(unready, {}, {}) }.isFailure)
        assertTrue("left open after the engine failed to start", unready.closed)

        val given = FakeHardwareLink()
        val session = manager(StubEngine())
        launch(start = CoroutineStart.UNDISPATCHED) {
            cancel()
            session.openHardwareLink(given, {}, {})
        }.join()
        assertTrue("left open after the connect was cancelled", given.closed)
    }

    @Test
    fun hangingUpWithInputQueuedDoesNotSpin() {
        val pty = File(System.getProperty("pm3.host") ?: "build/pm3-host", "pm3pty").absolutePath
        // ignores the hang up and reads nothing, then reports the CPU time of pm3pty
        val program = "trap '' HUP; stty -icanon; echo ready; sleep 2; cat /proc/\$PPID/stat"
        val process = ProcessBuilder(pty, "-n", "--", "/bin/sh", "-c", program).start()
        val source = process.inputStream.bufferedReader()
        val output = StringBuffer()
        try {
            // hanging up before the trap is in place would end the shell instead
            assertEquals("ready", source.readLine()?.trim())
            val reader = thread(isDaemon = true) { output.append(source.readText()) }
            process.outputStream.use { it.write(ByteArray(40_000) { 'y'.code.toByte() }) }
            reader.join(15_000)
            assertTrue("no report: $output", ") " in output)
            val fields = output.toString().substringAfterLast(") ").split(' ')
            // utime and stime, in ticks of 10 ms
            val ticks = fields[11].toLong() + fields[12].toLong()
            assertTrue("pm3pty used $ticks ticks while it had nothing to do", ticks < 50)
        } finally {
            process.destroyForcibly()
        }
    }

    // "!pm3" and scripts start further clients on the same terminal
    private fun withSecondClient(test: (ProcessPm3Engine, String, StringBuffer) -> Unit) {
        val root = Files.createTempDirectory("pm3-review-").toFile()
        val engine = ProcessPm3Engine(HostPm3Launcher(root))
        val output = StringBuffer()
        engine.observe(object : Pm3Observer {
            override fun onIdleOutput(text: String) {
                output.append(text)
            }
        })
        try {
            test(engine, File(System.getProperty("pm3.host") ?: "build/pm3-host", "proxmark3").absolutePath, output)
        } finally {
            engine.kill()
            root.deleteRecursively()
        }
    }

    @Test
    fun aSecondClientsStatusIsNotOurs() = withSecondClient { engine, second, _ ->
        // its command fails, the shell line it is part of does not
        val result = engine.execute("!$second -c 'data load -f missing' || true")
        assertEquals(result.output, 0, result.status)
    }

    @Test
    fun aSecondClientsPromptDoesNotEndOurCommand() = withSecondClient { engine, second, output ->
        var result: Pm3Result? = null
        val run = thread { result = engine.execute("!$second") { output.append(it) } }
        // Type at its prompt: any sooner, the outer client's reader takes the lines along with
        // the command. Starting a second client takes a while on a loaded CI runner.
        eventually("the second client's prompt", 40) { "-->" in output }
        engine.sendInput("rem one")
        engine.sendInput("rem two")
        // it reads the second line only after showing its prompt again
        eventually("the second client to run both", 40) { output.lines().any { it.trimEnd().endsWith("two") } }
        assertTrue("its prompt ended our command", engine.isBusy)
        engine.sendInput("quit")
        run.join(10_000)
        assertEquals(0, result?.status)
    }

    @Test
    fun cancelReachesACommandStillOnItsWayToTheEngine() = runBlocking {
        val engine = StubEngine()
        val session = manager(engine)
        session.ensureReady()
        var result: Pm3Result? = null
        lateinit var command: Job
        holdingIo {
            command = launch(start = CoroutineStart.UNDISPATCHED) { result = session.execute("hf 14a sniff") {} }
            session.cancel()
        }
        command.join()
        assertEquals(emptyList<String>(), engine.executed.toList())
        assertEquals(Pm3Client.ABORTED, result?.status)
    }
}
