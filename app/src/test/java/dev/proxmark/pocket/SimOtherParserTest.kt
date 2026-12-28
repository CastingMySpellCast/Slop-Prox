package dev.proxmark.pocket

import dev.proxmark.pocket.nativebridge.ProcessPm3Engine
import dev.proxmark.pocket.terminal.AnsiParser
import dev.proxmark.pocket.tools.SmartKeyring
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Parsers and guided workflows against genuine client output for the simulator's
 * MIFARE Ultralight / NTAG, ISO 15693, iCLASS, sniff and RDV4 families
 * (app/src/test/resources/pm3sim/other, recorded with native/test/capture.py).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SimOtherParserTest {
    private fun fixture(path: String): String =
        checkNotNull(javaClass.getResource("/pm3sim/other/$path.txt")) { "Missing fixture $path" }.readText()

    private fun ingest(context: WorkflowContext, command: String, path: String) =
        TagWorkflowEngine.ingest(context, command, fixture(path))

    private val ntagUid = "04A1B2C3D4E5F6"

    @Test
    fun hfSearchIdentifiesEveryFamily() {
        for ((card, family, uid) in listOf(
            Triple("ntag213", TagFamily.NTAG_ULTRALIGHT, ntagUid),
            Triple("ntag215", TagFamily.NTAG_ULTRALIGHT, ntagUid),
            Triple("ntag216", TagFamily.NTAG_ULTRALIGHT, ntagUid),
            Triple("mfu", TagFamily.NTAG_ULTRALIGHT, ntagUid),
            Triple("mfu-ev1", TagFamily.NTAG_ULTRALIGHT, ntagUid),
            Triple("iso15693", TagFamily.ISO15693, "E007000012345678"),
            Triple("iclass", TagFamily.ICLASS, "4A678E15FEFF12E0")
        )) {
            val tag = ingest(WorkflowContext(), "hf search", "$card/hf_search").detectedTag
            assertNotNull("$card: nothing detected", tag)
            assertEquals(card, family, tag!!.family)
            assertEquals(card, uid, tag.uidOrId)
        }
    }

    @Test
    fun mfuInfoNamesTheChip() {
        for ((card, title) in listOf(
            "ntag213" to "NTAG 213", "ntag215" to "NTAG 215", "ntag216" to "NTAG 216",
            "mfu" to "MIFARE Ultralight", "mfu-ev1" to "MIFARE Ultralight EV1"
        )) {
            val tag = ingest(WorkflowContext(), "hf mfu info", "$card/hf_mfu_info").detectedTag
            assertNotNull("$card: nothing detected", tag)
            assertEquals(card, TagFamily.NTAG_ULTRALIGHT, tag!!.family)
            assertEquals(card, title, tag.title)
            assertEquals(card, ntagUid, tag.uidOrId)
        }
    }

    @Test
    fun mfuDumpIsKeptForCloning() {
        var context = ingest(WorkflowContext(), "hf mfu info", "ntag213/hf_mfu_info")
        context = ingest(context, "hf mfu dump", "ntag213/hf_mfu_dump")
        assertEquals("NTAG 213", context.detectedTag?.title)
        assertTrue("${context.lastDumpFile}", context.lastDumpFile.orEmpty().endsWith("hf-mfu-$ntagUid-dump.bin"))
        assertEquals(ntagUid, context.lastHfDump?.uidOrId)
        assertNull("A dump has no key file", context.lastKeyFile)
        assertTrue(context.nextSteps().any { it.id == "mfu_restore" })

        context = ingest(context, "hf mfu restore -f hf-mfu-$ntagUid-dump.bin",
            "ntag213/hf_mfu_restore_f_hf_mfu_04A1B2C3D4E5F6_dump_bin")
        assertTrue("A clean restore counts as a successful write", context.lastWriteSucceeded)
        assertTrue(context.nextSteps().any { it.id == "verify_write_NTAG_ULTRALIGHT" })
    }

    @Test
    fun blockCommandsKeepTheDetectedTag() {
        var context = ingest(WorkflowContext(), "hf mfu info", "ntag213/hf_mfu_info")
        val tag = context.detectedTag
        for (name in listOf("hf_mfu_rdbl_b_4", "hf_mfu_wrbl_b_8_d_01020304", "hf_mfu_ndefread")) {
            context = ingest(context, name.replace('_', ' '), "ntag213/$name")
            assertEquals(name, tag, context.detectedTag)
        }
    }

    @Test
    fun iso15693InfoAndDump() {
        var context = ingest(WorkflowContext(), "hf 15 info", "iso15693/hf_15_info")
        assertEquals(TagFamily.ISO15693, context.detectedTag?.family)
        assertEquals("E007000012345678", context.detectedTag?.uidOrId)
        context = ingest(context, "hf 15 dump", "iso15693/hf_15_dump")
        assertEquals(TagFamily.ISO15693, context.detectedTag?.family)
        assertTrue("${context.lastDumpFile}", context.lastDumpFile.orEmpty().contains("hf-15-E007000012345678-dump"))
    }

    @Test
    fun iclassInfoAndDump() {
        var context = ingest(WorkflowContext(), "hf iclass info", "iclass/hf_iclass_info")
        assertEquals(TagFamily.ICLASS, context.detectedTag?.family)
        assertEquals("HID iCLASS Legacy", context.detectedTag?.title)
        context = ingest(context, "hf iclass rdbl --blk 6 --ki 0", "iclass/hf_iclass_rdbl_blk_6_ki_0")
        assertEquals("4A678E15FEFF12E0", context.detectedTag?.uidOrId)
        context = ingest(context, "hf iclass dump --ki 0", "iclass/hf_iclass_dump_ki_0")
        assertEquals("4A678E15FEFF12E0", context.detectedTag?.uidOrId)
        assertTrue("${context.lastDumpFile}",
            context.lastDumpFile.orEmpty().endsWith("hf-iclass-4A678E15FEFF12E0-dump.bin"))
        assertTrue(SmartKeyring.extractKeysFromOutput(fixture("iclass/hf_iclass_info")).isEmpty())
    }

    @Test
    fun sniffedTraceBecomesATimeline() {
        val context = ingest(WorkflowContext(), "hf 14a sniff", "sniff/hf_14a_sniff")
        assertEquals("trace list -t 14a", context.nextSteps().first().command)

        val frames = TraceTimelineParser.parse(fixture("sniff/trace_list_t_14a"))
        assertEquals(17, frames.size)
        assertEquals("52", frames.first().dataHex)
        assertEquals("50 00 57 CD", frames.last().dataHex)
        assertEquals(9, frames.count { it.isReader })
        val read = frames[frames.size - 2]
        assertEquals("A frame wrapped onto two lines is one frame", 18, read.dataHex.split(' ').size)
        assertEquals(TraceCrcState.OK, read.crcState)
        assertTrue(frames.none { it.hasParityError || it.crcState == TraceCrcState.ERROR })
        assertTrue(frames.any { it.annotation.startsWith("READBLOCK") })
    }

    @Test
    fun smartCardTraceBecomesATimeline() {
        val frames = TraceTimelineParser.parse(fixture("rdv4/smart_list"))
        assertEquals(4, frames.size)
        assertEquals(19, frames[0].dataHex.split(' ').size)
        assertEquals("SELECT FILE", frames[0].annotation)
        assertEquals("61 17", frames[1].dataHex)
    }

    @Test
    fun antennaAndFirmwareReports() {
        val antenna = ReportParser.parseAntenna("sim", fixture("rdv4/hw_tune"), false)
        val expected = Report.antenna("sim", 34100, 28970, 24580, 34100, 95, emptyList(), false)
        assertEquals(expected.summary, antenna.summary)
        // the client's own verdict on each antenna comes after the numbers
        assertEquals(expected.lines + listOf("LF antenna" to "ok", "HF antenna" to "ok"), antenna.lines)

        val live = HardwareTelemetryParser.ingest(ProxmarkHardwareTelemetry(), fixture("rdv4/hw_tune"), "hw tune")
        assertEquals(34100, live.lf125Mv)
        assertEquals(28970, live.lf134Mv)
        assertEquals(24580, live.hfMv)

        val firmware = ReportParser.parseFirmware("sim", fixture("rdv4/hw_version"), false)
        // the reader runs "OS: Iceman/fake v4.0"; the client's own version line comes first
        assertEquals("Firmware v4.0", firmware.summary)
    }

    @Test
    fun guidedStepsRunAgainstTheSimulator() {
        for ((card, scan) in listOf(
            "ntag213" to "hf mfu info", "iso15693" to "hf 15 info", "iclass" to "hf iclass info"
        )) {
            Sim(card).use { sim ->
                var context = TagWorkflowEngine.ingest(WorkflowContext(), scan, sim.run(scan))
                val done = mutableSetOf<String>()
                // two rounds: what the first one dumps unlocks the clone and emulate steps
                repeat(2) {
                    val commands = context.nextSteps().filter { it.phoneNfcKind == null }
                        .flatMap { step -> step.command.split(';').map(String::trim) }
                        .filterNot { " sim " in it || it.endsWith("sniff") }
                        .filter(done::add)
                    assertTrue("$card: no steps to run", commands.isNotEmpty() || done.isNotEmpty())
                    for (command in commands) {
                        context = TagWorkflowEngine.ingest(context, command, sim.run(command))
                    }
                }
                assertNotNull("$card: nothing dumped", context.lastDumpFile)
            }
        }
    }

    /** The host client connected to a simulator with [card] on the HF antenna. */
    private inner class Sim(card: String) : AutoCloseable {
        private val root = Files.createTempDirectory("pm3sim-other-").toFile()
        private val engine: ProcessPm3Engine
        private val reader: Process

        init {
            val port = ServerSocket(0).use { it.localPort }
            val repository = File(System.getProperty("pm3.repository") ?: "..").absoluteFile
            reader = ProcessBuilder(
                "python3", "-I", File(repository, "native/test/fake_pm3.py").path,
                "--tcp", port.toString(), "--hf", card
            ).redirectErrorStream(true).start()
            val listening = CountDownLatch(1)
            thread(isDaemon = true) {
                reader.inputStream.bufferedReader().forEachLine { if ("listening" in it) listening.countDown() }
            }
            check(listening.await(10, TimeUnit.SECONDS)) { "The simulator did not start" }
            val launcher = HostPm3Launcher(root)
            launcher.prepare()
            engine = ProcessPm3Engine(launcher)
            val opened = engine.open("tcp:127.0.0.1:$port")
            check(opened.ok) { "${opened.error}\n${opened.output}" }
        }

        fun run(command: String): String {
            val result = engine.execute(command)
            val plain = AnsiParser.stripAnsi(result.output)
            assertEquals("`$command` failed:\n$plain", 0, result.status)
            return result.output
        }

        override fun close() {
            engine.kill()
            reader.destroy()
            reader.waitFor(5, TimeUnit.SECONDS)
            root.deleteRecursively()
        }
    }
}
