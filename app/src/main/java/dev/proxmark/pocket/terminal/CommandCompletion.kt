package dev.proxmark.pocket.terminal

import dev.proxmark.pocket.commands.CommandCatalog
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** One option of a command as doc/commands.json describes it; positional when it has no flags. */
data class CompletionOption(val flags: List<String>, val value: String?, val help: String)

data class CompletionCommand(val description: String = "", val options: List<CompletionOption> = emptyList())

/** What could come next on a command line. */
data class Completion(
    /** The line as Tab leaves it: completed as far as every candidate agrees. */
    val tab: String,
    val candidates: List<Candidate> = emptyList(),
    /** What the argument under the cursor is, such as "<hex> key". */
    val hint: String? = null
) {
    /** [line] is the whole line once this candidate is taken. */
    data class Candidate(val label: String, val line: String, val help: String = "")
}

object CompletionIndex {
    private val option = Regex("""^(?:(-[^-\s,]+),?\s*)?(--[^\s,]+)?\s*(<[^>]*>)?\s*(.*)$""")

    fun parse(json: String): Map<String, CompletionCommand> {
        val commands = JSONObject(json).getJSONObject("commands")
        val listed = commands.keys().asSequence().associateWith { name ->
            val command = commands.getJSONObject(name)
            CompletionCommand(command.optString("description"), options(command.optJSONArray("options")))
        }
        // commands.json leaves it out, the client has it
        val reveng = CommandCatalog.reveng
        return if (reveng.name in listed) listed
        else listed + (reveng.name to CompletionCommand(reveng.description, emptyList()))
    }

    private fun options(lines: JSONArray?): List<CompletionOption> {
        val found = mutableListOf<CompletionOption>()
        for (i in 0 until (lines?.length() ?: 0)) {
            val line = lines!!.getString(i).trim()
            val match = option.find(line)?.takeIf { line.startsWith('-') || line.startsWith('<') }
            if (match == null) {
                // the client's help wraps onto lines of its own
                found.removeLastOrNull()?.let { found += it.copy(help = "${it.help} $line") }
                continue
            }
            val (short, long, value, help) = match.destructured
            found += CompletionOption(listOf(short, long).filter { it.isNotEmpty() }, value.ifEmpty { null }, help)
        }
        return found
    }
}

/**
 * Completes command words, options, choices and file names at the end of a line.
 * [available] are the commands the client offers now; [files] the names that fit an
 * argument, as they are typed.
 */
class CommandCompleter(
    private val available: List<String>,
    private val commands: Map<String, CompletionCommand>,
    private val files: (command: String, option: CompletionOption?) -> List<String>
) {
    private data class Word(val start: Int, val text: String)

    fun complete(line: String): Completion {
        // the client splits at every ';', quoted or not: only the last command is completed
        val from = line.lastIndexOf(';') + 1
        val (words, current) = split(line, from)
        val typed = words.map { it.text.lowercase() }

        val known = (typed.size downTo 1).firstNotNullOfOrNull { count ->
            val name = typed.take(count).joinToString(" ")
            available.firstOrNull { it == name }?.let { it to count }
        }
        val found = mutableListOf<Item>()
        var hint: String? = null

        // the next word of a longer command
        val prefix = typed.joinToString("") { "$it " }
        val next = available.asSequence()
            .filter { it.startsWith(prefix) }
            .map { it.substring(prefix.length).substringBefore(' ') }
            .distinct()
            .toList()
        next.forEach { word ->
            found += Item(word, commands[prefix + word]?.description?.substringBefore(". ").orEmpty())
        }
        if (next.isNotEmpty() && words.isNotEmpty()) found += Item("help", "List these commands")

        if (known != null) {
            val (command, count) = known
            val options = commands[command]?.options.orEmpty()
            val arguments = words.drop(count).map { it.text }
            val before = arguments.lastOrNull()?.let { optionNamed(options, it) }
            if (before?.value != null) {
                hint = "${before.value} ${before.help}"
                found += valuesFor(command, before)
            } else {
                val positional = options.firstOrNull { it.flags.isEmpty() }
                if (!current.text.startsWith("-")) {
                    when {
                        command == "script run" -> {
                            val name = positional.takeIf { arguments.isEmpty() }
                            hint = name?.let { "${it.value} ${it.help}" }
                            found += fileItems(command, name)
                        }
                        positional != null -> {
                            hint = "${positional.value} ${positional.help}"
                            if (positional.value.isFile()) found += fileItems(command, positional)
                        }
                        current.text.isNotEmpty() -> found += fileItems(command, null)
                    }
                }
                if (current.text.isEmpty() || current.text.startsWith("-")) {
                    val used = arguments.flatMap { optionsIn(options, it) }.toSet()
                    options.filter { it.flags.isNotEmpty() && it !in used }
                        .sortedBy { "-h" in it.flags }
                        .forEach { option ->
                            val flag = option.flags.firstOrNull { it.startsWith(current.text) } ?: return@forEach
                            found += Item(flag, listOfNotNull(option.value, option.help).joinToString(" "))
                        }
                }
            }
        }

        val partial = current.text
        val matches = found.filter { it.text.startsWith(partial, ignoreCase = true) }.distinctBy { it.text }
        val head = line.substring(0, current.start)
        val candidates = matches.mapNotNull { item ->
            val written = written(item.text) ?: return@mapNotNull null
            Completion.Candidate(item.text, "$head$written ", item.help)
        }
        return Completion(tab(line, head, partial, candidates), candidates, hint)
    }

    private data class Item(val text: String, val help: String = "")

    // readline: all of a single candidate, else what every candidate starts with
    private fun tab(line: String, head: String, partial: String, candidates: List<Completion.Candidate>): String {
        if (candidates.isEmpty()) return line
        candidates.singleOrNull()?.let { return it.line }
        var common = candidates.first().label
        for (candidate in candidates) common = common.commonPrefixWith(candidate.label, ignoreCase = true)
        if (common.length <= partial.length) return line
        val quote = candidates.any { candidate -> candidate.label.any { it.isWhitespace() } }
        return head + (if (quote) "\"" else "") + common
    }

    // a name the client would read back as something else cannot be written at all
    private fun written(text: String): String? = when {
        text.any { it == ';' || it == '"' || it == '\'' || it.isISOControl() } -> null
        text.any { it.isWhitespace() } -> "\"$text\""
        else -> text
    }

    // the words before the cursor and the one under it, split as the client splits them
    private fun split(line: String, from: Int): Pair<List<Word>, Word> {
        val words = mutableListOf<Word>()
        val text = StringBuilder()
        var start = -1
        var quoted = false
        for (i in from until line.length) {
            val c = line[i]
            val quote = c == '"' || c == '\''
            when {
                quoted -> if (quote) quoted = false else text.append(c)
                c.isWhitespace() -> {
                    if (start >= 0) words += Word(start, text.toString())
                    start = -1
                    text.setLength(0)
                }
                else -> {
                    if (start < 0) start = i
                    // quotes mean nothing inside an option
                    if (quote && line[start] != '-') quoted = true else text.append(c)
                }
            }
        }
        return words to if (start >= 0) Word(start, text.toString()) else Word(line.length, "")
    }

    private fun optionNamed(options: List<CompletionOption>, word: String): CompletionOption? {
        if (!word.startsWith("-")) return null
        return options.firstOrNull { word in it.flags }
            // short flags written together: the last one takes the value
            ?: word.takeIf { !it.startsWith("--") && it.length > 2 }
                ?.let { bundle -> options.firstOrNull { "-${bundle.last()}" in it.flags } }
    }

    // every option a word gives, with short flags that are written together
    private fun optionsIn(options: List<CompletionOption>, word: String): List<CompletionOption> =
        if (word.startsWith("-") && !word.startsWith("--") && word.length > 2) {
            word.drop(1).mapNotNull { optionNamed(options, "-$it") }
        } else {
            listOfNotNull(optionNamed(options, word))
        }

    private fun valuesFor(command: String, option: CompletionOption): List<Item> {
        val value = option.value.orEmpty()
        if (value.isFile()) return fileItems(command, option)
        val choices = value.removeSurrounding("<", ">").split('|')
        return if (choices.size > 1 && choices.none { ' ' in it }) choices.map { Item(it) } else emptyList()
    }

    private fun String?.isFile(): Boolean =
        this != null && (this in fileValues || endsWith("|path>"))

    private fun fileItems(command: String, option: CompletionOption?): List<Item> =
        files(command, option).map { Item(it) }

    private companion object {
        val fileValues = setOf("<fn>", "<file>", "<fn w/o ext>", "<path>", "<filename>")
    }
}

