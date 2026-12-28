package dev.proxmark.pocket.terminal

/**
 * Reads the VT100/xterm sequences the client and its scripts print and applies
 * them to a [TerminalScreen]. It keeps its state between chunks, so a sequence
 * may be cut anywhere.
 */
internal class TerminalParser(private val screen: TerminalScreen) {
    private enum class State { TEXT, ESCAPE, ESCAPE_INTERMEDIATE, CSI, OSC, OSC_ESCAPE, STRING, STRING_ESCAPE }

    private var state = State.TEXT
    private val sequence = StringBuilder()
    private var oversized = false
    private var stringLength = 0
    private var style = CellStyle()
    private var savedStyle = CellStyle()

    fun feed(text: String) {
        for (c in text) accept(c)
    }

    fun reset() {
        state = State.TEXT
        sequence.setLength(0)
        style = CellStyle()
        savedStyle = CellStyle()
    }

    private fun accept(c: Char) {
        when (state) {
            State.TEXT -> text(c)
            State.ESCAPE -> escape(c)
            State.ESCAPE_INTERMEDIATE -> state = State.TEXT
            State.CSI -> csi(c)
            State.OSC -> osc(c)
            State.OSC_ESCAPE -> if (c == '\\') {
                state = State.TEXT
                dispatchOsc()
            } else {
                // not a terminator: the string is broken off and a new sequence starts
                state = State.ESCAPE
                escape(c)
            }
            State.STRING -> when (c) {
                '\u001B' -> state = State.STRING_ESCAPE
                '\u0007', CANCEL, SUBSTITUTE -> state = State.TEXT
                else -> if (++stringLength > MAX_STRING) state = State.TEXT
            }
            State.STRING_ESCAPE -> if (c == '\\') {
                state = State.TEXT
            } else {
                state = State.ESCAPE
                escape(c)
            }
        }
    }

    private fun text(c: Char) {
        when (c) {
            '\u001B' -> state = State.ESCAPE
            '\r' -> screen.carriageReturn()
            // the pty sends CR LF; the app's own messages end lines with LF alone
            '\n', '\u000B', '\u000C' -> {
                screen.carriageReturn()
                screen.lineFeed()
            }
            '\b' -> screen.backspace()
            '\t' -> screen.tab()
            else -> if (c >= ' ' && c !in '\u007F'..'\u009F') screen.write(c, style)
        }
    }

    private fun escape(c: Char) {
        state = State.TEXT
        when (c) {
            '[' -> start(State.CSI)
            ']' -> start(State.OSC)
            'P', 'X', '^', '_' -> {
                stringLength = 0
                state = State.STRING
            }
            '7' -> {
                screen.saveCursor()
                savedStyle = style
            }
            '8' -> {
                screen.restoreCursor()
                style = savedStyle
            }
            'D' -> screen.lineFeed()
            'E' -> {
                screen.carriageReturn()
                screen.lineFeed()
            }
            'M' -> screen.reverseIndex()
            'c' -> {
                screen.eraseInDisplay(2)
                screen.moveTo(0, 0)
                style = CellStyle()
            }
            '\u001B' -> state = State.ESCAPE
            in ' '..'/' -> state = State.ESCAPE_INTERMEDIATE
            else -> if (c < ' ') text(c)
        }
    }

    private fun start(next: State) {
        sequence.setLength(0)
        oversized = false
        state = next
    }

    private fun csi(c: Char) {
        when (c) {
            in '0'..'?', in ' '..'/' -> collect(c, MAX_CSI)
            in '@'..'~' -> {
                state = State.TEXT
                if (!oversized) dispatchCsi(sequence.toString(), c)
            }
            '\u001B' -> state = State.ESCAPE
            CANCEL, SUBSTITUTE -> state = State.TEXT
            else -> if (c < ' ') {
                // controls inside a sequence act at once
                text(c)
                state = State.CSI
            } else {
                state = State.TEXT
                text(c)
            }
        }
    }

    private fun osc(c: Char) {
        when (c) {
            '\u0007' -> {
                state = State.TEXT
                dispatchOsc()
            }
            '\u001B' -> state = State.OSC_ESCAPE
            CANCEL, SUBSTITUTE -> state = State.TEXT
            // never terminated: give it up at the end of its line instead of hiding what follows
            '\r', '\n' -> {
                state = State.TEXT
                text(c)
            }
            else -> collect(c, MAX_OSC)
        }
    }

    private fun collect(c: Char, limit: Int) {
        if (sequence.length < limit) sequence.append(c) else oversized = true
    }

    // only hyperlinks matter; window titles, palettes and clipboard writes are dropped
    private fun dispatchOsc() {
        if (oversized || !sequence.startsWith("8;")) return
        val separator = sequence.indexOf(";", 2)
        if (separator < 0) return
        style = style.copy(link = sequence.substring(separator + 1).ifEmpty { null })
    }

    private fun dispatchCsi(parameters: String, command: Char) {
        // private modes (cursor visibility, synchronized output, alternate screen) change nothing here
        if (parameters.firstOrNull() in PRIVATE_MARKERS || parameters.any { it in ' '..'/' }) return
        if (command == 'm') {
            style = style.copy(sgr = style.sgr.apply(parameters))
            return
        }
        val arguments = parameters.split(';')
        fun count(index: Int = 0) = arguments.getOrNull(index)?.toIntOrNull()?.takeIf { it > 0 } ?: 1
        val mode = arguments[0].toIntOrNull() ?: 0
        when (command) {
            'A' -> screen.moveBy(-count(), 0)
            'B', 'e' -> screen.moveBy(count(), 0)
            'C', 'a' -> screen.moveBy(0, count())
            'D' -> screen.moveBy(0, -count())
            'E' -> {
                screen.moveBy(count(), 0)
                screen.carriageReturn()
            }
            'F' -> {
                screen.moveBy(-count(), 0)
                screen.carriageReturn()
            }
            'G', '`' -> screen.moveToColumn(count() - 1)
            'd' -> screen.moveToRow(count() - 1)
            'H', 'f' -> screen.moveTo(count(0) - 1, count(1) - 1)
            'J' -> screen.eraseInDisplay(mode)
            'K' -> screen.eraseInLine(mode)
            '@' -> screen.insertCharacters(count())
            'P' -> screen.deleteCharacters(count())
            'X' -> screen.eraseCharacters(count())
            'L' -> screen.insertLines(count())
            'M' -> screen.deleteLines(count())
            'S' -> screen.scrollUp(count())
            'T' -> screen.scrollDown(count())
            's' -> screen.saveCursor()
            'u' -> screen.restoreCursor()
        }
    }

    private companion object {
        const val CANCEL = '\u0018'
        const val SUBSTITUTE = '\u001A'
        const val MAX_CSI = 128
        const val MAX_OSC = 4096
        const val MAX_STRING = 65_536
        val PRIVATE_MARKERS = setOf('<', '=', '>', '?')
    }
}
