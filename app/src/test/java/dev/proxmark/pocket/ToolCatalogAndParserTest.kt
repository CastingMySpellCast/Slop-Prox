package dev.proxmark.pocket

import dev.proxmark.pocket.nativebridge.StreamingUtf8Collector
import dev.proxmark.pocket.tools.ToolCatalog
import dev.proxmark.pocket.tools.ToolCategory
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolCatalogAndParserTest {
    @Test fun toolCatalogCoversAllMajorCategoriesAndBuildsParameterizedCommands() {
        assertTrue(ToolCatalog.byCategory(ToolCategory.HF).isNotEmpty())
        assertTrue(ToolCatalog.byCategory(ToolCategory.LF).isNotEmpty())
        assertTrue(ToolCatalog.byCategory(ToolCategory.SCRIPTS).isNotEmpty())
        assertTrue(ToolCatalog.byCategory(ToolCategory.HARDWARE).isNotEmpty())

        val autopwn = ToolCatalog.tools.first { it.id == "hf_mf_autopwn" }
        assertEquals("pocket_smart_keys", autopwn.params.first { it.id == "dict" }.defaultValue)
        assertEquals(
            "hf mf autopwn --1k -f mfc_default_keys -k FFFFFFFFFFFF",
            autopwn.buildCommand(mapOf("size" to "--1k", "dict" to "mfc_default_keys", "key" to "FFFFFFFFFFFF"))
        )

        val apdu = ToolCatalog.tools.first { it.id == "hf_14a_apdu" }
        assertEquals(
            "hf 14a apdu -s -d 00A40400",
            apdu.buildCommand(mapOf("select" to "true", "data" to "00A40400"))
        )
        assertEquals(
            "hf 14a apdu -d 00A40400",
            apdu.buildCommand(mapOf("select" to "false", "data" to "00A40400"))
        )
    }

    @Test fun everyToolCatalogCommandAndFlagExistsInUpstreamProxmark3() {
        val cwd = File(System.getProperty("user.dir")!!).canonicalFile
        val srcDir = listOf(
            File(cwd, "third_party/proxmark3/client/src"),
            File(cwd.parentFile, "third_party/proxmark3/client/src")
        ).firstOrNull { it.isDirectory }
        assertTrue(
            "Upstream submodule third_party/proxmark3/client/src must exist for CLI parity check (cwd=$cwd)",
            srcDir != null
        )

        val cliInitRe = Regex("""CLIParserInit\s*\([^,]*,\s*"([^"]+)"""")
        val argRe = Regex("""arg_\w+\s*\(\s*([^,]+),\s*([^,]+),""")
        val upstreamCmds = HashMap<String, Pair<Set<String>, Set<String>>>()

        srcDir!!.walkTopDown()
            .filter { it.isFile && it.extension == "c" }
            .forEach { file ->
                val text = file.readText()
                for (m in cliInitRe.findAll(text)) {
                    val cmd = m.groupValues[1]
                    val endIdx = text.indexOf("arg_param_end", m.range.first)
                        .let { if (it < 0) (m.range.first + 2000).coerceAtMost(text.length) else it + 20 }
                    val block = text.substring(m.range.first, endIdx)
                    val shorts = HashSet<String>()
                    val longs = HashSet<String>()
                    for (am in argRe.findAll(block)) {
                        val s = am.groupValues[1].trim()
                        val l = am.groupValues[2].trim()
                        if (s.startsWith("\"") && s.endsWith("\"")) {
                            for (ch in s.substring(1, s.length - 1)) {
                                shorts.add("-$ch")
                            }
                        }
                        if (l.startsWith("\"") && l.endsWith("\"")) {
                            for (opt in l.substring(1, l.length - 1).split(",")) {
                                longs.add("--$opt")
                            }
                        }
                    }
                    upstreamCmds[cmd] = shorts to longs
                }
            }

        assertTrue("Expected > 500 upstream CLIParserInit commands, got ${upstreamCmds.size}", upstreamCmds.size > 500)

        val failures = mutableListOf<String>()
        for (tool in ToolCatalog.tools) {
            val tokens = tool.command.trim().split(Regex("\\s+"))
            var matched: String? = null
            var matchedLen = 0
            for (k in minOf(4, tokens.size) downTo 1) {
                val prefix = tokens.take(k).joinToString(" ")
                if (upstreamCmds.containsKey(prefix)) {
                    matched = prefix
                    matchedLen = k
                    break
                }
            }
            if (matched == null) {
                failures.add("${tool.id}: command '${tool.command}' not found in upstream CLIParserInit")
                continue
            }
            val (shorts, longs) = upstreamCmds[matched]!!
            val flags = mutableListOf<String>()
            flags += tokens.drop(matchedLen).filter { it.startsWith("-") }
            for (p in tool.params) {
                flags += p.flag.split(Regex("\\s+")).filter { it.startsWith("-") }
                for (c in p.choices) {
                    flags += c.split(Regex("\\s+")).filter { it.startsWith("-") }
                }
                flags += p.defaultValue.split(Regex("\\s+")).filter { it.startsWith("-") }
            }
            for (fl in flags) {
                val valid = if (fl.startsWith("--")) fl in longs else fl in shorts
                if (!valid) {
                    failures.add("${tool.id} ('$matched'): unknown flag '$fl' (short=$shorts, long=$longs)")
                }
            }
        }
        assertEquals("ToolCatalog upstream parity failures:\n${failures.joinToString("\n")}", emptyList<String>(), failures)
    }

    @Test fun reportParserExtractsVerbatimPm3AndPm5FirmwareAndAntennaWithoutFabricatingCurve() {
        // `hw version` of a simulated AT91 reader, as the client printed it
        fun fixture(path: String): String =
            requireNotNull(javaClass.classLoader?.getResourceAsStream("pm3/$path.txt")) { path }
                .bufferedReader().readText()
        val pm3 = ReportParser.parseFirmware("PM3_RDV4.0", fixture("hw/version-sim"), demo = false)
        assertEquals(TestKind.FIRMWARE, pm3.kind)
        assertEquals("Firmware v4.0", pm3.summary)
        assertTrue(pm3.lines.any { it.first == "Unique ID" && it.second == "0x1122334455667788" })
        assertTrue(pm3.lines.any { it.first == "Flash" && it.second == "317.4 of 512 KiB" })

        // the device's "OS" line, not the client block above it which also says Iceman
        val rdv4 = ReportParser.parseFirmware("PM3_RDV4.0", fixture("hw/version-rdv4"), demo = false)
        assertEquals("Firmware v4.20728-118", rdv4.summary)
        assertTrue(rdv4.lines.contains("Firmware" to "Iceman/master/v4.20728-118-g3f9c1a2b4"))
        assertTrue(rdv4.lines.any { it.first == "Warning" })
        assertTrue(ReportParser.parseFirmware("PM3", fixture("hw/version-generic"), demo = false)
            .lines.contains("Model" to "PM3 GENERIC"))

        // Verbatim upstream PM5 AT32 `hw version` output (cmdhw.c:184)
        val pm5Out = """
             [ Proxmark5 ]
              Firmware.................. PM5
              OS......... Iceman/master/v4.24001
              Nonvolatile Program Memory Size: 1024 KB, Used: 412345 bytes
              Processor Unique ID: 0x11223344AABBCCDD
        """.trimIndent()
        val pm5 = ReportParser.parseFirmware("PM5", pm5Out, demo = false)
        assertEquals("Firmware v4.24001", pm5.summary)
        assertTrue(pm5.lines.any { it.first == "Unique ID" && it.second == "0x11223344AABBCCDD" })
        assertTrue(pm5.lines.any { it.first == "Flash" && it.second == "402.7 of 1024 KiB" })

        // `hw tune` as the client printed it
        val tune = ReportParser.parseAntenna("PM3_RDV4.0", fixture("hw/tune-generic"), demo = false)
        assertEquals(TestKind.ANTENNA, tune.kind)
        assertEquals("LF 24.80 V · HF 24.58 V", tune.summary)
        assertTrue(tune.lines.contains("LF at 125 kHz" to "24.10 V"))
        assertTrue(tune.lines.contains("LF at 134 kHz" to "21.97 V"))
        assertTrue(tune.lines.contains("Resonance" to "125.0 kHz"))
        assertTrue(tune.lines.contains("HF at 13.56 MHz" to "24.58 V"))
        assertTrue(tune.lines.contains("LF antenna" to "ok"))
        assertTrue(tune.lines.contains("HF antenna" to "ok"))
        assertEquals(2, ReportParser.pingMillis(fixture("hw/ping")))
        assertEquals(null, ReportParser.pingMillis("[!] Ping response timeout"))
        // P1-2: Never fabricate a synthetic Gaussian sweep curve when text-mode `hw tune` has no samples.
        assertTrue("Text-mode hw tune must not fabricate synthetic curve samples", tune.samples.isEmpty())
    }

    @Test fun streamingUtf8CollectorReassemblesSplitMultiByteCharacters() {
        val text = "✓ Proxmark3 — café 🚀"
        val bytes = text.toByteArray(Charsets.UTF_8)
        val chunks = StringBuilder()
        val collector = StreamingUtf8Collector { chunks.append(it) }
        // Feed 1 byte at a time to stress multibyte UTF-8 boundary handling.
        for (b in bytes) {
            collector.onOutputBytes(byteArrayOf(b), 1)
        }
        val full = collector.finish()
        assertEquals(text, full)
        assertEquals(text, chunks.toString())
    }
}
