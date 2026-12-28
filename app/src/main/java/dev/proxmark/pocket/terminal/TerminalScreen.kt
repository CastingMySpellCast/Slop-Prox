package dev.proxmark.pocket.terminal

import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration

/** How one character cell looks, and the OSC 8 link it belongs to. */
internal data class CellStyle(val sgr: SgrStyle = SgrStyle.PLAIN, val link: String? = null)

/** One line of the terminal. Rows keep their id when they move, so the list can follow them. */
internal class TerminalRow(private val id: Long) {
    private val text = StringBuilder()
    private val styles = ArrayList<CellStyle>()
    private var rendered: TerminalLine? = null

    val length: Int get() = text.length

    fun put(column: Int, char: Char, style: CellStyle) {
        padTo(column)
        if (column == text.length) {
            text.append(char)
            styles.add(style)
        } else {
            text.setCharAt(column, char)
            styles[column] = style
        }
        rendered = null
    }

    fun truncate(column: Int) {
        if (column >= text.length) return
        text.setLength(column)
        styles.subList(column, styles.size).clear()
        rendered = null
    }

    fun blank(from: Int, to: Int) {
        for (i in from until minOf(to, text.length)) {
            text.setCharAt(i, ' ')
            styles[i] = CellStyle()
        }
        rendered = null
    }

    fun delete(column: Int, count: Int) {
        if (column >= text.length) return
        val end = minOf(column + count, text.length)
        text.delete(column, end)
        styles.subList(column, end).clear()
        rendered = null
    }

    fun insertBlanks(column: Int, count: Int) {
        if (column >= text.length) return
        text.insert(column, " ".repeat(count))
        styles.addAll(column, List(count) { CellStyle() })
        truncate(TerminalScreen.MAX_COLUMNS)
        rendered = null
    }

    fun render(): TerminalLine = rendered ?: TerminalLine(id, raw(), styled()).also { rendered = it }

    private fun padTo(column: Int) {
        while (text.length < column) {
            text.append(' ')
            styles.add(CellStyle())
        }
    }

    private inline fun runs(same: (CellStyle, CellStyle) -> Boolean, action: (Int, Int, CellStyle) -> Unit) {
        var from = 0
        while (from < text.length) {
            var to = from + 1
            while (to < text.length && same(styles[from], styles[to])) to++
            action(from, to, styles[from])
            from = to
        }
    }

    // the line as escape codes again, so it can be exported or parsed like the client's output
    private fun raw(): String {
        val out = StringBuilder(text.length)
        var sgr = SgrStyle.PLAIN
        var link: String? = null
        runs({ a, b -> a == b }) { from, to, style ->
            if (style.link != link) {
                if (link != null) out.append(LINK_END)
                style.link?.let { out.append("\u001B]8;;").append(it).append("\u001B\\") }
                link = style.link
            }
            if (style.sgr != sgr) {
                out.append(style.sgr.sequence())
                sgr = style.sgr
            }
            out.append(text, from, to)
        }
        if (link != null) out.append(LINK_END)
        if (sgr != SgrStyle.PLAIN) out.append(SgrStyle.PLAIN.sequence())
        return out.toString()
    }

    private fun styled() = buildAnnotatedString {
        append(text.toString())
        runs({ a, b -> a.sgr == b.sgr }) { from, to, style ->
            style.sgr.spanStyle()?.let { addStyle(it, from, to) }
        }
        runs({ a, b -> a.link == b.link }) { from, to, style ->
            val url = style.link
            // tags and scripts can print anything, so only web links are clickable
            if (url != null && (url.startsWith("https://", true) || url.startsWith("http://", true))) {
                addLink(LinkAnnotation.Url(url, linkStyles), from, to)
            }
        }
    }

    private companion object {
        const val LINK_END = "\u001B]8;;\u001B\\"
        val linkStyles = TextLinkStyles(SpanStyle(textDecoration = TextDecoration.Underline))
    }
}

/**
 * A screen of [rows] lines over its scrollback, with the cursor operations the
 * client and its scripts use. Lines are not wrapped here: the console wraps them
 * itself, so copied and saved text keeps the client's lines.
 */
internal class TerminalScreen(private val rows: Int, private val maxLines: Int) {
    // scrollback, then the screen rows that have been written to
    private val lines = ArrayDeque<TerminalRow>()
    private var nextId = 1L
    /** Index in [lines] of the first screen row. */
    private var top = 0
    private var row = 0
    var column = 0
        private set
    private var savedRow = 0
    private var savedColumn = 0
    private var clearedTop = -1

    /** Index of the first line of a cleared screen that has not scrolled since, else -1. */
    val clearedScreenStart: Int get() = if (top == clearedTop && top > 0) top else -1

    /** Lines to show: blank rows after both the last text and the cursor are left out. */
    fun visibleRows(): List<TerminalRow> = lines.subList(0, visibleCount()).toList()

    fun visibleCount(): Int {
        var end = lines.size
        while (end > top + row && lines[end - 1].length == 0) end--
        return end
    }

