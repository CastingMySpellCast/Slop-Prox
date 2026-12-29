package dev.proxmark.pocket.tools

import dev.proxmark.pocket.terminal.AnsiParser

/**
 * Live execution stage HUD parsed from streaming `hf mf autopwn`, `hardnested`,
 * `staticnested`, `darkside`, `fchk`, `chk`, and `hf iclass loclass` console output.
 */
data class AutopwnStageState(
    val active: Boolean = false,
    val commandTitle: String = "",
    val stageLabel: String = "Starting…",
    val detail: String = "",
    val cpuCores: Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
    val simdLabel: String? = null,
    val keysRecovered: Int = 0,
    val startedAtMs: Long = 0L,
    /** The highest stage reached so far; see [AutopwnHudParser.ingest]. */
    internal val rank: Int = 0
)

object AutopwnHudParser {
    private val simdCoreRe = Regex("""using\s+(\d+)\s+threads\s+and\s+([A-Za-z0-9_-]+)\s+SIMD""", RegexOption.IGNORE_CASE)
    // autopwn's own end-of-attack summary when it gives up with some keys already recovered, e.g.
    // "Keeping the 31 keys recovered so far" (cmdhfmf.c); there is no real "found N / M keys" line
    // anywhere in the client -- the per-key lines below are its only other count-bearing output.
    private val keepingKeysRe = Regex("""keeping\s+the\s+(\d+)\s+keys?\s+recovered""", RegexOption.IGNORE_CASE)
    private val foundSingleKeyRe = Regex("""found\s+(?:valid\s+)?key\s*\[""", RegexOption.IGNORE_CASE)
    // autopwn names every key once here; the attack that found it may have printed it already
    private val autopwnKeyRe =
        Regex("""target sector\s+\d+\s+key type\s+[ab]\s+--\s+found valid key\s*\[""", RegexOption.IGNORE_CASE)
    // the keys `mf_nested` and `mf_static_nested` have left to try (mifarehost.c)
    private val candidatesRe = Regex("""found\s+\d+\s+key candidate""")
    // the commands that move from one attack to another, or are one of those that print no banner
    private val attackTitles = setOf("Smart Autopwn", "Darkside Attack", "Nested Attack", "StaticNested Attack")
    // the real per-block read progress while dumping a card, e.g. "Sector...  3 block... 12 ( ok )"
    // (cmdhfmf.c); loose enough to survive the column padding the client varies by sector number.
    private val sectorProgressRe = Regex("""sector\.\.\.\s*(\d+)\s+block""", RegexOption.IGNORE_CASE)
    // the client's own announcement on entering a sub-attack, e.g. "--- Enter hardnested key
    // recovery mode ---" or "--- Enter dictionary recovery mode ---" (cmdhfmf.c). A word that
    // merely appears elsewhere -- the final key table's legend ("N:Nested", "H:Hardnested") or a
    // found-key annotation ("used for nested / hardnested attack") -- never matches this, so it
    // cannot move the stage on its own.
    private val enterModeRe = Regex("""enter\s+([a-z ]{1,40}?)\s+(?:key\s+)?recovery mode""", RegexOption.IGNORE_CASE)

    // every attack this HUD can show, from the first key check to the final dump; once a later
    // one is reached nothing that matches an earlier one -- a legend, a summary, a retry notice
    // naming the sub-attack it gave up on -- can move the stage back.
    private const val RANK_CHECK = 1
    private const val RANK_ATTACK = 2
    private const val RANK_DUMPING = 3

    fun shouldTrack(command: String): Boolean {
        val c = command.trim().lowercase()
        return c.startsWith("hf mf autopwn") ||
            c.startsWith("hf mf hardnested") ||
            c.startsWith("hf mf nested") ||
            c.startsWith("hf mf staticnested") ||
            c.startsWith("hf mf darkside") ||
            c.startsWith("hf mf fchk") ||
            c.startsWith("hf mf chk") ||
            c.startsWith("hf iclass loclass")
    }

    fun initial(command: String, nowMs: Long = System.currentTimeMillis()): AutopwnStageState {
        val c = command.trim().lowercase()
        val title = when {
            c.startsWith("hf mf autopwn") -> "Smart Autopwn"
            c.startsWith("hf mf hardnested") -> "Hardnested Attack"
            c.startsWith("hf mf staticnested") -> "StaticNested Attack"
            c.startsWith("hf mf darkside") -> "Darkside Attack"
            c.startsWith("hf mf nested") -> "Nested Attack"
            c.startsWith("hf iclass loclass") -> "iCLASS Loclass"
            else -> "Key Recovery"
        }
        return AutopwnStageState(
            active = true,
            commandTitle = title,
            stageLabel = "Initializing RF & key check…",
            detail = "The phone is kept awake while it works",
            cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
            startedAtMs = nowMs
        )
    }

    fun ingest(current: AutopwnStageState, rawChunk: String): AutopwnStageState {
        // line by line: one read can hold the end of one stage and the start of the next
        return AnsiParser.stripAnsi(rawChunk).lineSequence().filter { it.isNotBlank() }.fold(current, ::ingestLine)
    }

