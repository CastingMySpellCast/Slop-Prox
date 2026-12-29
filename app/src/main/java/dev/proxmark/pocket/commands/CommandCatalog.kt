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
    /** What the client calls the category, such as "MIFARE Desfire RFIDs"; empty until it is asked. */
    var title = ""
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

/**
 * Every command of the client, arranged by the words of its name. [titles] are the client's
 * names for the categories, from [CommandDump].
 */
class CommandCatalog(docs: Collection<CommandDoc>, private val titles: Map<String, String> = emptyMap()) {
    val commands: Map<String, CommandDoc> = docs.associateBy { it.name }
    val root = CommandNode("", "")

    init {
        for (doc in commands.values) {
            val words = doc.name.split(' ')
            words.foldIndexed(root) { index, node, word ->
                node.child(word).also { child ->
                    if (index < words.lastIndex) child.title = titles[child.path].orEmpty()
                }
            }.command = doc
        }
    }

    fun node(path: String): CommandNode? =
        if (path.isEmpty()) root
        else path.split(' ').fold(root as CommandNode?) { node, word -> node?.get(word) }

    /**
     * Commands that have every word of [query] in their name, their description or what their
     * categories are called and known as ("desfire", "iso14443a"), names first.
     */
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
                else -> {
                    val about = "$name ${doc.description.lowercase()} ${categoryText(doc.name)}"
                    if (words.all { it in about }) 4 else return@mapNotNull null
                }
            }
            rank to doc
        }.sortedWith(compareBy({ it.first }, { it.second.name })).map { it.second }
    }

    /** With the commands the client has but commands.json does not list, and its category titles. */
    fun plus(extra: Collection<CommandDoc>, titles: Map<String, String> = emptyMap()): CommandCatalog {
        val missing = extra.filter { it.name !in commands }
        val all = this.titles + titles
        return if (missing.isEmpty() && all == this.titles) this else CommandCatalog(commands.values + missing, all)
    }

    // the titles and other names of every category above the command
    private fun categoryText(name: String): String {
        val words = name.split(' ')
        return (1 until words.size).joinToString(" ") { depth ->
            val path = words.take(depth).joinToString(" ")
            "${titles[path].orEmpty()} ${otherNames[path].orEmpty()}"
        }.lowercase()
    }

    companion object {
        // the client's command list cannot describe it: it is one command with a command line of its own
        internal val reveng = CommandDoc(
            name = "reveng", description = "CRC calculations with the RevEng software", offline = true,
            options = listOf("<args> options and values as RevEng takes them, such as -g -v 11223344"),
            usage = "reveng [<args>]..."
        )

        // what people call the tags behind a category, which its commands do not say
        private val otherNames = mapOf(
            "hf 14a" to "iso14443a iso 14443-a nfc-a",
            "hf 14b" to "iso14443b iso 14443-b nfc-b",
            "hf 15" to "iso15693 iso 15693 nfc-v icode",
            "hf emrtd" to "passport identity card",
            "hf felica" to "felica nfc-f suica",
            "hf iclass" to "iclass picopass hid",
            "hf mf" to "mifare classic",
            "hf mfdes" to "mifare desfire",
            "hf mfp" to "mifare plus",
            "hf mfu" to "mifare ultralight ntag amiibo",
            "hf topaz" to "nfc type 1 jewel",
            "emv" to "payment credit debit bank card",
            "lf em 410x" to "em4100 em4102",
            "lf hid" to "hid prox wiegand",
            "lf t55xx" to "t5577 t55x7",
            "mem" to "flash memory storage",
            "pm5 bwm" to "bluetooth wifi battery",
            "smart" to "smartcard contact chip iso7816 sim",
            "usart" to "bluetooth serial blueshark",
            "wiegand" to "facility code card number"
        )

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
                }.toList() + listOfNotNull(reveng.takeIf { !commands.has(it.name) })
            )
        }

        private fun JSONObject.strings(key: String): List<String> {
            val array = optJSONArray(key) ?: return emptyList()
            return List(array.length()) { array.getString(it) }
        }
    }
}
