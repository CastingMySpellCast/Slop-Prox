package dev.proxmark.pocket.flow

/**
 * The one place that decides whether a command line may run without a human tapping a confirm
 * button, and whether a typed value is safe to splice into a command at all.
 *
 * Every command the engine runs — including a custom command line from a user-authored
 * automation rule with `autoRun = true` — goes through [isDestructive] before it runs; a
 * destructive command always needs an explicit confirmation, regardless of what the caller or a
 * stored rule intended. [isAutoRunEligible] is a separate, narrower, default-deny allow-list: an
 * unrecognized command (including every `script run ...`, since a script's effects can't be
 * classified from its name alone) is never auto-run-eligible even if it isn't destructive.
 */
object CommandSafety {
    /**
     * Verbs that write, erase, reset or flash a card/device. Deliberately over-inclusive: a false
     * "this needs confirmation" costs one tap, a false "this is safe" can brick hardware.
     */
    private val destructiveTokens = setOf(
        "clone", "restore", "cload", "csetuid", "csetblk", "cgetblk", "cwipe", "gdmcfg", "gdmsetblk",
        "gdmwipe", "wipe", "write", "wrbl", "wrbyte", "setbl", "setblk", "setuid", "setmod",
        "flash", "erase", "format", "reset", "econfig", "unlock", "destroy", "upload"
    )

    // `sim` is intentionally not here: it drives the antenna as a fake card but never touches
    // the physical card/tag on it, matching how tools/TagWorkflowEngine already treats it
    // (isDestructive = false on its sim steps). It is also not on the auto-run allow-list below,
    // so it still always needs a plain tap — just not the stronger write-style confirmation.

    /** Any character that would let a typed value smuggle extra commands past the client's own splitter. */
    private val injectionChars = charArrayOf(';', '\n', '\r', '\u0000')

    private fun tokensOf(part: String): List<String> =
        part.trim().lowercase().split(Regex("\\s+")).filterNot { it.isEmpty() }

    /** True if any `;`-separated part of [command] contains a destructive verb as a whole token. */
    fun isDestructive(command: String): Boolean =
        command.split(';').any { part -> tokensOf(part).any { it in destructiveTokens } }

    // Default-deny: only these may run without a tap, and only when isDestructive is also false.
    private val autoRunPhrasePrefixes = listOf(
        "lf search", "lf read", "hf search", "trace list", "trace save", "emv scan", "piv scan",
        "nfc decode", "wiegand decode", "hw version", "hw status", "hw tune", "hw ping"
    )
    private val autoRunPrefixWords = setOf("data", "analyse")
    private val autoRunTailWords = setOf("info", "reader", "view", "dump", "detect", "demod")

    private fun isAllowListedPart(part: String): Boolean {
        val trimmed = part.trim().lowercase()
        if (autoRunPhrasePrefixes.any { trimmed == it || trimmed.startsWith("$it ") }) return true
        val tokens = tokensOf(part)
        if (tokens.isEmpty()) return false
        if (tokens.first() in autoRunPrefixWords) return true
        return tokens.any { it in autoRunTailWords }
    }

    /**
     * True only for a plain read-only command on the explicit allow-list — never for an unknown
     * command, a custom/script command, or anything [isDestructive] already flags.
     */
    fun isAutoRunEligible(command: String): Boolean {
        if (command.isBlank()) return false
        if (isDestructive(command)) return false
        val parts = command.split(';').map { it.trim() }.filterNot { it.isEmpty() }
        if (parts.isEmpty()) return false
        return parts.all { isAllowListedPart(it) }
    }

    /**
     * Null when [value] is safe to splice into a generated command (a filename, typed label, or
     * hex field a user entered); otherwise the reason it was refused. The client itself splits
     * input on `;` even inside quotes, and a newline ends a line early, so both must be rejected
     * here rather than merely sanitized — a silently-edited value could still name the wrong file.
     */
    fun rejectInjection(value: String): String? {
        val bad = value.firstOrNull { it in injectionChars }
        return when (bad) {
            ';' -> "Can't contain ';' — the client would treat the rest as a second command."
            '\n', '\r' -> "Can't contain a line break — the client would run it as a second command."
            '\u0000' -> "Can't contain a null byte."
            else -> null
        }
    }
}
