package dev.proxmark.pocket

import dev.proxmark.pocket.terminal.AnsiParser
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Parses live RRG/Iceman text output from `hw version`, `hw tune`, and `hw ping`
 * into structured diagnostic Reports so native sessions populate History cleanly.
 */
object ReportParser {
    // Real upstream `hw tune` formats (cmdhw.c:1183, 1186, 1192, 1272)
    private val upstream125 = Regex("""125(?:\.00)?\s*kHz\s*\.+\s*([0-9]+(?:\.[0-9]+)?)\s*V""", RegexOption.IGNORE_CASE)
    private val upstream134 = Regex("""134(?:\.\d+)?\s*kHz\s*\.+\s*([0-9]+(?:\.[0-9]+)?)\s*V""", RegexOption.IGNORE_CASE)
    private val upstreamOpt = Regex("""([0-9]+(?:\.[0-9]+)?)\s*kHz\s+optimal\s*\.+\s*([0-9]+(?:\.[0-9]+)?)\s*V""", RegexOption.IGNORE_CASE)
    private val upstreamHf = Regex("""13\.56\s*MHz\s*\.+\s*([0-9]+(?:\.[0-9]+)?)\s*V""", RegexOption.IGNORE_CASE)

    // Legacy / alternate summary formats
    private val legacy125 = Regex("""LF antenna:\s*([0-9]+(?:\.[0-9]+)?)\s*V\s*@\s*125""", RegexOption.IGNORE_CASE)
    private val legacy134 = Regex("""LF antenna:\s*([0-9]+(?:\.[0-9]+)?)\s*V\s*@\s*134""", RegexOption.IGNORE_CASE)
    private val legacyOpt = Regex("""LF optimal:\s*([0-9]+(?:\.[0-9]+)?)\s*V\s*@\s*([0-9]+(?:\.[0-9]+)?)\s*kHz""", RegexOption.IGNORE_CASE)
    private val legacyHf = Regex("""HF antenna:\s*([0-9]+(?:\.[0-9]+)?)\s*V\s*@\s*13\.56""", RegexOption.IGNORE_CASE)

    // Real upstream `hw version` chip/unique ID and flash formats (cmdhw.c:184, 442, 2210)
    private val uniqueIdRe = Regex("""(?:Processor\s+Unique\s+ID|Chip\s+ID)[^0-9a-fA-F]*0x([0-9a-fA-F]+)""", RegexOption.IGNORE_CASE)
    private val at91FlashRe = Regex("""Embedded\s+flash\s+memory\s+(\d+)K\s+bytes\s*\(\s*([0-9]+(?:\.[0-9]+)?)%\s*used\s*\)""", RegexOption.IGNORE_CASE)
    private val pm5FlashRe = Regex("""Nonvolatile\s+Program\s+Memory\s+Size:\s*(\d+)\s*KB,\s*Used:\s*(\d+)\s*bytes""", RegexOption.IGNORE_CASE)
    private val compactFlashRe = Regex("""([0-9]+(?:\.[0-9]+)?)\s*(?:bytes|KiB|KB)\s*/\s*([0-9]+)\s*(?:bytes|KiB|KB)""", RegexOption.IGNORE_CASE)

    private val armOsRe = Regex("""^\s*(?:\[[+=*!#]\]\s*)?OS\s*[.:]""", RegexOption.IGNORE_CASE)

    fun parseFirmware(device: String, rawOutput: String, demo: Boolean): Report {
        val clean = AnsiParser.stripAnsi(rawOutput).trim()
        val idHex = uniqueIdRe.find(clean)?.groupValues?.getOrNull(1)?.uppercase()

        var used = 0L
        var total = -1L
        val at91 = at91FlashRe.find(clean)
        val pm5 = pm5FlashRe.find(clean)
        val compact = compactFlashRe.find(clean)
        when {
            at91 != null -> {
                val totalKb = at91.groupValues[1].toLongOrNull() ?: 0L
                val pct = at91.groupValues[2].toDoubleOrNull() ?: 0.0
                if (totalKb > 0) {
                    total = totalKb * 1024L
                    used = (total * pct / 100.0).roundToLong()
                }
            }
            pm5 != null -> {
                val totalKb = pm5.groupValues[1].toLongOrNull() ?: 0L
                val usedBytes = pm5.groupValues[2].toLongOrNull() ?: 0L
                if (totalKb > 0) total = totalKb * 1024L
                used = usedBytes
            }
            compact != null -> {
                val uVal = compact.groupValues[1].toDoubleOrNull() ?: 0.0
                val tVal = compact.groupValues[2].toLongOrNull() ?: -1L
                val isBytes = compact.value.contains("bytes", ignoreCase = true)
                used = if (isBytes) uVal.toLong() else (uVal * 1024).toLong()
                total = if (tVal <= 0) -1L else if (isBytes) tVal else tVal * 1024L
            }
        }

        // the reader's own `OS:` line; the client prints its version above it
        val osLine = clean.lineSequence().firstOrNull { armOsRe.containsMatchIn(it) }
            ?: clean.lineSequence().firstOrNull { line ->
                line.contains("OS", ignoreCase = true) || line.contains("Iceman", ignoreCase = true) ||
                    line.contains("v4.", ignoreCase = true)
            }
        val release = osLine?.let { Regex("""\bv?\d+\.\d+(?:\.\d+)?""").find(it)?.value }
        val lines = buildList {
            if (!idHex.isNullOrBlank()) {
                val label = if (clean.contains("Processor Unique ID", ignoreCase = true)) "Unique ID" else "Chip ID"
                add(label to "0x$idHex")
            }
            if (used > 0L) {
                val usedKiB = "%.1f".format(java.util.Locale.US, used / 1024.0)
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
        fun mv(primary: Regex, fallback: Regex): Int {
            val v = primary.find(clean)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                ?: fallback.find(clean)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                ?: 0.0
            return (v * 1000.0).roundToInt()
        }

        val lf125 = mv(upstream125, legacy125)
        val lf134 = mv(upstream134, legacy134)
        val hf = mv(upstreamHf, legacyHf)

        val upOpt = upstreamOpt.find(clean)
        val legOpt = if (upOpt == null) legacyOpt.find(clean) else null
        val optKhz: Double? = upOpt?.groupValues?.getOrNull(1)?.toDoubleOrNull()
            ?: legOpt?.groupValues?.getOrNull(2)?.toDoubleOrNull()
        val optVolts: Double = upOpt?.groupValues?.getOrNull(2)?.toDoubleOrNull()
            ?: legOpt?.groupValues?.getOrNull(1)?.toDoubleOrNull()
            ?: (maxOf(lf125, lf134) / 1000.0)
        val peak = (optVolts * 1000.0).roundToInt()
        val divider = if (optKhz != null && optKhz > 40.0) {
            ((12000.0 / optKhz) - 1.0).roundToInt().coerceIn(19, 255)
        } else 0

        // Do NOT fabricate a synthetic Gaussian sweep curve: text-mode `hw tune` does not
        // print raw 256-point sweep samples, so pass emptyList() unless real samples exist.
        return Report.antenna(device, lf125, lf134, hf, peak, divider, emptyList(), demo)
    }
}
