package dev.proxmark.pocket

import android.os.Looper
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import dev.proxmark.pocket.firmware.ElfImage
import dev.proxmark.pocket.firmware.FirmwareTarget
import dev.proxmark.pocket.firmware.FlashJob
import dev.proxmark.pocket.firmware.FlashSource
import dev.proxmark.pocket.firmware.StagedImage
import dev.proxmark.pocket.nativebridge.Pm3Engine
import dev.proxmark.pocket.nativebridge.Pm3Event
import dev.proxmark.pocket.nativebridge.Pm3Graph
import dev.proxmark.pocket.nativebridge.Pm3Observer
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.nativebridge.Pm3Result
import dev.proxmark.pocket.nativebridge.Pm3SessionManager
import dev.proxmark.pocket.tools.DetectedTag
import dev.proxmark.pocket.tools.HfDumpArtifact
import dev.proxmark.pocket.tools.TagFamily
import dev.proxmark.pocket.tools.TagFrequency
import dev.proxmark.pocket.tools.TagWorkflowEngine
import dev.proxmark.pocket.tools.WorkflowContext
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** What a command, a scan or a write leaves behind for someone who does not read the console. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CommandOutcomeTest {
    private val context = RuntimeEnvironment.getApplication()
    private val client = Client()
    private lateinit var controller: SessionController

    @Before
    fun setUp() {
        val session = Pm3SessionManager(
            context,
            nativeEngine = client,
            resourceExtractor = { Pm3Resources.homeDir(it).apply { mkdirs() } }
        )
        controller = SessionController(context, session)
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
            check(System.currentTimeMillis() < end) { "Timed out waiting for $what" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun run(command: String, output: String, status: Int = 0) {
        client.output = output
        client.status = status
        controller.executeCommand(command)
        await(command) { !controller.busy }
    }

    @Test
    fun aWriteWithFailedBlocksSaysThatItFailed() {
        run("hf mf restore --1k -f a", "[=]   0: 00 ( fail )\n[=]   1: 00 ( ok )\n[=]   2: 00 ( fail )\n")
        assertTrue(controller.output, "The write failed: 2 " in controller.output)
    }

    @Test
    fun aWriteThatTookEveryBlockSaysSo() {
        run("hf mf wrbl --blk 1 -d 00", "[+] Write ( ok )\n")
        assertTrue(controller.output, "Written." in controller.output)
    }

    @Test
    fun aScanThatFindsNothingSaysSo() {
        run("auto", "[=] Failed both LF / HF SEARCH,\n[=] Trying `lf read` and save a trace for you\n")
        assertTrue(controller.output, "No card was found" in controller.output)
    }

    @Test
    fun aPlotTheScanOpensByItselfStaysAway() {
        client.plotDuring = "auto"
        client.block = "auto"
        client.output = "[=] Trying `lf read` and save a trace for you\n"
        controller.executeCommand("auto")
        // a real client asks for the plot while the scan still runs: hold the fake until the app has
        // seen it, or an instant answer can finish the scan first, which no real client does
        await("the scan") { "auto" in client.executed }
        client.release.countDown()
        await("auto") { !controller.busy }
        assertFalse(controller.showWaveformPlot)
        assertFalse(controller.plot.isOpen)
    }

    // the step that compares the read with what was written is the one to point at
    @Test
    fun aCopyTheClientCannotCheckPointsAtTheStepThatDoes() {
        val fob = DetectedTag(
            TagFamily.EM410X, TagFrequency.LF_125, "EM410x", "ID 0F0368568B", "0F0368568B",
            cloneCommand = "lf em 410x clone --id 0F0368568B", readCommand = "lf em 410x reader"
        )
        controller.workflow = WorkflowContext(detectedTag = fob, lastCloneableLfTag = fob)
        run("lf em 410x clone --id 0F0368568B", "[+] Done!\n")
        assertTrue(controller.output, "Check it with Verify Written Tag" in controller.output)
        // a write the app knows nothing about has no such step
        controller.workflow = WorkflowContext()
        run("lf em 410x clone --id 1111111111", "[+] Done!\n")
        assertTrue(controller.output, "Scan it to check the result" in controller.output)
    }

    private fun savedCardOnScreen(): WorkflowContext {
        val saved = HfDumpArtifact(
            TagFamily.MIFARE_CLASSIC, "MIFARE Classic 1K", "DEADBEEF", "hf-mf-DEADBEEF-dump.bin", mifareSizeFlag = "--1k"
        )
        return WorkflowContext(detectedTag = TagWorkflowEngine.writtenCard(saved), lastHfDump = saved)
    }

    private val dumpedAgain = "[+] Saved 1024 bytes to binary file `hf-mf-DEADBEEF-dump-001.bin`"

    // the output of a write that loses its link is never read, and the card may still have changed
    @Test
    fun aWriteCutOffByALostLinkIsStillRemembered() {
        controller.workflow = savedCardOnScreen()
        client.block = "hf mf restore --1k -f a"
        controller.executeCommand("hf mf restore --1k -f a")
        await("the write") { "hf mf restore --1k -f a" in client.executed }
        controller.disconnect()
        client.release.countDown()
        assertTrue(controller.workflow.writtenSinceDump)
    }

    @Test
    fun aDumpThatMayBeOfTheCopyIsNotTakenAndSaysSo() {
        controller.workflow = savedCardOnScreen().copy(writtenSinceDump = true)
        run("hf mf autopwn", dumpedAgain)
        assertEquals("hf-mf-DEADBEEF-dump.bin", controller.workflow.lastHfDump?.dumpFile)
        assertTrue(controller.output, "This may be your copy" in controller.output)
    }

    @Test
    fun aConfirmedReadTakesItsPlace() {
        controller.workflow = savedCardOnScreen().copy(writtenSinceDump = true)
        client.output = dumpedAgain
        controller.executeCommand("hf mf autopwn", asked = true)
        await("autopwn") { !controller.busy }
        assertEquals("hf-mf-DEADBEEF-dump-001.bin", controller.workflow.lastHfDump?.dumpFile)
        assertFalse(controller.workflow.writtenSinceDump)
        assertFalse(controller.output, "This may be your copy" in controller.output)
    }

    @Test
    fun clearingTheScreenDoesNotForgetThatTheSavedCardIsEv1() {
        controller.workflow = savedCardOnScreen().copy(ev1Dump = "hf-mf-DEADBEEF-dump.bin")
        controller.clearWorkflowTag()
        assertEquals("hf-mf-DEADBEEF-dump.bin", controller.workflow.ev1Dump)
    }

    @Test
    fun aClosedWaveformCardStillGetsLaterCaptures() {
        run("lf read", "")
        assertTrue(controller.showWaveformPlot)
        controller.showWaveformPlot = false
        client.samples = intArrayOf(9, 9, 9)
        run("lf search", "")
        assertEquals(listOf(9, 9, 9), controller.waveformSamples.toList())
    }

    @Test
    fun stoppingACommandFileEndsItInsteadOfLettingItWriteOn() {
        client.block = "script run wipe.cmd"
        controller.executeCommand("script run wipe.cmd")
        await("the script") { client.executed.contains("script run wipe.cmd") }
        controller.cancel()
        await("the client to be ended") { client.kills.get() > 0 }
    }

    @Test
    fun continuingAtTheFlashersQuestionClearsTheQuestion() {
        client.asks = true
        val image = StagedImage(File(context.cacheDir, "my.elf"), ElfImage(ElfImage.Chip.AT91, false))
        controller.flashFirmware(FlashJob(FlashSource.Files(listOf(image)), target = FirmwareTarget.Tcp("10.0.0.5", 4321)))
        await("the question") { controller.firmware.waitingForEnter }
        controller.sendEnter()
        assertFalse(controller.firmware.waitingForEnter)
    }

    private class Client : Pm3Engine {
        @Volatile var output = ""
        @Volatile var status = 0
        @Volatile var samples = intArrayOf(1, 2, 3)
        @Volatile var plotDuring: String? = null
        @Volatile var block: String? = null
        @Volatile var asks = false
        val executed = CopyOnWriteArrayList<String>()
        val kills = AtomicInteger()
        val release = CountDownLatch(1)
        private var observer: Pm3Observer? = null

        override val isNativeAvailable = true
        override fun ensureInitialized(homeDir: File) {}
        override fun observe(o: Pm3Observer?) {
            observer = o
        }
        override fun open(port: String?, onChunk: (String) -> Unit) = Pm3Result(0, "")
        override fun close() {}
        override fun isConnected() = false
        override fun isPm5() = false
        override fun clientVersion() = "test"
        override fun execute(command: String, onChunk: (String) -> Unit): Pm3Result {
            executed.add(command)
            if (command == plotDuring) observer?.onEvent(Pm3Event.Plot("show", 1))
            if (command == block) release.await(20, TimeUnit.SECONDS)
            onChunk(output)
            return Pm3Result(status, output, if (status == 0) null else "failed")
        }
        override fun graph() = Pm3Graph(
            sequence = executed.size.toLong(), overlaysOn = false, gridLocked = false, samples = samples,
            overlay = IntArray(0), demod = ByteArray(0), demodStart = 0, demodClock = 0, gridX = 0.0, gridY = 0.0,
            defaultGridX = 0.0, defaultGridY = 0.0, gridOffset = 0.0, cursorScale = 1.0, cursorUnit = "", markerA = 0,
            markerB = 0, markerC = 0, markerD = 0, tempMarkers = emptyList()
        )
        override fun sendInput(text: String) = true
        override fun vocabulary(onlyAvailable: Boolean) = emptyList<String>()
        override fun cancel() {}
        override fun kill() {
            kills.incrementAndGet()
            release.countDown()
        }
        override fun flash(
            port: String,
            imagePaths: List<String>,
            unlockBootloader: Boolean,
            force: Boolean,
            onChunk: (String) -> Unit
        ): Pm3Result {
            if (asks) {
                onChunk("[=] Press ENTER to continue or CTRL-C to cancel...")
                release.await(20, TimeUnit.SECONDS)
            }
            return Pm3Result(0, "")
        }
    }
}
