package dev.proxmark.pocket.terminal

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration

/**
 * Parses ANSI SGR escape sequences emitted by the RRG/Iceman client into styled
 * Compose AnnotatedString spans, normalizing CRLF and in-place CR progress updates.
 */
object AnsiParser {
    private val oscRegex = Regex("""\u001B\][^\u0007\u001B]*(?:\u0007|\u001B\\)""")
    private val csiRegex = Regex("""\u001B\[([0-9;?]*)([A-Za-z])""")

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
            var style = SgrStyle.PLAIN
            var cursor = 0
            fun appendRun(end: Int) {
                if (end <= cursor) return
                val from = length
                append(cleaned.substring(cursor, end))
                style.spanStyle()?.let { addStyle(it, from, length) }
            }
            for (match in csiRegex.findAll(cleaned)) {
                appendRun(match.range.first)
                val (params, finalByte) = match.destructured
                if (finalByte == "m" && '?' !in params) style = style.apply(params)
                cursor = match.range.last + 1
            }
            appendRun(cleaned.length)
        }
    }

    internal fun paletteColor(n: Int): Color {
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

/** The SGR attributes in effect, as a terminal keeps them between lines. */
internal data class SgrStyle(
    val fg: Int = DEFAULT,
    val bg: Int = DEFAULT,
    val bold: Boolean = false,
    val dim: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val inverse: Boolean = false,
    val strike: Boolean = false
) {
    /** Applies the parameters of one `CSI ... m` sequence. */
    fun apply(parameters: String): SgrStyle {
        val codes = parameters.split(';').flatMap { group ->
            val parts = group.split(':')
            // 38:5:n and 38:2::r:g:b carry their colour in sub-parameters
            if (parts.size > 1 && (parts[0] == "38" || parts[0] == "48")) parts.filter { it.isNotEmpty() }
            else listOf(parts[0])
        }.map { it.toIntOrNull() ?: 0 }
        var style = this
        var i = 0
        while (i < codes.size) {
            when (val c = codes[i]) {
                0 -> style = PLAIN
                1 -> style = style.copy(bold = true)
                2 -> style = style.copy(dim = true)
                3 -> style = style.copy(italic = true)
                4, 21 -> style = style.copy(underline = true)
                7 -> style = style.copy(inverse = true)
                9 -> style = style.copy(strike = true)
                22 -> style = style.copy(bold = false, dim = false)
                23 -> style = style.copy(italic = false)
                24 -> style = style.copy(underline = false)
                27 -> style = style.copy(inverse = false)
                29 -> style = style.copy(strike = false)
                in 30..37 -> style = style.copy(fg = c - 30)
                39 -> style = style.copy(fg = DEFAULT)
                in 40..47 -> style = style.copy(bg = c - 40)
                49 -> style = style.copy(bg = DEFAULT)
                in 90..97 -> style = style.copy(fg = c - 90 + 8)
                in 100..107 -> style = style.copy(bg = c - 100 + 8)
                38, 48 -> {
                    val colour = when (codes.getOrNull(i + 1)) {
                        5 -> codes.getOrNull(i + 2)?.coerceIn(0, 255)?.also { i += 2 }
                        2 -> if (i + 4 < codes.size) {
                            val (r, g, b) = listOf(codes[i + 2], codes[i + 3], codes[i + 4]).map { it.coerceIn(0, 255) }
                            i += 4
                            RGB or (r shl 16) or (g shl 8) or b
                        } else null
                        else -> null
                    } ?: break
                    style = if (c == 38) style.copy(fg = colour) else style.copy(bg = colour)
                }
            }
            i++
        }
        return style
    }

    fun spanStyle(): SpanStyle? {
        if (this == PLAIN) return null
        var foreground = when {
            fg == DEFAULT -> null
            fg >= RGB -> Color(0xFF000000.toInt() or (fg and 0xFFFFFF))
            // bold picks the bright variant of the eight base colours, as xterm does
            bold && fg < 8 -> AnsiParser.paletteColor(fg + 8)
            else -> AnsiParser.paletteColor(fg)
        }
        var background = when {
            bg == DEFAULT -> null
            bg >= RGB -> Color(0xFF000000.toInt() or (bg and 0xFFFFFF)).copy(alpha = BACKGROUND_ALPHA)
            else -> AnsiParser.paletteColor(bg).copy(alpha = BACKGROUND_ALPHA)
        }
        if (inverse) {
            val text = foreground ?: defaultFg
            foreground = background?.copy(alpha = 1f) ?: inverseFg
            background = text
        }
        if (dim) foreground = (foreground ?: defaultFg).copy(alpha = 0.65f)
        val decorations = listOfNotNull(
            TextDecoration.Underline.takeIf { underline },
            TextDecoration.LineThrough.takeIf { strike }
        )
        return SpanStyle(
            color = foreground ?: Color.Unspecified,
            background = background ?: Color.Unspecified,
            fontWeight = if (bold) FontWeight.Bold else null,
            fontStyle = if (italic) FontStyle.Italic else null,
            textDecoration = if (decorations.isEmpty()) null else TextDecoration.combine(decorations)
        )
    }

    /** The escape sequence that sets exactly this style. */
    fun sequence(): String {
        if (this == PLAIN) return "\u001B[0m"
        val codes = mutableListOf("0")
        if (bold) codes += "1"
        if (dim) codes += "2"
        if (italic) codes += "3"
        if (underline) codes += "4"
        if (inverse) codes += "7"
        if (strike) codes += "9"
        fun colour(value: Int, base: Int) {
            when {
                value == DEFAULT -> {}
                value >= RGB -> codes += "${base + 8};2;${value shr 16 and 255};${value shr 8 and 255};${value and 255}"
                value < 8 -> codes += "${base + value}"
                value < 16 -> codes += "${base + 60 + value - 8}"
                else -> codes += "${base + 8};5;$value"
            }
        }
        colour(fg, 30)
        colour(bg, 40)
        return "\u001B[" + codes.joinToString(";") + "m"
    }

    companion object {
        const val DEFAULT = -1
        private const val RGB = 0x1000000
        private const val BACKGROUND_ALPHA = 0.28f
        private val defaultFg = Color(0xFFF4EEE8)
        private val inverseFg = Color(0xFF1A1614)
        val PLAIN = SgrStyle()
    }
}
