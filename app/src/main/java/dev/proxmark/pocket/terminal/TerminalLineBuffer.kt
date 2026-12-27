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
 * Incremental line-oriented ANSI terminal buffer.
 *
 * - Capped to [maxLines] committed lines to keep memory bounded during long sniffs/cracks.
 * - Handles CRLF (`\r\n`), lone CR (`\r`) in-place progress overwrites (such as upstream
 *   `ui.c:print_progress` in `lf tune` / `hf tune`), and CSI erase-line (`\x1b[2K`) cleanly:
 *   a trailing `\r` keeps the current reading visible until the next overwrite arrives.
 * - Strips stray `\b` backspace bytes so they never render as tofu glyphs.
 */
class TerminalLineBuffer(
    private val maxLines: Int = DEFAULT_MAX_LINES
) {
    private val committed = ArrayDeque<TerminalLine>()
    private val currentRaw = StringBuilder()
    private var nextId = 1L
    private var currentId = nextId++
    private var pendingOverwrite = false
    private var cachedCurrent: TerminalLine? = null
    private var cachedSnapshot: List<TerminalLine> = emptyList()
    private var dirty = false

    val isEmpty: Boolean
        get() = committed.isEmpty() && currentRaw.isEmpty()

    val lineCount: Int
        get() = committed.size + if (currentRaw.isNotEmpty()) 1 else 0

    fun append(chunk: String) {
        if (chunk.isEmpty()) return
        var i = 0
        val n = chunk.length
        while (i < n) {
            val ch = chunk[i]
            when {
                // Skip BEL/BS control bytes emitted before `\x1b[2K\r` by upstream print_progress
                ch == '\b' -> {
                    i++
                }
                // Handle CSI 2K (erase entire current line)
                ch == '\u001B' && i + 3 < n &&
                    chunk[i + 1] == '[' && chunk[i + 2] == '2' && chunk[i + 3] == 'K' -> {
                    pendingOverwrite = true
                    i += 4
                }
                ch == '\r' -> {
                    if (i + 1 < n && chunk[i + 1] == '\n') {
                        commitCurrentLine()
                        i += 2
                    } else {
                        // Keep the just-printed progress text visible until new content overwrites it.
                        pendingOverwrite = true
                        i++
                    }
                }
                ch == '\n' -> {
                    commitCurrentLine()
                    i++
                }
                else -> {
                    if (pendingOverwrite) {
                        currentRaw.setLength(0)
                        pendingOverwrite = false
                    }
                    currentRaw.append(ch)
                    cachedCurrent = null
                    dirty = true
                    i++
                }
            }
        }
    }

    private fun commitCurrentLine() {
        val raw = currentRaw.toString()
        val line = cachedCurrent ?: TerminalLine(currentId, raw, AnsiParser.parse(raw))
        committed.addLast(line)
        while (committed.size > maxLines) {
            committed.removeFirst()
        }
        currentRaw.setLength(0)
        pendingOverwrite = false
        currentId = nextId++
        cachedCurrent = null
        dirty = true
    }

    fun snapshot(): List<TerminalLine> {
        if (!dirty) return cachedSnapshot
        val out = ArrayList<TerminalLine>(committed.size + 1)
        out.addAll(committed)
        if (currentRaw.isNotEmpty()) {
            val cur = cachedCurrent ?: TerminalLine(
                currentId,
                currentRaw.toString(),
                AnsiParser.parse(currentRaw.toString())
            ).also { cachedCurrent = it }
            out.add(cur)
        }
        cachedSnapshot = out
        dirty = false
        return out
    }

    fun plainText(): String {
        val lines = snapshot()
        if (lines.isEmpty()) return ""
        return lines.joinToString("\n") { AnsiParser.stripAnsi(it.raw) }.trimEnd()
    }

    fun rawText(): String {
        val lines = snapshot()
        if (lines.isEmpty()) return ""
        return lines.joinToString("\n") { it.raw }
    }

    fun clear() {
        committed.clear()
        currentRaw.setLength(0)
        pendingOverwrite = false
        currentId = nextId++
        cachedCurrent = null
        cachedSnapshot = emptyList()
        dirty = false
    }

    companion object {
        const val DEFAULT_MAX_LINES = 2500
    }
}
