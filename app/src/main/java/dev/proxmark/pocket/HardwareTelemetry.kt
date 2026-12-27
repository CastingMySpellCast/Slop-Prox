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
 * Live hardware telemetry parsed automatically from connected Proxmark `hw status`,
 * `hw version`, `hw tune`, `lf tune`, `hf tune`, and `pm5 bwm info` output.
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
    private val lf125Re = Regex("""(?:LF antenna:|LF)\s*(\d+\.\d+)\s*V\s*(?:at|[-@])\s*125""", RegexOption.IGNORE_CASE)
    private val lf125MvRe = Regex("""125\.00\s*kHz[^0-9]*?(\d{3,5})\s*mV""", RegexOption.IGNORE_CASE)
    private val lf134Re = Regex("""(?:LF antenna:|LF)\s*(\d+\.\d+)\s*V\s*(?:at|[-@])\s*134""", RegexOption.IGNORE_CASE)
    private val lf134MvRe = Regex("""134\.20\s*kHz[^0-9]*?(\d{3,5})\s*mV""", RegexOption.IGNORE_CASE)
    private val lfOptRe = Regex("""LF optimal:\s*(\d+\.\d+)\s*V\s*(?:at|[-@])\s*([0-9.]+\s*kHz)""", RegexOption.IGNORE_CASE)
    private val hfVoltRe = Regex("""(?:HF antenna:|HF)\s*(\d+\.\d+)\s*V\s*(?:at|[-@])\s*13\.56""", RegexOption.IGNORE_CASE)
    private val hfMvRe = Regex("""13\.56\s*MHz[^0-9]*?(\d{3,5})\s*mV""", RegexOption.IGNORE_CASE)
    private val osRe = Regex("""OS\.+\s*(.+)""")
    private val mcuRe = Regex("""(?:uC:|MCU:)\s*([A-Za-z0-9/_-]+)""", RegexOption.IGNORE_CASE)
    private val fpgaRe = Regex("""FPGA mode\.+\s*(.+)""", RegexOption.IGNORE_CASE)

    fun ingest(current: ProxmarkHardwareTelemetry, rawOutput: String): ProxmarkHardwareTelemetry {
        val text = AnsiParser.stripAnsi(rawOutput)
        if (text.isBlank()) return current

        var next = current
        val lower = text.lowercase()

        // Board detection
        when {
            lower.contains("proxmark5") || lower.contains("pm5") -> next = next.copy(boardLabel = "Proxmark5", isPm5 = true)
            lower.contains("rdv4") -> next = next.copy(boardLabel = "Proxmark3 RDV4")
            lower.contains("pm3 easy") || lower.contains("generic") -> next = next.copy(boardLabel = "Proxmark3 Easy / Generic")
        }

        if (lower.contains("external flash") || lower.contains("spiffs") || lower.contains("flash memory")) {
            next = next.copy(hasFlash = true)
        }
        if (lower.contains("smartcard module") || lower.contains("iso 7816")) {
            next = next.copy(hasSmartcard = true)
        }
        if (lower.contains("blueshark") || lower.contains("bt add-on") || lower.contains("fpc usart")) {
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

        // Antenna voltages
        lf125Re.find(text)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { v ->
            next = next.copy(lf125Mv = (v * 1000.0).roundToInt())
        } ?: lf125MvRe.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { mv ->
            next = next.copy(lf125Mv = mv)
        }

        lf134Re.find(text)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { v ->
            next = next.copy(lf134Mv = (v * 1000.0).roundToInt())
        } ?: lf134MvRe.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { mv ->
            next = next.copy(lf134Mv = mv)
        }

        lfOptRe.find(text)?.let { m ->
            val v = m.groupValues[1]
            val khz = m.groupValues[2]
            next = next.copy(lfOptimalKhz = "$v V @ $khz")
        }

        hfVoltRe.find(text)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { v ->
            next = next.copy(hfMv = (v * 1000.0).roundToInt())
        } ?: hfMvRe.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { mv ->
            next = next.copy(hfMv = mv)
        }

        return next
    }
}
