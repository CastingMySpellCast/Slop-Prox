package dev.proxmark.pocket.commands

import dev.proxmark.pocket.terminal.AnsiParser

enum class OptionKind {
    /** A switch such as `-v`. */
    FLAG,
    /** A switch followed by a value, such as `-f <fn>`. */
    VALUE,
    /** A bare argument, such as `<hex>`. */
    POSITIONAL,
    /** A remark between options. */
    NOTE
}

enum class ValueType { TEXT, HEX, NUMBER, DECIMAL }

data class CommandOption(
    val kind: OptionKind,
    val flags: List<String> = emptyList(),
    val placeholder: String = "",
    val help: String = "",
    val required: Boolean = false,
    val repeatable: Boolean = false,
    /** Place among the positional arguments, in usage order. */
    val position: Int = -1
) {
    /** The same option keeps its key whether it was read from commands.json or from the client. */
    val key: String get() = flags.firstOrNull() ?: "#$position"

    /** The spelling written in a command line. */
    val flag: String get() = flags.firstOrNull { !it.startsWith("--") } ?: flags.firstOrNull().orEmpty()

    val label: String
        get() = listOf(flags.joinToString(", "), placeholder).filter { it.isNotEmpty() }.joinToString(" ")

    private val inner: String get() = placeholder.removeSurrounding("<", ">").removeSurrounding("[", "]")

    /** The values a placeholder such as `<plain|mac|encrypt>` allows, or none. */
    val choices: List<String>
        get() {
            val parts = inner.split('|', '/').map { it.substringBefore('(').trim() }
            if (parts.size < 2) return emptyList()
            val expanded = parts.flatMap { part ->
                val range = keyRange.matchEntire(part) ?: return@flatMap listOf(part)
                val (prefix, from, to) = range.destructured
                (from.toInt()..to.toInt()).map { "$prefix$it" }
            }
            return expanded.takeIf { list ->
                list.all { simpleWord.matches(it) && it.lowercase() !in typeWords }
            }.orEmpty()
        }

    /** The bounds of a placeholder such as `<0-7>` or `<1..14>`. */
    val range: LongRange?
        get() = numberRange.matchEntire(inner)?.destructured?.let { (from, to) -> from.toLong()..to.toLong() }

    val type: ValueType
        get() {
            val lower = inner.lowercase()
            return when {
                range != null -> ValueType.NUMBER
                choices.isNotEmpty() -> ValueType.TEXT
                lower in decimalWords -> ValueType.DECIMAL
                lower in numberWords -> ValueType.NUMBER
                lower == "hex" || lower == "4hex" || lower.startsWith("hex ") -> ValueType.HEX
                else -> ValueType.TEXT
            }
        }

    /** The default the help text names, such as "95" for "(def 95)". */
    val default: String?
        get() {
            bracketDefault.findAll(help).forEach { match ->
                val value = match.groupValues[1].replace("`", "").trim()
                if (value.isNotEmpty()) return value
            }
            return plainDefault.find(help)?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }
        }

    /** A flag the help marks as what happens anyway, such as "Input key A (def)". */
    val isDefaultFlag: Boolean get() = kind == OptionKind.FLAG && flagDefault.containsMatchIn(help)

    private companion object {
        val keyRange = Regex("""([A-Za-z]*?)(\d{1,2})\.\.[A-Za-z]*?(\d{1,2})""")
        val numberRange = Regex("""(\d+)\s*(?:-|\.\.)\s*(\d+)""")
        val simpleWord = Regex("""[A-Za-z0-9_.+-]+""")
        val typeWords = setOf(
            "hex", "dec", "decimal", "bin", "int", "pem", "der", "der-b64", "der-hex", "scalar-b64",
            "scalar-hex", "path", "fn", "file", "str", "name", "num", "txt", "..."
        )
        val numberWords = setOf(
            "dec", "decimal", "int", "ms", "us", "sec", "n", "num", "nr", "number", "idx", "index",
            "cycles", "mah", "mv", "db", "dbm", "dec, ms", "dec id"
        )
        val decimalWords = setOf("float", "dbl")
        val bracketDefault = Regex("""\(\s*(?:default|deft?)\b\s*[:=]?([^)]*)\)""", RegexOption.IGNORE_CASE)
        val plainDefault = Regex(
            """\bdefault\s*[:=]\s*`?([^\s,;()`]+)|\bdefault\s+(-?\d+(?:\.\d+)?\b|0x[0-9A-Fa-f]+\b|[0-9A-F]{4,}\b)""",
            RegexOption.IGNORE_CASE
        )
        val flagDefault = Regex("""\(\s*(?:default|def)\s*\)""", RegexOption.IGNORE_CASE)
    }
}

