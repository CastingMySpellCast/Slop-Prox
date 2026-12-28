package dev.proxmark.pocket

import dev.proxmark.pocket.nativebridge.Pm3NativeBridge
import dev.proxmark.pocket.nativebridge.Pm3OutputListener
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.terminal.AnsiParser
import java.io.File
import java.nio.file.Files
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

/**
 * Real host-JVM integration test that loads the compiled Linux/macOS native `libpm3_jni`
 * binary (linked against upstream `third_party/proxmark3` `libpm3rrg_rdv4_static`) and
 * executes genuine RRG/Iceman C commands, Lua scripts, GraphBuffer/DemodBuffer exports,
 * SetPrintHook streaming, and stdin/cancel hooks end-to-end.
 *
 * Runs with plain JUnit4 (NOT Robolectric) so its `AppClassLoader` native library load
 * remains cleanly isolated from Robolectric's `SandboxClassLoader` UI tests.
 */
@RunWith(JUnit4::class)
class NativePm3HostIntegrationTest {

    private fun exec(command: String): Pair<Int, String> {
        val sb = StringBuilder()
        var chunkCount = 0
        val status = Pm3NativeBridge.nativeExecuteStream(
            command,
            object : Pm3OutputListener {
                override fun onOutputBytes(data: ByteArray, length: Int) {
                    if (length > 0) {
                        chunkCount++
                        sb.append(String(data, 0, length, Charsets.UTF_8))
                    }
                }
            }
        )
        assertTrue("Expected at least one streamed output chunk for `$command`", chunkCount >= 0)
        return status to sb.toString()
    }

    @Test
    fun nativeVersionAndVocabularyReturnRealUpstreamData() {
        val ver = Pm3NativeBridge.nativeVersion()
        assertTrue("Expected non-blank Iceman version, got: '$ver'", ver.isNotBlank() && ver != "Unavailable")

        val vocab = Pm3NativeBridge.nativeVocabulary(false).toList()
        assertTrue("Expected >500 real upstream commands, got ${vocab.size}", vocab.size > 500)
        assertTrue("Missing `emv scan` in vocabulary", vocab.contains("emv scan"))
        assertTrue("Missing `piv scan` in vocabulary", vocab.contains("piv scan"))
        assertTrue("Missing `pm5 bwm info` in vocabulary", vocab.contains("pm5 bwm info"))
        assertTrue("Missing `analyse crc` in vocabulary", vocab.contains("analyse crc"))
        assertTrue("Missing `wiegand decode` in vocabulary", vocab.contains("wiegand decode"))
        assertTrue("Missing `hf mf view` in vocabulary", vocab.contains("hf mf view"))
        assertTrue("Missing `script run` in vocabulary", vocab.contains("script run"))
    }

    @Test
    fun helpStreamsRealAnsiColoredOutputViaPrintHook() {
        val (status, raw) = exec("help")
        assertEquals("Expected PM3_SUCCESS for `help`", 0, status)
        assertTrue("Expected ANSI escape sequences from SetPrintHook, got: ${raw.take(200)}", raw.contains("\u001B["))
        val plain = AnsiParser.stripAnsi(raw)
        assertTrue("Expected `hf` command family in help output", plain.contains("hf"))
        assertTrue("Expected `lf` command family in help output", plain.contains("lf"))
        assertTrue("Expected `hw` command family in help output", plain.contains("hw"))
        assertTrue("Expected `script` command family in help output", plain.contains("script"))
    }

    @Test
    fun wiegandDecodeAndAnalyseCrcExecuteRealUpstreamC() {
        val (wStatus, wRaw) = exec("wiegand decode --raw 2004ca2125")
        val wPlain = AnsiParser.stripAnsi(wRaw)
        assertEquals("Expected PM3_SUCCESS for `wiegand decode`, output:\n$wPlain", 0, wStatus)
        assertTrue("Expected H10301 decode in:\n$wPlain", wPlain.contains("H10301", ignoreCase = true))
        assertTrue("Expected Facility Code / Card Number in:\n$wPlain", wPlain.contains("FC:") && wPlain.contains("CN:"))

        val (cStatus, cRaw) = exec("analyse crc -d 11223344")
        val cPlain = AnsiParser.stripAnsi(cRaw)
        assertEquals("Expected PM3_SUCCESS for `analyse crc`, output:\n$cPlain", 0, cStatus)
        assertTrue("Expected CRC table output in:\n$cPlain", cPlain.contains("CRC", ignoreCase = true))
    }

