package dev.proxmark.pocket.flow

/** What a command did, in one sentence, for someone who does not read the client's output. */
data class Verdict(val message: String, val ok: Boolean)

object CommandVerdict {
    private val colors = Regex("\u001B\\[[0-9;]*[A-Za-z]")
    private val failedPart = Regex("\\(\\s*fail\\s*\\)")

    /** Null when there is nothing plain to say: the command reads, or the client did not tell. */
    fun of(command: String, output: String, ok: Boolean): Verdict? {
        val plain = colors.replace(output, "")
        // `auto` says this when neither band found a card, then records the raw signal
        if ("save a trace for you" in plain) {
            return Verdict(
                "No card was found. Lay it flat on the antenna, try the other side of the reader, then scan again.",
                false
            )
        }
        val line = command.trim().lowercase()
        if (!(line.startsWith("hf ") || line.startsWith("lf ")) || !CommandSafety.isDestructive(line)) return null
        val failed = failedPart.findAll(plain).count()
        return when {
            failed > 0 -> Verdict(
                "The write failed: $failed ${if (failed == 1) "part" else "parts"} of the card " +
                    "${if (failed == 1) "was" else "were"} not written. Check that the card lies flat on the " +
                    "antenna and can be written, then try again.",
                false
            )
            !ok || "Can't " in plain -> Verdict("The write failed. The reason is in the output.", false)
            "( ok )" in plain -> Verdict("Written.", true)
            "Done!" in plain -> Verdict("Sent to the card. Scan it to check the result.", true)
            else -> null
        }
    }
}
