package dev.proxmark.pocket.tools

import dev.proxmark.pocket.terminal.AnsiParser

/**
 * Coordinates structured [WorkflowContext] state transitions and contextual
 * "If This → Then That" next steps for both connected Proxmark and standalone Phone NFC flows.
 */
object TagWorkflowEngine {
    private val dumpCommands = mapOf(
        TagFamily.LEGIC to "hf legic dump",
        TagFamily.TOPAZ to "hf topaz dump",
        TagFamily.LTO to "hf lto dump",
        TagFamily.XEROX to "hf xerox dump",
        TagFamily.ICTEL to "hf ictel dump"
    )

    private fun quoteArg(arg: String): String =
        if (arg.any { it.isWhitespace() } && !arg.startsWith("\"")) "\"$arg\"" else arg

    private val whitespaceRe = Regex("\\s+")

    /** [status] is the client's status for the command, when it came from the client. */
    fun ingest(current: WorkflowContext, command: String, rawOutput: String, status: Int? = null): WorkflowContext {
        val cmd = command.trim().lowercase()
        var next = current.copy(lastCommand = command.trim(), lastWriteSucceeded = false)
        // help text runs nothing, and the files its examples name are not there
        if (cmd.split(whitespaceRe).any { it == "-h" || it == "--help" }) return next

        val clean = TagParser.boundLines(AnsiParser.stripAnsi(rawOutput))

        TagParser.parseCapabilities(current.capabilities, cmd, clean)?.let { caps ->
            next = next.copy(capabilities = caps)
        }

        when {
            cmd.startsWith("hf 14a sniff") -> next = next.copy(lastTraceProtocol = "14a")
            cmd.startsWith("hf 14b sniff") -> next = next.copy(lastTraceProtocol = "14b")
            cmd.startsWith("hf 15 sniff") -> next = next.copy(lastTraceProtocol = "15")
            cmd.startsWith("hf iclass sniff") -> next = next.copy(lastTraceProtocol = "iclass")
            cmd.startsWith("hf felica sniff") -> next = next.copy(lastTraceProtocol = "felica")
            // `lf sniff` records raw LF samples into the graph buffer, same as `lf read` — it has no
            // `trace list -t <proto>` decoder of its own ("raw" is not a trace protocol name). Both
            // also erase whatever trace the reader held.
            cmd.startsWith("lf sniff") || cmd.startsWith("lf read") ->
                next = next.copy(hasRawLfSamples = true, lastTraceProtocol = null)
        }

        val detected = identifiedTag(current.detectedTag, cmd, clean)?.let { keepKnown(current.detectedTag, it) }

        // The client names what it saves after the card: a file named after another one was not read
        // from the card shown here.
        val card = detected ?: current.detectedTag
        val (savedDump, savedKey) = TagParser.extractSavedArtifacts(clean, cmd)
        val capture = savedDump?.takeIf { macCaptureRe.containsMatchIn(it) }
        val foundDump = savedDump?.takeIf { capture == null && TagParser.mayBeFrom(it, card) }
        val foundKey = savedKey?.takeIf { TagParser.mayBeFrom(it, card) && VaultActions.mayBeKeyFile(it) }
        if (cmd.startsWith("hf iclass sim")) next = next.copy(lastMacCapture = capture)
        if (foundDump != null) next = next.copy(lastDumpFile = foundDump)
        if (foundKey != null) next = next.copy(lastKeyFile = foundKey)

        if (TagParser.isWriteCommand(cmd) && (status == null || status == 0) &&
            clean.isNotBlank() && !TagParser.hasWriteError(clean, cmd)
        ) {
            next = next.copy(lastWriteSucceeded = true)
        }

        // A recovered T55xx password lives on the tag itself (TagParser/DetectedTag.t55xxPassword),
        // set fresh each parse, so it is never stale: a wipe or a different chip simply parses to a
        // new DetectedTag with no password, rather than needing separate clearing logic here.
        if (detected != null) {
            val lfCloneable = if (detected.cloneCommand != null && detected.frequency != TagFrequency.HF_13_56) {
                detected
            } else {
                next.lastCloneableLfTag
            }
            val sameCard = current.detectedTag?.uidOrId.equals(detected.uidOrId, ignoreCase = true) &&
                current.detectedTag?.family == detected.family
            val updatedDump = if (sameCard || foundDump != null) next.lastDumpFile else null
            val updatedKey = if (sameCard || foundKey != null) next.lastKeyFile else null
            val hfDumpArtifact = if (foundDump != null &&
                (detected.family == TagFamily.MIFARE_CLASSIC || detected.family == TagFamily.NTAG_ULTRALIGHT)
            ) {
                HfDumpArtifact(
                    family = detected.family,
                    title = detected.title,
                    uidOrId = detected.uidOrId,
                    dumpFile = foundDump,
                    keyFile = updatedKey,
                    mifareSizeFlag = detected.mifareSizeFlag
                )
            } else {
                next.lastHfDump
            }
            next = next.copy(
                detectedTag = detected,
                lastCloneableLfTag = lfCloneable,
                lastHfDump = hfDumpArtifact,
                lastDumpFile = updatedDump,
                lastKeyFile = updatedKey
            )
        } else if (foundDump != null) {
            val active = next.detectedTag
            if (active != null && (active.family == TagFamily.MIFARE_CLASSIC || active.family == TagFamily.NTAG_ULTRALIGHT)) {
                next = next.copy(
                    lastHfDump = HfDumpArtifact(
                        family = active.family,
                        title = active.title,
                        uidOrId = active.uidOrId,
                        dumpFile = foundDump,
                        keyFile = next.lastKeyFile,
                        mifareSizeFlag = active.mifareSizeFlag
                    )
                )
            }
        }

        // a new dump, or a blank that could take the last one
        return if (foundDump != null || detected != null) withSourceKeys(next) else next
    }

    // only these say which card is on the antenna; dump, view and decode output can name anything
    private val identifyingVerbs = setOf("auto", "search", "info", "reader", "watch", "detect", "p1detect", "demod")
    // `lf t55xx` prints the chip again with the password it found
    private val t55xxPasswordVerbs = setOf("chk", "bruteforce", "recoverpw")

