package dev.proxmark.pocket

import dev.proxmark.pocket.terminal.AnsiParser
import kotlin.math.roundToLong

enum class TraceCrcState { OK, ERROR, NONE }

/**
 * A line the client decrypted from a frame: plain data, or the key it used.
 */
data class TraceDecrypted(
    val text: String,
    val crcState: TraceCrcState = TraceCrcState.NONE,
    val annotation: String = "",
    /** The 12 hex digits of a key the client found or used. */
    val key: String? = null,
    /** The bit count of a Hitag frame. */
    val bits: Int? = null
)

data class TraceFrame(
    val index: Int,
    val startTime: Long,
    val endTime: Long,
    val deltaFromPrev: Long?,
    val source: String,
    val isReader: Boolean,
    val dataHex: String,
    val hasParityError: Boolean,
    val crcState: TraceCrcState,
    val annotation: String,
    /** Start and End as printed, with the decimals of `-u`. */
    val start: String = startTime.toString(),
    val end: String = endTime.toString(),
    /** The CRC column as printed: "ok", "!!", "A ok", "B ok" or nothing. */
    val crc: String = "",
    /** The bit count of a Hitag or short frame. */
    val bits: Int? = null,
    /** The "Frame Delay Time" the client printed before this frame. */
    val frameDelay: String? = null,
    val decrypted: List<TraceDecrypted> = emptyList(),
    /** What the client said about this frame, such as a command that cracks its keys. */
    val notes: List<String> = emptyList()
)

data class TraceTable(
    val frames: List<TraceFrame> = emptyList(),
    /** Such as "ISO14443A". */
    val protocol: String = "",
    /** What Start and End count, such as "microseconds". */
    val timeUnit: String = "",
    /** Hitag traces count bits where others check a CRC. */
    val bitColumn: Boolean = false,
    /** Lines inside the table that belong to no frame. */
    val notes: List<String> = emptyList()
)

/**
 * Reads the table that `trace list` and every `... list` command print
 * (client/src/cmdtrace.c): `Start | End | Src | Data | CRC | Annotation`.
 */
object TraceTimelineParser {
    fun parse(rawOutput: String): List<TraceFrame> = parseTable(rawOutput).frames

    /** The last table in [rawOutput]; empty when it holds none. */
    fun parseTable(rawOutput: String): TraceTable {
        if ("Annotation" !in rawOutput) return TraceTable()
        val lines = rawOutput.lineSequence().map { AnsiParser.stripAnsi(it).trimEnd() }.toList()
        val header = lines.indexOfLast { headerLine.containsMatchIn(it) }
        if (header < 0) return TraceTable()
        val bitColumn = headerLine.find(lines[header])!!.groupValues[1] == "Bit"
        // the regex takes cubic time on a long line, and the client's timing line is short
        val timing = lines.subList(0, header).asReversed().firstNotNullOfOrNull {
            if (it.length > MAX_TIMING_LINE || ("Timings" !in it && "all times are" !in it)) null else timingLine.find(it)
        }

        val builder = Builder(bitColumn)
        for (line in lines.subList(header + 1, lines.size)) {
            if (line.startsWith("---") || "---+---" in line) continue
            val columns = line.replaceFirst(logPrefix, "").split('|', limit = 6)
            if (columns.size == 6 && builder.row(columns.map { it.trim() })) continue
            builder.text(line)
        }
        return TraceTable(
            frames = builder.finish(),
            protocol = timing?.groupValues?.get(1).orEmpty(),
            timeUnit = timing?.groupValues?.get(2).orEmpty(),
            bitColumn = bitColumn,
            notes = builder.tableNotes
        )
    }

    private val headerLine = Regex("""\bStart\s*\|\s*End\s*\|\s*Src\s*\|\s*Data\b[^|]*\|\s*(CRC|Bit)\s*\|\s*Annotation""")
    private val timingLine = Regex("""(?:\[=]\s*)?(.+?) - .*?(?:all times are|Timings)(?: are)?(?: in)?\s+(.+)$""")
    private const val MAX_TIMING_LINE = 300
    private val logPrefix = Regex("""^\[[=+!#?\-]]\s""")
    private val time = Regex("""-?\d+(\.\d+)?""")
    private val hexByte = Regex("""[0-9A-Fa-f]{1,2}!?(\((\d+)\))?!?""")
    private val keyText = Regex("""\bkey:? ([0-9A-F]{12})\b""")
    private const val FRAME_DELAY = "Frame Delay Time"

    private class Builder(private val bitColumn: Boolean) {
        private val frames = mutableListOf<TraceFrame>()
        val tableNotes = mutableListOf<String>()
        private var delay: String? = null
        private var lastEnd: Long? = null
        // lines that are not rows, until it is known whether the table goes on
        private val loose = mutableListOf<String>()
        private var ended = false
        // how many bytes the last decrypted row held: a full one goes on in the next
        private var decryptedBytes = 0

