package dev.proxmark.pocket.flow

import dev.proxmark.pocket.tools.MagicCardType
import dev.proxmark.pocket.tools.TagFamily
import dev.proxmark.pocket.tools.TagParser
import dev.proxmark.pocket.tools.TagWorkflowEngine

/** The kinds of rewritable blank the Copy/Write tasks know how to target. */
enum class BlankKind(val label: String) {
    MIFARE_GEN1A("MIFARE Gen1A magic"),
    MIFARE_GEN2_CUID("MIFARE Gen2 / CUID magic"),
    MIFARE_GEN3("MIFARE Gen3 / APDU magic"),
    MIFARE_GEN4("MIFARE Gen4 GTU/GDM magic"),
    MAGIC_NTAG("Magic NTAG/Ultralight"),
    T5577("T5577/T5555/Q5 (LF)"),
    EM4305("EM4305/4469/4205/4369 (LF)")
}

data class BlankInfo(val kind: BlankKind, val label: String, val detail: String)

/**
 * Identifies the blank media currently on the antenna, for Copy's "identify the blank" step and
 * for Write. Reuses [TagParser]'s existing magic-MIFARE / magic-NTAG / T55xx detection (the same
 * text [dev.proxmark.pocket.tools.TagWorkflowEngine] already parses); EM4305/4469 blanks are not
 * swept by `lf search` and need their own `lf em 4x05 info` probe and parser, added here.
 */
object BlankIdentifier {
    // cmdlfem4x05.c: `PrintAndLogEx(SUCCESS, "Chip type..... " _YELLOW_("%s"), em_get_card_str(block0))`.
    private val em4x05ChipRe = Regex("""Chip\s+type\.*\s*[.:]*\s*(EM4305|EM4469|EM4205|EM4369)""", RegexOption.IGNORE_CASE)

    /** Probes to run, in order, to cover every blank kind this identifies. */
    val PROBE_COMMANDS = listOf("hf 14a info", "hf mf info", "hf mfu info", "lf t55xx detect", "lf em 4x05 info")

    /** Parses the output of `hf mf info`/`hf 14a info` (MIFARE/NTAG magic capability text). */
    fun fromHfInfo(cleanOutput: String): BlankInfo? {
        val tag = TagParser.parseTag(cleanOutput) ?: return null
        val kind = when {
            tag.family == TagFamily.MIFARE_CLASSIC -> when (tag.magicType) {
                MagicCardType.GEN1A -> BlankKind.MIFARE_GEN1A
                MagicCardType.GEN2_CUID -> BlankKind.MIFARE_GEN2_CUID
                MagicCardType.GEN3 -> BlankKind.MIFARE_GEN3
                // GDM (Gen4 GDM / USCUID) shares Gen4 GTU's "hf mf gload" full-dump write.
                MagicCardType.GEN4, MagicCardType.GDM -> BlankKind.MIFARE_GEN4
                null -> return null // a normal, non-magic card isn't a direct-write blank
            }
            tag.family == TagFamily.NTAG_ULTRALIGHT && tag.magicType != null -> BlankKind.MAGIC_NTAG
            else -> return null
        }
        return BlankInfo(kind, tag.title, tag.summaryBadge)
    }

    /** Parses the output of `lf t55xx detect`. */
    fun fromT55xxDetect(cleanOutput: String): BlankInfo? {
        val tag = TagParser.parseTag(cleanOutput) ?: return null
        if (tag.family != TagFamily.T55XX) return null
        return BlankInfo(BlankKind.T5577, tag.title, tag.summaryBadge)
    }

    /** Parses the output of `lf em 4x05 info`. */
    fun fromEm4x05Info(cleanOutput: String): BlankInfo? {
        val chip = em4x05ChipRe.find(cleanOutput)?.groupValues?.getOrNull(1) ?: return null
        return BlankInfo(BlankKind.EM4305, chip.uppercase(), "EM4x05-family chip, unlocked for writing")
    }

    /** Tries every parser above against one blob of output; whichever one matches wins. */
    fun fromAnyProbeOutput(cleanOutput: String): BlankInfo? =
        fromHfInfo(cleanOutput) ?: fromT55xxDetect(cleanOutput) ?: fromEm4x05Info(cleanOutput)

    /**
     * The command that writes [dumpFile] (already quoted if it needs it) onto a blank of [kind],
     * or null when this blank needs manual steps the flow engine doesn't automate (Gen3's
     * unlock/freeze dance has no single write command — see not_done notes).
     */
    fun writeCommandFor(kind: BlankKind, dumpFile: String, sizeFlag: String): String? = when (kind) {
        BlankKind.MIFARE_GEN1A -> "hf mf cload ${TagWorkflowEngine.loadSize(sizeFlag)}-f $dumpFile"
        BlankKind.MIFARE_GEN2_CUID -> "hf mf restore $sizeFlag -f $dumpFile"
        BlankKind.MIFARE_GEN4 -> "hf mf gload $sizeFlag -f $dumpFile"
        BlankKind.MAGIC_NTAG -> "hf mfu restore -f $dumpFile"
        BlankKind.MIFARE_GEN3 -> null
        BlankKind.T5577, BlankKind.EM4305 -> null // LF credentials carry their own clone/sim command instead
    }
}
