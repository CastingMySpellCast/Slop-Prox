package dev.proxmark.pocket.commands

import java.io.File

/** What a file argument takes, to offer the matching files first. */
enum class FileKind(val title: String, val extensions: Set<String>) {
    DUMP("Dumps", setOf("bin", "eml", "json", "mfd")),
    KEY("Key files", setOf("bin", "dic", "json", "key", "pem", "der")),
    DICTIONARY("Dictionaries", setOf("dic")),
    TRACE("Traces", setOf("trace")),
    SIGNAL("Signal captures", setOf("pm3")),
    SCRIPT("Scripts", setOf("lua", "cmd", "py")),
    ANY("Files", emptySet())
}

/**
 * [argument] is what goes on the command line, relative to the client's working folder or
 * absolute; [label] is the name shown for it.
 */
data class FileChoice(val argument: String, val bundled: Boolean, val label: String = argument)

object CommandFiles {
    private val filePlaceholders = setOf("<fn>", "<file>", "<fn w/o ext>", "<path>")
    private val outputCommands = setOf("save", "esave", "csave", "gsave", "gdmsave", "download", "dump")
    private val scriptFolders = listOf("luascripts", "cmdscripts", "pyscripts")

    /**
     * The kind of file [option] reads, or null when it takes no file of this phone: other
     * values, folders, names on the reader's own flash and files the command writes.
     */
    fun inputKind(command: String, option: CommandOption): FileKind? {
        if (option.kind != OptionKind.VALUE && option.kind != OptionKind.POSITIONAL) return null
        if (command == "script run") return FileKind.SCRIPT.takeIf { option.position == 0 }
        val help = option.help.lowercase()
        val takesFile = option.placeholder in filePlaceholders ||
            option.placeholder.endsWith("|path>") ||
            "--file" in option.flags
        if (!takesFile || command.startsWith("prefs ") || "--dir" in option.flags) return null
        if (onDevice(command, option) || isOutput(command, option)) return null
        return when {
            command == "trace load" -> FileKind.TRACE
            command == "data load" -> FileKind.SIGNAL
            // a list of passwords, which the help only calls "file name"
            command == "lf t55xx chk" -> FileKind.DICTIONARY
            "dictionary" in help || "*.dic" in help -> FileKind.DICTIONARY
            // a Nedap profile, not the keys its help mentions
            "profile" in help -> FileKind.ANY
            option.flags.any { it == "-k" || it == "--keys" || it == "--kf" || it == "--kfn" } ||
                "key" in help -> FileKind.KEY
            "dump" in help -> FileKind.DUMP
            command.substringAfterLast(' ') in setOf("restore", "view", "eload", "cload", "sim") -> FileKind.DUMP
            else -> FileKind.ANY
        }
    }

    // `mem spiffs` names are files on the reader, except the source of an upload and the target of a dump
    private fun onDevice(command: String, option: CommandOption): Boolean = when {
        command == "data diff" -> "--fa" in option.flags || "--fb" in option.flags
        !command.startsWith("mem spiffs ") -> false
        command == "mem spiffs upload" -> "--src" !in option.flags
        command == "mem spiffs dump" -> "--dest" !in option.flags
        else -> true
    }

    private fun isOutput(command: String, option: CommandOption): Boolean {
        val help = option.help.lowercase()
        if (option.flags.any { it == "--out" || it == "--output" || it == "--save" }) return true
        if ("load" !in help && (Regex("\\bsave\\b").containsMatchIn(help) || "output" in help)) return true
        if (command == "mem spiffs dump") return "--dest" in option.flags
        if (command in setOf("emv scan", "mqtt receive", "lf nedap create", "hw readmem", "hf mf isen")) return true
        return "-f" in option.flags && command.substringAfterLast(' ') in outputCommands
    }

    /**
     * What to type for [file], a file under [userDir], where the client runs. On a phone the
     * app's folder is reached through a link, so both are resolved before they are compared.
     */
    fun argumentFor(userDir: File, file: File): String = file.canonicalFile.relativeTo(userDir.canonicalFile).path

    /**
     * Files of [kind] the client finds: the user's own in [userDir], where it runs, then
     * the bundled ones in [shareDir]. With [everything], the user's files of any type.
     */
    fun list(userDir: File, shareDir: File, kind: FileKind, everything: Boolean = false): List<FileChoice> {
        fun matches(file: File) = kind.extensions.isEmpty() || file.extension.lowercase() in kind.extensions
        if (kind == FileKind.SCRIPT) {
            fun scripts(base: File, bundled: Boolean) = scriptFolders.flatMap { folder ->
                File(base, folder).walkTopDown().filter { it.isFile && matches(it) }
                    .map {
                        val name = it.relativeTo(File(base, folder)).path
                        FileChoice(scriptArgument(it) ?: name, bundled, name)
                    }
                    .toList()
            }
            return (scripts(userDir, false) + scripts(shareDir, true)).distinctBy { it.label }
                .sortedBy { it.label }
        }
        val own = userDir.walkTopDown()
            .maxDepth(USER_DEPTH)
            .onEnter { it == userDir || (it.name != "logs" && !it.name.startsWith(".")) }
            .filter { it.isFile && !it.name.startsWith(".") && it.name != "preferences.json" }
            .filter { everything || matches(it) }
            // key files share their extension with dumps: list each first where it belongs
            .sortedWith(compareBy<File> { misplaced(kind, it.name) }.thenByDescending { it.lastModified() })
            .map { FileChoice(it.relativeTo(userDir).path, bundled = false) }
            .toList()
        val (folder, pathOnly) = when (kind) {
            // the client looks dictionaries up by name
            FileKind.DICTIONARY -> "dictionaries" to false
            FileKind.TRACE, FileKind.SIGNAL -> "traces" to true
            else -> return own
        }
        val bundled = File(shareDir, folder).listFiles().orEmpty()
            .filter { it.isFile && matches(it) }
            .sortedBy { it.name.lowercase() }
            .map { FileChoice(if (pathOnly) it.absolutePath else it.name, bundled = true) }
        return own + bundled
    }

    // the client looks in the folder it runs in before the script folders, so a bare name can
    // start another file of that name; the name token ends at the first space
    private fun scriptArgument(file: File): String? = file.absolutePath.takeIf { path -> path.none { it.isWhitespace() } }

    /**
     * [line], a `script run`, with a script named as `script run` takes it replaced by its path
     * in the script folders, the user's own first. Left as it is when there is no such script.
     */
    fun withScriptPath(line: String, userDir: File, shareDir: File): String {
        val words = line.split(' ', limit = 4)
        val name = words.getOrNull(2)
        if (words.take(2) != listOf("script", "run") || name == null || name.startsWith("/") || name.startsWith("-")) {
            return line
        }
        // in the order the client tries them
        val kinds = listOf("lua" to "luascripts", "cmd" to "cmdscripts", "py" to "pyscripts")
        val typed = kinds.firstOrNull { name.endsWith(".${it.first}", ignoreCase = true) }
        val path = (typed?.let(::listOf) ?: kinds).firstNotNullOfOrNull { (extension, folder) ->
            val fileName = if (typed != null) name else "$name.$extension"
            listOf(userDir, shareDir).map { File(File(it, folder), fileName) }.firstOrNull { it.isFile }
        }?.let(::scriptArgument) ?: return line
        return (words.take(2) + path + words.drop(3)).joinToString(" ")
    }

    private fun misplaced(kind: FileKind, name: String): Boolean {
        val key = name.contains("key", ignoreCase = true)
        return kind == FileKind.DUMP && key || kind == FileKind.KEY && !key
    }

    private const val USER_DEPTH = 3
}
