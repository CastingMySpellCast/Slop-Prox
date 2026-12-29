package dev.proxmark.pocket

import dev.proxmark.pocket.nativebridge.ProcessPm3Engine
import dev.proxmark.pocket.terminal.AnsiParser
import dev.proxmark.pocket.tools.DetectedTag
import dev.proxmark.pocket.tools.TagFamily
import dev.proxmark.pocket.tools.TagWorkflowEngine
import dev.proxmark.pocket.tools.WorkflowContext
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Output the real client printed against native/test/pm3sim/lf.py (see native/test/capture.py). */
private fun fixture(path: String): String =
    requireNotNull(SimLfParserTest::class.java.getResource("/pm3sim/lf/$path.txt")) { "No fixture $path" }.readText()

private fun fileName(command: String) = command.replace(Regex("[^A-Za-z0-9]+"), "_").trim('_')

private fun captured(card: String, command: String) = fixture("$card/${fileName(command)}")

private class LfCard(
    val name: String,
    val reader: String,
    val family: TagFamily,
    val id: String,
    val source: String = name
)

private val cards = listOf(
    LfCard("em410x", "lf em 410x reader", TagFamily.EM410X, "0F0368568B"),
    LfCard("hid", "lf hid reader", TagFamily.HID_PROX, "0000000000000020063E02A3"),
    LfCard("indala", "lf indala reader", TagFamily.INDALA, "A0000000C2C436C1"),
    LfCard("awid", "lf awid reader", TagFamily.AWID, "26:50:1337"),
    LfCard("viking", "lf viking reader", TagFamily.VIKING, "00001337"),
    LfCard("ioprox", "lf io reader", TagFamily.IOPROX, "007859603059CDAF"),
    LfCard("paradox", "lf paradox reader", TagFamily.PARADOX, "96:40426"),
    LfCard("pyramid", "lf pyramid reader", TagFamily.PYRAMID, "26:123:11223")
)

class SimLfParserTest {
    private fun tagOf(card: String, command: String): DetectedTag? =
        TagWorkflowEngine.ingest(WorkflowContext(), command, captured(card, command)).detectedTag

    private fun assertCard(card: LfCard, command: String) {
        val tag = tagOf(card.source, command)
        assertNotNull("`$command` on ${card.name} was not recognised", tag)
        assertEquals(card.name, card.family, tag!!.family)
        assertEquals(card.name, card.id, tag.uidOrId)
    }

    @Test
    fun lfSearchOutputIsRecognised() {
        for (card in cards) assertCard(card, "lf search")
    }

    @Test
    fun readerOutputIsRecognised() {
        for (card in cards) assertCard(card, card.reader)
    }

    @Test
    fun fdxbOutputIsRecognised() {
        for (command in listOf("lf search", "lf fdxb reader")) {
            val tag = tagOf("fdxb", command)
            assertNotNull("`$command` on an FDX-B tag was not recognised:\n${captured("fdxb", command)}", tag)
            assertEquals(TagFamily.FDXB, tag!!.family)
            assertTrue(tag.cloneCommand!!, Regex("""--country 999 --national 0*112233""").containsMatchIn(tag.cloneCommand!!))
        }
    }

    @Test
    fun t55xxDetectAndPasswordCheckAreRecognised() {
        val blank = tagOf("t5577", "lf t55xx detect")!!
        assertEquals(TagFamily.T55XX, blank.family)
        assertFalse(blank.passwordLocked)
        assertTrue(blank.fields.toString(), ("Modulation" to "ASK") in blank.fields)

        val checked = tagOf("t5577-password", "lf t55xx chk -f t55xx_default_pwds")!!
        assertEquals(TagFamily.T55XX, checked.family)
        assertTrue(checked.passwordLocked)
    }