    // Without -v the client prints no banner for an attack, only what the attack itself reports.
    private fun attackOf(state: AutopwnStageState, line: String, lower: String): String? {
        // a dictionary key that fits hardnested's nonces is reported in the words a nested hit uses
        if (state.commandTitle !in attackTitles || "( dictionary )" in lower) return null
        return when {
            "running darkside" in lower -> "darkside"
            "nested attack failed" in lower && "hardnested" in lower -> "hardnested"
            // the static attack writes "target block" with a small t
            "target block" in lower && "found valid key" in lower ->
                if ("target block" in line) "static nested" else "nested"
            candidatesRe.containsMatchIn(lower) ->
                if (state.commandTitle == "StaticNested Attack" || "StaticNested" in state.stageLabel) "static nested"
                else "nested"
            else -> null
        }
    }

    private fun ingestLine(current: AutopwnStageState, clean: String): AutopwnStageState {
        // the run is dumping the card or already done: a legend, a final summary line or a
        // retry notice printed from here on must never move the stage back.
        if (current.rank >= RANK_DUMPING) return ingestKeyCounts(current, clean)

        var next = current
        // reached only with next.rank < RANK_DUMPING (the early return above), so this never
        // follows a later stage either
        simdCoreRe.find(clean)?.let { m ->
            val threads = m.groupValues[1].toIntOrNull() ?: next.cpuCores
            val simd = m.groupValues[2].uppercase()
            next = next.copy(
                cpuCores = threads,
                simdLabel = simd,
                stageLabel = "Hardnested ($threads cores · $simd)",
                detail = "Working out a key on the phone. This can take many minutes.",
                rank = RANK_ATTACK
            )
        }

        val lower = clean.lowercase()

        (enterModeRe.find(lower)?.groupValues?.get(1)?.trim() ?: attackOf(next, clean, lower))?.let { mode ->
            // checked in this order since "static nested" and "hardnested" also contain "nested"
            val (rank, label, detail) = when {
                "dictionary" in mode -> Triple(
                    RANK_CHECK, "Stage 1 · Fast Key Check", "Testing personal + saved + default dictionary keys"
                )
                "darkside" in mode -> Triple(
                    RANK_ATTACK, "Stage 2 · Darkside Attack", "Getting a first key from the card's error replies"
                )
                "static nested" in mode -> Triple(
                    RANK_ATTACK, "Stage 2 · StaticNested", "Working out keys from a card whose random number never changes"
                )
                "hardnested" in mode -> Triple(
                    RANK_ATTACK, "Stage 2 · Hardnested (${next.cpuCores} cores)",
                    "Collecting data from the card, then working out the key on the phone"
                )
                "nested" in mode -> Triple(
                    RANK_ATTACK, "Stage 2 · Nested Attack", "Getting the other keys from the card's weak random numbers"
                )
                else -> null
            } ?: Triple(-1, "", "")
            if (rank >= RANK_CHECK && rank >= next.rank) {
                next = next.copy(stageLabel = label, detail = detail, rank = rank)
            }
        }

        // a standalone `hf mf fchk` / `hf mf chk` (not via autopwn) prints its own banner
        if (next.rank < RANK_CHECK &&
            (lower.contains("running strategy") || lower.contains("start check for keys"))
        ) {
            next = next.copy(
                stageLabel = "Stage 1 · Fast Key Check",
                detail = "Testing personal + saved + default dictionary keys",
                rank = RANK_CHECK
            )
        }

        if (lower.contains("dumping card content") || lower.contains("downloading card content")) {
            next = next.copy(stageLabel = "Stage 3 · Dumping Memory", detail = "Saving the full binary dump and keys", rank = RANK_DUMPING)
        } else {
            sectorProgressRe.find(clean)?.groupValues?.getOrNull(1)?.let { sec ->
                next = next.copy(
                    stageLabel = "Stage 3 · Dumping Memory",
                    detail = "Reading sector $sec",
                    rank = RANK_DUMPING
                )
            }
        }

        // the real banner when the offline bruteforce actually starts (elite_crack.c:
        // bruteforceDump: "bruteforce using %zu threads"); the literal word "loclass" in that
        // file's own output only ever appears on failure ("loclass key recovery( fail )"), too
        // late to announce the stage.
        if (lower.contains("bruteforce using") && next.rank < RANK_ATTACK) {
            next = next.copy(
                stageLabel = "iCLASS Loclass (${next.cpuCores} cores)",
                detail = "Recovering an Elite/Legacy key from the captured MAC trace",
                rank = RANK_ATTACK
            )
        }

        return ingestKeyCounts(next, clean)
    }

    private fun ingestKeyCounts(current: AutopwnStageState, clean: String): AutopwnStageState {
        var next = current
        // each key as the client reports it, live
        val keyRe = if (current.commandTitle == "Smart Autopwn") autopwnKeyRe else foundSingleKeyRe
        val hits = keyRe.findAll(clean).count()
        if (hits > 0) {
            next = next.copy(keysRecovered = next.keysRecovered + hits)
        }
        // the end-of-attack summary when it stops with a partial set; a ceiling, not an addition,
        // since the per-key lines above already counted most or all of the same keys
        keepingKeysRe.find(clean)?.groupValues?.get(1)?.toIntOrNull()?.let { kept ->
            next = next.copy(
                keysRecovered = maxOf(next.keysRecovered, kept),
                detail = "Recovered $kept sector key" + (if (kept == 1) "" else "s")
            )
        }
        return next
    }
}