    private fun identifiedTag(known: DetectedTag?, cmd: String, clean: String): DetectedTag? {
        // an automation rule can chain commands, whose output comes in one piece
        val commands = cmd.split(';').map { part -> part.trim().split(whitespaceRe).takeWhile { !it.startsWith("-") } }
        // the output of several commands comes in one piece, so only a command on its own says more
        val only = commands.singleOrNull()?.joinToString(" ").orEmpty()
        if (commands.any(::identifies)) return TagParser.parseTag(clean, only)
        // A dump or autopwn keeps a card it could have read. With none shown, or another kind of
        // card, its output says which card it was.
        val read = commands.firstOrNull { it.lastOrNull() == "autopwn" || it.lastOrNull() == "dump" } ?: return null
        if (known != null && isReadBy(read, known)) return null
        return TagParser.parseTag(clean, only)?.takeIf { isReadBy(read, it) }
    }

    private fun identifies(words: List<String>): Boolean {
        val verb = words.lastOrNull() ?: return false
        return verb in identifyingVerbs || verb in t55xxPasswordVerbs && words.take(2) == listOf("lf", "t55xx")
    }

    // the cards the `hf <name> dump` commands read
    private val familyByCommand = mapOf(
        "mf" to TagFamily.MIFARE_CLASSIC, "mfu" to TagFamily.NTAG_ULTRALIGHT, "mfdes" to TagFamily.DESFIRE,
        "14b" to TagFamily.ISO14443B, "15" to TagFamily.ISO15693, "iclass" to TagFamily.ICLASS,
        "felica" to TagFamily.FELICA, "legic" to TagFamily.LEGIC, "lto" to TagFamily.LTO,
        "topaz" to TagFamily.TOPAZ, "xerox" to TagFamily.XEROX, "ictel" to TagFamily.ICTEL
    )

    // `hf mf dump` reads a MIFARE Classic: an ID that a transit decoder printed is not the card's
    private fun isReadBy(words: List<String>, tag: DetectedTag): Boolean {
        if (words.firstOrNull() == "lf") return tag.frequency != TagFrequency.HF_13_56
        val family = familyByCommand[words.getOrNull(1)] ?: return tag.frequency == TagFrequency.HF_13_56
        return tag.family == family
    }

    // `hf mf restore` takes the keys it writes from a key file, and `csave` and the like save none:
    // build it from the dump. Only a file that can be a key file goes on a write command.
    private fun withSourceKeys(ctx: WorkflowContext): WorkflowContext {
        val source = ctx.lastHfDump?.takeIf { it.family == TagFamily.MIFARE_CLASSIC } ?: return ctx
        val sectors = sectorsOf(source.mifareSizeFlag)
        val keys = source.keyFile?.takeIf { VaultActions.mayBeKeyFile(it, sectors) }
            ?: VaultActions.keyFileBeside(source.dumpFile, source.uidOrId)
        if (keys == source.keyFile) return ctx
        val onSource = ctx.detectedTag?.uidOrId.equals(source.uidOrId, ignoreCase = true)
        val adopt = onSource && ctx.lastKeyFile.let { it == null || it == source.keyFile || !VaultActions.mayBeKeyFile(it, sectors) }
        return ctx.copy(
            lastHfDump = source.copy(keyFile = keys),
            lastKeyFile = if (adopt) keys else ctx.lastKeyFile
        )
    }

    private fun sectorsOf(mifareSizeFlag: String?): Int = when (mifareSizeFlag) {
        "--4k" -> 40
        "--2k" -> 32
        "--1k" -> 16
        else -> 5
    }

    // a plain reader command says less about the same card than `hf mf info` did
    private fun keepKnown(previous: DetectedTag?, found: DetectedTag): DetectedTag {
        if (previous == null || previous.family != found.family ||
            !previous.uidOrId.equals(found.uidOrId, ignoreCase = true)
        ) {
            return found
        }
        return found.copy(
            prngStrength = found.prngStrength ?: previous.prngStrength,
            magicType = found.magicType ?: previous.magicType
        )
    }

    // Whether [card] can be the blank for [dump]. Two random IDs may be one card scanned twice, and a
    // blank does not show one.
    private fun isAnotherCard(dump: HfDumpArtifact, card: DetectedTag): Boolean =
        !dump.uidOrId.equals(card.uidOrId, ignoreCase = true) &&
            !(TagParser.isRandomId(dump.uidOrId) && TagParser.isRandomId(card.uidOrId))

    // cload and eload take a dump for 1K unless another size is named
    // `cload` and `eload` take 1K unless told otherwise, and write only that much of a larger dump
    internal fun loadSize(flag: String): String = if (flag == "--1k") "" else "$flag "

    private fun mfuSimType(title: String): Int = when {
        title.contains("AES", ignoreCase = true) -> 14
        title.contains("Ultralight C", ignoreCase = true) -> 13
        title.contains("NTAG", ignoreCase = true) || title.contains("EV1", ignoreCase = true) -> 7
        else -> 2
    }

    // every family TagParser builds through its `lf(...)`/`hf(...)` helpers carries its own
    // readCommand, so this needs no per-family table; `hf search`/`lf search` is only a fallback
    // for a tag parsed before readCommand existed (e.g. from a saved wallet entry).
    private fun verifyCommandFor(tag: DetectedTag): String =
        tag.readCommand ?: if (tag.frequency == TagFrequency.HF_13_56) "hf search" else "lf search"

    private val macCaptureRe = Regex("""(?:^|/)iclass_mac_attack(?:-\d+)?\.bin$""", RegexOption.IGNORE_CASE)