/** Options that exclude each other. */
data class OptionGroup(val title: String, val keys: List<String>, val required: Boolean = false)

data class CommandForm(
    val command: String,
    val options: List<CommandOption>,
    val groups: List<OptionGroup> = emptyList(),
    /** What the parser could not place; empty for every command of the bundled client. */
    val problems: List<String> = emptyList()
) {
    /** Options that start switched on: the app can only stop a run it stays attached to. */
    val initialValues: Map<String, List<String>>
        get() = options.filter { it.kind == OptionKind.FLAG && "--interactive" in it.flags }
            .associate { it.key to listOf("on") }
}

/** Builds a form from the option and usage lines of a command's help. */
object CommandFormParser {
    private val flagAt = Regex("""^(-[^-\s,]|--[^\s,=]+)(?=$|\s|,)""")
    private val groupedFlags = Regex("""^-([^-\s\[\]]+)\[([^\s\[\]]+)]$""")
    private val argumentStart = Regex(""" (?=\[|<|-)""")
    private val sizeFlags = setOf("--mini", "--1k", "--2k", "--4k", "--ul")
    private val downlinkFlags = setOf("--r0", "--r1", "--r2", "--r3")
    private val demodFlags = setOf("--ab", "--am", "--ar", "--fs", "--nr", "--p1", "--p2")
    // the usage shows a card size as optional, but these have no default
    private val sizeRequired = setOf("hf mf sim", "hf mf staticnested")

    private class Entry(
        val kind: OptionKind,
        val flags: List<String> = emptyList(),
        var placeholder: String = "",
        var help: String = ""
    ) {
        var required = false
        var repeatable = false
        var position = -1
        var used = false
    }

    // the client's `arg_litn("v", "verbose", 0, 2, ...)`
    private val verboseTwice = setOf(
        "lf nedap auth", "hf 14a ndefread", "hf mf ndefread", "hf fido reg", "hf fido make", "hf fido assert",
        "lf em 4x05 view", "hf mfp initp", "hf mfp ndefread"
    )

