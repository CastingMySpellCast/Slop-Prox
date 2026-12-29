package dev.proxmark.pocket.docs

/*
 * The subset of GitHub flavoured Markdown the Proxmark3 documentation uses.
 * Parsing is plain Kotlin; DocsScreen draws the result.
 */

internal sealed interface MdBlock {
    /** The text a search looks through, without markup. */
    val plain: String

    data class Heading(val level: Int, val text: String, val anchor: String) : MdBlock {
        override val plain get() = plainInline(text)
    }

    data class Paragraph(val text: String) : MdBlock {
        override val plain get() = plainInline(text)
    }

    data class Code(val text: String) : MdBlock {
        override val plain get() = text
    }

    /** [marker] is "•", a number with its dot, or a task box. */
    data class Item(val depth: Int, val marker: String, val text: String) : MdBlock {
        override val plain get() = plainInline(text)
    }

    data class Quote(val blocks: List<MdBlock>) : MdBlock {
        override val plain get() = blocks.joinToString("\n") { it.plain }
    }

    data class Table(val header: List<String>, val rows: List<List<String>>) : MdBlock {
        /** The rows as lines of Markdown, for where no grid can be drawn. */
        val asText get() = (listOf(header) + rows).joinToString("\n") { it.joinToString(" | ") }

        override val plain get() = (listOf(header) + rows).joinToString("\n") { row -> row.joinToString(" | ") { plainInline(it) } }
    }

    /** [link] is where a linked picture leads. */
    data class Image(val source: String, val alt: String, val link: String? = null) : MdBlock {
        override val plain get() = alt

        /** Stands for the picture where it is not drawn, and keeps what it leads to. */
        val asText get() = "[${alt.ifEmpty { "picture" }}](${link ?: source})"
    }

    data object Rule : MdBlock {
        override val plain get() = ""
    }
}

/** The text of a block as a search reads it, made once. */
internal class Searchable(val plain: String, val heading: Boolean) {
    val lower = plain.lowercase()
}

internal class MdDocument(val blocks: List<MdBlock>, anchors: Map<String, Int>) {
    val searchable: List<Searchable> by lazy { blocks.map { Searchable(it.plain, it is MdBlock.Heading) } }

    /** Heading slugs and HTML anchors to the index of the block they precede. */
    val anchors: Map<String, Int> = anchors

    val title: String? get() = blocks.filterIsInstance<MdBlock.Heading>().firstOrNull()?.plain?.takeIf { it.isNotBlank() }

    /** The block [anchor], already percent decoded, leads to; null when the document has no such place. */
    fun anchorIndex(anchor: String): Int? {
        val wanted = composed(anchor)
        val lower = wanted.lowercase()
        val letters = bare(lower)
        return anchors[anchor] ?: anchors[wanted] ?: anchors[lower]
            // hand written tables of contents are not always exact about punctuation
            ?: anchors.entries.firstOrNull { letters.isNotEmpty() && bare(it.key) == letters }?.value
            // a heading that grew since the link was written
            ?: anchors.entries.filter { it.key.startsWith("$lower-") }.minByOrNull { it.value }?.value
            // GitHub gives every page this one
            ?: 0.takeIf { lower == "top" }
    }

    private fun bare(anchor: String) = anchor.lowercase().filter { it.isLetterOrDigit() || it == '_' }
}

/** One spelling for an accented letter, however a file or a link wrote it. */
private fun composed(text: String) = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFC)

private val MARKS = setOf(
    CharCategory.NON_SPACING_MARK, CharCategory.COMBINING_SPACING_MARK, CharCategory.ENCLOSING_MARK
)