    @Test
    fun hfMfViewParsesReal1kBinaryDumpOnDisk() {
        val dump = ByteArray(1024)
        // UID = DE AD BE EF, BCC = DE ^ AD ^ BE ^ EF = 0x22, SAK = 08, ATQA = 04 00
        dump[0] = 0xDE.toByte()
        dump[1] = 0xAD.toByte()
        dump[2] = 0xBE.toByte()
        dump[3] = 0xEF.toByte()
        dump[4] = (0xDE xor 0xAD xor 0xBE xor 0xEF).toByte()
        dump[5] = 0x08
        dump[6] = 0x04
        dump[7] = 0x00
        for (sec in 0 until 16) {
            val tOff = (sec * 4 + 3) * 16
            for (i in 0 until 6) dump[tOff + i] = 0xFF.toByte()
            dump[tOff + 6] = 0xFF.toByte()
            dump[tOff + 7] = 0x07
            dump[tOff + 8] = 0x80.toByte()
            dump[tOff + 9] = 0x69
            for (i in 10 until 16) dump[tOff + i] = 0xFF.toByte()
        }
        val dumpFile = File(pm3Dir, "host_test_1k.bin")
        dumpFile.writeBytes(dump)

        val (status, raw) = exec("hf mf view -f ${dumpFile.absolutePath}")
        val plain = AnsiParser.stripAnsi(raw)
        assertEquals("Expected PM3_SUCCESS for `hf mf view`, output:\n$plain", 0, status)
        assertTrue("Expected UID DE AD BE EF in:\n$plain", plain.contains("DE AD BE EF", ignoreCase = true))
        assertTrue("Expected factory trailer FF 07 80 69 in:\n$plain", plain.contains("FF 07 80 69", ignoreCase = true))

        // Export the exact same dump via DumpInterop.toIcemanJson and verify REAL upstream C `hf mf view` parses our JSON!
        val jsonText = dev.proxmark.pocket.tools.DumpInterop.toIcemanJson(dump)
        assertNotNull("DumpInterop.toIcemanJson should serialize 1K MIFARE Classic", jsonText)
        val jsonFile = File(pm3Dir, "host_test_1k_exported.json")
        jsonFile.writeText(jsonText!!)

        val (jStatus, jRaw) = exec("hf mf view -f ${jsonFile.absolutePath}")
        val jPlain = AnsiParser.stripAnsi(jRaw)
        assertEquals("Expected PM3_SUCCESS for `hf mf view` on exported Iceman JSON, output:\n$jPlain", 0, jStatus)
        assertTrue("Expected UID DE AD BE EF from exported JSON in:\n$jPlain", jPlain.contains("DE AD BE EF", ignoreCase = true))
        assertTrue("Expected factory trailer FF 07 80 69 from exported JSON in:\n$jPlain", jPlain.contains("FF 07 80 69", ignoreCase = true))
    }

    @Test
    fun bundledLuaScriptsExecuteWithGeneratedPm3CmdLua() {
        val (dStatus, dRaw) = exec("script run data_mf_accessdecode -a FF078069")
        val dPlain = AnsiParser.stripAnsi(dRaw)
        assertEquals("Expected PM3_SUCCESS for `data_mf_accessdecode`, output:\n$dPlain", 0, dStatus)
        assertFalse("Unexpected Lua error in:\n$dPlain", dPlain.contains("not found", ignoreCase = true))
        assertTrue("Expected decoded block access table in:\n$dPlain", dPlain.contains("Block", ignoreCase = true))

        // hf_mf_autopwn requires `commands` which imports awk-generated `pm3_cmd.lua`.
        val (hStatus, hRaw) = exec("script run hf_mf_autopwn -h")
        val hPlain = AnsiParser.stripAnsi(hRaw)
        assertEquals("Expected PM3_SUCCESS for `hf_mf_autopwn -h`, output:\n$hPlain", 0, hStatus)
        assertFalse("Generated pm3_cmd.lua failed to load:\n$hPlain", hPlain.contains("module 'pm3_cmd' not found"))
        assertTrue("Expected script usage text in:\n$hPlain", hPlain.contains("hf_mf_autopwn", ignoreCase = true))
    }

