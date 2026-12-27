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
        val esc = 27.toChar()
        // Verbatim upstream PM3 AT91 `hw version` output (cmdhw.c:442, 2210)
        val pm3Out = """
             [ Proxmark3 ]
              External flash............ ${esc}[32mpresent${esc}[0m
              Smartcard reader.......... ${esc}[32mpresent${esc}[0m
             [ ARM ]
              OS......... Iceman/master/v4.23346
             [ Hardware ]
              --= uC: AT91SAM7S512 Rev A
              --= Embedded flash memory 512K bytes ( 62% used )
              --= Processor Unique ID: 0x270B0A40
        """.trimIndent()
        val pm3 = ReportParser.parseFirmware("PM3_RDV4.0", pm3Out, demo = false)
        assertEquals(TestKind.FIRMWARE, pm3.kind)
        assertEquals("Firmware v4.23346", pm3.summary)
        assertTrue(pm3.lines.any { it.first == "Unique ID" && it.second == "0x270B0A40" })
        assertTrue(pm3.lines.any { it.first == "Flash" && it.second == "317.4 of 512 KiB" })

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

        // Verbatim upstream `hw tune` output (cmdhw.c:1183, 1186, 1192, 1272)
        val tuneOut = """
            [=] -------- LF Antenna ----------
            ${esc}[32m[+]${esc}[0m 125.00 kHz ........... 24.10 V
            ${esc}[32m[+]${esc}[0m 134.00 kHz ........... 21.97 V
            ${esc}[32m[+]${esc}[0m 126.32 kHz optimal.... 24.58 V
            [=] -------- HF Antenna ----------
            ${esc}[32m[+]${esc}[0m 13.56 MHz............. 18.42 V
        """.trimIndent()
        val tune = ReportParser.parseAntenna("PM3_RDV4.0", tuneOut, demo = false)
        assertEquals(TestKind.ANTENNA, tune.kind)
        assertEquals("LF 24.58 V · HF 18.42 V", tune.summary)
        assertTrue(tune.lines.any { it.first == "LF at 125 kHz" && it.second == "24.10 V" })
        assertTrue(tune.lines.any { it.first == "LF at 134 kHz" && it.second == "21.97 V" })
        assertTrue(tune.lines.any { it.first == "HF at 13.56 MHz" && it.second == "18.42 V" })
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
