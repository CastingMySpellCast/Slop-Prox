package dev.proxmark.pocket.commands

/** A line of a command's examples and notes. */
data class CommandNote(
    /** The command line of an example, or the remark itself. */
    val text: String,
    /** What the example does, as its "-> ..." says. */
    val comment: String = "",
    val isExample: Boolean = false,
    /** An example that can be run as it stands, with nothing left to fill in. */
    val runnable: Boolean = false
)

object CommandNotes {
    private val arrow = Regex("""\s+(?:-+>|<-+)\s*""")
    // some remarks follow in brackets: "--rnd 45F5 (pm3 test key)"
    private val bracketed = Regex("""\s+\(([^()]*)\)$""")
    // <hex>, [tci], "04AABB...", ".bin|.eml" and "(on/off)" stand for something to type
    private val placeholder = Regex("""<[^>]*>|\[|\.\.\.|\||\([^()]*/[^()]*\)""")

    /** [notes] with the examples told apart: lines that start with a command of [commands]. */
    fun parse(notes: List<String>, commands: Set<String>): List<CommandNote> = notes.filter { it.isNotBlank() }.map { note ->
        val found = arrow.find(note)
        var line = (if (found == null) note else note.substring(0, found.range.first)).trim()
        if (!isCommand(line, commands)) return@map CommandNote(note.trim())
        val remark = bracketed.find(line)
        if (remark != null) line = line.substring(0, remark.range.first)
        CommandNote(
            text = line,
            comment = listOfNotNull(remark?.groupValues?.get(1), found?.let { note.substring(it.range.last + 1).trim() })
                .filter { it.isNotEmpty() }.joinToString(", "),
            isExample = true,
            runnable = !placeholder.containsMatchIn(line) && line.count { it == '"' } % 2 == 0 &&
                line.count { it == '\'' } % 2 == 0
        )
    }

    private fun isCommand(line: String, commands: Set<String>): Boolean {
        val words = line.split(' ').filter { it.isNotEmpty() }
        return (1..minOf(words.size, 5)).any { count ->
            // a one-word name such as "clear" also starts remarks
            words.take(count).joinToString(" ") in commands && (count > 1 || words.size == 1 || words[1].startsWith("-"))
        }
    }
}
