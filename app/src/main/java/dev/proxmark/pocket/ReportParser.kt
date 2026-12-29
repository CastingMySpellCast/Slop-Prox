package dev.proxmark.pocket

import dev.proxmark.pocket.terminal.AnsiParser
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Parses live RRG/Iceman text output from `hw version`, `hw tune`, and `hw ping`
 * into structured diagnostic Reports so native sessions populate History cleanly.
 */
object ReportParser {
    // `hw tune` formats of cmdhw.c
    private val upstream125 = Regex("""125(?:\.00)?\s*kHz\s*\.+\s*([0-9]+(?:\.[0-9]+)?)\s*V""", RegexOption.IGNORE_CASE)
    private val upstream134 = Regex("""134(?:\.\d+)?\s*kHz\s*\.+\s*([0-9]+(?:\.[0-9]+)?)\s*V""", RegexOption.IGNORE_CASE)
    private val upstreamOpt = Regex("""([0-9]+(?:\.[0-9]+)?)\s*kHz\s+optimal\s*\.+\s*([0-9]+(?:\.[0-9]+)?)\s*V""", RegexOption.IGNORE_CASE)
    private val upstreamHf = Regex("""13\.56\s*MHz\s*\.+\s*([0-9]+(?:\.[0-9]+)?)\s*V""", RegexOption.IGNORE_CASE)

    // Real upstream `hw version` chip/unique ID and flash formats (cmdhw.c:184, 442, 2210)
    private val uniqueIdRe = Regex("""(?:Processor\s+Unique\s+ID|Chip\s+ID)[^0-9a-fA-F]*0x([0-9a-fA-F]+)""", RegexOption.IGNORE_CASE)
    private val at91FlashRe = Regex("""Embedded\s+flash\s+memory\s+(\d+)K\s+bytes\s*\(\s*([0-9]+(?:\.[0-9]+)?)%\s*used\s*\)""", RegexOption.IGNORE_CASE)
    private val pm5FlashRe = Regex("""Nonvolatile\s+Program\s+Memory\s+Size:\s*(\d+)\s*KB,\s*Used:\s*(\d+)\s*bytes""", RegexOption.IGNORE_CASE)
    // the device's versions; the "[ Client ]" block above them is the app's own build
    private val osRe = Regex("""^\s*(?:\[[+=*!#]\]\s*)?OS\s*[.:]*\s+(\S.*)$""", RegexOption.MULTILINE)
    private val bootromRe = Regex("""^\s*Bootrom\s*[.:]+\s*(\S+)""", RegexOption.MULTILINE)
    private val releaseRe = Regex("""\bv?\d+\.\d+(?:-\d+)?""")
    private val modelRe = Regex("""^\s*(?:Firmware|Target)\.{2,}\s*(\S.*?)\s*$""", RegexOption.MULTILINE)
    private val lfVerdictRe = Regex("""LF antenna\.{3,}\s*(ok|marginal|unusable)""")
    private val hfVerdictRe = Regex("""HF antenna \(\s*(ok|marginal|unusable)\s*\)""")

    private val compactFlashRe = Regex("""([0-9]+(?:\.[0-9]+)?)\s*(?:bytes|KiB|KB)\s*/\s*([0-9]+)\s*(?:bytes|KiB|KB)""", RegexOption.IGNORE_CASE)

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

        val osLine = osRe.find(clean)?.groupValues?.get(1)
        val os = osLine?.substringBefore(' ')
        val release = osLine?.let { releaseRe.find(it)?.value ?: os }
        val lines = buildList {
            if (!idHex.isNullOrBlank()) {
                val label = if (clean.contains("Processor Unique ID", ignoreCase = true)) "Unique ID" else "Chip ID"
                add(label to "0x$idHex")
            }
            if (used > 0L) {
                val usedKiB = "%.1f".format(java.util.Locale.US, used / 1024.0)
                add("Flash" to if (total > 0) "$usedKiB of ${total / 1024} KiB" else "$usedKiB KiB used")
            }
            modelRe.find(clean)?.let { add("Model" to it.groupValues[1]) }
            if (os != null) add("Firmware" to os)
            bootromRe.find(clean)?.let { add("Bootrom" to it.groupValues[1]) }
            if (clean.contains("ARM firmware does not match")) {
                add("Warning" to "The firmware does not match this app's client. Flash the bundled firmware.")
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

    /** Round trip that `hw ping` measured, rounded up to whole milliseconds. */
    fun pingMillis(rawOutput: String): Int? =
        Regex("""Ping response received in ([0-9]+(?:\.[0-9]+)?) ms""").find(AnsiParser.stripAnsi(rawOutput))
            ?.groupValues?.get(1)?.toDoubleOrNull()?.let { ceil(it).toInt().coerceAtLeast(1) }

    private fun verdictText(verdict: String) = if (verdict == "ok") verdict
    else "$verdict: take tags off the antenna, move away from metal and test again"

    /** Whether [rawOutput] holds a result of `hw tune` at all: a verdict or a voltage. */
    fun hasAntennaReading(rawOutput: String): Boolean {
        val clean = AnsiParser.stripAnsi(rawOutput)
        return listOf(lfVerdictRe, hfVerdictRe, upstream125, upstream134, upstreamHf, upstreamOpt)
            .any { it.containsMatchIn(clean) }
    }

    fun parseAntenna(device: String, rawOutput: String, demo: Boolean): Report {
        val clean = AnsiParser.stripAnsi(rawOutput)
        fun mv(re: Regex): Int =
            ((re.find(clean)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: 0.0) * 1000.0).roundToInt()

        val lf125 = mv(upstream125)
        val lf134 = mv(upstream134)
        val hf = mv(upstreamHf)

        val optimal = upstreamOpt.find(clean)
        val optKhz: Double? = optimal?.groupValues?.getOrNull(1)?.toDoubleOrNull()
        val peak = optimal?.groupValues?.getOrNull(2)?.toDoubleOrNull()?.let { (it * 1000.0).roundToInt() }
            ?: maxOf(lf125, lf134)
        val divider = if (optKhz != null && optKhz > 40.0) {
            ((12000.0 / optKhz) - 1.0).roundToInt().coerceIn(19, 255)
        } else 0

        // Do NOT fabricate a synthetic Gaussian sweep curve: text-mode `hw tune` does not
        // print raw 256-point sweep samples, so pass emptyList() unless real samples exist.
        val report = Report.antenna(device, lf125, lf134, hf, peak, divider, emptyList(), demo)
        val verdicts = listOfNotNull(
            lfVerdictRe.find(clean)?.let { "LF antenna" to verdictText(it.groupValues[1]) },
            hfVerdictRe.find(clean)?.let { "HF antenna" to verdictText(it.groupValues[1]) }
        )
        return report.copy(lines = report.lines + verdicts)
    }
}
