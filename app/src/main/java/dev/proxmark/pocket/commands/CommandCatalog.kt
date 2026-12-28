package dev.proxmark.pocket.commands

import org.json.JSONObject

/** One command, as commands.json or the client's own help describes it. */
data class CommandDoc(
    val name: String,
    val description: String = "",
    val notes: List<String> = emptyList(),
    val offline: Boolean = false,
    /** One line per option, as the help prints them. */
    val options: List<String> = emptyList(),
    val usage: String = ""
)

/** One word of the command tree; a word can be a command and have subcommands. */
class CommandNode(val path: String, val word: String) {
    var command: CommandDoc? = null
        internal set
    private val branches = sortedMapOf<String, CommandNode>()

    /** Subcommands, those with subcommands of their own first. */
    val children: List<CommandNode> get() = branches.values.sortedBy { !it.isCategory }
    val isCategory: Boolean get() = branches.isNotEmpty()

    /** Commands here and below. */
    val size: Int get() = (if (command == null) 0 else 1) + branches.values.sumOf { it.size }

    operator fun get(word: String): CommandNode? = branches[word]

    internal fun child(word: String): CommandNode = branches.getOrPut(word) {
        CommandNode(if (path.isEmpty()) word else "$path $word", word)
    }
}

/** Every command of the client, arranged by the words of its name. */
class CommandCatalog(docs: Collection<CommandDoc>) {
    val commands: Map<String, CommandDoc> = docs.associateBy { it.name }
    val root = CommandNode("", "")

    init {
        for (doc in commands.values) {
            doc.name.split(' ').fold(root) { node, word -> node.child(word) }.command = doc
        }
    }

    fun node(path: String): CommandNode? =
        if (path.isEmpty()) root
        else path.split(' ').fold(root as CommandNode?) { node, word -> node?.get(word) }

    /** Commands whose name or description has every word of [query], names first. */
    fun search(query: String): List<CommandDoc> {
        val words = query.lowercase().split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        val phrase = words.joinToString(" ")
        return commands.values.mapNotNull { doc ->
            val name = doc.name.lowercase()
            val rank = when {
                name == phrase -> 0
                name.startsWith(phrase) -> 1
                words.all { it in name } -> 2
                words.all { it in name || it in doc.description.lowercase() } -> 3
                else -> return@mapNotNull null
            }
            rank to doc
        }.sortedWith(compareBy({ it.first }, { it.second.name })).map { it.second }
    }

    /** With the commands the client has but commands.json does not list. */
    fun plus(extra: Collection<CommandDoc>): CommandCatalog {
        val missing = extra.filter { it.name !in commands }
        return if (missing.isEmpty()) this else CommandCatalog(commands.values + missing)
    }

    companion object {
        fun parse(json: String): CommandCatalog {
            val commands = JSONObject(json).getJSONObject("commands")
            return CommandCatalog(
                commands.keys().asSequence().map { name ->
                    val entry = commands.getJSONObject(name)
                    CommandDoc(
                        name = name,
                        description = entry.optString("description").trim(),
                        notes = entry.strings("notes"),
                        offline = entry.optBoolean("offline"),
                        options = entry.strings("options"),
                        usage = entry.optString("usage").trim()
                    )
                }.toList()
            )
        }

        private fun JSONObject.strings(key: String): List<String> {
            val array = optJSONArray(key) ?: return emptyList()
            return List(array.length()) { array.getString(it) }
        }
    }
}