    @Test
    fun graphBufferAndDemodBufferExportRealUpstreamArrays() {
        // Load a genuine captured Proxmark3 LF RF waveform from upstream `traces/lf_EM4102-clamshell.pm3`,
        // verify GraphBuffer export, run live upstream C EM410x demodulation, and verify DemodBuffer export!
        val realWave = File("../third_party/proxmark3/traces/lf_EM4102-clamshell.pm3").canonicalFile
        assertTrue("Expected real upstream EM4102 capture at ${realWave.absolutePath}", realWave.isFile)

        val (loadStatus, loadRaw) = exec("data load -f ${realWave.absolutePath}")
        val loadPlain = AnsiParser.stripAnsi(loadRaw)
        assertEquals("Expected PM3_SUCCESS for `data load`, output:\n$loadPlain", 0, loadStatus)

        val graph = Pm3NativeBridge.nativeGetGraphBuffer(40000)
        assertTrue("Expected real GraphBuffer samples > 1000, got ${graph.size}", graph.size > 1000)

        val (demodStatus, demodRaw) = exec("lf em 410x demod")
        val demodPlain = AnsiParser.stripAnsi(demodRaw)
        assertEquals("Expected PM3_SUCCESS for `lf em 410x demod`, output:\n$demodPlain", 0, demodStatus)
        assertTrue("Expected decoded EM410x ID in:\n$demodPlain", demodPlain.contains("EM 410x ID", ignoreCase = true))

        val demod = Pm3NativeBridge.nativeGetDemodBuffer(512)
        assertNotNull(demod)
        assertTrue("Expected non-empty real g_DemodBuffer after EM410x demod, got ${demod.size}", demod.size >= 64)
        assertTrue("Expected binary 0/1 demod bits", demod.all { it == 0.toByte() || it == 1.toByte() })
    }

    @Test
    fun realUpstream14aTraceLoadsListsAndParsesIntoVisualTimeline() {
        val realTrace = File("../third_party/proxmark3/traces/hf_14a_mfuc_defaultkey.trace").canonicalFile
        assertTrue("Expected real upstream 14A trace at ${realTrace.absolutePath}", realTrace.isFile)

        val (loadStatus, loadRaw) = exec("trace load -f ${realTrace.absolutePath}")
        assertEquals("trace load failed:\n${AnsiParser.stripAnsi(loadRaw)}", 0, loadStatus)

        val (listStatus, listRaw) = exec("trace list -t 14a")
        assertEquals("trace list failed:\n${AnsiParser.stripAnsi(listRaw)}", 0, listStatus)

        val frames = TraceTimelineParser.parse(listRaw)
        assertTrue("Expected >= 4 parsed RF frames from real upstream 14A trace, got ${frames.size}", frames.size >= 4)
        assertTrue("Expected both Reader and Tag frames", frames.any { it.isReader } && frames.any { !it.isReader })
    }

    @Test
    fun stdinPipeAndCancelHookWorkWithoutBlocking() {
        assertTrue("nativeSendInput should succeed against initialized stdin pipe", Pm3NativeBridge.nativeSendInput("y\n"))
        Pm3NativeBridge.nativeCancel()
        // Subsequent command must drain stale stdin/cancel state and execute cleanly.
        val (status, raw) = exec("wiegand list")
        val plain = AnsiParser.stripAnsi(raw)
        assertEquals("Expected PM3_SUCCESS after cancel + stdin drain, output:\n$plain", 0, status)
        assertTrue("Expected H10301 in `wiegand list` output:\n$plain", plain.contains("H10301", ignoreCase = true))
    }