private val FENCE = Regex("^(\\s*)(`{3,}|~{3,})\\s*([^`]*)$")
private val HEADING = Regex("^ {0,3}(#{1,6})(?:\\s+(.*?))?\\s*$")
private val ITEM = Regex("^(\\s*)([-*+]|\\d{1,3}[.)])(?:\\s+(.*))?$")
private val RULE = Regex("^ {0,3}([-*_])(\\s*\\1){2,}\\s*$")
private val TABLE_DIVIDER = Regex("^\\s*\\|?\\s*:?-+:?\\s*(\\|\\s*:?-+:?\\s*)*\\|?\\s*$")
private val REFERENCE = Regex("^ {0,3}\\[([^\\]]+)]:\\s*<?([^\\s>]+)>?.*$")
private val FOOTNOTE = Regex("^ {0,3}\\[\\^([^\\]\\s]+)]:\\s*(.*)$", RegexOption.MULTILINE)
private val FOOTNOTE_MARK = Regex("\\[\\^([^\\]\\s]+)]")
private val COMMENT = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)
private val OPEN_COMMENT = Regex("<!--.*")
private val SHORT_REFERENCE = Regex("\\[((?:!\\[[^\\]\\[]*]\\([^()]*\\)|[^\\]\\[])+)](?:\\[([^\\]]*)])?(?![(:])")
private val HTML_LINK = Regex("<a\\s[^>]*?\\bhref\\s*=\\s*[\"']([^\"']+)[\"'][^>]*>(.*?)</a>", RegexOption.IGNORE_CASE)
private val ANCHOR_TAG = Regex("<a\\s+(?:name|id)\\s*=\\s*[\"']([^\"']+)[\"'][^>]*>(\\s*</a>)?", RegexOption.IGNORE_CASE)
private val IMG_TAG = Regex("<img\\b[^>]*>", RegexOption.IGNORE_CASE)
private val HTML_TAG = Regex("</?(a|b|i|u|p|br|hr|div|span|sub|sup|em|strong|code|kbd|center|details|summary|table|thead|tbody|tr|td|th|ul|ol|li|h[1-6]|font|pre|blockquote)\\b[^>]*>", RegexOption.IGNORE_CASE)

