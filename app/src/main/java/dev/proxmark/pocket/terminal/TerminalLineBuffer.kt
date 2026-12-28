package dev.proxmark.pocket.terminal

import androidx.compose.ui.text.AnnotatedString

/**
 * Immutable rendered terminal line for O(1) per-line LazyColumn rendering.
 * ANSI styling is computed once per line instead of re-parsing the full buffer on every chunk.
 */
data class TerminalLine(
    val id: Long,
    val raw: String,
    val styled: AnnotatedString
)

/**
 * The console's terminal: a VT100/xterm screen of [rows] lines over a scrollback,
 * capped at [maxLines] lines in all.
 *
 * It handles carriage returns, backspace and tabs, cursor addressing, erasing
 * and editing within the screen, `clear` and `clear -b`, colours and OSC 8
 * hyperlinks, with sequences split anywhere between chunks. Only lines that
 * changed are rendered again.
 */
class TerminalLineBuffer(
    maxLines: Int = DEFAULT_MAX_LINES,
    rows: Int = DEFAULT_ROWS
) {
    private val screen = TerminalScreen(rows, maxLines)
    private val parser = TerminalParser(screen)
    private var cachedSnapshot: List<TerminalLine> = emptyList()
    private var dirty = false

    val isEmpty: Boolean get() = screen.visibleCount() == 0

    val lineCount: Int get() = screen.visibleCount()

    /**
     * Index in [snapshot] where a cleared screen starts, else -1. The console
     * shows that line at its top, as a terminal does after `clear`.
     */
    val clearedScreenStart: Int get() = screen.clearedScreenStart

    /** Column of the cursor, 0 at the start of a line. */
    val cursorColumn: Int get() = screen.column

    /** Whether the line the cursor is on has no text. */
    val isCursorLineBlank: Boolean get() = screen.cursorLineLength == 0

    fun append(chunk: String) {
        if (chunk.isEmpty()) return
        parser.feed(chunk)
        dirty = true
    }

    /** Moves the cursor below all output, before the app writes a line of its own. */
    fun moveToEnd() = screen.moveToEnd()

    fun snapshot(): List<TerminalLine> {
        if (!dirty) return cachedSnapshot
        cachedSnapshot = screen.visibleRows().map { it.render() }
        dirty = false
        return cachedSnapshot
    }

    fun plainText(): String = snapshot().joinToString("\n") { it.styled.text }.trimEnd()

    fun rawText(): String = snapshot().joinToString("\n") { it.raw }

    fun clear() {
        screen.reset()
        parser.reset()
        cachedSnapshot = emptyList()
        dirty = false
    }

    companion object {
        const val DEFAULT_MAX_LINES = 2500

        /** The height of the app's pseudo terminal (pm3pty). */
        const val DEFAULT_ROWS = 40
    }
}
