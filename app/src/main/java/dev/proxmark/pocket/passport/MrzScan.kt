package dev.proxmark.pocket.passport

/*
 * The accept rule of tools/ePassport/epassport/ocr/mrz_ocr.py for text that OCR
 * read from a photo: a read counts only when every check digit validates.
 */

internal object MrzText {
    private val WIDTHS = intArrayOf(44, 36, 30)
    private const val SLACK = 12

    /** Positions that only hold digits ('n') or letters ('a'): line, start, end. */
    private val FIELDS = mapOf(
        "TD3" to "0a0-2 0a2-5 1n9-10 1a10-13 1n13-19 1n19-20 1a20-21 1n21-27 1n27-28 1n42-43 1n43-44",
        "TD2" to "0a0-2 0a2-5 1n9-10 1a10-13 1n13-19 1n19-20 1a20-21 1n21-27 1n27-28 1n35-36",
        "TD1" to "0a0-2 0a2-5 0n14-15 1n0-6 1n6-7 1a7-8 1n8-14 1n14-15 1a15-18 1n29-30 2a0-30"
    )
    private val TO_DIGIT = "OQDUILTZASGBR".zip("0000111245688").toMap()
    private val TO_LETTER = "0124568".zip("OIZASGB").toMap()

    /** Repairs what OCR confuses, by field: a date never holds an O, a country never a 0. */
    fun coerce(lines: List<String>): List<String> {
        val spec = FIELDS[Mrz.kindOf(lines) ?: return lines] ?: return lines
        val out = lines.map { it.toCharArray() }
        for (field in spec.split(' ')) {
            val line = field[0] - '0'
            val table = if (field[1] == 'n') TO_DIGIT else TO_LETTER
            val (start, end) = field.substring(2).split('-').map { it.toInt() }
            for (i in start until end) out[line][i] = table[out[line][i]] ?: out[line][i]
        }
        return out.map { String(it) }
    }

    private fun looksLikeLine2(line: String) = line.length >= 28 &&
        line.substring(13, 19).all { it.isDigit() } && line.substring(21, 27).all { it.isDigit() }

    /** Pads or trims a line to [width] with trailing fillers only, never a line that ends in a check digit. */
    private fun fit(line: String, width: Int): String? {
        if (line.length == width) return line
        if (kotlin.math.abs(line.length - width) > SLACK) return null
        if (line.length < width) {
            return if (!line.endsWith(FILLER) || looksLikeLine2(line)) null else line.padEnd(width, FILLER)
        }
        return if (line.substring(width).any { it != FILLER }) null else line.substring(0, width)
    }

    private class Found(val mrz: Mrz, val line2Only: Boolean)

    /** [mrz] validated by all its check digits; [line2Only] when only that line was legible. */
    class Result(val mrz: Mrz?, val line2Only: Boolean, val reason: String) {
        override fun toString() = "MrzText.Result"
    }

    fun read(raw: String): Result {
        val cleaned = raw.lines().map(Mrz::cleanLine).filter { it.isNotEmpty() }
        val buckets = WIDTHS.associateWith { width -> cleaned.mapNotNull { fit(it, width) }.distinct() }
        var failed: Mrz? = null
        fun check(lines: List<String>, line2Only: Boolean): Found? {
            for (attempt in listOf(coerce(lines), lines)) {
                val mrz = Mrz.parse(attempt) ?: continue
                if (mrz.failedChecks.isEmpty()) return Found(mrz, line2Only)
                if (!line2Only && failed == null) failed = mrz
            }
            return null
        }
        for ((width, count) in listOf(44 to 2, 36 to 2, 30 to 3)) {
            val run = buckets.getValue(width)
            for (start in 0..run.size - count) {
                check(run.subList(start, start + count), false)?.let { return Result(it.mrz, false, "check digits valid") }
            }
        }
        // line 2 of a passport carries every check digit and all the key needs
        for (width in intArrayOf(44, 36)) {
            val head = if (width == 44) "P<UTO".padEnd(44, FILLER) else "I<UTO".padEnd(36, FILLER)
            for (line in buckets.getValue(width)) {
                check(listOf(head, line), true)?.let { return Result(it.mrz, true, "line 2 only, check digits valid") }
            }
        }
        val partial = failed
        return Result(
            null, false,
            if (partial != null) "Check digits failed: ${partial.failedChecks.joinToString()}." else "No MRZ found in the photo."
        )
    }
}