/** The names the client finds for a file argument, as they would be typed. */
class CompletionFiles(private val userDir: File, private val shareDir: File) {
    fun list(command: String, option: CompletionOption?): List<String> {
        val help = option?.help.orEmpty().lowercase()
        return when {
            command == "script run" && option != null -> scripts()
            // bundled traces are not found by name
            command == "trace load" -> own("trace") + bundled("traces", "trace").map { it.absolutePath }
            command == "data load" -> own("pm3") + bundled("traces", "pm3").map { it.name }
            "dictionary" in help || "*.dic" in help || command == "lf t55xx chk" -> dictionaries()
            else -> own(null)
        }
    }

    // what the user saved, newest first
    private fun own(extension: String?): List<String> = userDir.walkTopDown()
        .maxDepth(3)
        .onEnter { it == userDir || (it.name != "logs" && !it.name.startsWith(".")) }
        .filter { it.isFile && !it.name.startsWith(".") && it.name != "preferences.json" }
        .filter { extension == null || it.extension.equals(extension, ignoreCase = true) }
        .sortedByDescending { it.lastModified() }
        .map { it.relativeTo(userDir).path }
        .toList()

    private fun bundled(folder: String, extension: String): List<File> =
        File(shareDir, folder).listFiles().orEmpty()
            .filter { it.isFile && it.extension.equals(extension, ignoreCase = true) }
            .sortedBy { it.name.lowercase() }

    // dictionaries are found by name, wherever they are
    private fun dictionaries(): List<String> {
        val named = (File(userDir, "dictionaries").listFiles().orEmpty().filter { it.name.endsWith(".dic") } +
            bundled("dictionaries", "dic")).map { it.name }
        return (named + own("dic").filterNot { it.startsWith("dictionaries/") }).distinct().sorted()
    }

    private fun scripts(): List<String> {
        val folders = listOf("luascripts" to "lua", "pyscripts" to "py", "cmdscripts" to "cmd")
        val names = folders.flatMap { (folder, extension) ->
            listOf(userDir, shareDir).flatMap { File(it, folder).listFiles().orEmpty().toList() }
                .filter { it.isFile && it.extension == extension }
                .map { it.name }
        }.distinct()
        // the extension only matters where two scripts share a name
        val shared = names.groupingBy { it.substringBeforeLast('.') }.eachCount()
        return names.map { if (shared[it.substringBeforeLast('.')] == 1) it.substringBeforeLast('.') else it }
            // the client reads the name up to the first space
            .filter { name -> name.none { it.isWhitespace() } }
            .sorted()
    }
}
