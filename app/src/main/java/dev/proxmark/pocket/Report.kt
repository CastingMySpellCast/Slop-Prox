package dev.proxmark.pocket

import android.content.SharedPreferences
import dev.proxmark.pocket.diagnostics.Diagnostics
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

enum class TestKind(val command: String, val title: String, val summary: String, val icon: Int, val action: String, val hint: String) {
    LINK("hw ping", "Connection test", "Check reader response time", R.drawable.ic_equalizer, "Test connection",
        "Send five short pings to the reader and measure the round-trip time."),
    ANTENNA("hw tune", "Antenna test", "Measure LF and HF voltage", R.drawable.ic_sensors, "Test antennas",
        "Move cards, tags and metal away from both antennas. This test briefly powers the LF and HF coils."),
    FIRMWARE("hw version", "Firmware info", "View version and memory usage", R.drawable.ic_memory, "Read firmware info",
        "Read the installed firmware version, chip type and flash usage. This won’t update your device.")
}

/** Voltage ratings from the RRG client's `hw tune`, in millivolts. */
enum class Rating(val label: String) {
    OK("OK"), MARGINAL("Marginal"), UNUSABLE("Unusable");

    companion object {
        fun lf(peakMv: Int) = of(peakMv, 2_000, 10_000)
        fun hf(mv: Int) = of(mv, 3_000, 5_000)

        private fun of(mv: Int, unusableBelow: Int, marginalBelow: Int) = when {
            mv < unusableBelow -> UNUSABLE
            mv < marginalBelow -> MARGINAL
            else -> OK
        }
    }
}

data class Report(
    val kind: TestKind,
    val device: String,
    val summary: String,
    val lines: List<Pair<String, String>>,
    val samples: List<Int> = emptyList(),
    val timestamp: Long = System.currentTimeMillis(),
    val demo: Boolean = false
) {
    /** True when an antenna rated below OK. Reports saved before ratings existed return false. */
    val lowVoltage get() = kind == TestKind.ANTENNA && lines.any { (key, value) ->
        key.endsWith("rating") && value != Rating.OK.label
    }

    fun date(): String = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        .format(Date(timestamp))

    fun shareText(): String = buildString {
        if (demo) appendLine("Demo • Sample data")
        appendLine("Proxmark Pocket • " + kind.command)
        appendLine(device + " • " + date())
        appendLine(summary)
        lines.forEach { (key, value) -> appendLine(key + "  " + value) }
        if (kind == TestKind.LINK) appendLine("Pings (ms)  " + samples.joinToString())
    }.trimEnd()

    companion object {
        fun link(device: String, pings: List<Int>, demo: Boolean): Report {
            val mean = pings.average().roundToInt()
            return Report(TestKind.LINK, device, "$mean ms average", listOf(
                "Fastest" to "${pings.min()} ms",
                "Slowest" to "${pings.max()} ms",
                "Replies" to "${pings.size} of ${pings.size}"
            ), pings, demo = demo)
        }

        fun firmware(device: String, version: String, chip: Long, used: Long, total: Long, demo: Boolean): Report {
            val usedKiB = fmt("%.1f", used / 1024.0)
            val flash = if (total > 0) "$usedKiB of ${total / 1024} KiB" else "$usedKiB KiB used"
            // Bootrom, compiler and FPGA versions can all differ from the installed OS.
            val os = version.lineSequence().find { it.trimStart().startsWith("os", ignoreCase = true) }
            val release = os?.let { Regex("""\bv?\d+\.\d+(?:\.\d+)?""").find(it)?.value }
            return Report(TestKind.FIRMWARE, device, release?.let { "Firmware $it" } ?: "Firmware details",
                listOf("Chip ID" to "0x" + chip.toString(16).uppercase().padStart(8, '0'), "Flash" to flash,
                    "Build" to version),
                demo = demo)
        }

        fun antenna(device: String, data: Diagnostics.Antenna): Report =
            antenna(device, data.lf125Mv, data.lf134Mv, data.hfMv, data.peakMv, data.peakDivider,
                data.curve.toList(), false)

        fun antenna(device: String, lf125: Int, lf134: Int, hf: Int, peak: Int, divider: Int,
                    curve: List<Int>, demo: Boolean): Report {
            val frequency = if (divider in 19..255) fmt("%.1f kHz", 12000.0 / (divider + 1)) else "No peak"
            fun volts(mv: Int) = fmt("%.2f V", mv / 1000.0)
            return Report(TestKind.ANTENNA, device, "LF ${volts(peak)} · HF ${volts(hf)}", listOf(
                "LF at 125 kHz" to volts(lf125),
                "LF at 134 kHz" to volts(lf134),
                "LF peak" to volts(peak),
                "Resonance" to frequency,
                "LF rating" to Rating.lf(peak).label,
                "HF at 13.56 MHz" to volts(hf),
                "HF rating" to Rating.hf(hf).label
            ), curve, demo = demo)
        }

        private fun fmt(format: String, value: Double) = String.format(Locale.US, format, value)
    }
}