private fun attribute(tag: String, name: String): String? =
    Regex("\\b$name\\s*=\\s*[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE).find(tag)?.groupValues?.get(1)

/** The end of the code span opening at [at], or -1 when its backticks stay unmatched. */
private fun codeSpanEnd(text: String, at: Int): Int {
    val ticks = ticksAt(text, at)
    var i = at + ticks
    while (i < text.length) {
        if (text[i] != '`') {
            i++
            continue
        }
        val closing = ticksAt(text, i)
        if (closing == ticks) return i + closing
        i += closing
    }
    return -1
}

private fun ticksAt(text: String, at: Int): Int {
    var end = at
    while (end < text.length && text[end] == '`') end++
    return end - at
}

/** Where scanning goes on after [at], stepping over an escape or a whole code span. */
private fun next(text: String, at: Int): Int = when (text[at]) {
    '\\' -> at + 2
    '`' -> codeSpanEnd(text, at).takeIf { it > 0 } ?: (at + ticksAt(text, at))
    else -> at + 1
}

/** Replaces the matches of [regex] that do not start inside a code span. */
private fun replaceOutsideCode(text: String, regex: Regex, transform: (MatchResult) -> String): String {
    var match = regex.find(text) ?: return text
    val out = StringBuilder()
    var copied = 0
    var i = 0
    while (i < text.length) {
        if (match.range.first < i) match = regex.find(text, i) ?: break
        if (match.range.first == i) {
            out.append(text, copied, i).append(transform(match))
            copied = match.range.last + 1
            i = maxOf(copied, i + 1)
        } else {
            i = next(text, i)
        }
    }
    return out.append(text.substring(copied)).toString()
}

/** `[label](destination)` or, when [image], `![label](destination)`; [end] is past the closing parenthesis. */
private class Link(val image: Boolean, val label: String, val destination: String, val end: Int)

private fun linkAt(text: String, at: Int): Link? {
    val image = text[at] == '!'
    val open = if (image) at + 1 else at
    if (text.getOrNull(open) != '[') return null
    val close = matching(text, open, '[', ']')
    if (close < 0 || text.getOrNull(close + 1) != '(') return null
    val end = matching(text, close + 1, '(', ')')
    if (end < 0) return null
    val destination = text.substring(close + 2, end).trim()
        .substringBefore(" \"").trim().removeSurrounding("<", ">")
    return Link(image, text.substring(open + 1, close), destination, end + 1)
}

/** GitHub's anchor for a heading. */
internal fun slug(heading: String): String = buildString {
    for (c in composed(heading).trim().lowercase()) {
        when {
            c.isLetterOrDigit() || c == '-' || c == '_' || c.category in MARKS -> append(c)
            c == ' ' -> append('-')
        }
    }
}

internal fun parseMarkdown(source: String): MdDocument {
    var text = source.replace("\r\n", "\n").replace('\t', ' ')
    text = text.removePrefix("\uFEFF")
    val references = HashMap<String, String>()
    var fenced = false
    val lines = ArrayList<String>()
    // comments and link definitions are removed outside code only
    var comment = false
    // a note would be taken for a link definition and vanish; it is written out instead
    val notes = FOOTNOTE.findAll(text).map { it.groupValues[1] }.toSet()
    var inNote = false
    for (raw in text.split('\n')) {
        if (!comment && FENCE.matches(raw)) fenced = !fenced
        if (fenced || !comment && FENCE.matches(raw)) {
            lines.add(raw)
            continue
        }
        var line = raw
        if (comment) {
            val end = line.indexOf("-->")
            if (end < 0) continue
            line = line.substring(end + 3)
            comment = false
        }
        line = replaceOutsideCode(line, COMMENT) { "" }
        line = replaceOutsideCode(line, OPEN_COMMENT) {
            comment = true
            ""
        }
        val note = FOOTNOTE.matchEntire(line)
        // indented lines go on with the note above
        if (inNote && note == null) {
            if (line.isNotBlank() && line.startsWith("  ")) line = line.trimStart() else inNote = false
        }
        if (notes.isNotEmpty()) {
            if (note != null) {
                line = "Note ${note.groupValues[1]}: ${note.groupValues[2]}"
                lines.add("")
                inNote = true
            }
            line = replaceOutsideCode(line, FOOTNOTE_MARK) {
                if (it.groupValues[1] in notes) "[note ${it.groupValues[1]}]" else it.value
            }
        }
        val reference = REFERENCE.matchEntire(line)
        if (reference != null) {
            references[reference.groupValues[1].lowercase()] = reference.groupValues[2]
        } else {
            lines.add(line)
        }
    }
    val parser = MdParser(references)
    parser.parse(lines)
    return MdDocument(parser.blocks, parser.anchors)
}

private class MdParser(private val references: Map<String, String>) {
    val blocks = ArrayList<MdBlock>()
    val anchors = HashMap<String, Int>()
    private val used = HashMap<String, Int>()
    private val paragraph = StringBuilder()

    private fun heading(level: Int, raw: String) {
        val text = clean(raw.trimEnd().replace(Regex("\\s+#+$"), ""))
        val base = slug(plainInline(text))
        val count = used.merge(base, 1, Int::plus)!! - 1
        val anchor = if (count == 0) base else "$base-$count"
        anchors.putIfAbsent(anchor, blocks.size)
        blocks.add(MdBlock.Heading(level, text, anchor))
    }

    /** Outside code: takes anchors out, turns HTML pictures and links into Markdown and drops other tags. */
    private fun clean(line: String): String {
        if ('<' !in line) return expandReferences(line)
        var out = replaceOutsideCode(line, ANCHOR_TAG) {
            anchors.putIfAbsent(it.groupValues[1], blocks.size)
            ""
        }
        out = replaceOutsideCode(out, IMG_TAG) {
            val src = attribute(it.value, "src")
            if (src == null) "" else "![${attribute(it.value, "alt").orEmpty()}]($src)"
        }
        out = replaceOutsideCode(out, HTML_LINK) {
            val (href, label) = it.destructured
            if (label.isBlank()) "" else "[${label.trim()}]($href)"
        }
        out = replaceOutsideCode(out, HTML_TAG) {
            if (it.groupValues[1].equals("br", ignoreCase = true)) "\n" else ""
        }
        return expandReferences(out)
    }

    private fun expandReferences(line: String): String {
        if (references.isEmpty() || '[' !in line) return line
        return replaceOutsideCode(line, SHORT_REFERENCE) {
            val label = it.groupValues[1]
            val key = it.groupValues[2].ifEmpty { label }.lowercase()
            references[key]?.let { url -> "[$label]($url)" } ?: it.value
        }
    }

    /** The paragraph read so far, with the pictures in it as blocks of their own. */
    private fun flush() {
        if (paragraph.isEmpty()) return
        val text = paragraph.toString().trim()
        paragraph.clear()
        var from = 0
        fun prose(to: Int) {
            val before = text.substring(from, to).trim()
            if (before.isNotEmpty()) blocks.add(MdBlock.Paragraph(before))
        }
        var i = 0
        while (i < text.length) {
            val found = if (text[i] == '[' || text[i] == '!') linkAt(text, i) else null
            if (found == null) {
                i = next(text, i)
                continue
            }
            val picture = when {
                found.image -> MdBlock.Image(found.destination, found.label)
                // a link whose whole label is a picture; one with words as well stays a link
                else -> found.label.trim().let { label ->
                    val inner = if (label.startsWith("![")) linkAt(label, 0) else null
                    if (inner == null || inner.end != label.length) null
                    else MdBlock.Image(inner.destination, inner.label, found.destination)
                }
            }
            if (picture != null) {
                prose(i)
                blocks.add(picture)
                from = found.end
            }
            i = found.end
        }
        prose(text.length)
    }

    fun parse(lines: List<String>) {
        var i = 0
        var inList = false
        while (i < lines.size) {
            val line = lines[i]
            val fence = FENCE.matchEntire(line)
            if (fence != null) {
                flush()
                val indent = fence.groupValues[1].length
                val marker = fence.groupValues[2]
                val body = ArrayList<String>()
                i++
                while (i < lines.size) {
                    val closing = lines[i].trim()
                    if (closing.startsWith(marker) && closing.all { it == marker[0] }) break
                    body.add(lines[i].drop(minOf(indent, lines[i].takeWhile { it == ' ' }.length)))
                    i++
                }
                blocks.add(MdBlock.Code(body.joinToString("\n")))
                i++
                continue
            }
            if (line.isBlank()) {
                flush()
                i++
                continue
            }
            if (!inList && paragraph.isEmpty() && line.startsWith("    ")) {
                val body = ArrayList<String>()
                while (i < lines.size && (lines[i].startsWith("    ") || lines[i].isBlank())) {
                    body.add(lines[i].drop(4))
                    i++
                }
                blocks.add(MdBlock.Code(body.joinToString("\n").trimEnd()))
                continue
            }
            val heading = HEADING.matchEntire(line)
            if (heading != null) {
                flush()
                inList = false
                heading(heading.groupValues[1].length, heading.groupValues[2])
                i++
                continue
            }
            val trimmed = line.trim()
            if (paragraph.isNotEmpty() && (trimmed.all { it == '=' } || trimmed.length >= 2 && trimmed.all { it == '-' })) {
                val text = paragraph.toString().trim()
                paragraph.clear()
                heading(if (trimmed[0] == '=') 1 else 2, text)
                i++
                continue
            }
            if (RULE.matches(line)) {
                flush()
                inList = false
                blocks.add(MdBlock.Rule)
                i++
                continue
            }
            if ('|' in line && i + 1 < lines.size && '|' in lines[i + 1] && TABLE_DIVIDER.matches(lines[i + 1])) {
                flush()
                val header = cells(line)
                val rows = ArrayList<List<String>>()
                i += 2
                while (i < lines.size && '|' in lines[i] && lines[i].isNotBlank()) {
                    rows.add(cells(lines[i]).dropLastWhile { it.isEmpty() })
                    i++
                }
                // cells beyond the header are kept, some documents put links there
                val width = maxOf(header.size, rows.maxOfOrNull { it.size } ?: 0)
                fun widened(row: List<String>) = List(width) { row.getOrElse(it) { "" } }
                blocks.add(MdBlock.Table(widened(header), rows.map(::widened)))
                continue
            }
            if (trimmed.startsWith(">")) {
                flush()
                val quoted = ArrayList<String>()
                while (i < lines.size && lines[i].trim().startsWith(">")) {
                    quoted.add(lines[i].trim().removePrefix(">").removePrefix(" "))
                    i++
                }
                val inner = MdParser(references).apply { parse(quoted) }
                blocks.add(MdBlock.Quote(inner.blocks))
                continue
            }
            val item = ITEM.matchEntire(line)
            if (item != null) {
                flush()
                inList = true
                var body = item.groupValues[3]
                val bullet = item.groupValues[2]
                var marker = if (bullet.length == 1) "•" else bullet
                if (body.startsWith("[ ] ")) {
                    marker = "☐"
                    body = body.drop(4)
                } else if (body.startsWith("[x] ", ignoreCase = true)) {
                    marker = "☑"
                    body = body.drop(4)
                }
                i++
                // wrapped lines of the same item
                while (i < lines.size && lines[i].isNotBlank() && lines[i].startsWith(" ") &&
                    !ITEM.matches(lines[i]) && !FENCE.matches(lines[i]) && !lines[i].trim().startsWith(">") &&
                    !lines[i].trim().startsWith("|")
                ) {
                    body += " " + lines[i].trim()
                    i++
                }
                val depth = (item.groupValues[1].length / 2).coerceAtMost(4)
                blocks.add(MdBlock.Item(depth, marker, clean(body)))
                continue
            }
            if (!line.startsWith(" ")) inList = false
            val cleaned = clean(trimmed)
            if (cleaned.isNotBlank()) {
                if (paragraph.isNotEmpty() && !paragraph.endsWith("\n")) paragraph.append(' ')
                paragraph.append(cleaned)
                if (line.endsWith("  ") || line.endsWith("\\")) {
                    if (line.endsWith("\\")) paragraph.setLength(paragraph.length - 1)
                    paragraph.append('\n')
                }
            }
            i++
        }
        flush()
    }

    private fun cells(line: String): List<String> {
        val body = line.trim().removePrefix("|").let { if (it.endsWith("|") && !it.endsWith("\\|")) it.dropLast(1) else it }
        val out = ArrayList<String>()
        val cell = StringBuilder()
        var code = false
        var i = 0
        while (i < body.length) {
            val c = body[i]
            when {
                c == '\\' && i + 1 < body.length && body[i + 1] == '|' -> {
                    cell.append('|')
                    i++
                }
                c == '`' -> {
                    code = !code
                    cell.append(c)
                }
                c == '|' && !code -> {
                    out.add(clean(cell.toString().trim()))
                    cell.clear()
                }
                else -> cell.append(c)
            }
            i++
        }
        out.add(clean(cell.toString().trim()))
        return out
    }
}

/** A run of text of one style. [link] is the unresolved target. */
internal data class MdSpan(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val code: Boolean = false,
    val strike: Boolean = false,
    val link: String? = null
)

/** A bare address, with the parentheses that pair up inside it. */
private val URL = Regex("^https?://(?:[^\\s<>()\\[\\]`\"'“”‘’]|\\([^\\s()]*\\))+")

/** What ends a sentence, not the address written at its end. */
private const val AFTER_URL = ".,;:!?*…"

internal fun parseInline(text: String): List<MdSpan> {
    val out = ArrayList<MdSpan>()
    inline(text, MdSpan(""), out)
    return out
}

internal fun plainInline(text: String): String = parseInline(text).joinToString("") { it.text }

private fun inline(text: String, style: MdSpan, out: MutableList<MdSpan>) {
    val run = StringBuilder()
    fun flush() {
        if (run.isNotEmpty()) out.add(style.copy(text = run.toString()))
        run.clear()
    }
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c == '\\' && i + 1 < text.length && !text[i + 1].isLetterOrDigit() && !text[i + 1].isWhitespace()) {
            run.append(text[i + 1])
            i += 2
            continue
        }
        if (c == '`') {
            val end = codeSpanEnd(text, i)
            val ticks = ticksAt(text, i)
            if (end < 0) {
                run.append(text, i, i + ticks)
                i += ticks
            } else {
                flush()
                val body = text.substring(i + ticks, end - ticks)
                out.add(style.copy(text = if (body.startsWith(" ") && body.endsWith(" ") && body.isNotBlank()) body.substring(1, body.length - 1) else body, code = true))
                i = end
            }
            continue
        }
        if (c == '[' || c == '!') {
            val found = linkAt(text, i)
            if (found != null) {
                flush()
                // a picture inside a link leads where the link does
                val target = if (found.image) style.link ?: found.destination else found.destination
                inline(found.label.ifEmpty { found.destination }, style.copy(link = target), out)
                i = found.end
                continue
            }
        }
        if (c == '<') {
            val end = text.indexOf('>', i)
            val inner = if (end > 0) text.substring(i + 1, end) else ""
            if (inner.startsWith("http://") || inner.startsWith("https://")) {
                flush()
                out.add(style.copy(text = inner, link = inner))
                i = end + 1
                continue
            }
        }
        if (c == 'h' && style.link == null && (i == 0 || !text[i - 1].isLetterOrDigit())) {
            val url = URL.find(text.substring(i))?.value?.trimEnd { it in AFTER_URL }
            if (url != null && !url.endsWith("//")) {
                flush()
                out.add(style.copy(text = url, link = url))
                i += url.length
                continue
            }
        }
        if (c == '*' || c == '_' || c == '~') {
            val double = text.getOrNull(i + 1) == c
            val marker = if (double) "$c$c" else "$c"
            // an underscore inside a word, as in file_names, is just text
            val opens = (c != '~' || double) &&
                text.getOrNull(i + marker.length)?.isWhitespace() == false &&
                !(c == '_' && i > 0 && text[i - 1].isLetterOrDigit())
            if (opens) {
                var end = text.indexOf(marker, i + marker.length + 1)
                while (end > 0 && (text[end - 1].isWhitespace() ||
                        (c == '_' && text.getOrNull(end + marker.length)?.isLetterOrDigit() == true))
                ) {
                    end = text.indexOf(marker, end + 1)
                }
                if (end > 0) {
                    flush()
                    val styled = when {
                        c == '~' -> style.copy(strike = true)
                        double -> style.copy(bold = true)
                        else -> style.copy(italic = true)
                    }
                    inline(text.substring(i + marker.length, end), styled, out)
                    i = end + marker.length
                    continue
                }
            }
        }
        run.append(c)
        i++
    }
    flush()
}

private fun matching(text: String, open: Int, left: Char, right: Char): Int {
    var depth = 0
    var i = open
    while (i < text.length) {
        when (text[i]) {
            left -> depth++
            right -> if (--depth == 0) return i
        }
        // brackets in code or escaped do not count
        i = next(text, i)
    }
    return -1
}
