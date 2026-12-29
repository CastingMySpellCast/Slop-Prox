package dev.proxmark.pocket.flow

/** What a command did, in one sentence, for someone who does not read the client's output. */
/** [unchecked]: the client sent the write and cannot say whether the card took it. */
data class Verdict(val message: String, val ok: Boolean, val unchecked: Boolean = false)

object CommandVerdict {
    private val colors = Regex("\u001B\\[[0-9;]*[A-Za-z]")
    private val failedPart = Regex("\\(\\s*fail\\s*\\)")
    private val okPart = Regex("\\(\\s*ok\\s*\\)")
    // the block number that starts a row of a write table, such as "[=]   4 | 00 11 … | ( fail ) key B"
    private val tableRow = Regex("^\\S*\\s*(\\d+)\\s*\\|")

    // what `hf mfu restore` says when it leaves a part of the dump off the card
    private val leftOut = Regex(
        "Dump is bigger than the tag|special blocks not restored|uid and lock bytes not restored"
    )

    private class Refused(val count: Int, val onlyCardNumber: Boolean)

    // `hf mf restore` tries one key and then the other, so a block counts by whether any try took
    private fun failedParts(plain: String): Refused {
        val written = HashSet<String>()
        val refused = HashSet<String>()
        var unnumbered = 0
        unnumbered += plain.lineSequence().count { "failed to write block" in it }
        plain.lineSequence().forEach { line ->
            val failed = failedPart.containsMatchIn(line)
            val block = tableRow.find(line.trim())?.groupValues?.get(1)
            when {
                block == null -> if (failed) unnumbered++
                failed -> refused.add(block)
                okPart.containsMatchIn(line) -> written.add(block)
            }
        }
        val left = refused - written
        return Refused(unnumbered + left.size, unnumbered == 0 && left == setOf("0") && written.isNotEmpty())
    }

    // a block that was skipped, or never answered for, has no row that says so
    private fun gaps(plain: String) = "Skipping," in plain || "command execution time out" in plain ||
        "Dump file ends before" in plain || leftOut.containsMatchIn(plain)

    /** A restore that wrote everything but the card number, which only a magic card lets change. */
    fun refusedOnlyCardNumber(command: String, output: String): Boolean {
        val plain = colors.replace(output, "")
        return command.trim().lowercase().startsWith("hf mf restore") && failedParts(plain).onlyCardNumber &&
            !gaps(plain)
    }

    /** Null when there is nothing plain to say: the command reads, or the client did not tell. */
    fun of(command: String, output: String, ok: Boolean): Verdict? {
        val plain = colors.replace(output, "")
        // `auto` says this when neither band found a card, then records the raw signal
        if ("save a trace for you" in plain || "Failed both LF / HF SEARCH" in plain) {
            return Verdict(
                "No card was found. Lay it flat on the antenna, try the other side of the reader, then scan again.",
                false
            )
        }
        val line = command.trim().lowercase()
        if (!(line.startsWith("hf ") || line.startsWith("lf ")) || !CommandSafety.isDestructive(line)) return null
        val refused = failedParts(plain)
        val failed = refused.count
        val gaps = gaps(plain)
        return when {
            refusedOnlyCardNumber(line, plain) -> Verdict(
                "Written, except the card number (UID) in block 0. Only magic cards let that change.", true
            )
            failed > 0 -> Verdict(
                "The write failed: $failed ${if (failed == 1) "part" else "parts"} of the card " +
                    "${if (failed == 1) "was" else "were"} not written. Check that the card lies flat on the " +
                    "antenna and can be written, then try again." +
                    when {
                        !line.startsWith("hf mf restore") -> ""
                        "--ka" in line -> " A card used before may have keys of its own."
                        else -> " If the card already has keys of its own, choose a file with those keys and tick " +
                            "\"This card already has these keys\"."
                    },
                false
            )
            !ok || "Can't " in plain -> Verdict("The write failed. The reason is in the output.", false)
            gaps -> Verdict(
                "Not all of the card may have been written. Read it back to check; the output says what was left.",
                false
            )
            "( ok )" in plain -> Verdict("Written.", true)
            "Done!" in plain -> Verdict("Sent to the card. Scan it to check the result.", true, unchecked = true)
            else -> null
        }
    }
}