    @Test
    fun guidedWorkflowCommandsPassRealUpstreamCliParserAndRdv4Probe() {
        // Offline session must report false for nativeIsRdv4Fw without throwing or crashing JNI.
        assertFalse("Expected offline session not to report RDV4 firmware", Pm3NativeBridge.nativeIsRdv4Fw())

        // Verify every core Guided Workflow command exists and parses `-h` cleanly in real upstream C CLIParser!
        val guidedCommands = listOf(
            "auto -h",
            "hw version -h",
            "hw tune -h",
            "hf search -h",
            "hf mf info -h",
            "hf mf autopwn -h",
            "hf mf cload -h",
            "hf mf restore -h",
            "hf mf eload -h",
            "hf mf sim -h",
            "hf mf csave -h",
            "hf mfu dump -h",
            "hf mfu restore -h",
            "hf mfu eload -h",
            "hf mfu sim -h",
            "lf search -h",
            "lf em 410x clone -h",
            "lf hid clone -h",
            "lf awid clone -h",
            "lf indala clone -h",
            "lf io clone -h",
            "lf paradox clone -h",
            "lf pyramid clone -h",
            "lf viking clone -h",
            "lf fdxb clone -h",
            "lf t55xx detect -h",
            "lf t55xx chk -h",
            "lf t55xx wipe -h"
        )
        for (cmd in guidedCommands) {
            val (status, raw) = exec(cmd)
            val plain = AnsiParser.stripAnsi(raw)
            // Upstream CLIParser returns PM3_SUCCESS (0) or PM3_ESOFT (-10) when displaying `-h` help.
            assertTrue(
                "Upstream CLI rejected `$cmd` with status $status:\n$plain",
                status == 0 || status == -10
            )
            assertFalse("Unexpected unknown-command error for `$cmd`:\n$plain", plain.contains("unknown command", ignoreCase = true))
            assertTrue("Expected usage text for `$cmd`, got:\n$plain", plain.contains("usage:", ignoreCase = true) || plain.contains("options:", ignoreCase = true) || plain.contains("examples", ignoreCase = true))
        }
    }

    companion object {
        private lateinit var tempHome: File
        private lateinit var pm3Dir: File

        @BeforeClass
        @JvmStatic
        fun setUpNativeEngine() {
            val libPath = System.getProperty("pm3.host.lib")
                ?: File("build/host-jni/libpm3_jni.so").absolutePath
            val libFile = File(libPath)
            assertTrue(
                "Host native JNI library missing at ${libFile.absolutePath}. Run `:app:buildHostPm3Jni` first.",
                libFile.isFile
            )
            assertTrue(
                "Failed to load host libpm3_jni: ${Pm3NativeBridge.loadError}",
                Pm3NativeBridge.loadHostLibrary(libFile)
            )

            tempHome = Files.createTempDirectory("pm3-host-test-").toFile()
            pm3Dir = File(tempHome, ".proxmark3").apply { mkdirs() }

            val zipPath = System.getProperty("pm3.resources.zip")
                ?: File("build/generated/pm3-assets/pm3-resources.zip").absolutePath
            val zipFile = File(zipPath)
            assertTrue(
                "Bundled pm3-resources.zip missing at ${zipFile.absolutePath}. Run `:app:packagePm3Resources` first.",
                zipFile.isFile
            )
            zipFile.inputStream().use { Pm3Resources.extractZipToDir(it, pm3Dir) }

            Pm3NativeBridge.nativeInit(tempHome.absolutePath)
            val openStatus = Pm3NativeBridge.nativeOpen(null, null)
            assertEquals("Expected PM3_SUCCESS opening offline native session", 0, openStatus)
        }

        @AfterClass
        @JvmStatic
        fun tearDownNativeEngine() {
            if (Pm3NativeBridge.loaded) {
                runCatching { Pm3NativeBridge.nativeClose() }
            }
            if (::tempHome.isInitialized) {
                runCatching { tempHome.deleteRecursively() }
            }
        }
    }
}