    fun suggestNextSteps(ctx: WorkflowContext, connected: Boolean = true): List<NextStepAction> {
        val steps = mutableListOf<NextStepAction>()
        val tag = ctx.detectedTag

        // Standalone Phone NFC next steps when no Proxmark is connected
        if (!connected && tag != null && tag.frequency == TagFrequency.HF_13_56) {
            return suggestPhoneNfcNextSteps(ctx, tag)
        }

        // Sniff follow-ups
        ctx.lastTraceProtocol?.let { proto ->
            // any other command, another kind of sniff included, may have replaced the trace
            if (ctx.lastCommand?.trim()?.startsWith("hf $proto sniff", ignoreCase = true) == true) {
                steps += NextStepAction(
                    id = "trace_list_$proto",
                    stepBadge = "Follow-up · Dissect",
                    title = "Decode Captured Trace ($proto)",
                    subtitle = "Inspect every frame captured during the sniff session.",
                    command = "trace list -t $proto",
                    isPrimary = true
                )
                steps += NextStepAction(
                    id = "trace_save_$proto",
                    stepBadge = "Save",
                    title = "Save Trace",
                    subtitle = "Store the capture in ~/.proxmark3/ for offline inspection.",
                    command = "trace save -f capture_${proto}.trace"
                )
            }
        }

        // `hf iclass sim -t 2` (not a plain sniff) is what actually produces the nr/mac pairs loclass wants,
        // saved as iclass_mac_attack.bin — see cmdhficlass.c's own "Try `hf iclass loclass -f ...`" hint;
        // later captures are iclass_mac_attack-001.bin and so on.
        val capture = ctx.lastMacCapture
        if (ctx.lastCommand?.trim()?.lowercase()?.startsWith("hf iclass sim") == true && capture != null) {
            steps += NextStepAction(
                id = "iclass_loclass_followup",
                stepBadge = "Follow-up · Attack",
                title = "Run iCLASS Loclass",
                subtitle = "Recover the iCLASS Elite/Legacy key from the captured reader MACs.",
                command = "hf iclass loclass -f ${quoteArg(capture)}",
                isPrimary = true
            )
        }

        if (ctx.hasRawLfSamples &&
            ctx.lastCommand?.lowercase()?.let { it.startsWith("lf read") || it.startsWith("lf sniff") } == true
        ) {
            steps += NextStepAction(
                id = "lf_raw_demod",
                stepBadge = "Follow-up · Demod",
                title = "Auto-Demodulate LF Buffer (ASK)",
                subtitle = "Attempt ASK/Biphase/Manchester demodulation on your captured waveform.",
                command = "data rawdemod --ab",
                isPrimary = true
            )
            steps += NextStepAction(
                id = "lf_raw_plot",
                stepBadge = "Visualize",
                title = "Plot Captured LF Waveform",
                subtitle = "Inspect raw samples with pinch-zoom and bit-clock grid lines.",
                command = "data plot"
            )
            steps += NextStepAction(
                id = "lf_search_offline",
                stepBadge = "Identify",
                title = "Search Captured Buffer",
                subtitle = "Run LF protocol detectors against the samples already in the graph buffer.",
                command = "lf search -1"
            )
        }

        if (tag == null) return steps

        // Step 3 · Verify Clone (Proxmark read-back + dual-radio Phone NFC verify for HF tags)
        if (ctx.lastWriteSucceeded) {
            val verifyCmd = verifyCommandFor(tag)
            steps += NextStepAction(
                id = "verify_write_${tag.family.name}",
                stepBadge = "Step 3 · Verify Clone",
                title = "Verify Written Tag",
                subtitle = "Read back the card on the ${tag.frequency.antennaHint} to confirm the clone succeeded.",
                command = verifyCmd,
                placementPrompt = "Leave the newly written card on the ${tag.frequency.antennaHint}.",
                isPrimary = true
            )
            if (tag.frequency == TagFrequency.HF_13_56) {
                steps += NextStepAction(
                    id = "verify_phone_nfc_${tag.family.name}",
                    stepBadge = "Dual-Radio · Phone NFC",
                    title = "Verify Clone on Phone NFC",
                    subtitle = "Tap the newly cloned HF card on your phone to confirm real-world UID, SAK, and NDEF response.",
                    command = "Phone NFC → Identify & Verify",
                    placementPrompt = "Hold the newly cloned HF card against the back of your phone.",
                    phoneNfcKind = PhoneNfcStepKind.IDENTIFY_VERIFY
                )
            }
        }

        when (tag.family) {
            TagFamily.MIFARE_CLASSIC -> {
                val sizeFlag = tag.mifareSizeFlag ?: "--1k"
                val hasDump = !ctx.lastDumpFile.isNullOrBlank()
                val pendingHf = ctx.lastHfDump?.takeIf {
                    it.family == TagFamily.MIFARE_CLASSIC &&
                        isAnotherCard(it, tag)
                }

                if (!hasDump && pendingHf != null) {
                    val safeDump = quoteArg(pendingHf.dumpFile)
                    // `hf mf restore` needs a key file; [withSourceKeys] made one where the dump could be read
                    val keyArg = pendingHf.keyFile?.let { " -k ${quoteArg(it)}" }
                    val srcSize = pendingHf.mifareSizeFlag ?: sizeFlag
                    when (tag.magicType) {
                        MagicCardType.GEN1A -> steps += NextStepAction(
                            id = "mf_write_pending_gen1a",
                            stepBadge = "Ready · 1-Tap Clone",
                            title = "Write ${pendingHf.title} to This Gen1A Blank",
                            subtitle = "Clones saved dump `${pendingHf.dumpFile}` (UID ${pendingHf.uidOrId}) onto this Gen1A card.",
                            command = "hf mf cload ${loadSize(srcSize)}-f $safeDump",
                            placementPrompt = "Keep this Gen1A magic blank steady on the HF (flat) antenna.",
                            isPrimary = !ctx.lastWriteSucceeded,
                            isDestructive = true
                        )
                        MagicCardType.GEN4 -> steps += NextStepAction(
                            id = "mf_write_pending_gen4",
                            stepBadge = "Ready · 1-Tap Clone",
                            title = "Write ${pendingHf.title} to This Gen4 GTU Blank",
                            subtitle = "Loads saved dump `${pendingHf.dumpFile}` (UID ${pendingHf.uidOrId}) onto this Gen4 GTU/GDM card.",
                            command = "hf mf gload $srcSize -f $safeDump",
                            placementPrompt = "Keep this Gen4 GTU magic blank steady on the HF (flat) antenna.",
                            isPrimary = !ctx.lastWriteSucceeded,
                            isDestructive = true
                        )
                        MagicCardType.GEN3 -> steps += NextStepAction(
                            id = "mf_write_pending_gen3_manual",
                            stepBadge = "Ready · 1-Tap Clone",
                            title = "Gen3 Blank Needs Manual UID Unlock First",
                            subtitle = "Gen3/APDU blanks have no single write command. Run `hf mf gen3uid` to set the UID, " +
                                "then `hf mf gen3blk` for the rest of block 0, before restoring `${pendingHf.dumpFile}`.",
                            command = "hf mf gen3uid -h"
                        )
                        else -> if (keyArg != null) steps += NextStepAction(
                            id = "mf_write_pending_gen2",
                            stepBadge = "Ready · 1-Tap Clone",
                            title = "Write ${pendingHf.title} to This Blank",
                            subtitle = "Restores saved dump `${pendingHf.dumpFile}` (UID ${pendingHf.uidOrId}) onto this Gen2/CUID card.",
                            command = "hf mf restore $srcSize -f $safeDump$keyArg",
                            placementPrompt = "Keep this Gen2 / CUID blank steady on the HF (flat) antenna.",
                            isPrimary = !ctx.lastWriteSucceeded,
                            isDestructive = true
                        )
                    }
                }

                if (!hasDump) {
                    val primaryAvailable = !ctx.lastWriteSucceeded && steps.none { it.id.startsWith("mf_write_pending_") }
                    if (tag.magicType == MagicCardType.GEN1A) {
                        steps += NextStepAction(
                            id = "mf_step1_csave",
                            stepBadge = "Step 1 · Instant Dump",
                            title = "Dump Gen1A Card via Backdoor",
                            subtitle = "Gen1A magic backdoor detected — dumps all sectors in ~1 second without cracking.",
                            command = "hf mf csave $sizeFlag",
                            placementPrompt = "Keep the Gen1A card steady on the HF (flat) antenna.",
                            isPrimary = primaryAvailable
                        )
                    }
                    val prngNote = when (tag.prngStrength?.lowercase()) {
                        "weak" -> "Weak PRNG detected — Smart Keyring + nested will recover keys very quickly."
                        "static" -> "Static nonce detected — Smart Keyring + staticnested will recover keys quickly."
                    "static encrypted" -> "Static encrypted nonce — autopwn runs the backdoor (SEN) recovery for it."
                        "hard", "hardened" -> "Hardened PRNG — tests your personal keyring first, then multi-core ARM NEON hardnested."
                        else -> "Tests your Smart Keyring first, then runs darkside/nested/hardnested on all phone cores."
                    }
                    steps += NextStepAction(
                        id = "mf_step1_autopwn",
                        stepBadge = "Step 1 · Smart Autopwn",
                        title = "Crack Keys & Dump Card",
                        subtitle = prngNote,
                        command = "hf mf autopwn $sizeFlag -f ${SmartKeyring.SMART_DICT_NAME}",
                        placementPrompt = "Keep the MIFARE Classic card steady on the HF (flat) antenna.",
                        isPrimary = primaryAvailable && tag.magicType != MagicCardType.GEN1A
                    )
                    steps += NextStepAction(
                        id = "mf_step1_info",
                        stepBadge = "Inspect",
                        title = "Check PRNG & Magic Backdoor",
                        subtitle = "Check if this card is already a Gen1A/Gen2/Gen4 magic blank.",
                        command = "hf mf info"
                    )
                    steps += NextStepAction(
                        id = "mf_step1_ndef",
                        stepBadge = "Read",
                        title = "Read NDEF / MAD Records",
                        subtitle = "Decode URLs, contacts, or MAD directories if present.",
                        command = "hf mf ndefread"
                    )
                } else {
                    val dump = ctx.lastDumpFile!!
                    val safeDump = quoteArg(dump)
                    val keyArg = ctx.lastKeyFile?.takeIf { VaultActions.mayBeKeyFile(it, sectorsOf(tag.mifareSizeFlag)) }
                        ?.let { " -k ${quoteArg(it)}" }
                    steps += NextStepAction(
                        id = "mf_step2_cload",
                        stepBadge = "Step 2 · Clone (Gen1A)",
                        title = "Clone to Gen1A Magic Card",
                        subtitle = "Uses saved dump `$dump`. Best for Chinese Gen1A magic blanks.",
                        command = "hf mf cload ${loadSize(sizeFlag)}-f $safeDump",
                        placementPrompt = "Remove the original card and place a Gen1A magic blank on the HF (flat) antenna.",
                        isPrimary = !ctx.lastWriteSucceeded,
                        isDestructive = true
                    )
                    if (keyArg != null) steps += NextStepAction(
                        id = "mf_step2_restore",
                        stepBadge = "Step 2 · Clone (Gen2 / CUID)",
                        title = "Restore to Gen2 / CUID Blank",
                        subtitle = "Writes dump `$dump` onto a Gen2 / CUID or standard card.",
                        command = "hf mf restore $sizeFlag -f $safeDump$keyArg",
                        placementPrompt = "Remove the original card and place a Gen2 / CUID magic blank on the HF (flat) antenna.",
                        isDestructive = true
                    )
                    steps += NextStepAction(
                        id = "mf_step2_gload",
                        stepBadge = "Step 2 · Clone (Gen4 GTU)",
                        title = "Load to Gen4 GTU / GDM Blank",
                        subtitle = "Writes dump `$dump` onto a Gen4 GTU/GDM magic card.",
                        command = "hf mf gload $sizeFlag -f $safeDump",
                        placementPrompt = "Remove the original card and place a Gen4 GTU magic blank on the HF (flat) antenna.",
                        isDestructive = true
                    )
                    steps += NextStepAction(
                        id = "mf_step2_sim",
                        stepBadge = "Emulate",
                        title = "Load & Simulate Dump on Proxmark",
                        subtitle = "Uploads `$dump` into emulator memory and emulates UID ${tag.uidOrId}.",
                        command = "hf mf eload ${loadSize(sizeFlag)}-f $safeDump; hf mf sim $sizeFlag -u ${tag.uidOrId}"
                    )
                    steps += NextStepAction(
                        id = "mf_step2_view",
                        stepBadge = "Inspect",
                        title = "View Saved Dump",
                        subtitle = "Decode sectors, keys, and access bits from `$dump` offline.",
                        command = "hf mf view -f $safeDump"
                    )
                }
            }

            TagFamily.NTAG_ULTRALIGHT -> {
                val dump = ctx.lastDumpFile
                val simType = mfuSimType(tag.title)
                val pendingNtag = ctx.lastHfDump?.takeIf {
                    it.family == TagFamily.NTAG_ULTRALIGHT &&
                        !it.uidOrId.equals(tag.uidOrId, ignoreCase = true)
                }
                if (dump == null && pendingNtag != null) {
                    val safePending = quoteArg(pendingNtag.dumpFile)
                    steps += NextStepAction(
                        id = "mfu_write_pending",
                        stepBadge = "Ready · 1-Tap Clone",
                        title = "Write ${pendingNtag.title} to This Blank",
                        subtitle = "Restores saved dump `${pendingNtag.dumpFile}` onto this blank tag.",
                        command = "hf mfu restore -f $safePending",
                        placementPrompt = "Keep this blank NTAG/Ultralight steady on the HF (flat) antenna.",
                        isPrimary = !ctx.lastWriteSucceeded,
                        isDestructive = true
                    )
                }
                if (dump == null) {
                    steps += NextStepAction(
                        id = "mfu_dump",
                        stepBadge = "Step 1 · Dump",
                        title = "Dump All Tag Pages",
                        subtitle = "Read every memory page and save a copy on this phone.",
                        command = "hf mfu dump",
                        placementPrompt = "Keep the ${tag.title} tag on the HF (flat) antenna.",
                        isPrimary = !ctx.lastWriteSucceeded && pendingNtag == null
                    )
                    steps += NextStepAction(
                        id = "mfu_ndef",
                        stepBadge = "Read",
                        title = "Read NDEF Payload",
                        subtitle = "Decode URLs, text, Wi-Fi or contact records on the tag.",
                        command = "hf mfu ndefread"
                    )
                    steps += NextStepAction(
                        id = "mfu_info",
                        stepBadge = "Inspect",
                        title = "Detailed Chip & Password Info",
                        subtitle = "Check version bytes, signature, lock bits, and counter.",
                        command = "hf mfu info"
                    )
                } else {
                    val safeDump = quoteArg(dump)
                    steps += NextStepAction(
                        id = "mfu_restore",
                        stepBadge = "Step 2 · Clone",
                        title = "Write Dump to Blank Tag",
                        subtitle = "Restore `$dump` onto a compatible NTAG/Ultralight blank.",
                        command = "hf mfu restore -f $safeDump",
                        placementPrompt = "Remove the original tag and place a blank NTAG/Ultralight on the HF antenna.",
                        isPrimary = !ctx.lastWriteSucceeded,
                        isDestructive = true
                    )
                    steps += NextStepAction(
                        id = "mfu_sim",
                        stepBadge = "Emulate",
                        title = "Load & Simulate Tag on Proxmark",
                        subtitle = "Uploads `$dump` to emulator memory and simulates type $simType.",
                        command = "hf mfu eload -f $safeDump; hf mfu sim -t $simType"
                    )
                    steps += NextStepAction(
                        id = "mfu_nfc_decode",
                        stepBadge = "Inspect",
                        title = "Decode NDEF from Dump",
                        subtitle = "Parse NDEF records offline from `$dump`.",
                        command = "nfc decode -f $safeDump"
                    )
                }
            }

            TagFamily.DESFIRE -> {
                steps += NextStepAction(
                    id = "desfire_lsapp",
                    stepBadge = "Step 1 · Enumerate",
                    title = "List DESFire Applications (AIDs)",
                    subtitle = "Discover installed applications and free memory.",
                    command = "hf mfdes lsapp",
                    isPrimary = true
                )
                steps += NextStepAction(
                    id = "desfire_info",
                    stepBadge = "Inspect",
                    title = "Detailed DESFire Hardware Info",
                    subtitle = "Check EV1/EV2/EV3 version, key settings, and ATS.",
                    command = "hf mfdes info"
                )
            }

            TagFamily.MIFARE_PLUS -> {
                steps += NextStepAction(
                    id = "mfp_info",
                    stepBadge = "Step 1 · Inspect",
                    title = "Inspect MIFARE Plus Security Level",
                    subtitle = "Determine SL1/SL2/SL3 mode and compatibility.",
                    command = "hf mfp info",
                    isPrimary = true
                )
                steps += NextStepAction(
                    id = "mfp_chk",
                    stepBadge = "Audit",
                    title = "Check Default Keys",
                    subtitle = "Test known MIFARE Plus keys against sectors.",
                    command = "hf mfp chk"
                )
            }

            TagFamily.ICLASS -> {
                steps += NextStepAction(
                    id = "iclass_dump",
                    stepBadge = "Step 1 · Dump",
                    title = "Dump iCLASS Legacy Memory",
                    subtitle = "Authenticate with standard key index 0 and dump blocks.",
                    command = "hf iclass dump --ki 0",
                    isPrimary = true
                )
                steps += NextStepAction(
                    id = "iclass_loclass_capture",
                    stepBadge = "Attack",
                    title = "Capture Reader Keys (Loclass)",
                    subtitle = "Hold the Proxmark to a real reader; it emulates 9 CSNs and saves the MACs by itself, giving up after about 40 s. Stop discards the capture.",
                    command = "hf iclass sim -t 2"
                )
                steps += NextStepAction(
                    id = "iclass_sniff",
                    stepBadge = "Capture",
                    title = "Sniff Reader/Tag Traffic",
                    subtitle = "Record over-the-air frames for trace list/save. iCLASS sniff has no Stop key — end it from the device button or by disconnecting.",
                    command = "hf iclass sniff"
                )
            }

            TagFamily.ISO15693 -> {
                steps += NextStepAction(
                    id = "hf15_dump",
                    stepBadge = "Step 1 · Dump",
                    title = "Dump ISO 15693 Blocks",
                    subtitle = "Read all data blocks from this NFC-V tag.",
                    command = "hf 15 dump",
                    isPrimary = true
                )
            }

            TagFamily.FELICA -> {
                steps += NextStepAction(
                    id = "felica_info",
                    stepBadge = "Step 1 · Inspect",
                    title = "Inspect FeliCa System Codes",
                    subtitle = "Query system codes and services.",
                    command = "hf felica rqsyscode",
                    isPrimary = true
                )
            }

            TagFamily.ISO14443A_OTHER -> {
                steps += NextStepAction(
                    id = "hf14a_info_more",
                    stepBadge = "Step 1 · Inspect",
                    title = "Deep ISO 14443-A Fingerprint",
                    subtitle = "Read full ATS, magic tests, and card type hints.",
                    command = "hf 14a info",
                    isPrimary = true
                )
                steps += NextStepAction(
                    id = "hf14a_emv",
                    stepBadge = "Check",
                    title = "Scan EMV / Payment Apps",
                    subtitle = "Check if this ISO 14443-4 card exposes EMV contactless apps.",
                    command = "emv scan"
                )
                steps += NextStepAction(
                    id = "hf14a_sim_uid",
                    stepBadge = "Emulate",
                    title = "Simulate UID ${tag.uidOrId}",
                    subtitle = "Emulate this UID on the HF antenna.",
                    command = "hf 14a sim -t 1 --uid ${tag.uidOrId}"
                )
            }

            TagFamily.ISO14443B -> {
                steps += NextStepAction(
                    id = "hf14b_info",
                    stepBadge = "Inspect",
                    title = "Read ISO 14443-B Details",
                    subtitle = "Inspect PUPI, App Data, and Calypso info.",
                    command = "hf 14b info",
                    isPrimary = true
                )
            }

            TagFamily.T55XX -> {
                if (tag.passwordLocked && tag.t55xxPassword == null) {
                    val unread = tag.uidOrId == TagParser.T55XX_UNREAD
                    if (unread) {
                        steps += NextStepAction(
                            id = "t55_detect_again",
                            stepBadge = "Retry",
                            title = "Read the Tag Again",
                            subtitle = "Reposition the tag, then detect it again.",
                            command = "lf t55xx detect",
                            placementPrompt = "Keep the tag flat on the LF (coil) antenna."
                        )
                    }
                    steps += NextStepAction(
                        id = "t55_chk_pwd",
                        stepBadge = "Step 1 · Unlock",
                        title = "Try Default T55xx Passwords",
                        subtitle = (if (unread) "Only if this is a T5577 with a password. "
                        else "This T5577 has password mode enabled. ") +
                            "Trying passwords can brick a T55x7 that has none.",
                        command = "lf t55xx chk -f t55xx_default_pwds",
                        placementPrompt = "Keep the locked T5577 tag on the LF (coil) antenna.",
                        isPrimary = !ctx.lastWriteSucceeded,
                        // not a write, but it can damage the tag, so it asks first
                        isDestructive = true,
                        warning = T55XX_CHK_WARNING
                    )
                    // No plain "lf t55xx wipe" offer here: on a password-locked chip whose password
                    // is still unknown, the client's wipe silently does nothing without `-p`.
                } else if (tag.passwordLocked) {
                    // The password from a prior `lf t55xx chk` is known: a wipe without it
                    // cannot authenticate to the tag and leaves it exactly as locked.
                    steps += NextStepAction(
                        id = "t55_wipe_with_password",
                        stepBadge = "Step 2 · Unlock",
                        title = "Wipe / Reset T5577 with Found Password",
                        subtitle = "Uses the recovered password ${tag.t55xxPassword} to authenticate and factory-reset the tag.",
                        command = "lf t55xx wipe -p ${tag.t55xxPassword}",
                        placementPrompt = "Keep the T5577 tag on the LF (coil) antenna.",
                        isPrimary = !ctx.lastWriteSucceeded,
                        isDestructive = true
                    )
                } else {
                    val pendingLf = ctx.lastCloneableLfTag
                    if (pendingLf?.cloneCommand != null) {
                        steps += NextStepAction(
                            id = "t55_write_last_lf",
                            stepBadge = "Ready · 1-Tap Clone",
                            title = "Write ${pendingLf.title} to This Blank",
                            subtitle = "Clones your previously scanned ${pendingLf.summaryBadge} onto this T5577.",
                            command = pendingLf.cloneCommand,
                            placementPrompt = "Keep this blank T5577 steady on the LF (coil) antenna.",
                            isPrimary = !ctx.lastWriteSucceeded,
                            isDestructive = true
                        )
                    }
                    steps += NextStepAction(
                        id = "t55_dump",
                        stepBadge = "Inspect",
                        title = "Dump T5577 Blocks",
                        subtitle = "Read pages 0 and 1 (all 32-bit blocks) before writing.",
                        command = "lf t55xx dump",
                        isPrimary = !ctx.lastWriteSucceeded && pendingLf == null
                    )
                    steps += NextStepAction(
                        id = "t55_wipe",
                        stepBadge = "Clean",
                        title = "Wipe T5577 to Blank",
                        subtitle = "Reset configuration and zero blocks cleanly.",
                        command = "lf t55xx wipe",
                        placementPrompt = "Keep the T5577 tag on the LF (coil) antenna.",
                        isDestructive = true
                    )
                }
            }

            TagFamily.EM4X05 -> {
                val hasDump = !ctx.lastDumpFile.isNullOrBlank()
                if (hasDump) {
                    steps += NextStepAction(
                        id = "em4x05_restore",
                        stepBadge = "Step 2 · Restore",
                        title = "Restore Dump to This Chip",
                        subtitle = "Writes saved dump `${ctx.lastDumpFile}` back onto this EM4305/4469 chip.",
                        command = "lf em 4x05 restore -f ${quoteArg(ctx.lastDumpFile!!)}",
                        placementPrompt = "Keep the EM4305/4469 chip on the LF (coil) antenna.",
                        isPrimary = !ctx.lastWriteSucceeded,
                        isDestructive = true
                    )
                } else {
                    steps += NextStepAction(
                        id = "em4x05_dump",
                        stepBadge = "Step 1 · Dump",
                        title = "Dump EM4305/4469 Chip",
                        subtitle = "Reads every word before wiping or rewriting it.",
                        command = "lf em 4x05 dump",
                        isPrimary = true
                    )
                }
                steps += NextStepAction(
                    id = "em4x05_wipe",
                    stepBadge = "Clean",
                    title = "Wipe EM4305/4469 to Blank",
                    subtitle = "Resets the chip's configuration word and zeroes its data blocks.",
                    command = "lf em 4x05 wipe",
                    placementPrompt = "Keep the EM4305/4469 chip on the LF (coil) antenna.",
                    isDestructive = true
                )
            }

            TagFamily.EM410X,
            TagFamily.HID_PROX,
            TagFamily.AWID,
            TagFamily.INDALA,
            TagFamily.IOPROX,
            TagFamily.PARADOX,
            TagFamily.PYRAMID,
            TagFamily.VIKING,
            TagFamily.FDXB,
            TagFamily.ELECTRA,
            TagFamily.AVID,
            TagFamily.DESTRON,
            TagFamily.GALLAGHER,
            TagFamily.NORALSY,
            TagFamily.PRESCO,
            TagFamily.SECURAKEY,
            TagFamily.VISA2000,
            TagFamily.JABLOTRON,
            TagFamily.GPROXII,
            TagFamily.NEDAP,
            TagFamily.PAC,
            TagFamily.WATCHNET,
            TagFamily.ICT,
            TagFamily.IDTECK,
            TagFamily.KERI,
            TagFamily.TROVAN,
            // COTAG has no clone/sim command upstream; it falls through below to the read-again offer.
            TagFamily.COTAG,
            // NEXWATCH and PAXTON keep their own cases below (scrambled raw id; Hitag 2 target).
            TagFamily.MOTOROLA -> {
                tag.cloneCommand?.let { cloneCmd ->
                    steps += NextStepAction(
                        id = "lf_clone_${tag.family.name}",
                        stepBadge = "Step 1 · Clone to Blank",
                        title = "Clone ${tag.title} to ${tag.cloneTarget}",
                        subtitle = "Writes ${tag.summaryBadge} directly onto a rewritable ${tag.cloneTarget} blank.",
                        command = cloneCmd,
                        placementPrompt = "1. Remove the original ${tag.title} card.\n2. Place a blank ${tag.cloneTarget} fob/card on the ${tag.frequency.antennaHint}.",
                        isPrimary = !ctx.lastWriteSucceeded,
                        isDestructive = true
                    )
                }
                tag.simCommand?.let { simCmd ->
                    steps += NextStepAction(
                        id = "lf_sim_${tag.family.name}",
                        stepBadge = "Emulate",
                        title = "Simulate ${tag.title}",
                        subtitle = "Broadcast ${tag.summaryBadge} from the Proxmark LF coil (tap Stop to end).",
                        command = simCmd
                    )
                }
                if (tag.family == TagFamily.HID_PROX && tag.rawHex != null) {
                    steps += NextStepAction(
                        id = "lf_hid_wiegand",
                        stepBadge = "Decode",
                        title = "Decode All Wiegand Formats",
                        subtitle = "Inspect all matching Wiegand bit layouts for raw hex ${tag.rawHex}.",
                        command = "wiegand decode --raw ${tag.rawHex}"
                    )
                }
                if (tag.cloneCommand != null && tag.cloneTarget == "T5577") {
                    steps += NextStepAction(
                        id = "lf_check_blank",
                        stepBadge = "Prepare Blank",
                        title = "Check Blank T5577 First",
                        subtitle = "Swap to your blank fob and verify it isn't password-locked before cloning.",
                        command = "lf t55xx detect"
                    )
                }
                if (tag.cloneCommand == null) {
                    tag.readCommand?.let { read ->
                        steps += NextStepAction(
                            id = "lf_read_${tag.family.name}",
                            stepBadge = "Read",
                            title = "Read the ${tag.family.label} Tag Again",
                            subtitle = "The client has no command that copies this tag.",
                            command = read,
                            isPrimary = true
                        )
                    }
                }
            }

            TagFamily.EM4X05,
            TagFamily.EM4X50,
            TagFamily.EM4X70,
            TagFamily.HITAG,
            TagFamily.NTAG424,
            TagFamily.EMV,
            TagFamily.SEOS,
            TagFamily.ST25TA,
            TagFamily.LEGIC,
            TagFamily.TOPAZ,
            TagFamily.LTO,
            TagFamily.THINFILM,
            TagFamily.TEXKOM,
            TagFamily.XEROX,
            TagFamily.ICTEL -> {
                tag.infoCommand?.let { info ->
                    steps += NextStepAction(
                        id = "info_${tag.family.name}",
                        stepBadge = "Step 1 · Inspect",
                        title = "Read ${tag.family.label} Details",
                        subtitle = "Read what this ${tag.family.label} tag holds.",
                        command = info,
                        isPrimary = true
                    )
                }
                dumpCommands[tag.family]?.let { dumpCommand ->
                    steps += NextStepAction(
                        id = "dump_${tag.family.name}",
                        stepBadge = "Dump",
                        title = "Dump ${tag.family.label} Memory",
                        subtitle = "Read the tag's memory and save a copy on this phone.",
                        command = dumpCommand
                    )
                }
            }

            // Paxton Net2 fobs are Hitag 2 (not T5577) — its own case keeps the placement wording honest.
            TagFamily.PAXTON -> {
                tag.cloneCommand?.let { cloneCmd ->
                    steps += NextStepAction(
                        id = "lf_clone_${tag.family.name}",
                        stepBadge = "Step 1 · Clone to Blank",
                        title = "Clone ${tag.title} to Hitag 2",
                        subtitle = "Writes ${tag.summaryBadge} onto a rewritable Hitag 2 blank (not T5577).",
                        command = cloneCmd,
                        placementPrompt = "1. Remove the original Paxton fob.\n2. Place a blank Hitag 2 card/fob on the ${tag.frequency.antennaHint}.",
                        isPrimary = !ctx.lastWriteSucceeded,
                        isDestructive = true
                    )
                }
                tag.simCommand?.let { simCmd ->
                    steps += NextStepAction(
                        id = "lf_sim_${tag.family.name}",
                        stepBadge = "Emulate",
                        title = "Simulate ${tag.title}",
                        subtitle = "Broadcast ${tag.summaryBadge} from the Proxmark LF coil (tap Stop to end).",
                        command = simCmd
                    )
                }
            }

            // NexWatch's reader-side output only exposes a scrambled subset of the raw frame, not enough
            // to safely build a `clone --raw`/`sim --raw` command — identify only, no clone/sim offered.
            TagFamily.NEXWATCH -> {
                steps += NextStepAction(
                    id = "lf_nexwatch_info",
                    stepBadge = "Inspect",
                    title = "NexWatch Detected",
                    subtitle = "Raw ID is scrambled in the reader output; cloning this family isn't wired up yet. Re-run to confirm the read.",
                    command = "lf nexwatch reader"
                )
            }
        }

        return steps
    }

