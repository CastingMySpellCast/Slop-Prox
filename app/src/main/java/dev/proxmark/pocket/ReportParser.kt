package dev.proxmark.pocket

import dev.proxmark.pocket.terminal.AnsiParser
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Parses live RRG/Iceman text output from `hw version`, `hw tune`, and `hw ping`
 * into structured diagnostic Reports so native sessions populate History & charts cleanly.
 */
object ReportParser {
    private val volt125 = Regex("""LF antenna:\s*([0-9]+(?:\.[0-9]+)?)\s*V\s*@\s*125""", RegexOption.IGNORE_CASE)
    private val volt134 = Regex("""LF antenna:\s*([0-9]+(?:\.[0-9]+)?)\s*V\s*@\s*134""", RegexOption.IGNORE_CASE)
    private val voltOpt = Regex("""LF optimal:\s*([0-9]+(?:\.[0-9]+)?)\s*V\s*@\s*([0-9]+(?:\.[0-9]+)?)\s*kHz""", RegexOption.IGNORE_CASE)
    private val voltHf = Regex("""HF antenna:\s*([0-9]+(?:\.[0-9]+)?)\s*V\s*@\s*13\.56""", RegexOption.IGNORE_CASE)
    private val chipIdRe = Regex("""Chip ID.*?0x([0-9a-fA-F]+)""", RegexOption.IGNORE_CASE)
    private val flashUsedRe = Regex("""([0-9]+(?:\.[0-9]+)?)\s*(?:bytes|KiB|KB)\s*/\s*([0-9]+)\s*(?:bytes|KiB|KB)""", RegexOption.IGNORE_CASE)

    fun parseFirmware(device: String, rawOutput: String, demo: Boolean): Report {
        val clean = AnsiParser.stripAnsi(rawOutput).trim()
        val chipHex = chipIdRe.find(clean)?.groupValues?.getOrNull(1)
        val chipId = chipHex?.toLongOrNull(16) ?: 0L
        var used = 0L
        var total = -1L
        val flashMatch = flashUsedRe.find(clean)
        if (flashMatch != null) {
            val uVal = flashMatch.groupValues[1].toDoubleOrNull() ?: 0.0
            val tVal = flashMatch.groupValues[2].toLongOrNull() ?: -1L
            val isBytes = flashMatch.value.contains("bytes", ignoreCase = true)
            used = if (isBytes) uVal.toLong() else (uVal * 1024).toLong()
            total = if (tVal <= 0) -1L else if (isBytes) tVal else tVal * 1024L
        }
        val osLine = clean.lineSequence().firstOrNull { line ->
            line.contains("OS", ignoreCase = true) || line.contains("Iceman", ignoreCase = true) ||
                line.contains("v4.", ignoreCase = true)
        }
        val release = osLine?.let { Regex("""\bv?\d+\.\d+(?:\.\d+)?""").find(it)?.value }
        val lines = buildList {
            if (chipId != 0L) add("Chip ID" to "0x${chipId.toString(16).uppercase()}")
            if (used > 0L) {
                val usedKiB = "%.1f".format(used / 1024.0)
                add("Flash" to if (total > 0) "$usedKiB of ${total / 1024} KiB" else "$usedKiB KiB used")
            }
            add("Build" to clean.ifBlank { "No firmware details returned." })
        }
        return Report(
            kind = TestKind.FIRMWARE,
            device = device,
            summary = release?.let { "Firmware $it" } ?: "Firmware details",
            lines = lines,
            demo = demo
        )
    }

    fun parseAntenna(device: String, rawOutput: String, demo: Boolean): Report {
        val clean = AnsiParser.stripAnsi(rawOutput)
        fun mv(regex: Regex): Int =
            ((regex.find(clean)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: 0.0) * 1000.0).roundToInt()

        val lf125 = mv(volt125)
        val lf134 = mv(volt134)
        val hf = mv(voltHf)
        val optMatch = voltOpt.find(clean)
        val peak = ((optMatch?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: (maxOf(lf125, lf134) / 1000.0)) * 1000.0).roundToInt()
        val optKhz = optMatch?.groupValues?.getOrNull(2)?.toDoubleOrNull()
        val divider = if (optKhz != null && optKhz > 40.0) {
            ((12000.0 / optKhz) - 1.0).roundToInt().coerceIn(19, 255)
        } else if (peak > 0) 95 else 0

        // Approximate LF response curve around the measured resonance peak for display when raw sweep isn't printed.
        val curve = if (divider in 19..255 && peak > 0) {
            val maxSample = (peak / 512.0).coerceIn(1.0, 255.0)
            List(256) { d ->
                (2 + maxSample * exp(-((d - divider) / 13.0).pow(2))).roundToInt().coerceIn(0, 255)
            }
        } else emptyList()

        return Report.antenna(device, lf125, lf134, hf, peak, divider, curve, demo)
    }
}