    fun parse(doc: CommandDoc): CommandForm {
        val entries = doc.options.map { it.trim() }.filter { it.isNotEmpty() }.map { entry(it) }.toMutableList()
        val problems = mutableListOf<String>()
        var positions = 0

        fun find(flag: String) = entries.firstOrNull { flag in it.flags }

        fun use(flag: String, value: String?, required: Boolean, repeat: Boolean) {
            val entry = find(flag)
            if (entry == null) {
                problems += "usage flag $flag has no option line"
                return
            }
            if (entry.used) {
                entry.repeatable = true
                return
            }
            entry.used = true
            entry.required = required
            entry.repeatable = repeat
            if (value != null) {
                entry.placeholder = value
                entry.help = entry.help.removePrefix(value).trim()
            }
        }

        fun usePositional(placeholder: String, required: Boolean, repeat: Boolean) {
            val again = entries.firstOrNull { it.kind == OptionKind.POSITIONAL && it.used && it.placeholder == placeholder }
            if (again != null) {
                again.repeatable = true
                return
            }
            val entry = entries.firstOrNull { it.kind == OptionKind.POSITIONAL && !it.used && it.placeholder == placeholder }
                ?: Entry(OptionKind.POSITIONAL, placeholder = placeholder).also { entries += it }
            entry.used = true
            entry.required = required
            entry.repeatable = repeat
            entry.position = positions++
        }

        // these count -v twice, which their usage lines do not show
        if (doc.name in verboseTwice && find("-v") != null) {
            entries += Entry(OptionKind.FLAG, listOf("-vv"), help = "Even more detail").also { it.used = true }
        }

        val tokens = usageTokens(doc.usage)
        var i = 0
        while (i < tokens.size) {
            var token = tokens[i++]
            val grouped = groupedFlags.matchEntire(token)
            if (grouped != null) {
                grouped.groupValues[1].forEach { use("-$it", null, required = true, repeat = false) }
                grouped.groupValues[2].forEach { use("-$it", null, required = false, repeat = false) }
                continue
            }
            val repeat = token.endsWith("...")
            if (repeat) token = token.removeSuffix("...")
            when {
                token.startsWith("[") -> {
                    val body = token.removePrefix("[").removeSuffix("]").trim()
                    when {
                        body.startsWith("-") -> {
                            val flag = body.substringBefore(' ')
                            val value = body.substringAfter(' ', "").trim().ifEmpty { null }
                            if (value == null && flag.length > 2 && !flag.startsWith("--")) {
                                flag.drop(1).forEach { use("-$it", null, required = false, repeat = repeat) }
                            } else {
                                use(flag, value, required = false, repeat = repeat)
                            }
                        }
                        body.startsWith("<") -> usePositional(body, required = false, repeat = repeat)
                        else -> problems += "unknown usage part $token"
                    }
                }
                token.startsWith("-") -> {
                    if (token.length > 2 && !token.startsWith("--")) {
                        token.drop(1).forEach { use("-$it", null, required = true, repeat = false) }
                        continue
                    }
                    // a required option's value is the next word, when its help line starts with it
                    val next = tokens.getOrNull(i)?.removeSuffix("...")
                    val entry = find(token)
                    if (next != null && entry != null && !next.startsWith("-") && entry.help.startsWith(next)) {
                        use(token, next, required = true, repeat = tokens[i].endsWith("..."))
                        i++
                    } else {
                        use(token, null, required = true, repeat = repeat)
                    }
                }
                token.startsWith("<") -> usePositional(token, required = true, repeat = repeat)
                // words of a remark inside the usage line
            }
        }

        for (entry in entries) {
            if (entry.kind == OptionKind.FLAG && !entry.used && "-h" !in entry.flags) {
                problems += "option ${entry.flags.first()} is not in the usage"
                if (entry.help.startsWith("<")) entry.placeholder = entry.help.substringBefore('>') + ">"
            }
            if (entry.kind == OptionKind.POSITIONAL && !entry.used) {
                problems += "argument ${entry.placeholder} is not in the usage"
                entry.position = positions++
            }
        }

        val options = entries.filterNot { "-h" in it.flags }.map {
            CommandOption(
                kind = if (it.kind == OptionKind.FLAG && it.placeholder.isNotEmpty()) OptionKind.VALUE else it.kind,
                flags = it.flags,
                placeholder = it.placeholder,
                help = it.help,
                required = it.required,
                repeatable = it.repeatable,
                position = it.position
            )
        }
        return CommandForm(doc.name, options, groups(doc.name, options), problems)
    }