    private fun suggestPhoneNfcNextSteps(ctx: WorkflowContext, tag: DetectedTag): List<NextStepAction> {
        val steps = mutableListOf<NextStepAction>()
        val dump = ctx.lastDumpFile
        when (tag.family) {
            TagFamily.MIFARE_CLASSIC -> {
                val pendingHf = ctx.lastHfDump?.takeIf {
                    it.family == TagFamily.MIFARE_CLASSIC &&
                        isAnotherCard(it, tag)
                }
                if (dump == null && pendingHf != null) {
                    steps += NextStepAction(
                        id = "phone_mfc_write_pending",
                        stepBadge = "Phone NFC · 1-Tap Clone",
                        title = "Write ${pendingHf.title} to This Blank",
                        subtitle = "Clones saved dump `${pendingHf.dumpFile}` (UID ${pendingHf.uidOrId}) onto this Gen2/CUID blank.",
                        command = "Phone NFC → Write Gen2/CUID (${pendingHf.dumpFile})",
                        placementPrompt = "Hold this blank Gen2 / CUID card against the back of your phone.",
                        isPrimary = true,
                        isDestructive = true,
                        phoneNfcKind = PhoneNfcStepKind.WRITE_MIFARE_CLASSIC,
                        fileArg = pendingHf.dumpFile
                    )
                }
                if (dump == null) {
                    steps += NextStepAction(
                        id = "phone_mfc_dump",
                        stepBadge = "Phone NFC · Dump",
                        title = "Dictionary Dump via Phone NFC",
                        subtitle = "Tests custom_keys.dic & bundled .dic keys natively on your phone (fast resumable mode).",
                        command = "Phone NFC → MIFARE Classic Dump",
                        placementPrompt = "Hold the MIFARE Classic card against the back of your phone.",
                        isPrimary = pendingHf == null,
                        phoneNfcKind = PhoneNfcStepKind.DUMP_MIFARE_CLASSIC
                    )
                } else {
                    steps += NextStepAction(
                        id = "phone_mfc_clone",
                        stepBadge = "Phone NFC · Clone",
                        title = "Clone Dump → Gen2 / CUID Blank",
                        subtitle = "Writes saved dump `$dump` (with Block 0 & Trailer toggles) via your phone's NFC radio.",
                        command = "Phone NFC → Write Gen2/CUID ($dump)",
                        placementPrompt = "Hold a blank Gen2 / CUID card against the back of your phone.",
                        isPrimary = true,
                        isDestructive = true,
                        phoneNfcKind = PhoneNfcStepKind.WRITE_MIFARE_CLASSIC,
                        fileArg = dump
                    )
                    steps += NextStepAction(
                        id = "phone_mfc_inspect",
                        stepBadge = "Saved dump · Offline",
                        title = "Open Dump in Hex / Sector Editor",
                        subtitle = "Inspect, edit UID/keys, diff, or convert `$dump` offline.",
                        command = "hf mf view -f ${quoteArg(dump)}",
                        phoneNfcKind = PhoneNfcStepKind.OPEN_VAULT_DUMP,
                        fileArg = dump
                    )
                }
            }
            TagFamily.NTAG_ULTRALIGHT -> {
                val pendingNtag = ctx.lastHfDump?.takeIf {
                    it.family == TagFamily.NTAG_ULTRALIGHT &&
                        !it.uidOrId.equals(tag.uidOrId, ignoreCase = true)
                }
                if (dump == null && pendingNtag != null) {
                    steps += NextStepAction(
                        id = "phone_ntag_write_pending",
                        stepBadge = "Phone NFC · 1-Tap Clone",
                        title = "Write ${pendingNtag.title} to This Blank",
                        subtitle = "Writes user pages from `${pendingNtag.dumpFile}` onto this blank tag via Phone NFC.",
                        command = "Phone NFC → Write NTAG (${pendingNtag.dumpFile})",
                        placementPrompt = "Hold this blank NTAG / Ultralight tag against the back of your phone.",
                        isPrimary = true,
                        isDestructive = true,
                        phoneNfcKind = PhoneNfcStepKind.WRITE_NTAG,
                        fileArg = pendingNtag.dumpFile
                    )
                }
                if (dump == null) {
                    steps += NextStepAction(
                        id = "phone_ntag_dump",
                        stepBadge = "Phone NFC · Dump",
                        title = "Dump NTAG / Ultralight Pages",
                        subtitle = "Reads full page map via GET_VERSION + READ and saves a dump.",
                        command = "Phone NFC → NTAG Full Dump",
                        placementPrompt = "Hold the ${tag.title} tag against the back of your phone.",
                        isPrimary = pendingNtag == null,
                        phoneNfcKind = PhoneNfcStepKind.DUMP_NTAG
                    )
                } else {
                    steps += NextStepAction(
                        id = "phone_ntag_write",
                        stepBadge = "Phone NFC · Write",
                        title = "Write Dump to Blank NTAG",
                        subtitle = "Writes user pages from `$dump` directly using Phone NFC.",
                        command = "Phone NFC → Write NTAG ($dump)",
                        placementPrompt = "Hold a blank NTAG / Ultralight tag against the back of your phone.",
                        isPrimary = true,
                        isDestructive = true,
                        phoneNfcKind = PhoneNfcStepKind.WRITE_NTAG,
                        fileArg = dump
                    )
                    steps += NextStepAction(
                        id = "phone_ntag_inspect",
                        stepBadge = "Saved dump · Offline",
                        title = "Open Dump in Page Editor",
                        subtitle = "Edit pages, decode NDEF, or export Flipper `.nfc` from `$dump`.",
                        command = "nfc decode -f ${quoteArg(dump)}",
                        phoneNfcKind = PhoneNfcStepKind.OPEN_VAULT_DUMP,
                        fileArg = dump
                    )
                }
            }
            TagFamily.DESFIRE, TagFamily.ISO14443A_OTHER, TagFamily.ISO14443B -> {
                steps += NextStepAction(
                    id = "phone_desfire_emv",
                    stepBadge = "Phone NFC · Probe",
                    title = "DESFire & EMV Deep Probe",
                    subtitle = "Reads DESFire HW/SW/AIDs and EMV contactless PPSE/AID/masked PAN via ISO-DEP.",
                    command = "Phone NFC → DESFire & EMV Probe",
                    placementPrompt = "Hold the ISO-DEP / DESFire / payment card against the back of your phone.",
                    isPrimary = true,
                    phoneNfcKind = PhoneNfcStepKind.PROBE_DESFIRE_EMV
                )
            }
            TagFamily.ISO15693 -> {
                steps += NextStepAction(
                    id = "phone_15693_dump",
                    stepBadge = "Phone NFC · Dump",
                    title = "Dump ISO 15693 (NfcV) Blocks",
                    subtitle = "Reads ICODE / ST25TV / Tag-it system info and memory blocks into a dump.",
                    command = "Phone NFC → ISO 15693 Dump",
                    placementPrompt = "Hold the ISO 15693 tag against the back of your phone.",
                    isPrimary = true,
                    phoneNfcKind = PhoneNfcStepKind.DUMP_ISO15693
                )
            }
            else -> {
                if (dump != null) {
                    steps += NextStepAction(
                        id = "phone_generic_inspect",
                        stepBadge = "Saved dump · Offline",
                        title = "Inspect Saved Dump",
                        subtitle = "Open `$dump` in the offline Dump Editor.",
                        command = "Dumps and keys → $dump",
                        isPrimary = true,
                        phoneNfcKind = PhoneNfcStepKind.OPEN_VAULT_DUMP,
                        fileArg = dump
                    )
                }
            }
        }
        return steps
    }

    fun filterHardwareTools(
        tools: List<ProxTool>,
        capabilities: DeviceCapabilities,
        showAll: Boolean
    ): List<ProxTool> {
        if (showAll || !capabilities.detected) return tools
        return tools.filter { tool ->
            when (tool.hardwareScope) {
                HardwareScope.ANY -> true
                HardwareScope.PM5 -> capabilities.isPm5
                HardwareScope.RDV4 -> !capabilities.isPm5 &&
                    (!capabilities.checkedRdv4Addons || capabilities.hasRdv4Flash || capabilities.hasRdv4Smartcard)
            }
        }
    }
}
