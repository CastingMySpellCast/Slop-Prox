package dev.proxmark.pocket

import dev.proxmark.pocket.nativebridge.StreamingUtf8Collector
import dev.proxmark.pocket.tools.ToolCatalog
import dev.proxmark.pocket.tools.ToolCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolCatalogAndParserTest {
    @Test fun toolCatalogCoversAllMajorCategoriesAndBuildsParameterizedCommands() {
        assertTrue(ToolCatalog.byCategory(ToolCategory.SEARCH).isNotEmpty())
        assertTrue(ToolCatalog.byCategory(ToolCategory.HF).isNotEmpty())
        assertTrue(ToolCatalog.byCategory(ToolCategory.LF).isNotEmpty())
        assertTrue(ToolCatalog.byCategory(ToolCategory.HARDWARE).isNotEmpty())
        assertTrue(ToolCatalog.byCategory(ToolCategory.ANALYZE).isNotEmpty())

        val autopwn = ToolCatalog.tools.first { it.id == "hf_mf_autopwn" }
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

    @Test fun reportParserExtractsFirmwareAndAntennaFromIcemanAnsiOutput() {
        val fwOut = "\u001B[32m[+]\u001B[0m [ARM]\n OS: v4.23346 Iceman\n Chip ID: 0x270B0A40\n Flash: 320.0 KiB / 512 KiB\n"
        val fw = ReportParser.parseFirmware("PM3_RDV4.0", fwOut, demo = false)
        assertEquals(TestKind.FIRMWARE, fw.kind)
        assertEquals("Firmware v4.23346", fw.summary)
        assertTrue(fw.lines.any { it.first == "Chip ID" && it.second == "0x270B0A40" })

        val tuneOut = """
            [+] LF antenna: 24.10 V @ 125.00 kHz
            [+] LF antenna: 21.97 V @ 134.00 kHz
            [+] LF optimal: 24.58 V @ 126.32 kHz (divisor 94)
            [+] HF antenna: 18.42 V @ 13.56 MHz
        """.trimIndent()
        val tune = ReportParser.parseAntenna("PM3_RDV4.0", tuneOut, demo = false)
        assertEquals(TestKind.ANTENNA, tune.kind)
        assertEquals("LF 24.58 V · HF 18.42 V", tune.summary)
        assertEquals(256, tune.samples.size)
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
