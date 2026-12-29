package dev.proxmark.pocket

import android.os.Looper
import dev.proxmark.pocket.firmware.ElfImage
import dev.proxmark.pocket.firmware.FirmwareTarget
import dev.proxmark.pocket.firmware.FlashJob
import dev.proxmark.pocket.firmware.FlashSource
import dev.proxmark.pocket.firmware.StagedImage
import dev.proxmark.pocket.flow.CommandVerdict
import dev.proxmark.pocket.nativebridge.Pm3Engine
import dev.proxmark.pocket.nativebridge.Pm3Event
import dev.proxmark.pocket.nativebridge.Pm3Graph
import dev.proxmark.pocket.nativebridge.Pm3Observer
import dev.proxmark.pocket.nativebridge.Pm3OneShot
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.nativebridge.Pm3Result
import dev.proxmark.pocket.nativebridge.Pm3SessionManager
import dev.proxmark.pocket.nativebridge.StreamingUtf8Collector
import dev.proxmark.pocket.tools.TagParser
import java.io.File
import java.nio.file.Files
import java.net.ServerSocket
import dev.proxmark.pocket.transport.UsbReaderDevice
import dev.proxmark.pocket.nativebridge.ProcessPm3Engine
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbDevice
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecheckFindingsTest {
    private val context = RuntimeEnvironment.getApplication()
    private val client = Client()
    private lateinit var controller: SessionController
    private val said = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        val session = Pm3SessionManager(
            context,
            nativeEngine = client,
            resourceExtractor = { Pm3Resources.homeDir(it).apply { mkdirs() } }
        )
        controller = SessionController(context, session)
        controller.onOutcome = { said.add(it) }
        await("start up") { controller.resourcesReady && !controller.busy }
    }

    @After
    fun tearDown() {
        client.release.countDown()
        controller.shutdown()
    }

    private fun await(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!condition()) {
            check(System.currentTimeMillis() < end) { "Timed out waiting for $what\n${controller.output}" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun connect() {
        controller.connectTcp("10.0.0.5", 4321)
        await("the connection") { controller.hardwareConnected && !controller.busy }
    }

    private fun run(command: String, output: String = "") {
        client.output = output
        controller.executeCommand(command)
        await(command) { !controller.busy }
    }

    private fun start(command: String) {
        // a fresh latch: an earlier stop has spent the last one, and the command would not wait
        client.release = CountDownLatch(1)
        client.block = command
        controller.executeCommand(command)
        await(command) { command in client.executed }
    }

    /** `hf mf restore` tries key B, then key A, and prints a row for each try. */
    @Test
    fun aRestoreThatGotInWithTheSecondKeyIsNotAFailure() {
        val rows = (0..3).joinToString("\n") {
            "[=]   $it | 00 11 22 33 44 55 66 77 88 99 AA BB CC DD EE FF | ( fail ) key B\n" +
                "[=]   $it | 00 11 22 33 44 55 66 77 88 99 AA BB CC DD EE FF | ( ok )"
        }
        val verdict = CommandVerdict.of("hf mf restore --1k", "$rows\n[=] Done!\n", true)!!
        assertEquals("Written.", verdict.message)
        val failed = CommandVerdict.of(
            "hf mf restore --1k",
            "$rows\n[=]   4 | 00 | ( fail ) key B\n[=]   4 | 00 | ( fail ) key A\n", true
        )!!
        assertTrue(failed.message, "1 part " in failed.message)
    }

    @Test
    fun aListenForgetsTheAddressOfAnEarlierReader() {
        connect()
        controller.disconnect()
        await("the disconnect") { !controller.busy }
        controller.listenForReader(18888)
        assertNull(controller.attemptedConnection)
    }

    @Test
    fun aTypedPortInTheFirmwareHostIsNotBracketedAsAnAddress() {
        val image = StagedImage(File(context.cacheDir, "my.elf"), ElfImage(ElfImage.Chip.AT91, false))
        controller.flashFirmware(
            FlashJob(FlashSource.Files(listOf(image)), target = FirmwareTarget.Tcp("reader.local:4321", 18888))
        )
        await("the flash") { controller.firmware.outcome != null && !controller.flashing }
        assertEquals(listOf("tcp:reader.local:4321"), client.ports.toList())
    }

    @Test
    fun stoppingACommandThatAsksSaysThatTheConnectionClosed() {
        connect()
        client.asking = true
        start("hf mf wipe")
        controller.cancel()
        await("the stop") { !controller.busy }
        assertTrue("${controller.error}", controller.error?.startsWith("Stopping that command") == true)
    }

    @Test
    fun stoppingAShellProgramSaysThatTheConnectionClosed() {
        connect()
        start("!sleep 60")
        controller.cancel()
        await("the stop") { !controller.busy }
        assertTrue("${controller.error}", controller.error?.startsWith("Stopping that command") == true)
    }

    @Test
    fun anEarlierCommandsButtonLineDoesNotLabelALaterStop() {
        run("hf 14a sniff", "[=] Press pm3 button to abort sniffing\n")
        said.clear()
        start("hf 14a reader")
        controller.cancel()
        assertEquals(emptyList<String>(), said.toList())
    }

    @Test
    fun anIclassSniffOnlyEndsWithTheButton() {
        start("hf iclass sniff")
        controller.cancel()
        assertTrue(said.toString(), said.any { "button" in it })
    }

    @Test
    fun aCommandFileNamedWithoutItsExtensionIsEndedAtOnce() {
        File(Pm3Resources.pm3Dir(context), "cmdscripts").apply { mkdirs() }.resolve("wipe.cmd").writeText("hw ping\n")
        start("sc r wipe")
        controller.cancel()
        assertTrue(client.kills.get() > 0)
    }

    @Test
    fun theTraceOnTheCardOutlivesAStoppedClient() {
        run("lf read")
        client.observer!!.onClientExit(1)
        shadowOf(Looper.getMainLooper()).idle()
        client.samples = IntArray(0)
        controller.refreshWaveform()
        controller.plot.open()
        repeat(40) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) }
        assertEquals(listOf(1, 2, 3), controller.waveformSamples.toList())
        assertNotNull(controller.plot.graph)
        // and a restarted client with an empty buffer does not wipe it either
        controller.showWaveformPlot = false
        run("hf 14a reader")
        assertEquals(listOf(1, 2, 3), controller.waveformSamples.toList())
    }

    @Test
    fun theAntennaTestLeavesThePlotAndTheCardTraceAlone() {
        run("lf read")
        controller.showWaveformPlot = false
        client.samples = intArrayOf(7, 7)
        // a diagnostic holds the reader without a command of its own
        controller.progress = "Measuring antennas…"
        client.observer!!.onEvent(Pm3Event.Plot("show", 2))
        repeat(40) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        assertFalse(controller.showWaveformPlot)
        assertFalse(controller.plot.isOpen)
        assertEquals(listOf(1, 2, 3), controller.waveformSamples.toList())
        controller.progress = null
    }

    @Test
    fun aDumpWithKeyInItsNameStaysADumpWhateverItsFormat() {
        val dir = Pm3Resources.pm3Dir(context).apply { mkdirs() }
        dir.resolve("office-key-card.json").writeText("{}")
        dir.resolve("office-key-card.eml").writeText("00")
        dir.resolve("hf-mf-01020304-key.bin").writeBytes(ByteArray(192))
        assertTrue(Pm3Resources.listDumps(context).containsAll(listOf("office-key-card.json", "office-key-card.eml")))
        assertEquals(listOf("hf-mf-01020304-key.bin"), Pm3Resources.listKeyFiles(context))
    }

    private fun mfuRestore(vararg lines: String) = (
        listOf("[=] Restoring `dump.bin` to card", "[=] Restoring data blocks.", "[=] .......") +
            lines + "[?] Hint: Try `hf mfu dump --ns` to verify" + "[=] Done!"
        ).joinToString("\n", postfix = "\n")

    @Test
    fun anUltralightRestoreThatLeftSomethingOutIsNotAWrite() {
        val command = "hf mfu restore -f dump.bin -s"
        for (warning in listOf(
            "[!] Dump is bigger than the tag, pages 0x10..0x2A not restored",
            "[!] Dump does not match the tag, special blocks not restored",
            "[!] No BCC in the dump, uid and lock bytes not restored",
            "[!] failed to write block 7",
            "[!] command execution time out"
        )) {
            assertTrue(warning, TagParser.hasWriteError(mfuRestore(warning), command))
            assertFalse(warning, CommandVerdict.of(command, mfuRestore(warning), true)!!.ok)
        }
        // pages a restore never writes are no fault
        val whole = mfuRestore(
            "[=] Config pages 0x29..0x2C not restored",
            "[=] Key pages 0x30..0x37 not restored"
        )
        assertFalse(TagParser.hasWriteError(whole, command))
        assertTrue(CommandVerdict.of(command, whole, true)!!.ok)
    }

    @Test
    fun aRunningMeterDoesNotKeepAllItPrints() {
        val kept = StreamingUtf8Collector({})
        val idle = StreamingUtf8Collector({}).apply { keep = false }
        val line = ("x".repeat(99) + "\n").toByteArray()
        repeat(60_000) {
            kept.onOutputBytes(line, line.size)
            idle.onOutputBytes(line, line.size)
        }
        val last = "the end\n".toByteArray()
        kept.onOutputBytes(last, last.size)
        val result = kept.finish()
        assertTrue("${result.length}", result.length in 500_000..2_100_000)
        assertTrue(result.startsWith("x".repeat(99) + "\n") && result.endsWith("the end\n"))
        assertEquals("", idle.finish())
    }

    @Test
    fun theNotificationNamesTheCommandWithoutItsArguments() {
        connect()
        val service = shadowOf(context)
        while (service.nextStartedService != null) Unit
        start("hf mf wrbl --blk 4 -k A0A1A2A3A4A5 -d 00112233445566778899AABBCCDDEEFF")
        val shown = generateSequence { service.nextStartedService }
            .joinToString { intent -> intent.extras?.keySet().orEmpty().joinToString { "${intent.extras?.get(it)}" } }
        assertTrue(shown, "Running: hf mf wrbl" in shown)
        assertFalse(shown, "A0A1" in shown || "0011" in shown)
    }

    @Test
    fun aRebootRemembersItsTargetAndNamesTheReaderItWouldFallBackTo() {
        val target = FirmwareTarget.Tcp("10.0.0.9", 18888)
        controller.runOneShot(Pm3OneShot.RebootToBootloader, target, "", 18888)
        await("the reboot") { controller.firmware.outcome != null && !controller.flashing }
        assertEquals(target, controller.firmware.way)
        client.flashStatus = 1
        val image = StagedImage(File(context.cacheDir, "my.elf"), ElfImage(ElfImage.Chip.AT91, false))
        val source = FlashSource.Files(listOf(image))
        controller.flashFirmware(FlashJob(source, target = target))
        await("the flash") { controller.firmware.outcome != null && !controller.flashing }
        assertEquals("10.0.0.9:18888", controller.wirelessCurrentReader(source))
    }

    @Test
    fun choosingAReaderEndsTheWaitForANetworkOne() {
        controller.listenForReader(18888)
        await("the wait") { "listen" in client.executed }
        controller.connectTcp("10.0.0.5", 4321)
        await("the other reader") { controller.hardwareConnected && !controller.busy }
        assertNull(controller.listening)
        assertEquals("10.0.0.5", controller.attemptedConnection?.address)
    }

    @Test
    fun theStopNotesStayInTheGuidedConsole() {
        connect()
        controller.forceReset()
        await("the reset") { !controller.busy && !controller.hardwareConnected }
        assertTrue(guided(), "Force reset requested" in guided())
        connect()
        start("script run wipe.cmd")
        controller.cancel()
        await("the stop") { !controller.busy }
        assertTrue(guided(), "the client was ended" in guided())
    }

    private fun guided() = controller.guidedLines.joinToString("\n") { it.raw }

    @Test
    fun aRefusedWifiReaderIsNotFlashedOverTheAir() {
        client.openFailure = "[!!] Capabilities structure version sent by Proxmark3 is not the one expected by this client! (v9 != v14)\n"
        controller.connectTcp("10.0.0.5", 4321)
        await("the refusal") { !controller.busy && controller.error != null }
        assertNotNull(controller.firmwareWarning)
        val image = StagedImage(File(context.cacheDir, "my.elf"), ElfImage(ElfImage.Chip.AT91, false))
        val source = FlashSource.Files(listOf(image))
        assertNull(controller.wirelessCurrentReader(source))
        assertEquals("10.0.0.5:4321", controller.wirelessCurrentReader(Pm3OneShot.RebootToBootloader))
        controller.flashFirmware(FlashJob(source))
        await("the flash") { controller.firmware.outcome != null && !controller.flashing }
        assertEquals(emptyList<String>(), client.ports.toList())
        assertTrue(controller.firmware.outcome!!.message, "USB" in controller.firmware.outcome!!.message)
    }

    @Test
    fun aClientThatDiesOnItsOwnIsReported() {
        connect()
        client.observer!!.onClientExit(139)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("${controller.error}", "client stopped unexpectedly" in controller.error.orEmpty())
    }

    @Test
    fun aClientTheUserEndedIsNotReportedAsDead() {
        connect()
        client.exitsOnKill = true
        controller.forceReset()
        await("the reset") { !controller.busy && !controller.hardwareConnected }
        assertNull(controller.error)
        connect()
        // the worst order, which the real client's threads can produce: the command is over
        // before its client is heard to have ended
        run("quit")
        client.observer!!.onClientExit(0)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(controller.error)
    }

    @Test
    fun aLinkLostDuringAWriteSaysTheCardMayBeHalfWritten() {
        connect()
        start("hf mf wipe")
        controller.lostConnection()
        assertTrue("${controller.error}", "partly written" in controller.error.orEmpty())
    }

    @Test
    fun aLinkLostDuringAReadSaysNothingAboutWriting() {
        connect()
        start("hf 14a reader")
        controller.lostConnection()
        assertFalse("${controller.error}", "partly written" in controller.error.orEmpty())
    }

    @Test
    fun tryingAgainAfterAReplugTakesTheReaderThatIsThereNow() {
        val manager = shadowOf(context.getSystemService(UsbManager::class.java))
        val old = usbDevice(1, 0x9ac4, 0x4b8f, productName = "PM3")
        val asked = CopyOnWriteArrayList<UsbDevice>()
        controller.onConnectUsb = { asked.add(it.device) }
        controller.connectUsb(UsbReaderDevice(old, "PM3", "9AC4:4B8F", true))
        await("the refusal") { !controller.busy && controller.error != null }
        val replugged = usbDevice(2, 0x9ac4, 0x4b8f, productName = "PM3")
        manager.addOrUpdateUsbDevice(replugged, false)
        controller.failedAttempt!!.retry()
        assertEquals(listOf(replugged.deviceName), asked.map { it.deviceName })
    }

    @Test
    fun aReaderThatStaysSilentComesWithSomethingToCheck() {
        val root = Files.createTempDirectory("pm3-silent-").toFile()
        val launcher = HostPm3Launcher(root)
        val engine = ProcessPm3Engine(launcher)
        try {
            ServerSocket(0).use { silent ->
                val result = engine.open("tcp:127.0.0.1:${silent.localPort}")
                assertFalse(result.ok)
                assertTrue("${result.error}", "switched on" in result.error.orEmpty())
            }
        } finally {
            engine.kill()
            root.deleteRecursively()
        }
    }

    private class Client : Pm3Engine {
        @Volatile var output = ""
        @Volatile var flashStatus = 0
        @Volatile var openFailure: String? = null
        @Volatile var exitsOnKill = false
        @Volatile var samples = intArrayOf(1, 2, 3)
        @Volatile var plotDuring: String? = null
        @Volatile var block: String? = null
        /** The running command waits at a question, so a stop ends the client. */
        @Volatile var asking = false
        @Volatile private var connected = false
        @Volatile var observer: Pm3Observer? = null
        val executed = CopyOnWriteArrayList<String>()
        val ports = CopyOnWriteArrayList<String>()
        val kills = AtomicInteger()
        @Volatile var release = CountDownLatch(1)

        override val isNativeAvailable = true
        override fun ensureInitialized(homeDir: File) {}
        override fun observe(o: Pm3Observer?) {
            observer = o
        }
        override fun open(port: String?, onChunk: (String) -> Unit): Pm3Result {
            if (port != null) openFailure?.let { return Pm3Result(-1, it, "Proxmark3 did not answer.") }
            connected = port != null
            return Pm3Result(0, "")
        }
        override fun listen(port: String, onChunk: (String) -> Unit): Pm3Result {
            executed.add("listen")
            release.await(20, TimeUnit.SECONDS)
            return Pm3Result(-1, "", "No reader connected.")
        }
        override fun close() {
            connected = false
        }
        override fun isConnected() = connected
        override fun isPm5() = false
        override fun clientVersion() = "test"
        override val enterAnswers get() = asking
        override fun execute(command: String, onChunk: (String) -> Unit): Pm3Result {
            executed.add(command)
            if (command == plotDuring) observer?.onEvent(Pm3Event.Plot("show", 1))
            if (command == block) release.await(20, TimeUnit.SECONDS)
            onChunk(output)
            return Pm3Result(0, output)
        }
        override fun graph() = Pm3Graph(
            sequence = executed.size.toLong(), overlaysOn = false, gridLocked = false, samples = samples,
            overlay = IntArray(0), demod = ByteArray(0), demodStart = 0, demodClock = 0, gridX = 0.0, gridY = 0.0,
            defaultGridX = 0.0, defaultGridY = 0.0, gridOffset = 0.0, cursorScale = 1.0, cursorUnit = "", markerA = 0,
            markerB = 0, markerC = 0, markerD = 0, tempMarkers = emptyList()
        )
        override fun sendInput(text: String) = true
        override fun vocabulary(onlyAvailable: Boolean) = listOf("hf mf", "hf mf wrbl")
        // as the real client: a stop that has to end it reports the exit before it returns
        override fun cancel() {
            if (asking || block?.startsWith("!") == true) {
                connected = false
                release.countDown()
                observer?.onClientExit(143)
            }
        }
        override fun kill() {
            kills.incrementAndGet()
            if (exitsOnKill) {
                exitsOnKill = false
                observer?.onClientExit(143)
            }
            release.countDown()
        }
        override fun oneShot(operation: Pm3OneShot, port: String, wireless: Boolean, onChunk: (String) -> Unit) =
            Pm3Result(0, "")
        override fun flash(
            port: String,
            imagePaths: List<String>,
            unlockBootloader: Boolean,
            force: Boolean,
            onChunk: (String) -> Unit
        ): Pm3Result {
            ports.add(port)
            return Pm3Result(flashStatus, "")
        }
    }
}
