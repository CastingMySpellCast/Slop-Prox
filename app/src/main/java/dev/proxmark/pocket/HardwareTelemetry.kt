package dev.proxmark.pocket

import dev.proxmark.pocket.terminal.AnsiParser
import dev.proxmark.pocket.tools.DeviceCapabilities
import dev.proxmark.pocket.tools.TagParser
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
    val hfMv: Int? = null,
    /** The client's own judgement in `hw tune`: ok, marginal or unusable. */
    val lfVerdict: String? = null,
    val hfVerdict: String? = null,
    /** The voltages of the last `hw tune`. A live tune reads with a card on the antenna, so it is no health check. */
    val lfTuneMv: Int? = null,
    val hfTuneMv: Int? = null
) {
    val lfGrade: AntennaGrade
        get() = grade(lfVerdict, lfTuneMv)

    val hfGrade: AntennaGrade
        get() = grade(hfVerdict, hfTuneMv)

    private fun grade(verdict: String?, mv: Int?): AntennaGrade = when {
        verdict == "marginal" || verdict == "unusable" -> AntennaGrade.WEAK
        verdict == "ok" -> if (mv != null && mv >= 16_000) AntennaGrade.STRONG else AntennaGrade.OK
        mv == null -> AntennaGrade.UNKNOWN
        mv >= 16_000 -> AntennaGrade.STRONG
        mv >= 7_000 -> AntennaGrade.OK
        else -> AntennaGrade.WEAK
    }
}

object HardwareTelemetryParser {
    private fun lowerCommand(command: String) = command.trim().lowercase()
    // `hw tune` formats of cmdhw.c
    private val upstreamLf125Re = Regex("""125(?:\.00)?\s*kHz\s*\.+\s*([0-9]+(?:\.[0-9]+)?)\s*V""", RegexOption.IGNORE_CASE)
    private val upstreamLf134Re = Regex("""134(?:\.\d+)?\s*kHz\s*\.+\s*([0-9]+(?:\.[0-9]+)?)\s*V""", RegexOption.IGNORE_CASE)
    // starts at the first digit of a number only, or a long run of digits takes minutes
    private val upstreamLfOptRe =
        Regex("""(?<!\d)([0-9]++(?:\.[0-9]++)?)\s*kHz\s+optimal\s*\.+\s*([0-9]+(?:\.[0-9]+)?)\s*V""", RegexOption.IGNORE_CASE)
    private val upstreamHfRe = Regex("""13\.56\s*MHz\s*\.+\s*([0-9]+(?:\.[0-9]+)?)\s*V""", RegexOption.IGNORE_CASE)

