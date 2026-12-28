package dev.proxmark.pocket

import android.os.Looper
import dev.proxmark.pocket.nativebridge.Pm3SessionManager
import dev.proxmark.pocket.nativebridge.ProcessPm3Engine
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The timeline against the tables the client prints for its bundled traces. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TraceTimelineTest {
    private lateinit var root: File
    private lateinit var launcher: HostPm3Launcher
    private lateinit var engine: ProcessPm3Engine

    @Before
    fun setUp() {
        root = Files.createTempDirectory("pm3-trace-test-").toFile()
        launcher = HostPm3Launcher(root)
        launcher.prepare()
        engine = ProcessPm3Engine(launcher)
    }

    @After
    fun tearDown() {
        engine.kill()
        root.deleteRecursively()
    }

    private fun load(trace: String) {
        val file = File(launcher.shareDir, "traces/$trace")
        assertTrue(engine.execute("trace load -f ${file.absolutePath}").ok)
    }

    private fun list(command: String): TraceTable {
        val result = engine.execute(command)
        assertTrue("$command\n${result.output}", result.ok)
        return TraceTimelineParser.parseTable(result.output)
    }

    private fun rows(command: String) = engine.execute(command).output.lines().count {
        it.contains("Rdr") && it.contains('|') || it.contains("| Tag ")
    }

    @Test
    fun framesDelaysParityAndShortFrames() {
        load("hf_14a_reader_4b_rats.trace")
        val table = list("trace list -1 -t 14a --frame")
        assertEquals("ISO14443A", table.protocol)
        assertEquals("carrier periods (1/13.56MHz)", table.timeUnit)
        assertFalse(table.bitColumn)
        val frames = table.frames
        assertEquals((1..frames.size).toList(), frames.map { it.index })
        assertEquals("52(7)", frames[0].dataHex)
        assertEquals(7, frames[0].bits)
        assertEquals("WUPA", frames[0].annotation)
        assertNull(frames[0].frameDelay)
        // the delay row belongs between the two frames, not inside the first
        assertEquals("1108", frames[1].frameDelay)
        assertEquals(2100L - 992L, frames[1].deltaFromPrev)
        assertEquals("04 03!", frames[1].dataHex)
        assertTrue(frames[1].hasParityError)
        assertEquals(TraceCrcState.OK, frames.first { it.annotation == "SELECT_UID" }.crcState)
        assertTrue(frames.none { "Frame" in it.dataHex })
    }

    @Test
    fun microsecondTimesAndRelativeMode() {
        load("hf_14a_reader_4b_rats.trace")
        val plain = list("trace list -1 -t 14a")
        val table = list("trace list -1 -t 14a -r -u")
        assertEquals("microseconds", table.timeUnit)
        assertEquals(plain.frames.map { it.dataHex }, table.frames.map { it.dataHex })
        assertEquals("0.0", table.frames[0].start)
        assertEquals("73.2", table.frames[0].end)
        assertEquals("154.9", table.frames[1].start)
        assertEquals(155L, table.frames[1].startTime)
        assertEquals("81.7", table.frames[1].frameDelay)
        // -u alone prints no delay rows
        assertEquals(plain.frames.size, list("trace list -1 -t 14a -u").frames.size)
    }

    @Test
    fun decryptedRowsKeysAndAnnotations() {
        load("hf_mf_hid_sio_sim.trace")
        val table = list("hf mf list -1")
        assertEquals(rows("hf mf list -1"), table.frames.size)
        val first = table.frames.first { frame -> frame.decrypted.any { it.key != null } }
        assertEquals("A0A1A2A3A4A5", first.decrypted[0].key)
        assertTrue(first.decrypted[0].text.startsWith("key A0A1A2A3A4A5 prng"))
        assertEquals("30 00 02 A8", first.decrypted[1].text)
        assertEquals("READBLOCK(0)", first.decrypted[1].annotation)
        assertEquals(TraceCrcState.OK, first.decrypted[1].crcState)
        // the reply's plain text belongs to the reply
        val reply = table.frames[first.index]
        assertEquals("56 DD 89 78 7A 88 04 00 C8 23 00 20 00 00 00 19 D3 99", reply.decrypted.single().text)
        assertTrue(table.frames.flatMap { it.decrypted }.any { it.text.startsWith("last used key") && it.key != null })
    }

    @Test
    fun longFramesGoOnOverSeveralRows() {
        load("hf_mfp_read_sc0_sl3.trace")
        val frames = list("hf mfp list -1").frames
        val step = frames.single { it.annotation == "SECOND AUTH STEP" }
        assertEquals(37, step.dataHex.split(' ').size)
        assertEquals(TraceCrcState.OK, step.crcState)
        assertTrue(step.dataHex.startsWith("0B 00 72 B6") && step.dataHex.endsWith("B4 DA"))
    }

    @Test
    fun hitagBitCountsNegativeTimesAndDecryptedFrames() {
        load("lf_hitag_crypto_dump.trace")
        val table = list("lf hitag list -1")
        assertTrue(table.bitColumn)
        assertEquals(5, table.frames[0].bits)
        assertEquals("18", table.frames[0].dataHex)
        assertTrue(table.frames.all { it.crcState == TraceCrcState.NONE })
        assertTrue(table.frames.any { it.startTime < 0 })
        val answer = table.frames.first { it.annotation.startsWith("NrAr") }.decrypted.single()
        assertEquals("NrAr decrypted", answer.annotation)
        assertEquals(64, answer.bits)
        assertEquals("00 00 00 00 FF FF FF FF", answer.text)
    }

    @Test
    fun calypsoCrcTypesCountAsOk() {
        load("hf_14b_reader.trace")
        val frames = list("hf calypso list -1").frames
        assertEquals("B ok", frames[0].crc)
        assertTrue(frames.all { it.crcState == TraceCrcState.OK })
    }

    @Test
    fun everyListCommandPrintsATableTheTimelineReads() {
        val catalogue = JSONObject(launcher.commandsFile.readText()).getJSONObject("commands")
        val aliases = catalogue.keys().asSequence()
            .filter { it.endsWith(" list") && "trace list" in catalogue.getJSONObject(it).optString("description") }
            .toList()
        assertTrue("$aliases", aliases.size > 25)
        load("hf_14a_mfu.trace")
        for (command in aliases + "trace list -t 14a") {
            val frames = list("$command -1").frames
            assertTrue("`$command` gave no frames", frames.isNotEmpty())
        }
        // a hex dump for Wireshark is not a table
        assertTrue(list("trace list -1 -t 14a -x").frames.isEmpty())
    }

    @Test
    fun linesBetweenRowsStayWithTheirFrame() {
        val output = """
            [+] Recorded activity ( 10 bytes )
                  Start |        End | Src | Data (! denotes parity error)        | CRC | Annotation
            ------------+------------+-----+--------------------------------------+-----+--------------------
                      0 |        992 | Rdr |44! 0D  59  13                        |     | AUTH: nr ar (enc)
            Nested authentication detected!
            tools/mfc/card_reader/mf_nonce_brute 1 2 3 4 5 6 7 8 9
                        |            |  *  |                                nested probable key: A0A1A2A3A4A5     ks2:01 ks3:02 |     |
                   2100 |       4468 | Tag |04  00                                |     |
            [=] User interrupted detected. Aborting

            unrelated output of the next command
        """.trimIndent()
        val frames = TraceTimelineParser.parse(output)
        assertEquals(2, frames.size)
        assertEquals(listOf("Nested authentication detected!", "tools/mfc/card_reader/mf_nonce_brute 1 2 3 4 5 6 7 8 9"), frames[0].notes)
        assertEquals("A0A1A2A3A4A5", frames[0].decrypted.single().key)
        assertEquals(listOf("User interrupted detected. Aborting"), frames[1].notes)
        assertTrue(TraceTimelineParser.parse("Start | End\nno table here").isEmpty())
    }

    @Test
    fun theTimelineOpensForAnyCommandThatPrintsATrace() {
        val app = RuntimeEnvironment.getApplication()
        val session = Pm3SessionManager(app, nativeEngine = engine, resourceExtractor = { launcher.homeDir })
        val controller = SessionController(app, session)
        val trace = File(launcher.shareDir, "traces/hf_14a_reader_4b.trace")
        controller.executeCommand("trace load -f ${trace.absolutePath}; hf 14a list -1; wiegand list")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!controller.showTraceTimeline) {
            assertTrue("No timeline:\n${controller.output}", System.nanoTime() < deadline)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertEquals("ISO14443A", controller.traceTable.protocol)
        assertTrue(controller.traceFrames.size >= 4)
        // what `wiegand list` printed afterwards is not part of the last frame
        assertEquals(emptyList<String>(), controller.traceFrames.last().notes)
        controller.shutdown()
    }
}