    @Test
    fun aDetectThatReadsNothingClaimsNothingAndOffersNoWrite() {
        val context = TagWorkflowEngine.ingest(
            WorkflowContext(), "lf t55xx detect", captured("t5577-password", "lf t55xx detect")
        )
        assertEquals("T55xx Not Read", context.detectedTag?.title)
        assertEquals(
            listOf("lf t55xx detect", "lf t55xx chk -f t55xx_default_pwds"),
            context.nextSteps().map { it.command }
        )
        // nothing writes; the password check can damage the tag, so it alone asks first
        assertEquals(
            listOf("lf t55xx chk -f t55xx_default_pwds"),
            context.nextSteps().filter { it.isDestructive }.map { it.command }
        )
    }

    @Test
    fun aScannedCredentialIsOfferedForTheBlank() {
        var context = TagWorkflowEngine.ingest(WorkflowContext(), "lf search", captured("em410x", "lf search"))
        context = TagWorkflowEngine.ingest(context, "lf t55xx detect", captured("t5577", "lf t55xx detect"))
        val write = context.nextSteps().single { it.isPrimary }
        assertEquals("lf em 410x clone --id 0F0368568B", write.command)
    }

    @Test
    fun aFailedCloneIsNotReportedAsWritten() {
        val command = "lf indala clone -r a0000000c2c436c1"
        val output = captured("clone_readonly", command)
        assertTrue(output, AnsiParser.stripAnsi(output).contains("fail"))
        assertFalse(TagWorkflowEngine.ingest(WorkflowContext(), command, output).lastWriteSucceeded)
    }

    /** After `lf t55xx chk` found the password, a wipe without it cannot work. */
    @Test
    fun theFoundPasswordIsUsedToWipe() {
        val command = "lf t55xx chk -f t55xx_default_pwds"
        val context = TagWorkflowEngine.ingest(WorkflowContext(), command, captured("t5577-password", command))
        val wipe = context.nextSteps().single { it.command.startsWith("lf t55xx wipe") }
        assertTrue("`${wipe.command}` lacks the password", wipe.command.contains("51243648"))
    }

    @Test
    fun aTagThatDoesNotAnswerDetectGetsAPasswordCheck() {
        val command = "lf t55xx detect"
        val context = TagWorkflowEngine.ingest(WorkflowContext(), command, captured("t5577-password", command))
        assertTrue(
            "No `lf t55xx chk` after:\n${captured("t5577-password", command)}",
            context.nextSteps().any { it.command.startsWith("lf t55xx chk") }
        )
    }

    @Test
    fun searchingTheCapturedBufferStaysOffline() {
        val context = TagWorkflowEngine.ingest(WorkflowContext(), "lf read", captured("idle", "lf read"))
        val search = context.nextSteps().single { it.id == "lf_search_offline" }
        // `lf search -u` reads the antenna again, -1 searches the graph buffer
        assertTrue("`${search.command}` reads the tag again", search.command.contains("-1"))
    }

    @Test
    fun tuneReadingsReachTheMeters() {
        val hw = HardwareTelemetryParser.ingest(ProxmarkHardwareTelemetry(), captured("tune", "hw tune"), "hw tune")
        assertEquals(34100, hw.lf125Mv)
        assertEquals(24580, hw.hfMv)
        for (folder in listOf("tune", "tune_values")) {
            val suffix = if (folder == "tune") "" else " --value"
            val lf = HardwareTelemetryParser.ingest(
                ProxmarkHardwareTelemetry(), captured(folder, "lf tune -n 5$suffix"), "lf tune"
            )
            assertEquals(21409, lf.lf125Mv)
            val hf = HardwareTelemetryParser.ingest(
                ProxmarkHardwareTelemetry(), captured(folder, "hf tune -n 5$suffix"), "hf tune"
            )
            assertEquals(24689, hf.hfMv)
        }
    }

    @Test
    fun the134kHzVoltageOfHwTuneReachesTheMeter() {
        // the client prints 134.83 kHz (divisor 88)
        val hw = HardwareTelemetryParser.ingest(ProxmarkHardwareTelemetry(), captured("tune", "hw tune"), "hw tune")
        assertEquals(28970, hw.lf134Mv)
    }
}