    /**
     * The `<command> -h` output of the client, which is exact for the client that runs
     * where commands.json can lag behind its sources.
     */
    fun parseHelp(name: String, output: String): CommandDoc? {
        val lines = AnsiParser.stripAnsi(output).replace("\r", "").split('\n')
        val usageAt = lines.indexOfFirst { it.trim() == "usage:" }
        if (usageAt < 0) return null
        val optionsAt = lines.drop(usageAt).indexOfFirst { it.trim() == "options:" }.let { if (it < 0) -1 else it + usageAt }
        if (optionsAt < 0) return null
        val notesAt = lines.drop(optionsAt).indexOfFirst { it.trim() == "examples/notes:" }
            .let { if (it < 0) lines.size else it + optionsAt }

        val options = mutableListOf<String>()
        for (line in lines.subList(optionsAt + 1, notesAt)) {
            if (line.isBlank()) continue
            val indent = line.indexOfFirst { it != ' ' }
            // a wrapped help text is indented to its column
            if (indent > 4 && options.isNotEmpty()) options[options.lastIndex] += " " + line.trim()
            else options += line.trim()
        }
        return CommandDoc(
            name = name,
            description = lines.take(usageAt).map { it.trim() }
                .filter { it.isNotEmpty() && !it.endsWith("$name -h") }
                .joinToString(" "),
            notes = if (notesAt < lines.size) {
                lines.drop(notesAt + 1).map { it.trim() }.dropLastWhile { it.isEmpty() }
            } else {
                emptyList()
            },
            options = options,
            usage = lines.subList(usageAt + 1, optionsAt).joinToString(" ").trim().replace(Regex("\\s+"), " ")
        )
    }

    /** [read] from the client's help, keeping the wording commands.json has for the command. */
    fun merge(listed: CommandDoc?, read: CommandDoc): CommandDoc = listed?.copy(
        description = listed.description.ifEmpty { read.description },
        notes = read.notes.ifEmpty { listed.notes },
        options = read.options,
        usage = read.usage
    ) ?: read

    private fun entry(line: String): Entry = when {
        line.startsWith("-") -> {
            val flags = mutableListOf<String>()
            var rest = line
            while (true) {
                val match = flagAt.find(rest) ?: break
                flags += match.value
                rest = rest.substring(match.value.length)
                val more = rest.startsWith(",")
                rest = rest.removePrefix(",").trimStart()
                if (!more) break
            }
            if (flags.isEmpty()) Entry(OptionKind.NOTE, help = line)
            else Entry(OptionKind.FLAG, flags = flags, help = rest)
        }
        line.startsWith("<") && '>' in line -> {
            val end = line.indexOf('>') + 1
            Entry(OptionKind.POSITIONAL, placeholder = line.substring(0, end), help = line.substring(end).trim())
        }
        else -> Entry(OptionKind.NOTE, help = line)
    }

    // splits at spaces outside [..] and <..>; "<[0-9A-Z<]>" only closes at ">"
    private fun usageTokens(usage: String): List<String> {
        val start = argumentStart.find(usage) ?: return emptyList()
        val text = usage.substring(start.range.last + 1).trim()
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var depth = 0
        var angle = false
        for (c in text) {
            if (angle) {
                current.append(c)
                if (c == '>') angle = false
                continue
            }
            when {
                c == '<' -> { angle = true; current.append(c) }
                c == '[' -> { depth++; current.append(c) }
                c == ']' -> { depth--; current.append(c) }
                c == ' ' && depth <= 0 -> {
                    if (current.isNotEmpty()) tokens += current.toString()
                    current.clear()
                }
                else -> current.append(c)
            }
        }
        if (current.isNotEmpty()) tokens += current.toString()
        return tokens
    }

    private fun groups(command: String, options: List<CommandOption>): List<OptionGroup> {
        fun flagsIn(set: Set<String>) = options.filter { it.kind == OptionKind.FLAG && it.flags.any { flag -> flag in set } }
            .map { it.key }
        val groups = mutableListOf<OptionGroup>()
        flagsIn(sizeFlags).takeIf { it.size > 1 }?.let { groups += OptionGroup("Card size", it, command in sizeRequired) }
        flagsIn(downlinkFlags).takeIf { it.size > 1 }?.let { groups += OptionGroup("Downlink mode", it) }
        if (command == "data rawdemod") {
            groups += OptionGroup("Modulation", flagsIn(demodFlags), required = true)
        }
        val keyA = options.firstOrNull { it.kind == OptionKind.FLAG && "-a" in it.flags && "key a" in it.help.lowercase() }
        val keyB = options.firstOrNull { it.kind == OptionKind.FLAG && "-b" in it.flags && "key b" in it.help.lowercase() }
        if (keyA != null && keyB != null) groups += OptionGroup("Key type", listOf(keyA.key, keyB.key))
        return groups
    }
}