        fun row(columns: List<String>): Boolean {
            val (start, end, source, data, crc) = columns
            val annotation = columns[5]
            if ((start.isNotEmpty() && !time.matches(start)) || (end.isNotEmpty() && !time.matches(end))) return false
            val src = source.lowercase()
            if (src !in setOf("", "rdr", "tag", "*", "pcd", "reader")) return false
            keepLoose()
            when {
                data.startsWith(FRAME_DELAY) -> delay = data.removePrefix(FRAME_DELAY).trim()
                src == "*" -> decrypted(data, crc, annotation)
                src.isEmpty() && start.isEmpty() -> continuation(data, crc, annotation)
                src.isNotEmpty() && start.isNotEmpty() -> frame(start, end.ifEmpty { start }, source, data, crc, annotation)
                else -> return false
            }
            return true
        }

        private fun frame(start: String, end: String, source: String, data: String, crc: String, annotation: String) {
            val startTime = start.toDouble().roundToLong()
            val endTime = end.toDouble().roundToLong()
            val bytes = bytes(data)
            frames += TraceFrame(
                index = frames.size + 1,
                startTime = startTime,
                endTime = endTime,
                // signed: a frame can start before the one before it ended
                deltaFromPrev = lastEnd?.let { startTime - it },
                source = source,
                isReader = !source.equals("tag", ignoreCase = true),
                dataHex = bytes?.first ?: data,
                hasParityError = '!' in data,
                crcState = crcState(crc),
                annotation = annotation,
                start = start,
                end = end,
                crc = crc,
                bits = if (bitColumn) crc.toIntOrNull() else bytes?.second,
                frameDelay = delay
            )
            delay = null
            lastEnd = endTime
            decryptedBytes = 0
        }

        // a long frame goes on in rows of its own; CRC and annotation come with the last
        private fun continuation(data: String, crc: String, annotation: String) {
            val frame = frames.removeLastOrNull() ?: return
            val bytes = bytes(data)
            frames += frame.copy(
                dataHex = listOf(frame.dataHex, bytes?.first ?: data).filter { it.isNotEmpty() }.joinToString(" "),
                hasParityError = frame.hasParityError || '!' in data,
                crcState = if (frame.crcState == TraceCrcState.NONE) crcState(crc) else frame.crcState,
                crc = frame.crc.ifEmpty { crc },
                bits = frame.bits ?: if (bitColumn) crc.toIntOrNull() else bytes?.second,
                annotation = listOf(frame.annotation, annotation).filter { it.isNotEmpty() }.joinToString(" ")
            )
        }

        private fun decrypted(data: String, crc: String, annotation: String) {
            val frame = frames.removeLastOrNull() ?: return
            val bytes = bytes(data)
            val line = TraceDecrypted(
                text = bytes?.first ?: data.replace(spaces, " "),
                crcState = crcState(crc),
                annotation = annotation,
                key = if (bytes == null) keyText.find(data)?.groupValues?.get(1) else null,
                bits = if (bitColumn) crc.toIntOrNull() else null
            )
            val last = frame.decrypted.lastOrNull()
            // every row of one decrypted frame carries the same CRC and annotation
            val goesOn = last != null && bytes != null && decryptedBytes == ROW_BYTES &&
                last.annotation == line.annotation && (bitColumn || last.crcState == line.crcState)
            val lines = if (goesOn) {
                frame.decrypted.dropLast(1) + last!!.copy(text = "${last.text} ${line.text}", bits = line.bits ?: last.bits)
            } else {
                frame.decrypted + line
            }
            decryptedBytes = if (bytes == null) 0 else bytes.first.count { it == ' ' } + 1
            frames += frame.copy(decrypted = lines)
        }

        fun text(line: String) {
            val note = line.replaceFirst(logPrefix, "").trim()
            if (note.isEmpty()) ended = true
            else if (!ended) loose += note
        }

        // the table went on, so what stood between its rows belongs to it
        private fun keepLoose() {
            ended = false
            if (loose.isEmpty()) return
            val frame = frames.removeLastOrNull()
            if (frame == null) tableNotes += loose else frames += frame.copy(notes = frame.notes + loose)
            loose.clear()
        }

        fun finish(): List<TraceFrame> {
            // after the last row: only what follows it without a blank line
            keepLoose()
            return frames
        }

        private fun crcState(crc: String): TraceCrcState = when {
            bitColumn || crc.isEmpty() -> TraceCrcState.NONE
            crc.endsWith("ok", ignoreCase = true) -> TraceCrcState.OK
            '!' in crc || crc.contains("err", ignoreCase = true) || crc.equals("bad", ignoreCase = true) ->
                TraceCrcState.ERROR
            else -> TraceCrcState.NONE
        }

        // hex bytes with their parity marks, and the bit count of a short frame
        private fun bytes(data: String): Pair<String, Int?>? {
            val words = data.replace("[", " ").replace("]", " ").trim().split(spaces)
            var bits: Int? = null
            for (word in words) {
                val match = hexByte.matchEntire(word) ?: return null
                bits = match.groupValues[2].toIntOrNull() ?: bits
            }
            return words.joinToString(" ") { it.uppercase() } to bits
        }

        private companion object {
            const val ROW_BYTES = 18
            val spaces = Regex("\\s+")
        }
    }
}
