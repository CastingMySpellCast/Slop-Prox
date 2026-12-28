package dev.proxmark.pocket.passport

import java.util.Calendar

/*
 * ICAO 9303 machine readable zone, TD1 (3x30), TD2 (2x36) and TD3 (2x44), with
 * the rules of tools/ePassport/epassport/emrtd/mrz.py. toString() of these
 * classes never shows their content, which must not reach a log.
 */

internal const val FILLER = '<'

/** A field and the verdict of its check digit, null when there is none. */
internal class Checked(val value: String, val ok: Boolean? = null)

internal class Mrz(
    val kind: String,
    val lines: List<String>,
    val documentCode: String,
    val issuingState: String,
    val surname: String,
    val givenNames: String,
    val documentNumber: Checked,
    val nationality: String,
    val dateOfBirth: Checked,
    val sex: Char,
    val dateOfExpiry: Checked,
    val optionalData: Checked,
    val composite: Checked,
    val optionalData2: String = ""
) {
    val documentType: String
        get() = when (documentCode.take(1)) {
            "P" -> "PASSPORT"
            "I", "A", "C" -> "IDENTITY CARD"
            "V" -> "VISA"
            "D" -> "DIPLOMATIC"
            else -> documentCode.ifEmpty { "DOCUMENT" }
        }

    val sexLabel: String get() = if (sex == 'M' || sex == 'F') sex.toString() else "X"
    val birthText: String get() = dateText(dateOfBirth.value, past = true)
    val expiryText: String get() = dateText(dateOfExpiry.value, past = false)

    val failedChecks: List<String>
        get() = listOf(
            "document number" to documentNumber, "date of birth" to dateOfBirth,
            "date of expiry" to dateOfExpiry, "optional data" to optionalData, "composite" to composite
        ).filter { it.second.ok == false }.map { it.first }

    /** True when the expiry date lies before [today] (yyyymmdd). */
    fun expired(today: Int = today()): Boolean =
        expandDate(dateOfExpiry.value, past = false, today = today)?.let { it < today } ?: false

    override fun toString() = "Mrz($kind)"

    companion object {
        private val WEIGHTS = intArrayOf(7, 3, 1)

        fun charValue(c: Char): Int = when (c) {
            FILLER -> 0
            in '0'..'9' -> c - '0'
            in 'A'..'Z' -> c - 'A' + 10
            else -> throw IllegalArgumentException("not an MRZ character")
        }

        fun checkDigit(data: String): Char =
            '0' + data.indices.sumOf { charValue(data[it]) * WEIGHTS[it % 3] } % 10

        /** A filler check digit is only right for a field that is itself blank. */
        fun verify(data: String, digit: Char): Boolean = when {
            digit == FILLER -> data.all { it == FILLER }
            digit !in '0'..'9' -> false
            else -> checkDigit(data) == digit
        }

        /** Upper case, the characters OCR takes a filler for, and nothing else. */
        fun cleanLine(raw: String): String = buildString {
            for (c in raw.trim().uppercase()) {
                when (c) {
                    '«', '»', '_', '—', '–', '-', '~', '*' -> append(FILLER)
                    in '0'..'9', in 'A'..'Z', FILLER -> append(c)
                }
            }
        }

        fun kindOf(lines: List<String>): String? = when {
            lines.size == 3 && lines.all { it.length == 30 } -> "TD1"
            lines.size == 2 && lines.all { it.length == 36 } -> "TD2"
            lines.size == 2 && lines.all { it.length == 44 } -> "TD3"
            else -> null
        }

        /** Null when the lines do not have the shape of an MRZ. Failed check digits are only recorded. */
        fun parse(input: List<String>): Mrz? {
            val lines = input.map(::cleanLine).filter { it.isNotEmpty() }
            return when (kindOf(lines)) {
                "TD3" -> td3(lines[0], lines[1], lines)
                "TD2" -> td2(lines[0], lines[1], lines)
                "TD1" -> td1(lines[0], lines[1], lines[2], lines)
                else -> null
            }
        }

        /** The text of EF_DG1, lines without separators. */
        fun parseRun(text: String): Mrz? {
            for (width in intArrayOf(44, 36, 30)) {
                if (text.length % width == 0 && text.length / width in 2..3) {
                    parse(text.chunked(width))?.let { return it }
                }
            }
            return null
        }

        private fun trim(value: String) = value.trimEnd(FILLER)
        private fun checked(value: String, digit: Char) = Checked(value, verify(value, digit))

        private fun names(field: String): Pair<String, String> {
            val body = trim(field)
            val split = body.indexOf("<<")
            val surname = if (split < 0) body else body.substring(0, split)
            val given = if (split < 0) "" else body.substring(split + 2)
            return surname.replace(FILLER, ' ').trim() to
                given.split(FILLER).filter { it.isNotEmpty() }.joinToString(" ")
        }

        /**
         * Numbers over nine characters continue, with their check digit, in the optional
         * data. Returns the number and what is left of the optional data.
         */
        private fun documentNumber(field: String, digit: Char, optional: String): Pair<Checked, String> {
            if (digit != FILLER) return Checked(trim(field), verify(field, digit)) to optional
            // the rest of the number ends at the first filler, the State's own data follows it
            val overflow = optional.substringBefore(FILLER)
            if (overflow.length < 2) return Checked(trim(field), false) to optional
            val full = trim(field) + overflow.dropLast(1)
            return Checked(full, verify(full, overflow.last())) to optional.substringAfter(FILLER, "")
        }

        private fun td3(l1: String, l2: String, lines: List<String>): Mrz {
            val (surname, given) = names(l1.substring(5))
            val (number, optional) = documentNumber(l2.substring(0, 9), l2[9], l2.substring(28, 42))
            return Mrz(
                "TD3", lines, trim(l1.substring(0, 2)), trim(l1.substring(2, 5)), surname, given,
                number, trim(l2.substring(10, 13)), checked(l2.substring(13, 19), l2[19]), l2[20],
                checked(l2.substring(21, 27), l2[27]),
                Checked(trim(optional), verify(l2.substring(28, 42), l2[42])),
                Checked("", verify(l2.substring(0, 10) + l2.substring(13, 20) + l2.substring(21, 43), l2[43]))
            )
        }

        private fun td2(l1: String, l2: String, lines: List<String>): Mrz {
            val (surname, given) = names(l1.substring(5))
            val (number, optional) = documentNumber(l2.substring(0, 9), l2[9], l2.substring(28, 35))
            return Mrz(
                "TD2", lines, trim(l1.substring(0, 2)), trim(l1.substring(2, 5)), surname, given,
                number, trim(l2.substring(10, 13)), checked(l2.substring(13, 19), l2[19]), l2[20],
                checked(l2.substring(21, 27), l2[27]), Checked(trim(optional)),
                Checked("", verify(l2.substring(0, 10) + l2.substring(13, 20) + l2.substring(21, 35), l2[35]))
            )
        }

        private fun td1(l1: String, l2: String, l3: String, lines: List<String>): Mrz {
            val (surname, given) = names(l3)
            val (number, optional) = documentNumber(l1.substring(5, 14), l1[14], l1.substring(15))
            return Mrz(
                "TD1", lines, trim(l1.substring(0, 2)), trim(l1.substring(2, 5)), surname, given,
                number, trim(l2.substring(15, 18)), checked(l2.substring(0, 6), l2[6]), l2[7],
                checked(l2.substring(8, 14), l2[14]),
                Checked(trim(optional)),
                Checked("", verify(l1.substring(5) + l2.substring(0, 7) + l2.substring(8, 15) + l2.substring(18, 29), l2[29])),
                trim(l2.substring(18, 29))
            )
        }

        fun today(): Int = Calendar.getInstance().let {
            it.get(Calendar.YEAR) * 10_000 + (it.get(Calendar.MONTH) + 1) * 100 + it.get(Calendar.DAY_OF_MONTH)
        }

        /** YYMMDD as yyyymmdd: births lie in the past, expiry dates mostly ahead. */
        fun expandDate(yymmdd: String, past: Boolean, today: Int = today()): Int? {
            if (yymmdd.length != 6 || !yymmdd.all { it in '0'..'9' }) return null
            val month = yymmdd.substring(2, 4).toInt()
            val day = yymmdd.substring(4, 6).toInt()
            if (month !in 1..12 || day !in 1..DAYS[month - 1]) return null
            val now = today / 10_000
            var year = now / 100 * 100 + yymmdd.substring(0, 2).toInt()
            if (past) {
                if (year > now) year -= 100
            } else if (year < now - 20) {
                year += 100
            } else if (year > now + 30) {
                year -= 100
            }
            return year * 10_000 + month * 100 + day
        }

        val DAYS = intArrayOf(31, 29, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)
        private val MONTHS = listOf("JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC")

        /** 01 JAN 1989, or the digits when they are no date. */
        fun dateText(yymmdd: String, past: Boolean): String =
            expandDate(yymmdd, past)?.let { longDate(it.toString()) } ?: yymmdd

        /** `20200401` as `01 APR 2020`, anything else as it is. */
        fun longDate(value: String): String {
            val digits = value.filter { it in '0'..'9' }
            if (digits.length != 8) return value
            val month = digits.substring(4, 6).toInt()
            if (month !in 1..12) return value
            return "${digits.substring(6)} ${MONTHS[month - 1]} ${digits.substring(0, 4)}"
        }

        private val BLIND = "L1S8G6Z5I8D3B1C2A0E4".toSet()

        /** Characters of a document number the 7-3-1 check digits cannot tell from a look-alike. */
        fun unverifiable(number: String): String = number.filter { it in BLIND }.toSet().sorted().joinToString("")
    }
}
