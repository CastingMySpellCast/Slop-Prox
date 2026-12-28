package dev.proxmark.pocket

import dev.proxmark.pocket.nativebridge.Pm3Event
import dev.proxmark.pocket.nativebridge.Pm3Observer
import dev.proxmark.pocket.nativebridge.ProcessPm3Engine
import dev.proxmark.pocket.terminal.AnsiParser
import dev.proxmark.pocket.tools.DumpInterop
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The app's engine driving the real Iceman client: the patched sources built for
 * this computer, started through the same terminal launcher as on Android.
 * Robolectric only provides org.json here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NativePm3HostIntegrationTest {
    private lateinit var root: File
    private lateinit var launcher: HostPm3Launcher
    private lateinit var engine: ProcessPm3Engine
    private val events = CopyOnWriteArrayList<Pm3Event>()
    private val exits = CopyOnWriteArrayList<Int>()

    @Before
    fun setUp() {
        root = Files.createTempDirectory("pm3-host-test-").toFile()
        launcher = HostPm3Launcher(root)
        launcher.prepare()
        engine = ProcessPm3Engine(launcher)
        engine.observe(object : Pm3Observer {
            override fun onEvent(event: Pm3Event) {
                events.add(event)
            }

            override fun onClientExit(code: Int) {
                exits.add(code)
            }
        })
    }

    @After
    fun tearDown() {
        engine.kill()
        root.deleteRecursively()
    }

    private fun run(command: String): Pair<Int, String> {
        val result = engine.execute(command)
        return result.status to AnsiParser.stripAnsi(result.output)
    }

    private fun assertOk(command: String): String {
        val (status, output) = run(command)
        assertEquals("`$command` failed:\n$output", 0, status)
        return output
    }

    private fun shared(path: String) = File(launcher.shareDir, path).also {
        assertTrue("Missing ${it.absolutePath}", it.isFile)
    }

    @Test
    fun vocabularyListsTheWholeClient() {
        val vocabulary = engine.vocabulary(false)
        assertTrue("Only ${vocabulary.size} commands", vocabulary.size > 900)
        for (command in listOf(
            "emv scan", "piv scan", "pm5 bwm info", "analyse crc", "wiegand decode",
            "hf mf view", "script run", "lf em 410x demod", "mem spiffs tree"
        )) {
            assertTrue("Missing `$command`", command in vocabulary)
        }
        val offline = engine.vocabulary(true)
        assertTrue("wiegand decode" in offline)
        assertFalse("Offline, `hf 14a reader` must not be offered", "hf 14a reader" in offline)
    }

    @Test
    fun helpStreamsColoredOutput() {
        val chunks = StringBuilder()
        val result = engine.execute("help") { chunks.append(it) }
        assertEquals(0, result.status)
        assertTrue("No colors in: ${result.output.take(200)}", result.output.contains("\u001B["))
        val plain = AnsiParser.stripAnsi(result.output)
        for (family in listOf("hf", "lf", "hw", "script", "trace", "data")) assertTrue(plain.contains(family))
        assertEquals(result.output, chunks.toString())
        assertFalse("App markers leaked into the output", result.output.contains("\u001B]5113"))
    }

    @Test
    fun offlineToolsRun() {
        val wiegand = assertOk("wiegand decode --raw 2004ca2125")
        assertTrue(wiegand, wiegand.contains("H10301") && wiegand.contains("FC:") && wiegand.contains("CN:"))
        assertTrue(assertOk("analyse crc -d 11223344").contains("CRC", ignoreCase = true))
        assertTrue(assertOk("wiegand list;analyse lrc -d 04008064BA").contains("H10301"))
    }

    @Test
    fun mifareViewReadsBinaryAndJsonDumps() {
        val dump = ByteArray(1024)
        byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte()).copyInto(dump)
        dump[4] = (0xDE xor 0xAD xor 0xBE xor 0xEF).toByte()
        dump[5] = 0x08
        dump[6] = 0x04
        for (sector in 0 until 16) {
            val trailer = (sector * 4 + 3) * 16
            for (i in 0 until 16) dump[trailer + i] = 0xFF.toByte()
            dump[trailer + 7] = 0x07
            dump[trailer + 8] = 0x80.toByte()
            dump[trailer + 9] = 0x69
        }
        val binary = File(launcher.userDir, "host_test_1k.bin").apply { writeBytes(dump) }
        val json = DumpInterop.toIcemanJson(dump)
        assertNotNull(json)
        val jsonFile = File(launcher.userDir, "host_test_1k.json").apply { writeText(json!!) }

        for (file in listOf(binary, jsonFile)) {
            val output = assertOk("hf mf view -f ${file.absolutePath}")
            assertTrue(output, output.contains("DE AD BE EF", ignoreCase = true))
            assertTrue(output, output.contains("FF 07 80 69", ignoreCase = true))
        }
    }

    @Test
    fun bundledAndUserScriptsRun() {
        assertTrue(assertOk("script run data_mf_accessdecode -a FF078069").contains("Block", ignoreCase = true))
        val autopwn = assertOk("script run hf_mf_autopwn -h")
        assertFalse(autopwn, autopwn.contains("module 'pm3_cmd' not found"))

        File(launcher.userDir, "cmdscripts").mkdirs()
        File(launcher.userDir, "cmdscripts/mine.cmd").writeText("wiegand list\nrem done\n")
        assertTrue(assertOk("script run mine").contains("H10301"))
    }

    @Test
    fun aScriptReadsTypedInput() {
        File(launcher.userDir, "luascripts").mkdirs()
        File(launcher.userDir, "luascripts/ask.lua").writeText(
            "print('waiting for input')\nlocal line = io.read()\nprint('got [' .. line .. ']')\n"
        )
        assertFalse("Input without a running command", engine.sendInput("early"))
        val output = runWhileReacting("script run ask", "waiting for input") {
            assertTrue(engine.sendInput("hello there\n"))
        }
        assertTrue(output, output.contains("got [hello there]"))
    }

    @Test
    fun enterStopsARunningCommandAndTheClientStays() {
        File(launcher.userDir, "luascripts").mkdirs()
        File(launcher.userDir, "luascripts/spin.lua").writeText(
            "print('spinning')\nwhile not core.kbd_enter_pressed() do end\nprint('stopped')\n"
        )
        assertOk("wiegand list")
        val output = runWhileReacting("script run spin", "spinning") { engine.cancel() }
        assertTrue(output, output.contains("stopped"))
        assertTrue(assertOk("wiegand list").contains("H10301"))
        assertTrue("The client must not have been restarted", exits.isEmpty())
    }

    @Test
    fun aSecondCancelKillsAStuckCommandAndTheNextOneRuns() {
        File(launcher.userDir, "luascripts").mkdirs()
        File(launcher.userDir, "luascripts/stuck.lua").writeText("print('stuck')\nwhile true do end\n")
        runWhileReacting("script run stuck", "stuck") {
            engine.cancel()
            Thread.sleep(200)
            engine.cancel()
        }
        assertTrue(assertOk("wiegand list").contains("H10301"))
        assertTrue("The exit was not reported", exits.isNotEmpty())
    }

    @Test
    fun graphAndDemodComeFromTheClient() {
        assertOk("data load -f ${shared("traces/lf_EM4102-clamshell.pm3").absolutePath}")
        val loaded = engine.graph()
        assertNotNull(loaded)
        assertTrue("Only ${loaded!!.samples.size} samples", loaded.samples.size > 1000)

        assertTrue(assertOk("lf em 410x demod").contains("EM 410x ID"))
        val demod = engine.graph()!!.demod
        assertTrue("Only ${demod.size} bits", demod.size >= 64)
        assertTrue(demod.all { it == 0.toByte() || it == 1.toByte() })
    }

    @Test
    fun dataPlotAsksTheAppToShowItsPlot() {
        assertOk("data load -f ${shared("traces/lf_EM4102-clamshell.pm3").absolutePath}")
        assertOk("data plot")
        assertTrue(events.toString(), events.any { it is Pm3Event.Plot && it.action == "show" })
        val graph = engine.lastGraph()
        assertNotNull("No plot was written", graph)
        assertTrue(graph!!.samples.size > 1000)
    }

    @Test
    fun traceListParsesIntoTheTimeline() {
        assertOk("trace load -f ${shared("traces/hf_14a_mfuc_defaultkey.trace").absolutePath}")
        val frames = TraceTimelineParser.parse(engine.execute("trace list -t 14a").output)
        assertTrue("Only ${frames.size} frames", frames.size >= 4)
        assertTrue(frames.any { it.isReader } && frames.any { !it.isReader })
    }

    @Test
    fun guidedWorkflowCommandsPassTheCliParser() {
        val commands = listOf(
            "auto -h", "hw version -h", "hw tune -h", "hf search -h", "hf mf info -h", "hf mf autopwn -h",
            "hf mf cload -h", "hf mf restore -h", "hf mf eload -h", "hf mf sim -h", "hf mf csave -h",
            "hf mfu dump -h", "hf mfu restore -h", "hf mfu eload -h", "hf mfu sim -h", "lf search -h",
            "lf em 410x clone -h", "lf hid clone -h", "lf awid clone -h", "lf indala clone -h",
            "lf io clone -h", "lf paradox clone -h", "lf pyramid clone -h", "lf viking clone -h",
            "lf fdxb clone -h", "lf t55xx detect -h", "lf t55xx chk -h", "lf t55xx wipe -h"
        )
        for (command in commands) {
            val (status, output) = run(command)
            assertTrue("`$command` returned $status:\n$output", status == 0 || status == -10)
            assertTrue("No usage text for `$command`:\n$output", output.contains("usage:", ignoreCase = true))
        }
    }

    @Test
    fun aReaderOverTcpConnectsAndDisconnects() {
        FakeReader().use { reader ->
            val opened = engine.open("tcp:127.0.0.1:${reader.port}")
            assertTrue("${opened.error}\n${opened.output}", opened.ok)
            assertTrue(engine.isConnected())
            assertTrue(engine.isRdv4Fw())
            assertTrue(engine.hasFlash())
            assertTrue(engine.hasSmartcard())
            assertFalse(engine.isPm5())
            assertTrue(events.any { it is Pm3Event.Device })
            assertTrue("hw ping" in engine.vocabulary(true))
            assertOk("hw ping")
            assertTrue(reader.requests, reader.requests.contains("cmd 0x0109"))

            engine.close()
            assertFalse(engine.isConnected())
            assertFalse(engine.isRdv4Fw())
            assertOk("wiegand list")

            assertTrue(engine.open("tcp:127.0.0.1:${reader.port}").ok)
            assertTrue(engine.isConnected())
            assertTrue(engine.open(null).ok)
            assertFalse(engine.isConnected())
        }
    }

    @Test
    fun aDeadPortFailsAndLeavesTheClientOffline() {
        val port = java.net.ServerSocket(0).use { it.localPort }
        val opened = engine.open("tcp:127.0.0.1:$port")
        assertFalse(opened.ok)
        assertNotNull(opened.error)
        assertFalse(engine.isConnected())
        assertTrue(assertOk("wiegand list").contains("H10301"))
    }

    @Test
    fun killStopsTheClientAndTheNextCommandStartsAnother() {
        assertOk("wiegand list")
        assertTrue(engine.client.isRunning)
        engine.kill()
        assertFalse(engine.client.isRunning)
        assertTrue(assertOk("wiegand list").contains("H10301"))
    }

    // runs a command, and calls [react] once its output shows [marker]
    private fun runWhileReacting(command: String, marker: String, react: () -> Unit): String {
        val output = StringBuffer()
        val seen = CountDownLatch(1)
        val worker = thread {
            engine.execute(command) {
                output.append(it)
                if (marker in output) seen.countDown()
            }
        }
        assertTrue("`$command` never printed '$marker':\n$output", seen.await(30, TimeUnit.SECONDS))
        react()
        worker.join(TimeUnit.SECONDS.toMillis(30))
        assertFalse("`$command` did not finish:\n$output", worker.isAlive)
        return AnsiParser.stripAnsi(output.toString())
    }
}