    val cursorLineLength: Int get() = lines.getOrNull(top + row)?.length ?: 0

    fun write(char: Char, style: CellStyle) {
        if (column >= MAX_COLUMNS) {
            column = 0
            lineFeed()
        }
        current().put(column, char, style)
        column++
    }

    fun lineFeed() {
        current() // the line being left is part of the output even when it is empty
        if (row < rows - 1) row++ else top++
    }

    fun carriageReturn() {
        column = 0
    }

    fun backspace() {
        if (column > 0) column--
    }

    fun tab() {
        column = minOf((column / 8 + 1) * 8, MAX_COLUMNS - 1)
    }

    fun moveTo(screenRow: Int, screenColumn: Int) {
        row = screenRow.coerceIn(0, rows - 1)
        column = screenColumn.coerceIn(0, MAX_COLUMNS - 1)
    }

    fun moveBy(rowDelta: Int, columnDelta: Int) = moveTo(
        (row + rowDelta.toLong()).coerceIn(0, rows.toLong()).toInt(),
        (column + columnDelta.toLong()).coerceIn(0, MAX_COLUMNS.toLong()).toInt()
    )

    fun moveToRow(screenRow: Int) = moveTo(screenRow, column)

    fun moveToColumn(screenColumn: Int) = moveTo(row, screenColumn)

    fun reverseIndex() {
        if (row > 0) row-- else scrollDown(1)
    }

    fun saveCursor() {
        savedRow = row
        savedColumn = column
    }

    fun restoreCursor() = moveTo(savedRow, savedColumn)

    fun eraseInLine(mode: Int) {
        val line = lines.getOrNull(top + row) ?: return
        when (mode) {
            0 -> line.truncate(column)
            1 -> line.blank(0, column + 1)
            2 -> line.truncate(0)
        }
    }

    fun eraseInDisplay(mode: Int) {
        when (mode) {
            0 -> {
                eraseInLine(0)
                dropFrom(top + row + 1)
            }
            1 -> {
                for (i in top until minOf(top + row, lines.size)) lines[i].truncate(0)
                eraseInLine(1)
            }
            // the cleared screen moves into the scrollback, as most terminals do
            2 -> {
                var end = lines.size
                while (end > top && lines[end - 1].length == 0) end--
                dropFrom(end)
                top = end
                clearedTop = top
            }
            3 -> {
                repeat(top) { lines.removeFirst() }
                top = 0
                clearedTop = -1
            }
        }
    }

    fun eraseCharacters(count: Int) {
        lines.getOrNull(top + row)?.blank(column, column + minOf(count, MAX_COLUMNS))
    }

    fun deleteCharacters(count: Int) {
        lines.getOrNull(top + row)?.delete(column, minOf(count, MAX_COLUMNS))
    }

    fun insertCharacters(count: Int) {
        lines.getOrNull(top + row)?.insertBlanks(column, minOf(count, MAX_COLUMNS))
    }

    fun insertLines(count: Int) {
        column = 0
        if (top + row >= lines.size) return
        repeat(minOf(count, rows - row)) { lines.add(top + row, newRow()) }
        dropFrom(top + rows)
        trim()
    }

    fun deleteLines(count: Int) {
        column = 0
        repeat(minOf(count, rows - row)) {
            if (top + row < lines.size) lines.removeAt(top + row)
        }
    }

    fun scrollUp(count: Int) {
        repeat(minOf(count, rows)) {
            if (top >= lines.size) lines.addLast(newRow())
            top++
        }
        trim()
    }

    fun scrollDown(count: Int) {
        repeat(minOf(count, rows)) { lines.add(top, newRow()) }
        dropFrom(top + rows)
        trim()
    }

    /** Puts the cursor on a new line after everything written, wherever it was moved to. */
    fun moveToEnd() {
        val end = visibleCount()
        if (end == 0 || (top + row >= end - 1 && column == 0 && cursorLineLength == 0)) return
        val screenRow = end - top
        if (screenRow >= rows) {
            top = end - (rows - 1)
            row = rows - 1
        } else {
            row = maxOf(screenRow, 0)
        }
        column = 0
    }

    fun reset() {
        lines.clear()
        top = 0
        row = 0
        column = 0
        savedRow = 0
        savedColumn = 0
        clearedTop = -1
    }

    private fun current(): TerminalRow {
        while (lines.size <= top + row) lines.addLast(newRow())
        trim()
        return lines[top + row]
    }

    private fun dropFrom(index: Int) {
        while (lines.size > index) lines.removeLast()
    }

    private fun trim() {
        while (lines.size > maxLines) {
            lines.removeFirst()
            if (clearedTop > 0) clearedTop--
            if (top > 0) top-- else if (row > 0) row--
        }
    }

    private fun newRow() = TerminalRow(nextId++)

    companion object {
        /** Longer runs without a line break wrap, so a runaway script cannot grow one line forever. */
        const val MAX_COLUMNS = 4096
    }
}