/** native/test/fake_pm3.py with a card on the LF antenna, its button pressed after a second. */
private class SimulatedLfReader(card: String) : AutoCloseable {
    val port: Int = ServerSocket(0).use { it.localPort }
    private val process: Process

    init {
        val repository = File(System.getProperty("pm3.repository") ?: "..").absoluteFile
        process = ProcessBuilder(
            "python3", "-I", File(repository, "native/test/fake_pm3.py").path,
            "--tcp", port.toString(), "--lf", card
        ).redirectErrorStream(true).apply { environment()["PM3SIM_BUTTON"] = "1" }.start()
        val listening = CountDownLatch(1)
        val log = StringBuffer()
        thread(isDaemon = true) {
            process.inputStream.bufferedReader().forEachLine {
                log.appendLine(it)
                if ("listening" in it) listening.countDown()
            }
        }
        check(listening.await(10, TimeUnit.SECONDS)) { "The simulator did not start: $log" }
    }

    override fun close() {
        process.destroy()
        process.waitFor(5, TimeUnit.SECONDS)
    }
}

/** The follow-ups the app suggests, run by the app's engine against the simulator. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SimLfFollowUpTest {
    private fun <T> withReader(card: String, block: (ProcessPm3Engine) -> T): T {
        val root = Files.createTempDirectory("pm3-sim-lf-").toFile()
        val engine = ProcessPm3Engine(HostPm3Launcher(root).apply { prepare() })
        try {
            SimulatedLfReader(card).use { reader ->
                val opened = engine.open("tcp:127.0.0.1:${reader.port}")
                assertTrue("${opened.error}\n${opened.output}", opened.ok)
                return block(engine)
            }
        } finally {
            engine.kill()
            root.deleteRecursively()
        }
    }

    private fun ProcessPm3Engine.follow(context: WorkflowContext, command: String): WorkflowContext {
        val result = execute(command)
        assertEquals("`$command` failed:\n${AnsiParser.stripAnsi(result.output)}", 0, result.status)
        return TagWorkflowEngine.ingest(context, command, result.output)
    }

    @Test
    fun everyCredentialClonesToABlankAndReadsBack() {
        for (card in cards) {
            withReader("t5577") { engine ->
                var context = TagWorkflowEngine.ingest(WorkflowContext(), card.reader, captured(card.source, card.reader))
                val clone = context.nextSteps().single { it.id.startsWith("lf_clone_") }
                context = engine.follow(context, clone.command)
                assertTrue("`${clone.command}` not reported as written", context.lastWriteSucceeded)
                val verify = context.nextSteps().first { it.id.startsWith("verify_write_") }
                assertEquals(card.reader, verify.command)
                val readBack = engine.follow(context, verify.command).detectedTag!!
                assertEquals(card.name, card.family, readBack.family)
                assertEquals(card.name, card.id, readBack.uidOrId)
            }
        }
    }

    @Test
    fun everySimulationAndCheckCommandRuns() {
        withReader("t5577") { engine ->
            for (card in cards) {
                val context = TagWorkflowEngine.ingest(WorkflowContext(), card.reader, captured(card.source, card.reader))
                for (step in context.nextSteps().filter { !it.isDestructive }) engine.follow(context, step.command)
            }
            val blank = TagWorkflowEngine.ingest(WorkflowContext(), "lf t55xx detect", captured("t5577", "lf t55xx detect"))
            for (step in blank.nextSteps()) engine.follow(blank, step.command)
        }
    }

    @Test
    fun theSuggestedWipeUnlocksAPasswordTag() {
        withReader("t5577-password") { engine ->
            var context = engine.follow(WorkflowContext(), "lf t55xx chk -f t55xx_default_pwds")
            val wipe = context.nextSteps().single { it.command.startsWith("lf t55xx wipe") }
            context = engine.follow(context, wipe.command)
            val after = engine.follow(context, "lf t55xx detect").detectedTag
            assertEquals("`${wipe.command}` left the tag locked", false, after?.passwordLocked)
        }
    }
}
