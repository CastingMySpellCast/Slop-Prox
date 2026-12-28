package dev.proxmark.pocket

import dev.proxmark.pocket.terminal.AnsiParser
import kotlin.math.roundToInt

enum class AntennaGrade(val label: String) {
    STRONG("Strong"),
    OK("Usable"),
    WEAK("Weak / Detuned"),
    UNKNOWN("Untested")
}

/**
 * Live hardware telemetry parsed automatically from connected Proxmark handshake,
 * `hw status`, `hw version`, `hw tune`, `lf tune`, `hf tune`, and `pm5 bwm info` output.
 */
data class ProxmarkHardwareTelemetry(
    val boardLabel: String = "Proxmark3",
    val mcuLabel: String? = null,
    val osVersion: String? = null,
    val fpgaMode: String? = null,
    val hasFlash: Boolean = false,
    val hasSmartcard: Boolean = false,
    val hasBtAddon: Boolean = false,
    val isPm5: Boolean = false,
    val lf125Mv: Int? = null,
    val lf134Mv: Int? = null,
    val lfOptimalKhz: String? = null,
    val hfMv: Int? = null
) {
    val lfGrade: AntennaGrade
        get() = gradeVoltage(lf125Mv)

    val hfGrade: AntennaGrade
        get() = gradeVoltage(hfMv)

    private fun gradeVoltage(mv: Int?): AntennaGrade = when {
        mv == null -> AntennaGrade.UNKNOWN
        mv >= 16_000 -> AntennaGrade.STRONG
        mv >= 7_000 -> AntennaGrade.OK
        else -> AntennaGrade.WEAK
    }
}

object HardwareTelemetryParser {
    // Real upstream `hw tune` formats (cmdhw.c:1183, 1186, 1192, 1272)
    private val upstreamLf125Re = Regex("""125(?:\.00)?\s*kHz\s*\.+\s*([0-9]+(?:\.[0-9]+)?)\s*V""", RegexOption.IGNORE_CASE)
    private val upstreamLf134Re = Regex("""134(?:\.\d+)?\s*kHz\s*\.+\s*([0-9]+(?:\.[0-9]+)?)\s*V""", RegexOption.IGNORE_CASE)
    private val upstreamLfOptRe = Regex("""([0-9]+(?:\.[0-9]+)?)\s*kHz\s+optimal\s*\.+\s*([0-9]+(?:\.[0-9]+)?)\s*V""", RegexOption.IGNORE_CASE)
    private val upstreamHfRe = Regex("""13\.56\s*MHz\s*\.+\s*([0-9]+(?:\.[0-9]+)?)\s*V""", RegexOption.IGNORE_CASE)

    // Legacy & alternate summary formats
    private val legacyLf125Re = Regex("""(?:LF antenna:|LF)\s*(\d+(?:\.\d+)?)\s*V\s*(?:at|[-@])\s*125""", RegexOption.IGNORE_CASE)
    private val lf125MvRe = Regex("""125(?:\.00)?\s*kHz[^0-9\n]*?(\d{3,5})\s*mV""", RegexOption.IGNORE_CASE)
    private val legacyLf134Re = Regex("""(?:LF antenna:|LF)\s*(\d+(?:\.\d+)?)\s*V\s*(?:at|[-@])\s*134""", RegexOption.IGNORE_CASE)
    private val lf134MvRe = Regex("""134(?:\.\d+)?\s*kHz[^0-9\n]*?(\d{3,5})\s*mV""", RegexOption.IGNORE_CASE)
    private val legacyLfOptRe = Regex("""LF optimal:\s*(\d+(?:\.\d+)?)\s*V\s*(?:at|[-@])\s*([0-9.]+\s*kHz)""", RegexOption.IGNORE_CASE)
    private val legacyHfVoltRe = Regex("""(?:HF antenna:|HF)\s*(\d+(?:\.\d+)?)\s*V\s*(?:at|[-@])\s*13\.56""", RegexOption.IGNORE_CASE)
    private val hfMvRe = Regex("""13\.56\s*MHz[^0-9\n]*?(\d{3,5})\s*mV""", RegexOption.IGNORE_CASE)

    // Live `lf tune` / `hf tune` readings (`#  29120 mV /  29 V`)
    private val liveTuneMvRe = Regex("""(\d{3,5})\s*mV""", RegexOption.IGNORE_CASE)

