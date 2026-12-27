package dev.proxmark.pocket.tools

import dev.proxmark.pocket.terminal.AnsiParser

/**
 * Live execution stage HUD parsed from streaming `hf mf autopwn`, `hardnested`,
 * `staticnested`, `darkside`, `fchk`, and `hf iclass loclass` console output.
 */
data class AutopwnStageState(
    val active: Boolean = false,
    val commandTitle: String = "",
    val stageLabel: String = "Starting…",
    val detail: String = "",
    val cpuCores: Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
    val simdLabel: String? = null,
    val keysRecovered: Int = 0,
    val startedAtMs: Long = 0L
)

object AutopwnHudParser {
    private val simdCoreRe = Regex("""using\s+(\d+)\s+threads\s+and\s+([A-Za-z0-9_-]+)\s+SIMD""", RegexOption.IGNORE_CASE)
    private val foundKeyCountRe = Regex("""found\s+(\d+)\s*/\s*(\d+)\s+keys""", RegexOption.IGNORE_CASE)
    private val foundSingleKeyRe = Regex("""found\s+(?:valid\s+)?key\s*\[""", RegexOption.IGNORE_CASE)
    private val dumpSectorRe = Regex("""(?:dumping|reading)\s+sector\s+(\d+)""", RegexOption.IGNORE_CASE)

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
            detail = "WakeLock active · keeping phone performance cores awake",
            cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
            startedAtMs = nowMs
        )
    }

    fun ingest(current: AutopwnStageState, rawChunk: String): AutopwnStageState {
        val clean = AnsiParser.stripAnsi(rawChunk)
        if (clean.isBlank()) return current

        var next = current
        simdCoreRe.find(clean)?.let { m ->
            val threads = m.groupValues[1].toIntOrNull() ?: next.cpuCores
            val simd = m.groupValues[2].uppercase()
            next = next.copy(
                cpuCores = threads,
                simdLabel = simd,
                stageLabel = "Hardnested ($threads cores · $simd)",
                detail = "Bitsliced Crypto1 state-space reduction running on phone CPU"
            )
        }

        val lower = clean.lowercase()
        when {
            lower.contains("fast check") || lower.contains("fchk") || lower.contains("loaded ") && lower.contains("keys from") -> {
                next = next.copy(
                    stageLabel = "Stage 1 · Fast Key Check",
                    detail = "Testing personal + Vault + default dictionary keys"
                )
            }
            lower.contains("darkside") -> {
                next = next.copy(
                    stageLabel = "Stage 2 · Darkside Attack",
                    detail = "Recovering first sector key via NACK parity oracle"
                )
            }
            lower.contains("staticnested") || lower.contains("static encrypted") -> {
                next = next.copy(
                    stageLabel = "Stage 2 · StaticNested",
                    detail = "Exploiting static nonce PRNG on phone CPU"
                )
            }
            lower.contains("running nested") || lower.contains("nested attack") -> {
                next = next.copy(
                    stageLabel = "Stage 2 · Nested Attack",
                    detail = "Recovering remaining sector keys from weak PRNG"
                )
            }
            lower.contains("hardnested") && next.simdLabel == null -> {
                next = next.copy(
                    stageLabel = "Stage 2 · Hardnested",
                    detail = "Collecting encrypted nonces & solving on ${next.cpuCores} phone cores"
                )
            }
            lower.contains("dumping") || lower.contains("reading card") || lower.contains("saved ") && lower.contains("dump") -> {
                val sec = dumpSectorRe.find(clean)?.groupValues?.getOrNull(1)
                next = next.copy(
                    stageLabel = "Stage 3 · Dumping Memory",
                    detail = if (sec != null) "Reading sector $sec into Vault" else "Saving full binary dump & keys to Vault"
                )
            }
            lower.contains("loclass") -> {
                next = next.copy(
                    stageLabel = "iCLASS Loclass (${next.cpuCores} cores)",
                    detail = "Recovering Elite/Legacy key from captured MAC trace"
                )
            }
        }

        foundKeyCountRe.findAll(clean).lastOrNull()?.let { m ->
            val found = m.groupValues[1].toIntOrNull()
            val total = m.groupValues[2].toIntOrNull()
            if (found != null) {
                next = next.copy(
                    keysRecovered = maxOf(next.keysRecovered, found),
                    detail = if (total != null) "Recovered $found / $total sector keys" else next.detail
                )
            }
        } ?: run {
            val hits = foundSingleKeyRe.findAll(clean).count()
            if (hits > 0) {
                next = next.copy(keysRecovered = next.keysRecovered + hits)
            }
        }

        return next
    }
}
