package dev.proxmark.pocket.terminal

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration

/**
 * Parses ANSI SGR escape sequences emitted by the RRG/Iceman client into styled
 * Compose AnnotatedString spans, normalizing CRLF and in-place CR progress updates.
 */
object AnsiParser {
    private val oscRegex = Regex("""\u001B\][^\u0007\u001B]*(?:\u0007|\u001B\\)""")
    private val csiRegex = Regex("""\u001B\[([0-9;?]*)([A-Za-z])""")

    private val defaultFg = Color(0xFFF4EEE8)

    private val standardColors = arrayOf(
        Color(0xFF4A423E), // 30 black (lifted for dark bg readability)
        Color(0xFFFF6B6B), // 31 red
        Color(0xFF69DB7C), // 32 green
        Color(0xFFFFD43B), // 33 yellow
        Color(0xFF74C0FC), // 34 blue
        Color(0xFFDA77F2), // 35 magenta
        Color(0xFF66D9E8), // 36 cyan
        Color(0xFFE9E2DC)  // 37 white
    )

    private val brightColors = arrayOf(
        Color(0xFF8D827C), // 90 bright black / gray
        Color(0xFFFF8787), // 91 bright red
        Color(0xFF8CE99A), // 92 bright green
        Color(0xFFFFE066), // 93 bright yellow
        Color(0xFFA5D8FF), // 94 bright blue
        Color(0xFFE599F7), // 95 bright magenta
        Color(0xFF99E9F2), // 96 bright cyan
        Color(0xFFFFFFFF)  // 97 bright white
    )

    /**
     * Normalizes `\r\n` to `\n` and collapses bare `\r` progress overwrites within a line
     * while preserving text before a trailing `\r` when nothing follows to overwrite it.
     */
    fun normalizeCarriageReturns(raw: String): String {
        if (!raw.contains('\r')) return raw
        val normalized = raw.replace("\r\n", "\n")
        if (!normalized.contains('\r')) return normalized
        val out = StringBuilder(normalized.length)
        var lineStart = 0
        var pendingOverwrite = false
        for (ch in normalized) {
            when (ch) {
                '\r' -> pendingOverwrite = true
                '\n' -> {
                    out.append('\n')
                    lineStart = out.length
                    pendingOverwrite = false
                }
                else -> {
                    if (pendingOverwrite) {
                        out.setLength(lineStart)
                        pendingOverwrite = false
                    }
                    out.append(ch)
                }
            }
        }
        return out.toString()
    }

    fun stripAnsi(raw: String): String {
        val noOsc = oscRegex.replace(normalizeCarriageReturns(raw), "")
        return csiRegex.replace(noOsc, "")
            .replace("\u001B", "")
    }

    fun parse(raw: String): AnnotatedString {
        val cleaned = oscRegex.replace(normalizeCarriageReturns(raw), "")
        return buildAnnotatedString {
            var fg: Color? = null
            var bg: Color? = null
            var bold = false
            var dim = false
            var underline = false

            fun currentStyle(): SpanStyle? {
                if (fg == null && bg == null && !bold && !dim && !underline) return null
                val effectiveFg = when {
                    fg != null && dim -> fg!!.copy(alpha = 0.65f)
                    fg != null -> fg!!
                    dim -> defaultFg.copy(alpha = 0.65f)
                    else -> Color.Unspecified
                }
                return SpanStyle(
                    color = effectiveFg,
                    background = bg ?: Color.Unspecified,
                    fontWeight = if (bold) FontWeight.Bold else null,
                    textDecoration = if (underline) TextDecoration.Underline else null
                )
            }

            var cursor = 0
            for (match in csiRegex.findAll(cleaned)) {
                val start = match.range.first
                if (start > cursor) {
                    val segment = cleaned.substring(cursor, start)
                    val style = currentStyle()
                    if (style != null) {
                        val s = length
                        append(segment)
                        addStyle(style, s, length)
                    } else {
                        append(segment)
                    }
                }
                val paramsStr = match.groupValues[1]
                val finalByte = match.groupValues[2]
                if (finalByte == "m") {
                    val codes = if (paramsStr.isEmpty()) listOf(0)
                    else paramsStr.split(';').mapNotNull { it.toIntOrNull() }.ifEmpty { listOf(0) }
                    var i = 0
                    while (i < codes.size) {
                        when (val c = codes[i]) {
                            0 -> {
                                fg = null; bg = null; bold = false; dim = false; underline = false
                            }
                            1 -> bold = true
                            2 -> dim = true
                            4 -> underline = true
                            22 -> { bold = false; dim = false }
                            24 -> underline = false
                            in 30..37 -> fg = if (bold) brightColors[c - 30] else standardColors[c - 30]
                            38 -> {
                                // 256-color (38;5;n) or truecolor (38;2;r;g;b)
                                if (i + 2 < codes.size && codes[i + 1] == 5) {
                                    fg = color256(codes[i + 2])
                                    i += 2
                                } else if (i + 4 < codes.size && codes[i + 1] == 2) {
                                    fg = Color(
                                        codes[i + 2].coerceIn(0, 255),
                                        codes[i + 3].coerceIn(0, 255),
                                        codes[i + 4].coerceIn(0, 255)
                                    )
                                    i += 4
                                }
                            }
                            39 -> fg = null
                            in 40..47 -> bg = standardColors[c - 40].copy(alpha = 0.28f)
                            49 -> bg = null
                            in 90..97 -> fg = brightColors[c - 90]
                            in 100..107 -> bg = brightColors[c - 100].copy(alpha = 0.28f)
                        }
                        i++
                    }
                }
                cursor = match.range.last + 1
            }

            if (cursor < cleaned.length) {
                val tail = cleaned.substring(cursor)
                val style = currentStyle()
                if (style != null) {
                    val s = length
                    append(tail)
                    addStyle(style, s, length)
                } else {
                    append(tail)
                }
            }
        }
    }

    private fun color256(n: Int): Color {
        val code = n.coerceIn(0, 255)
        return when {
            code < 8 -> standardColors[code]
            code < 16 -> brightColors[code - 8]
            code < 232 -> {
                val idx = code - 16
                val r = (idx / 36) * 51
                val g = ((idx / 6) % 6) * 51
                val b = (idx % 6) * 51
                Color(r, g, b)
            }
            else -> {
                val gray = 8 + (code - 232) * 10
                Color(gray, gray, gray)
            }
        }
    }
}