/** What the confirmation says before [History] is cleared. */
fun clearHistoryWarning(count: Int, unreadable: Int): String {
    val removed = "This permanently removes $count diagnostic ${if (count == 1) "report" else "reports"}."
    return when (unreadable) {
        0 -> removed
        1 -> "$removed 1 stored entry that can’t be read is kept."
        else -> "$removed $unreadable stored entries that can’t be read are kept."
    }
}

/**
 * A small private history. Never store Bluetooth addresses or demo readings here.
 *
 * Every entry is read on its own. One that cannot be read (damaged, or written by another version)
 * is hidden, and every save writes it back untouched: clearing and the limit only apply to reports
 * the app can show. A stored value that cannot be kept that way is copied to a recovery key before
 * it is replaced.
 */
class History(private val prefs: SharedPreferences) {
    fun load(): List<Report> = read().reports

    /** How many stored entries [load] leaves out. */
    fun unreadableCount(): Int = read().unreadable.size

    fun save(reports: List<Report>) {
        val stored = read()
        val data = JSONArray()
        reports.filterNot { it.demo }.take(LIMIT).forEach { report ->
            data.put(JSONObject().apply {
                put("kind", report.kind.name)
                put("device", report.device)
                put("time", report.timestamp)
                put("summary", report.summary)
                put("lines", JSONArray(report.lines.map { listOf(it.first, it.second) }))
                put("samples", JSONArray(report.samples))
            })
        }
        stored.unreadable.forEach { data.put(it) }
        val edit = prefs.edit()
        stored.damaged?.let { original ->
            var slot = 0
            while (prefs.contains(RECOVERY + slot) && prefs.getString(RECOVERY + slot, null) != original) slot++
            edit.putString(RECOVERY + slot, original)
        }
        edit.putString(KEY, data.toString()).apply()
    }

    private class Stored(
        val reports: List<Report> = emptyList(),
        val unreadable: List<Any> = emptyList(),
        /** The whole stored value, when saving could not carry all of it over. */
        val damaged: String? = null
    )

    private fun read(): Stored {
        val value = prefs.all[KEY] ?: return Stored()
        val original = value.toString()
        val array = (value as? String)?.let { runCatching { JSONArray(it) }.getOrNull() }
            ?: return Stored(damaged = original)
        val reports = mutableListOf<Report>()
        val unreadable = mutableListOf<Any>()
        var damaged: String? = null
        for (index in 0 until array.length()) {
            val entry = array.get(index)
            val report = runCatching { parse(entry as JSONObject) }.getOrNull()
            when {
                report != null -> reports += report
                // org.json reads a number such as 1e999 but cannot write it, and would write nothing at all
                JSONArray().put(entry).toString() as String? == null -> damaged = original
                else -> unreadable += entry
            }
        }
        return Stored(reports, unreadable, damaged)
    }

    private fun parse(entry: JSONObject): Report {
        val lines = entry.getJSONArray("lines")
        val samples = entry.getJSONArray("samples")
        return Report(TestKind.valueOf(entry.getString("kind")), entry.getString("device"),
            entry.getString("summary"),
            List(lines.length()) { lines.getJSONArray(it).run { getString(0) to getString(1) } },
            List(samples.length()) { samples.getInt(it) }, entry.getLong("time"))
    }

    companion object {
        const val LIMIT = 40
        private const val KEY = "reports"
        private const val RECOVERY = "reports_recovery_"
    }
}