    // Upstream `hw version` / `hw status` fields (cmdhw.c:182, 252, 1938-1994, 2114-2145)
    private val osRe = Regex("""^\s*(?:\[[+=*!]\]\s*)?OS\s*[.:]+\s*(.+)$""", setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE))
    private val mcuRe = Regex("""(?:uC:|MCU:)\s*([A-Za-z0-9/_-]+)""", RegexOption.IGNORE_CASE)
    private val fpgaRe = Regex("""FPGA\s+mode\s*[.:]+\s*(.+)""", RegexOption.IGNORE_CASE)
    private val pm5Re = Regex("""(?:Proxmark5|(?:Target|Firmware|Device)\s*[.:]+\s*PM5\b)""", RegexOption.IGNORE_CASE)
    private val rdv4Re = Regex("""(?:Proxmark3\s+RDV4|(?:Target|Firmware|Device)\s*[.:]+\s*RDV4\b)""", RegexOption.IGNORE_CASE)
    private val genericRe = Regex("""(?:PM3\s*Easy|PM3GENERIC|(?:Target|Firmware|Device)\s*[.:]+\s*(?:PM3GENERIC|GENERIC)\b)""", RegexOption.IGNORE_CASE)

    // Explicit present vs absent checks so PM3 Easy ("External flash... absent") never shows RDV4 badges.
    private val extFlashStateRe = Regex(
        """(?:External\s+flash(?:\s+memory)?|Flash\s+Memory)(?:\s*[.:]+\s*|\s+)(present|detected|absent|not\s+present)""",
        RegexOption.IGNORE_CASE
    )
    private val smartcardStateRe = Regex(
        """Smartcard(?:\s+reader|\s+module)?(?:\s*[.:]+\s*|\s+)(present|detected|absent|not\s+present)""",
        RegexOption.IGNORE_CASE
    )
    private val btAddonRe = Regex("""(?:Blue\s*Shark|FPC\s+USART\s+.*(?:enabled|present)|Communicating\s+with\s+PM3\s+over\s+FPC\s+UART|BT\s+add-?on\s*[.:]+\s*present)""", RegexOption.IGNORE_CASE)

    fun ingest(current: ProxmarkHardwareTelemetry, rawOutput: String, command: String = ""): ProxmarkHardwareTelemetry {
        val text = AnsiParser.stripAnsi(rawOutput)
        if (text.isBlank()) return current

        var next = current

        // Board detection (precise patterns so random hex/help text never mislabels board)
        when {
            pm5Re.containsMatchIn(text) -> next = next.copy(boardLabel = "Proxmark5", isPm5 = true)
            rdv4Re.containsMatchIn(text) -> next = next.copy(boardLabel = "Proxmark3 RDV4")
            genericRe.containsMatchIn(text) -> next = next.copy(boardLabel = "Proxmark3 Easy / Generic")
        }

        extFlashStateRe.find(text)?.groupValues?.getOrNull(1)?.lowercase()?.let { state ->
            next = next.copy(hasFlash = state == "present" || state == "detected")
        }
        smartcardStateRe.find(text)?.groupValues?.getOrNull(1)?.lowercase()?.let { state ->
            next = next.copy(hasSmartcard = state == "present" || state == "detected")
        }
        if (btAddonRe.containsMatchIn(text)) {
            next = next.copy(hasBtAddon = true)
        }

        osRe.find(text)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let {
            next = next.copy(osVersion = it.take(44))
        }
        mcuRe.find(text)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let {
            next = next.copy(mcuLabel = it)
        }
        fpgaRe.find(text)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let {
            next = next.copy(fpgaMode = it.take(36))
        }

        // Antenna voltages: upstream `hw tune` (`125.00 kHz ... 29.85 V`), legacy, and mV formats
        val lf125Mv = upstreamLf125Re.find(text)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { (it * 1000.0).roundToInt() }
            ?: legacyLf125Re.find(text)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { (it * 1000.0).roundToInt() }
            ?: lf125MvRe.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (lf125Mv != null) {
            next = next.copy(lf125Mv = lf125Mv)
        }

        val lf134Mv = upstreamLf134Re.find(text)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { (it * 1000.0).roundToInt() }
            ?: legacyLf134Re.find(text)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { (it * 1000.0).roundToInt() }
            ?: lf134MvRe.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (lf134Mv != null) {
            next = next.copy(lf134Mv = lf134Mv)
        }

        upstreamLfOptRe.find(text)?.let { m ->
            val khz = m.groupValues[1]
            val v = m.groupValues[2]
            next = next.copy(lfOptimalKhz = "$v V @ $khz kHz")
        } ?: legacyLfOptRe.find(text)?.let { m ->
            val v = m.groupValues[1]
            val khz = m.groupValues[2]
            next = next.copy(lfOptimalKhz = "$v V @ $khz")
        }

        val hfMv = upstreamHfRe.find(text)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { (it * 1000.0).roundToInt() }
            ?: legacyHfVoltRe.find(text)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { (it * 1000.0).roundToInt() }
            ?: hfMvRe.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (hfMv != null) {
            next = next.copy(hfMv = hfMv)
        }

        // Also capture live `lf tune` / `hf tune` stream final mV reading into the meters.
        // The client redraws the reading after `\r` and erases it when it stops, which stripAnsi
        // follows like a terminal would, so look at every redraw.
        val redraws = AnsiParser.stripAnsi(rawOutput.replace('\r', '\n'))
        val lowerCmd = command.trim().lowercase()
        if (lowerCmd.startsWith("lf tune") && lf125Mv == null) {
            liveTuneMvRe.findAll(redraws).lastOrNull()?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { mv ->
                next = next.copy(lf125Mv = mv)
            }
        } else if (lowerCmd.startsWith("hf tune") && hfMv == null) {
            liveTuneMvRe.findAll(redraws).lastOrNull()?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { mv ->
                next = next.copy(hfMv = mv)
            }
        }

        return next
    }
}
