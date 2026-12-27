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
 * Incremental line-oriented ANSI/VT100 terminal buffer.
 *
 * - Capped to [maxLines] committed lines to keep memory bounded during long sniffs/cracks.
 * - Handles CRLF (`\r\n`), lone CR (`\r`) in-place progress overwrites (such as upstream
 *   `ui.c:print_progress` in `lf tune` / `hf tune` / `autopwn`), CSI erase-line (`\x1b[K`,
 *   `\x1b[0K`, `\x1b[1K`, `\x1b[2K`), and CSI cursor-up (`\x1b[A`, `\x1b[1A`) across arbitrary
 *   pipe chunk boundaries cleanly.
 * - Applies real `\b` backspace editing on the active line and never renders control tofu.
 */
class TerminalLineBuffer(
    private val maxLines: Int = DEFAULT_MAX_LINES
) {
    private val committed = ArrayDeque<TerminalLine>()
    private val currentRaw = StringBuilder()
    private val pendingEsc = StringBuilder()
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
        val input = if (pendingEsc.isNotEmpty()) {
            val combined = pendingEsc.toString() + chunk
            pendingEsc.setLength(0)
            combined
        } else {
            chunk
        }

        var i = 0
        val n = input.length
        while (i < n) {
            val ch = input[i]
            when {
                ch == '\b' -> {
                    if (!pendingOverwrite && currentRaw.isNotEmpty()) {
                        currentRaw.setLength(currentRaw.length - 1)
                        cachedCurrent = null
                        dirty = true
                    }
                    i++
                }
                ch == '\u0007' -> {
                    // Ignore BEL
                    i++
                }
                ch == '\u001B' -> {
                    if (i + 1 >= n) {
                        // Incomplete ESC at end of chunk: hold for next chunk
                        pendingEsc.append(ch)
                        break
                    }
                    val nextCh = input[i + 1]
                    if (nextCh == '[') {
                        // Scan CSI parameter bytes (`0x30..0x3F`) + intermediate (`0x20..0x2F`) until final (`0x40..0x7E`)
                        var j = i + 2
                        while (j < n && input[j].code !in 0x40..0x7E) {
                            j++
                        }
                        if (j >= n) {
                            // Incomplete CSI split across chunks: keep up to 24 chars for next chunk
                            if (n - i <= 24) {
                                pendingEsc.append(input, i, n)
                                break
                            }
                            i++
                            continue
                        }
                        val params = input.substring(i + 2, j)
                        val finalByte = input[j]
                        when (finalByte) {
                            'K' -> {
                                // Erase in line: K / 0K (cursor to EOL), 1K (SOL to cursor), 2K (entire line)
                                when (params) {
                                    "", "0" -> {
                                        if (pendingOverwrite) {
                                            currentRaw.setLength(0)
                                            pendingOverwrite = false
                                            cachedCurrent = null
                                            dirty = true
                                        }
                                        // When cursor is already at EOL (pendingOverwrite == false), 0K keeps currentRaw intact.
                                    }
                                    "1", "2" -> {
                                        currentRaw.setLength(0)
                                        pendingOverwrite = false
                                        cachedCurrent = null
                                        dirty = true
                                    }
                                }
                            }
                            'A' -> {
                                // Cursor up (e.g. `\x1b[1A` progress overwrite): re-open previous line if active line is empty
                                val steps = params.toIntOrNull()?.coerceIn(1, 4) ?: 1
                                if (currentRaw.isEmpty() && committed.isNotEmpty()) {
                                    repeat(steps.coerceAtMost(committed.size)) {
                                        val prev = committed.removeLast()
                                        currentId = prev.id
                                        currentRaw.setLength(0)
                                        currentRaw.append(prev.raw)
                                    }
                                    pendingOverwrite = true
                                    cachedCurrent = null
                                    dirty = true
                                }
                            }
                            'm' -> {
                                // SGR color/style sequence: keep verbatim in line for AnsiParser
                                if (pendingOverwrite) {
                                    currentRaw.setLength(0)
                                    pendingOverwrite = false
                                }
                                currentRaw.append(input, i, j + 1)
                                cachedCurrent = null
                                dirty = true
                            }
                            else -> {
                                // Ignore non-SGR cursor/screen control codes rather than showing raw garbage
                            }
                        }
                        i = j + 1
                    } else if (nextCh == ']') {
                        // OSC sequence: `\x1b]...\x07` or `\x1b]...\x1b\\`
                        var j = i + 2
                        var closed = false
                        while (j < n) {
                            if (input[j] == '\u0007') {
                                j++
                                closed = true
                                break
                            }
                            if (input[j] == '\u001B' && j + 1 < n && input[j + 1] == '\\') {
                                j += 2
                                closed = true
                                break
                            }
                            j++
                        }
                        if (!closed) {
                            if (n - i <= 128) {
                                pendingEsc.append(input, i, n)
                                break
                            }
                            i += 2
                            continue
                        }
                        i = j
                    } else {
                        // Non-CSI/OSC 2-char escape: skip cleanly
                        i += 2
                    }
                }
                ch == '\r' -> {
                    if (i + 1 < n && input[i + 1] == '\n') {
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
        pendingEsc.setLength(0)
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