    // Upstream `hw version` / `hw status` fields (cmdhw.c:182, 252, 1938-1994, 2114-2145)
    // the firmware's own version: "  OS......... Iceman/master/v4.x-n-ghash 2026-01-01 ..."
    // `[ \t]` at the start of a line: `\s` runs on through blank lines, which takes seconds for thousands
    private val osRe = Regex("""^[ \t]*(?:\[[+=*!#]\]\s*)?OS\s*[.:]+\s*(\S+)""", setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE))
    private val mcuRe = Regex("""(?:uC:|MCU:)\s*([A-Za-z0-9/_-]+)""", RegexOption.IGNORE_CASE)
    // `hw status`: "[#] Current FPGA image" followed by "[#]   mode.................... X"
    private val fpgaRe = Regex(
        """(?:FPGA\s+mode\s*[.:]+|Current FPGA image[ \t\r]*\n[ \t]*(?:\[#]\s*)?mode\s*\.+)[ \t]*(\S.*)""",
        RegexOption.IGNORE_CASE
    )
    private val lfVerdictRe = Regex("""LF antenna\.{3,}\s*(ok|marginal|unusable)""", RegexOption.IGNORE_CASE)
    private val hfVerdictRe = Regex("""HF antenna \(\s*(ok|marginal|unusable)\s*\)""", RegexOption.IGNORE_CASE)
    private val pm5Re = Regex("""(?:Proxmark5|(?:Target|Firmware|Device)\s*[.:]+\s*PM5\b)""", RegexOption.IGNORE_CASE)
    private val rdv4Re = Regex("""(?:Proxmark3\s+RDV4|(?:Target|Firmware|Device)\s*[.:]+\s*RDV4\b)""", RegexOption.IGNORE_CASE)
    // not the bare word PM3GENERIC: `hw tune` names it in a warning about an RDV4
    private val genericRe = Regex("""(?:PM3\s*Easy|(?:Target|Firmware|Device)\s*[.:]+\s*(?:PM3\s*)?GENERIC\b)""", RegexOption.IGNORE_CASE)

    // Explicit present vs absent checks so PM3 Easy ("External flash... absent") never shows RDV4 badges.
    private val extFlashStateRe = Regex(
        """(?:External\s+flash(?:\s+memory)?|Flash\s+Memory)(?:\s*[.:]+\s*|\s+)(present|detected|absent|not\s+present)""",
        RegexOption.IGNORE_CASE
    )
    private val smartcardStateRe = Regex(
        """Smartcard(?:\s+reader|\s+module)?(?:\s*[.:]+\s*|\s+)(present|detected|absent|not\s+present)""",
        RegexOption.IGNORE_CASE
    )
    private val btAddonRe = Regex("""(?:Blue\s*Shark|FPC\s+USART\s+for\s+BT\s+add-?on\s*[.:]+\s*present|Communicating\s+with\s+PM3\s+over\s+FPC\s+UART|BT\s+add-?on\s*[.:]+\s*present)""", RegexOption.IGNORE_CASE)

    fun ingest(current: ProxmarkHardwareTelemetry, rawOutput: String, command: String = ""): ProxmarkHardwareTelemetry {
        val text = TagParser.boundLines(AnsiParser.stripAnsi(rawOutput))
        if (text.isBlank()) return current

        var next = current

        // Board detection: only what describes the device, help and card data name other boards
        val source = lowerCommand(command)
        if (source.isEmpty() || source == "connect" || source.startsWith("hw ")) {
            when {
                pm5Re.containsMatchIn(text) -> next = next.copy(boardLabel = "Proxmark5", isPm5 = true)
                rdv4Re.containsMatchIn(text) -> next = next.copy(boardLabel = "Proxmark3 RDV4")
                genericRe.containsMatchIn(text) -> next = next.copy(boardLabel = "Proxmark3 Easy / Generic")
            }
        }

        extFlashStateRe.find(text)?.groupValues?.getOrNull(1)?.lowercase()?.let { state ->
            next = next.copy(hasFlash = state == "present" || state == "detected")
        }
        smartcardStateRe.find(text)?.groupValues?.getOrNull(1)?.lowercase()?.let { state ->
            next = next.copy(hasSmartcard = state == "present" || state == "detected")
        }
        // `hw status` reports the add-ons in sections of firmware lines instead
        if (lowerCommand(command).startsWith("hw status")) {
            val caps = TagParser.parseCapabilities(
                DeviceCapabilities(hasRdv4Flash = next.hasFlash, hasRdv4Smartcard = next.hasSmartcard),
                lowerCommand(command), text
            )
            if (caps != null) next = next.copy(hasFlash = caps.hasRdv4Flash, hasSmartcard = caps.hasRdv4Smartcard)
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
        lfVerdictRe.find(text)?.let { next = next.copy(lfVerdict = it.groupValues[1].lowercase()) }
        hfVerdictRe.find(text)?.let { next = next.copy(hfVerdict = it.groupValues[1].lowercase()) }

        // `hw tune`: "125.00 kHz ........... 29.85 V"
        fun millivolts(re: Regex): Int? =
            re.find(text)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { (it * 1000.0).roundToInt() }
        millivolts(upstreamLf125Re)?.let { next = next.copy(lf125Mv = it, lfTuneMv = it) }
        millivolts(upstreamLf134Re)?.let { next = next.copy(lf134Mv = it) }
        millivolts(upstreamHfRe)?.let { next = next.copy(hfMv = it, hfTuneMv = it) }
        upstreamLfOptRe.find(text)?.let { m ->
            next = next.copy(lfOptimalKhz = "${m.groupValues[2]} V @ ${m.groupValues[1]} kHz")
        }

        // The last reading of a live `lf tune` / `hf tune` also goes into the meters
        val live = if (TuneStreamParser.isLiveTune(command)) TuneStreamParser.extractReadings(rawOutput).lastOrNull() else null
        if (live != null) {
            next = if (lowerCommand(command).startsWith("hf")) next.copy(hfMv = live.mv)
            else next.copy(lf125Mv = live.mv)
        }

        return next
    }
}
