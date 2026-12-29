package dev.proxmark.pocket.commands

/** A command line built from a form, and what keeps it from being run. */
data class CommandLine(
    val line: String,
    val errors: List<String> = emptyList(),
    val warnings: List<String> = emptyList()
) {
    val runnable: Boolean get() = errors.isEmpty()
}

object CommandLineBuilder {
    /** Commands that read their arguments themselves: the rest of the line is passed on as typed. */
    private val rawArguments = setOf("script run", "data rawdemod", "reveng")
    private val hexDigits = Regex("[0-9A-Fa-f]*")
    private val integer = Regex("""[+-]?(\d+|0[xX][0-9A-Fa-f]+)""")
    private val decimal = Regex("""[+-]?\d+(\.\d+)?""")

    /**
     * [values] maps an option's key to what was entered for it; a flag is on when it has
     * any value. Options without a value are left out, so the client's defaults apply.
     */
    fun build(form: CommandForm, values: Map<String, List<String>>): CommandLine {
        val words = mutableListOf(form.command)
        val arguments = mutableListOf<String>()
        val raw = mutableListOf<String>()
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val passThrough = form.command in rawArguments
        var dashArgument = false

        for (option in form.options.sortedBy { if (it.kind == OptionKind.POSITIONAL) it.position else -1 }) {
            if (option.kind == OptionKind.NOTE) continue
            val entered = values[option.key].orEmpty().map { it.trim() }
                .map { if (passThrough) it else unquoted(it) }.filter { it.isNotEmpty() }
            val name = if (option.kind == OptionKind.POSITIONAL) option.placeholder else option.flag
            if (entered.isEmpty()) {
                if (option.required) errors += "$name is required"
                continue
            }
            if (entered.any(::unsafe)) {
                errors += "$name cannot contain \";\", line breaks or control characters: they end the command"
                continue
            }
            when (option.kind) {
                OptionKind.FLAG -> words += option.flag
                OptionKind.VALUE -> {
                    val given = if (option.repeatable) entered else entered.take(1)
                    for (value in given) {
                        check(option, name, value, warnings)
                        val word = quote(value)
                        if (word == null) errors += "$name cannot contain both spaces and quotes"
                        else words.apply { add(option.flag); add(word) }
                    }
                }
                OptionKind.POSITIONAL -> when {
                    // the script's name is read up to the first space, quotes included
                    form.command == "script run" && option.position == 0 -> {
                        if (entered[0].any { it.isWhitespace() }) errors += "$name cannot contain spaces"
                        else arguments += entered[0]
                    }
                    passThrough -> raw += entered
                    else -> {
                        val parts = if (option.repeatable) entered.flatMap { it.split(whitespace) } else entered.take(1)
                        for (part in parts) {
                            check(option, name, part, warnings)
                            val word = quote(part)
                            if (word == null) errors += "$name cannot contain both spaces and quotes"
                            else arguments += word
                            if (part.startsWith("-")) dashArgument = true
                        }
                    }
                }
                OptionKind.NOTE -> {}
            }
        }
        for (group in form.groups) {
            val chosen = group.keys.count { key -> values[key].orEmpty().any { it.isNotBlank() } }
            if (chosen > 1) errors += "Pick only one ${group.title.lowercase()}"
            if (chosen == 0 && group.required) errors += "Pick a ${group.title.lowercase()}"
        }
        // "-v -vv" would be three, one more than the client takes
        if ("-vv" in words) words.remove("-v")
        // a value such as -1 would otherwise be read as an option
        if (dashArgument) words += "--"
        val line = (words + arguments + raw).joinToString(" ")
        if (line.toByteArray(Charsets.UTF_8).size > MAX_LINE) errors += "The line is longer than the client accepts"
        return CommandLine(line, errors, warnings)
    }

    /**
     * Whether [value] would mean something else on a command line: the client splits at
     * every ";", quoted or not, and control characters act on the terminal it reads from.
     */
    fun unsafe(value: String): Boolean = value.any { it == ';' || (it.isISOControl() && it != '\t') }

    // the help's examples write quotes around values with spaces; they are not part of the value
    private fun unquoted(value: String): String {
        val quote = value.firstOrNull()?.takeIf { it == '"' || it == '\'' } ?: return value
        val inner = value.drop(1).dropLast(1)
        return if (value.length >= 2 && value.last() == quote && quote !in inner) inner else value
    }

    /** [value] as the client's argument splitter reads it back, or null when it cannot be written. */
    fun quote(value: String): String? {
        val quoted = value.any { it == ' ' || it == '\t' } || value.startsWith("\"") || value.startsWith("'")
        return when {
            !quoted -> value
            // any quote character ends a quoted word, and nothing escapes it
            value.any { it == '"' || it == '\'' } -> null
            else -> "\"$value\""
        }
    }

    private fun check(option: CommandOption, name: String, value: String, warnings: MutableList<String>) {
        when (option.type) {
            ValueType.HEX -> {
                val digits = value.filterNot { it.isWhitespace() }
                if (!hexDigits.matches(digits)) warnings += "$name expects hex digits"
                else if (digits.length % 2 != 0) warnings += "$name expects whole bytes (an even number of digits)"
            }
            ValueType.NUMBER -> {
                if (!integer.matches(value)) warnings += "$name expects a number"
                else option.range?.let { range ->
                    val number = value.toLongOrNull()
                    if (number != null && number !in range) warnings += "$name is outside ${range.first}-${range.last}"
                }
            }
            ValueType.DECIMAL -> if (!decimal.matches(value)) warnings += "$name expects a number"
            ValueType.TEXT -> {}
        }
    }

    private val whitespace = Regex("\\s+")
    private const val MAX_LINE = 4000
}
