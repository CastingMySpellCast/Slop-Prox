package dev.proxmark.pocket.nativebridge

import java.io.File

/** A key a running command reads by itself, rather than a line of text. */
enum class Pm3Key(val bytes: String) {
    ENTER("\n"),
    ESCAPE("\u001B"),
    UP("\u001B[A"),
    DOWN("\u001B[B"),
    RIGHT("\u001B[C"),
    LEFT("\u001B[D")
}

/** The question a running command waits on, with the answers it spells out. */
data class InputPrompt(
    val question: String,
    val answers: List<Answer> = emptyList()
) {
    /** [send] is the line to send, empty for Enter alone. */
    data class Answer(val label: String, val send: String)
}

/**
 * Reads what a command is asking from the last things it printed. Enter answers most
 * of these questions ("Press Enter to write the next card"), so Stop must not press it
 * while one is showing.
 */
object InputPrompts {
    /** How long output has to rest on an unfinished line before it is taken for a question. */
    const val SETTLE_MS = 200L

    /** The commands that read single keys, arrows and Esc included, while they run. */
    fun readsArrowKeys(command: String): Boolean = command.trim().lowercase().startsWith("hf iclass tagsim")

    /** Scripts read typed lines; the client's own commands only do where they ask. */
    fun isScript(command: String): Boolean = scriptName(command) != null

    /** A shell line, "!pm3" among them, runs programs that read what is typed. */
    fun isShell(command: String): Boolean = command.trimStart().startsWith("!")

    // the client takes unambiguous abbreviations
    private fun scriptName(command: String): String? =
        scriptRun.find(command.trim())?.groupValues?.get(1)

    /**
     * Whether [command] runs a Lua or Python script whose source reads lines, such as
     * "press Enter to program the card". An Enter meant to stop it could answer instead.
     */
    fun readsTypedLines(command: String, userDir: File, shareDir: File): Boolean {
        val name = scriptName(command) ?: return false
        return listOf(Triple("luascripts", ".lua", ::luaReads), Triple("pyscripts", ".py", ::pythonReads)).any { (dir, suffix, reads) ->
            val file = if (name.endsWith(suffix, ignoreCase = true)) name else name + suffix
            listOf(File(userDir, file), File(userDir, "$dir/$file"), File(shareDir, "$dir/$file"))
                .plus(listOfNotNull(File(file).takeIf { it.isAbsolute }))
                .any { it.isFile && it.length() < MAX_SCRIPT && reads(it.readText()) }
        }
    }

    /**
     * [tail] is the output [command] printed last, escape codes and all. Null while the
     * command is working, and when Enter is simply how it is stopped. Without
     * [anyOpenLine] only the wordings of a question count, not merely that a script
     * has left a line unfinished.
     */
    fun detect(tail: String, command: String, anyOpenLine: Boolean = true): InputPrompt? {
        val line = command.trim().lowercase()
        if (readsArrowKeys(line)) return null
        val lines = escapes.replace(tail, "").replace("\r\n", "\n").split('\n')
        // a line ended by CR is being redrawn, the command is busy
        if (lines.last().endsWith('\r')) return null
        // what stands before the cursor on its unfinished line
        val open = lines.last().substringAfterLast('\r').trim()
        val before = lines.dropLast(1).map { it.trimEnd('\r').substringAfterLast('\r').trim() }
            .filter { it.isNotEmpty() }
        val focus = open.ifEmpty { before.lastOrNull() ?: return null }
        // utils.input asks on the line above its " > ", other scripts above " --> "
        val question = if (focus == ">" || focus == "-->") before.lastOrNull() ?: focus else focus
        val asked = question.lowercase()
        val waiting = open.isNotEmpty()

        fun prompt(vararg answers: Pair<String, String>) =
            InputPrompt(question, answers.map { InputPrompt.Answer(it.first, it.second) })

        return when {
            waiting && yesNo.containsMatchIn(asked) -> prompt("Yes" to "y", "No" to "n")
            waiting && "(enter/n)" in asked -> prompt("Yes" to "", "No" to "n")
            "type 'q' and press enter" in asked -> prompt(
                *listOfNotNull("Continue" to "", ("Retry" to "r").takeIf { "type 'r'" in asked }, "Quit" to "q")
                    .toTypedArray()
            )
            enterTo.containsMatchIn(asked) ||
                enterLast.containsMatchIn(asked) && !stops.containsMatchIn(asked) -> prompt("Continue" to "")
            before.takeLast(4).any { "enter this line as given" in it.lowercase() } -> prompt()
            waiting && "(h/d)" in asked -> prompt("Hex" to "h", "Decimal" to "d")
            waiting && focus == ">" && default.containsMatchIn(question) -> {
                val value = default.find(question)!!.groupValues[1]
                if (value.equals("y", ignoreCase = true)) prompt("Yes" to "", "No" to "n")
                else prompt("Use $value" to "")
            }
            // any other unfinished line of a script is taken for a question
            anyOpenLine && waiting && isScript(line) -> prompt()
            else -> null
        }
    }

    private const val MAX_SCRIPT = 1_000_000L
    private val scriptRun = Regex("""^sc(?:r(?:i(?:pt?)?)?)?\s+r(?:un?)?\s+(\S+)""")
    // utils.input takes Enter for its default, as lf_em4100_bulk's "yes, program it".
    // utils.confirm wants a y or n, and where a script asks that first it also takes
    // an Enter that came too early.
    private fun luaReads(source: String): Boolean =
        luaRead.containsMatchIn(source) || luaInput.containsMatchIn(source) && !luaConfirm.containsMatchIn(source)

    private fun pythonReads(source: String): Boolean = pythonRead.containsMatchIn(source)

    private val luaRead = Regex("""\bio\.(stdin:)?read\s*\(""")
    private val luaInput = Regex("""\butils\.input\s*\(""")
    private val luaConfirm = Regex("""\butils\.confirm\s*\(""")
    private val pythonRead = Regex("""(?<![\w.])input\s*\(""")
    private val escapes = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]|\u001B\\][^\u0007\u001B]*(?:\u0007|\u001B\\\\)")
    private val yesNo = Regex("""\[y/n]|\(y/n\)|\(y or n\)|y\(es\)/n\(o\)""")
    private val enterTo = Regex("""\benter>?\s+to\s+(continue|program|write|create|retry)\b""")
    // a line may end by asking for Enter, but "Abort...... press Enter" says how to stop
    private val enterLast = Regex("""\bpress\s+<?enter>?\s*(\.*$|\.{2,})""")
    private val stops = Regex("""\b(abort|stop|exit|quit|interrupt|cancel)\b""")
    private val default = Regex("""\(default:\s*(.*?)\s*\)$""")
}
