package dev.proxmark.pocket.tools

import dev.proxmark.pocket.commands.CommandRisk
import dev.proxmark.pocket.flow.CommandVerdict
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

    /**
     * [status] is the client's status for the command, when it came from the client. [verifyRead] says the
     * read was asked for to check a write, where the command alone does not say so (a phone's). [asked] says
     * the command came from a step that said its dump replaces the saved one, and was confirmed.
     */
    fun ingest(
        current: WorkflowContext, command: String, rawOutput: String, status: Int? = null, verifyRead: Boolean = false,
        asked: Boolean = false
    ): WorkflowContext {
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

        var detected = identifiedTag(current.detectedTag, cmd, clean)?.let { keepKnown(current.detectedTag, it) }
        val scan = isScan(cmd)
        if (scan && detected == null && foundNothing(current, cmd, clean)) {
            // whatever was shown before is not what is on the antenna now; what was saved from it is kept
            return next.copy(
                detectedTag = null, lastDumpFile = null, lastKeyFile = null, scanMissed = true,
                verify = current.expected?.let { VerifyResult(VerifyOutcome.NOTHING_READ, describe(it)) }
            )
        }

        // The client names what it saves after the card: a file named after another one was not read
        // from the card shown here.
        val (savedDump, savedKey) = TagParser.extractSavedArtifacts(clean, cmd)
        val otherUid = if (detected == null) otherCardRead(current.detectedTag, cmd, savedDump) else null
        if (otherUid != null) {
            // Not attached to either: the card shown is gone, and only a scan says what took its place
            return next.copy(
                detectedTag = null, lastDumpFile = null, lastKeyFile = null, otherCardUid = otherUid
            )
        }
        val card = detected ?: current.detectedTag
        val capture = savedDump?.takeIf { macCaptureRe.containsMatchIn(it) }
        // Scan (`auto`) reads a MIFARE Classic it finds on its own. Of a card other than the one waiting to be
        // copied, that is not the dump to copy from then on; nor is any dump of the same ID after a write, which
        // may be of the copy. Replacing the saved dump then takes the step that asks first.
        val scanOfAnother = cmd.split(whitespaceRe).first() == "auto" && detected != null &&
            current.lastHfDump?.let { isAnotherCard(it, detected) } == true
        val unasked = !asked && (scanOfAnother || mayBeTheCopy(current, card))
        val foundDump = savedDump?.takeIf { !unasked && capture == null && TagParser.mayBeFrom(it, card) }
        val foundKey = savedKey?.takeIf { !unasked && TagParser.mayBeFrom(it, card) && VaultActions.mayBeKeyFile(it) }
        if (cmd.startsWith("hf iclass sim")) next = next.copy(lastMacCapture = capture)
        if (foundDump != null) next = next.copy(lastDumpFile = foundDump)
        if (!unasked) ev1SavedRe.find(AnsiParser.stripAnsi(rawOutput))?.let {
            next = next.copy(ev1Dump = it.groupValues[1].substringAfterLast('/'))
        }
        if (foundKey != null) next = next.copy(lastKeyFile = foundKey)

        // a card that is not magic keeps its number: written, but nothing a read could be compared with
        val keptNumber = CommandVerdict.refusedOnlyCardNumber(cmd, clean)
        if (TagParser.isWriteCommand(cmd) && (status == null || status == 0) &&
            clean.isNotBlank() && (keptNumber || !TagParser.hasWriteError(clean, cmd))
        ) {
            next = next.copy(lastWriteSucceeded = true)
        }
        if (TagParser.isWriteCommand(cmd)) {
            next = next.copy(
                expected = if (next.lastWriteSucceeded && !keptNumber) sourceOf(current, command.trim()) else null,
                verify = null
            )
        }
        // a failed write too: it may have changed the card part way
        if (mayChangeCard(cmd)) next = next.copy(writtenSinceDump = true)

        // a read after a write says whether the copy took
        val expected = current.expected
        var verifying = false
        if (scan && detected != null) {
            next = next.copy(scanMissed = false, otherCardUid = null, verify = null)
            // Any other scan is of whatever is on the antenna by then: it is not held against the write
            val checks = expected != null && (verifyRead || cmd == verifyCommandFor(expected).lowercase())
            if (expected != null && !checks && canShow(expected, detected)) next = next.copy(expected = null)
            if (expected != null && checks && canShow(expected, detected)) {
                verifying = true
                val outcome = if (isCopyOf(expected, detected)) VerifyOutcome.MATCH else VerifyOutcome.MISMATCH
                next = next.copy(expected = null, verify = VerifyResult(outcome, describe(expected), describe(detected)))
            }
        }

        // A recovered T55xx password lives on the tag itself (TagParser/DetectedTag.t55xxPassword),
        // set fresh each parse, so it is never stale: a wipe or a different chip simply parses to a
        // new DetectedTag with no password, rather than needing separate clearing logic here.
        if (detected != null) {
            // a read-back is not a new source: the card that was copied stays the one to copy
            val lfCloneable = if (!verifying && detected.cloneCommand != null && detected.frequency != TagFrequency.HF_13_56) {
                detected
            } else {
                next.lastCloneableLfTag
            }
            // a chip that gave no ID is named after its kind, which says nothing about which one it is
            val sameCard = current.detectedTag?.uidOrId.equals(detected.uidOrId, ignoreCase = true) &&
                current.detectedTag?.family == detected.family && detected.uidOrId != detected.chipset
            val updatedDump = if (sameCard || foundDump != null) next.lastDumpFile else null
            val updatedKey = if (sameCard || foundKey != null) next.lastKeyFile else null
            val newSource = foundDump != null &&
                (detected.family == TagFamily.MIFARE_CLASSIC || detected.family == TagFamily.NTAG_ULTRALIGHT)
            val hfDumpArtifact = if (foundDump != null && newSource) {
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
                writtenSinceDump = next.writtenSinceDump && !newSource,
                lastDumpFile = updatedDump,
                lastKeyFile = updatedKey
            )
        } else if (foundDump != null) {
            val active = next.detectedTag
            if (active != null && (active.family == TagFamily.MIFARE_CLASSIC || active.family == TagFamily.NTAG_ULTRALIGHT)) {
                next = next.copy(
                    writtenSinceDump = false,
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

    /** A command, on its own, whose point is to say which card is on the antenna now. */
    private fun isScan(cmd: String): Boolean {
        val words = cmd.split(whitespaceRe)
        // `lf search -1` and the like read a captured signal, not the antenna
        if (';' in cmd || "-1" in words || "-f" in words) return false
        val verbs = words.takeWhile { !it.startsWith("-") }
        val verb = verbs.lastOrNull() ?: return false
        return verb == "auto" || verb == "search" || verb == "info" || verb == "reader" || verb == "detect"
    }

    private val nothingFoundRe = Regex(
        """No known/supported 13\.56 MHz tags found|No known 125/134 kHz tags found|No known LF tags found|""" +
            """Failed both LF / HF SEARCH|\bno tag found\b|card select failed|Can't select card""",
        RegexOption.IGNORE_CASE
    )
    private val hitRe = Regex("""\bValid .+ found""")

    // a reader command prints nothing at all for an empty antenna, so after a write silence counts too
    private fun foundNothing(current: WorkflowContext, cmd: String, clean: String): Boolean =
        !hitRe.containsMatchIn(clean) &&
            (nothingFoundRe.containsMatchIn(clean) || cmd == current.expected?.readCommand?.lowercase() ||
                // an online `lf search` with nothing there ends without saying so (cmdlf.c CmdLFfind)
                cmd.startsWith("lf search") && " -u" !in cmd && "Checking for known tags" in clean ||
                // and these are silent: a card select that times out is only logged for debugging
                (cmd == "hf mf info" || cmd == "hf mfu info") && "UID" !in clean)

    // The client names a file after the card it read it from. When that is another card than the one shown,
    // the cards were swapped: what was saved is that card's.
    private fun otherCardRead(known: DetectedTag?, cmd: String, savedDump: String?): String? {
        if (known == null || savedDump == null || ';' in cmd || TagParser.mayBeFrom(savedDump, known)) return null
        val words = cmd.split(whitespaceRe).takeWhile { !it.startsWith("-") }
        if (words.lastOrNull() !in setOf("autopwn", "dump", "csave", "gsave")) return null
        if (words.firstOrNull() != "hf" || !isReadBy(words, known)) return null
        return TagParser.namedUid(savedDump)
    }

    /** What [command], a write that went through, has put on the card, when the app knows it. */
    private fun sourceOf(ctx: WorkflowContext, command: String): DetectedTag? {
        val cmd = command.lowercase()
        if (cmd.startsWith("lf ")) {
            return listOfNotNull(ctx.lastCloneableLfTag, ctx.detectedTag)
                .firstOrNull { it.cloneCommand.equals(command, ignoreCase = true) }
        }
        // these write block 0 too, so the copy answers with the same UID
        if (listOf("hf mf restore", "hf mf cload", "hf mf gload").none { cmd.startsWith("$it ") }) return null
        val dump = ctx.lastHfDump?.takeIf {
            it.family == TagFamily.MIFARE_CLASSIC && it.dumpFile.substringAfterLast('/').lowercase() in cmd
        } ?: return null
        return writtenCard(dump)
    }

    /** The card a saved dump makes of a blank. */
    internal fun writtenCard(dump: HfDumpArtifact): DetectedTag = DetectedTag(
        family = dump.family,
        frequency = TagFrequency.HF_13_56,
        title = dump.title,
        summaryBadge = "UID ${dump.uidOrId}",
        uidOrId = dump.uidOrId,
        mifareSizeFlag = dump.mifareSizeFlag,
        readCommand = if (dump.family == TagFamily.MIFARE_CLASSIC) "hf mf info" else "hf mfu info"
    )

    // `lf t55xx detect` reads the chip, not the credential on it
    private fun canShow(expected: DetectedTag, read: DetectedTag): Boolean =
        !(expected.frequency != TagFrequency.HF_13_56 && read.family == TagFamily.T55XX)

    private fun isCopyOf(expected: DetectedTag, read: DetectedTag): Boolean =
        if (expected.frequency == TagFrequency.HF_13_56) {
            read.frequency == TagFrequency.HF_13_56 && (read.uidOrId.equals(expected.uidOrId, ignoreCase = true) ||
                TagParser.isRandomId(read.uidOrId) && TagParser.isRandomId(expected.uidOrId))
        } else {
            read.family == expected.family && (read.uidOrId.equals(expected.uidOrId, ignoreCase = true) ||
                expected.cloneCommand != null && expected.cloneCommand.equals(read.cloneCommand, ignoreCase = true))
        }

    /** Whether [command] may leave a HF card holding something else, so that a later dump is not the original's. */
    fun mayChangeCard(command: String): Boolean = command.lowercase().split(';').any { part ->
        val cmd = part.trim()
        val words = cmd.split(whitespaceRe)
        val script = scriptRun(words)
        // help text runs nothing
        if (words.any { it == "-h" || it == "--help" }) false
        // a shell line gets the reader when it starts a client of its own
        else if (cmd.startsWith("!")) startsAClient(cmd.drop(1))
        else if (script != null) !writesNoCard(script)
        else (cmd.startsWith("hf ") || cmd.startsWith("nfc ")) && (TagParser.isWriteCommand(cmd) ||
            TagParser.mayBeShortWrite(cmd) || CommandRisk.lineNeedsConfirmation(cmd))
    }

    /** What a `script run` line names, also when typed short as the client takes it. */
    private fun scriptRun(words: List<String>): String? = words.getOrNull(2)?.takeIf {
        words[0].length >= 2 && "script".startsWith(words[0]) && "run".startsWith(words[1])
    }

    private fun writesNoCard(script: String): Boolean {
        // the user's own scripts and the tools folder are not what the list below was read from
        if ("/.proxmark3/" in script || "/tools/" in script || ".." in script) return false
        val name = script.substringAfterLast('/').substringBeforeLast('.')
        return name in scriptsThatWriteNoCard || scriptKindsThatWriteNoCard.any(name::startsWith)
    }

    // as the client decides which shell lines get the reader (patch 0606)
    private fun startsAClient(shell: String): Boolean = "pm3-clone" in shell ||
        shell.split(shellBreaks).any { it.substringAfterLast('/') in clientNames }

    private val shellBreaks = Regex("[\\s;&|()\"'`]+")
    private val clientNames = setOf("pm3", "proxmark3")

    // The bundled scripts that write no HF card: they read, imitate, convert or deal with LF or the reader. Every
    // other one counts as writing, the user's own included: a wrong "may be your copy" only costs a question.
    private val scriptKindsThatWriteNoCard = listOf("lf_", "data_", "mem_", "paxton_", "pm3_", "pm5_")
    internal val scriptsThatWriteNoCard = setOf(
        "hf_14a_read_ltocm", "hf_14a_simapdu", "hf_14b_calypso", "hf_14b_mobib", "hf_14b_simapdu", "hf_mf_autopwn",
        "hf_mf_dump_luxeo", "hf_mf_em_util", "hf_mf_keycheck", "hf_mf_mini_dumpdecrypt", "hf_mf_sim_hid",
        "hf_mf_tnp3_dump", "hf_mf_tnp3_sim", "hf_mf_uidbruteforce", "hf_mf_uidkeycalc", "hf_mf_uidkeycalc_mizip",
        "hf_mfu_amiibo_sim", "hf_mfu_pwdgen_italy", "hf_ndef_dump", "hf_ntag_bruteforce", "amiibo_change_uid",
        "example", "findbits", "first_flash_update_bwm", "fm11rf08s_full",
        "fm11rf08s_recovery", "init_rdv4", "intertic", "mf_backdoor_dump", "multi_bruteforce",
        "niimbot_tag_patcher", "ntag_getsig", "parity", "rdv4_init_extflash", "read_t-union", "spi_flash_decode",
        "test_psk_clone", "theremin", "update_bwm", "xorcheck"
    )

    /** Whether a dump of [card] may be of the copy made from the saved one: the same ID, after a write. */
    private fun mayBeTheCopy(ctx: WorkflowContext, card: DetectedTag?): Boolean =
        ctx.writtenSinceDump && card != null && ctx.lastHfDump?.let { !isAnotherCard(it, card) } == true

    /** What to say when [command] saved a dump that was not taken as the card to copy, as it may be the copy. */
    fun keptNote(
        before: WorkflowContext, after: WorkflowContext, command: String, rawOutput: String, asked: Boolean = false
    ): String? {
        val saved = before.lastHfDump?.takeIf { before.writtenSinceDump && !asked } ?: return null
        // another card's dump does become the card to copy
        if (after.lastHfDump?.dumpFile != saved.dumpFile) return null
        val cmd = command.trim().lowercase()
        val dump = TagParser.extractSavedArtifacts(AnsiParser.stripAnsi(rawOutput), cmd).first ?: return null
        if (!TagParser.mayBeFrom(dump, writtenCard(saved))) return null
        return "This may be your copy, so the card to copy is still the dump of ${saved.title} " +
            "(UID ${saved.uidOrId}) read before. The new one is in the vault."
    }

    /**
     * [dump], which a phone read saved of the card on screen. Only a MIFARE Classic or an NTAG becomes the card
     * to copy. A part read of one never pushes a whole dump out, and what may be a read of the copy only does so
     * if [asked]: the dump then stays in the vault and [ctx] is unchanged.
     */
    fun adoptPhoneDump(
        ctx: WorkflowContext, dump: String, key: String?, ev1: Boolean = false, asked: Boolean = false
    ): WorkflowContext {
        val saved = ctx.lastHfDump
        val source = ctx.detectedTag
            ?.takeIf { it.family == TagFamily.MIFARE_CLASSIC || it.family == TagFamily.NTAG_ULTRALIGHT }
            ?.let {
                HfDumpArtifact(it.family, it.title, it.uidOrId, dump, key ?: ctx.lastKeyFile, it.mifareSizeFlag)
            }
        if (source != null && saved != null &&
            ("-partial" in dump && "-partial" !in saved.dumpFile || !asked && mayBeTheCopy(ctx, ctx.detectedTag))
        ) return ctx
        return ctx.copy(
            lastDumpFile = dump,
            lastKeyFile = key ?: ctx.lastKeyFile,
            // by name, so it says nothing about any other dump
            ev1Dump = if (ev1) dump else ctx.ev1Dump,
            lastHfDump = source ?: saved,
            writtenSinceDump = ctx.writtenSinceDump && source == null
        )
    }

    /** Why [tag] cannot be copied, for a card built so that it can't be. */
    fun cannotBeCopied(tag: DetectedTag): String? {
        val smartcard = tag.family == TagFamily.ISO14443A_OTHER &&
            tag.fields.firstOrNull { it.first == "SAK" }?.second?.trim()?.take(2)?.toIntOrNull(16)
                ?.let { it and 0x20 != 0 } == true
        val secure = tag.family in setOf(TagFamily.DESFIRE, TagFamily.EMV, TagFamily.SEOS, TagFamily.MIFARE_PLUS)
        if (!secure && !smartcard) return null
        return "This is a secure card, the kind used by banks, transit and newer door systems. Its keys cannot " +
            "be read out, so it cannot be copied. You can still look at what it shows openly."
    }

    private fun describe(tag: DetectedTag): String = "${tag.title} (${tag.summaryBadge})"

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

    /**
     * What reading [tag] costs while a saved dump is the card to copy and this card has none of its own: the
     * new dump takes its place. Null when there is nothing to lose.
     */
    private fun replacesSaved(ctx: WorkflowContext, tag: DetectedTag): String? {
        val saved = ctx.lastHfDump?.takeIf { ctx.lastDumpFile.isNullOrBlank() } ?: return null
        val which = "the saved ${saved.title} (UID ${saved.uidOrId})"
        return when {
            isAnotherCard(saved, tag) -> "Reading this card replaces $which as the card to copy."
            ctx.writtenSinceDump -> "This may be your copy of $which: reading it replaces that dump."
            // the same card again, with nothing written since: a fresh read of it
            else -> null
        }
    }

    // cload and eload take a dump for 1K unless another size is named
    // `cload` and `eload` take 1K unless told otherwise, and write only that much of a larger dump
    internal fun loadSize(flag: String): String = if (flag == "--1k") "" else "$flag "

    private fun mfuSimType(title: String): Int = when {
        title.contains("AES", ignoreCase = true) -> 14
        title.contains("Ultralight C", ignoreCase = true) -> 13
        title.contains("NTAG", ignoreCase = true) || title.contains("EV1", ignoreCase = true) -> 7
        else -> 2
    }

    // `hf 14a sim -t`: 2 is an Ultralight, 4 any ISO 14443-4 card, 1 a MIFARE Classic 1K
    private fun simType(tag: DetectedTag): Int {
        val sak = tag.fields.firstOrNull { it.first == "SAK" }?.second?.toIntOrNull(16) ?: return 1
        return when {
            sak and 0x20 != 0 -> 4
            sak == 0 -> 2
            else -> 1
        }
    }

    // a UID is 4, 7 or 10 bytes, and block 0 of one length does not fit a card of another
    private fun idMismatch(source: String, blank: String): String? =
        if (source.length == blank.length) null
        else "The saved card has a ${source.length / 2}-byte ID and this one ${blank.length / 2} bytes: " +
            "writing it can leave this card unreadable."

    private fun blankIdNote(uid: String): String =
        if (uid.length == 8) "" else " The blank needs a ${uid.length / 2}-byte ID too."

    private const val NOT_A_BLANK = "This was not recognised as a blank: writing replaces what it holds."

    // every family TagParser builds through its `lf(...)`/`hf(...)` helpers carries its own
    // readCommand, so this needs no per-family table; `hf search`/`lf search` is only a fallback
    // for a tag parsed before readCommand existed (e.g. from a saved wallet entry).
    private fun verifyCommandFor(tag: DetectedTag): String =
        tag.readCommand ?: if (tag.frequency == TagFrequency.HF_13_56) "hf search" else "lf search"

    private val macCaptureRe = Regex("""(?:^|/)iclass_mac_attack(?:-\d+)?\.bin$""", RegexOption.IGNORE_CASE)

    fun suggestNextSteps(
        ctx: WorkflowContext, connected: Boolean = true, hasNfc: Boolean = true
    ): List<NextStepAction> {
        val steps = nextSteps(ctx, connected, hasNfc)
        if (hasNfc) return steps
        // no step is offered that needs a radio the phone does not have; what opens a saved file stays
        val usable = steps.filterNot { it.phoneNfcKind != null && it.phoneNfcKind != PhoneNfcStepKind.OPEN_VAULT_DUMP }
        val offline = if (connected) emptyList() else nextSteps(ctx, connected, hasNfc = true)
            .filter { it.phoneNfcKind == PhoneNfcStepKind.OPEN_VAULT_DUMP && usable.none { s -> s.command == it.command } }
        return usable + offline
    }

    private fun nextSteps(ctx: WorkflowContext, connected: Boolean, hasNfc: Boolean): List<NextStepAction> {
        val steps = mutableListOf<NextStepAction>()
        val tag = ctx.detectedTag

        // Once written, the write is not the next thing to do until a read says it failed
        val written = ctx.lastWriteSucceeded || ctx.expected != null || ctx.verify?.outcome == VerifyOutcome.MATCH

        // Standalone Phone NFC next steps when no Proxmark is connected
        if (!connected && hasNfc && (tag?.frequency ?: ctx.expected?.frequency) == TagFrequency.HF_13_56) {
            return suggestPhoneNfcNextSteps(ctx, tag, written)
        }

        // Sniff follow-ups
        ctx.lastTraceProtocol?.let { proto ->
            // any other command, another kind of sniff included, may have replaced the trace
            if (ctx.lastCommand?.trim()?.startsWith("hf $proto sniff", ignoreCase = true) == true) {
                steps += NextStepAction(
                    id = "trace_list_$proto",
                    stepBadge = "Follow-up · Decode",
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

        // Step 3 · Verify Clone (Proxmark read-back + dual-radio Phone NFC verify for HF tags)
        val target = ctx.expected ?: tag
        if (target != null && (ctx.lastWriteSucceeded || ctx.expected != null)) {
            steps += NextStepAction(
                id = "verify_write_${target.family.name}",
                stepBadge = "Step 3 · Verify Clone",
                title = "Verify Written Tag",
                subtitle = if (ctx.expected != null) "Read the card again and compare it with what was written."
                else "Read the card again to see what is on it. The app cannot compare this write for you.",
                command = verifyCommandFor(target),
                placementPrompt = "Leave the newly written card on the ${target.frequency.antennaHint}.",
                isPrimary = true
            )
            if (target.frequency == TagFrequency.HF_13_56) steps += phoneVerifyStep(target, primary = false)
        }

        if (tag == null) return steps

        when (tag.family) {
            TagFamily.MIFARE_CLASSIC -> {
                val sizeFlag = tag.mifareSizeFlag ?: "--1k"
                val hasDump = !ctx.lastDumpFile.isNullOrBlank()
                val pendingHf = ctx.lastHfDump?.takeIf {
                    it.family == TagFamily.MIFARE_CLASSIC &&
                        isAnotherCard(it, tag)
                }

                var laterWrite: NextStepAction? = null
                // why the dump waiting for a blank should not be written to this card as it is
                var doubtful: String? = null
                val replaces = replacesSaved(ctx, tag)
                if (!hasDump && pendingHf != null) {
                    val safeDump = quoteArg(pendingHf.dumpFile)
                    // `hf mf restore` needs a key file; [withSourceKeys] made one where the dump could be read
                    val keyArg = pendingHf.keyFile?.let { " -k ${quoteArg(it)}" }
                    val srcSize = pendingHf.mifareSizeFlag ?: sizeFlag
                    val mismatch = idMismatch(pendingHf.uidOrId, tag.uidOrId)
                    val warning = mismatch ?: NOT_A_BLANK.takeIf { tag.magicType == null }
                    doubtful = warning
                    val write = when (tag.magicType) {
                        MagicCardType.GEN1A -> NextStepAction(
                            id = "mf_write_pending_gen1a",
                            stepBadge = "Saved card ready",
                            title = "Write ${pendingHf.title} to This Gen1A Blank",
                            subtitle = "Clones saved dump `${pendingHf.dumpFile}` (UID ${pendingHf.uidOrId}) onto this Gen1A card.",
                            command = "hf mf cload ${loadSize(srcSize)}-f $safeDump",
                            placementPrompt = "Keep this Gen1A magic blank steady on the HF (flat) antenna.",
                            isDestructive = true
                        )
                        MagicCardType.GEN4 -> NextStepAction(
                            id = "mf_write_pending_gen4",
                            stepBadge = "Saved card ready",
                            title = "Write ${pendingHf.title} to This Gen4 GTU Blank",
                            subtitle = "Loads saved dump `${pendingHf.dumpFile}` (UID ${pendingHf.uidOrId}) onto this Gen4 GTU/GDM card.",
                            command = "hf mf gload $srcSize -f $safeDump",
                            placementPrompt = "Keep this Gen4 GTU magic blank steady on the HF (flat) antenna.",
                            isDestructive = true
                        )
                        MagicCardType.GEN3 -> NextStepAction(
                            id = "mf_write_pending_gen3_manual",
                            stepBadge = "Manual step",
                            title = "Gen3 Blank Needs Manual UID Unlock First",
                            subtitle = "Gen3/APDU blanks have no single write command. Run `hf mf gen3uid` to set the UID, " +
                                "then `hf mf gen3blk` for the rest of block 0, before restoring `${pendingHf.dumpFile}`.",
                            command = "hf mf gen3uid -h"
                        )
                        else -> keyArg?.let {
                            NextStepAction(
                                id = "mf_write_pending_gen2",
                                stepBadge = "Saved card ready",
                                title = "Write ${pendingHf.title} to " +
                                    if (tag.magicType == null) "the Card on the Antenna" else "This Blank",
                                subtitle = "Restores saved dump `${pendingHf.dumpFile}` (UID ${pendingHf.uidOrId}) onto " +
                                    if (tag.magicType == null) "the card with UID ${tag.uidOrId}." else "this Gen2/CUID card.",
                                command = "hf mf restore $srcSize -f $safeDump$keyArg",
                                placementPrompt = "Keep this Gen2 / CUID blank steady on the HF (flat) antenna.",
                                isDestructive = true
                            )
                        }
                    }
                    if (write != null) {
                        if (!write.isDestructive) steps += write
                        else if (warning == null) steps += write.copy(isPrimary = !written)
                        // offered below the steps that only read, with what speaks against it
                        else laterWrite = write.copy(subtitle = "$warning ${write.subtitle}", warning = warning)
                    }
                }

                // once written, the step to take is the read-back: a second check button would drop it
                if (!hasDump && doubtful != null && !written) {
                    steps += NextStepAction(
                        id = "mf_blank_check",
                        stepBadge = "Your blank",
                        title = if (tag.magicType == null) "Not a Recognised Blank: Check Again"
                        else "This Blank Does Not Fit: Check Another",
                        subtitle = "$doubtful " + if (tag.magicType == null) {
                            "Put your blank flat on the antenna and check it again."
                        } else "Put another blank on the antenna and check it.",
                        command = "hf mf info",
                        isPrimary = true
                    )
                }

                if (!hasDump) {
                    val primaryAvailable = !written && replaces == null
                    if (tag.magicType == MagicCardType.GEN1A) {
                        steps += NextStepAction(
                            id = "mf_step1_csave",
                            stepBadge = "Step 1 · Instant Dump",
                            title = "Dump Gen1A Card via Backdoor",
                            subtitle = replaces?.let { "$it " }.orEmpty() +
                                "Gen1A magic backdoor detected — dumps all sectors in ~1 second without cracking.",
                            command = "hf mf csave $sizeFlag",
                            placementPrompt = "Keep the Gen1A card steady on the HF (flat) antenna.",
                            isPrimary = primaryAvailable,
                            isDestructive = replaces != null,
                            warning = replaces
                        )
                    }
                    val prngNote = when (tag.prngStrength?.lowercase()) {
                        "weak" -> "Weak PRNG: a known weakness, so finding the keys is usually quick."
                        "static" -> "This card repeats its random number, so finding its keys is usually quick."
                    "static encrypted" -> "Static encrypted nonce — autopwn runs the backdoor (SEN) recovery for it."
                        "hard", "hardened" -> "Better protected card: tries your saved keys first. Cracking the rest can take many minutes."
                        else -> "Tries your saved keys first, then works out the rest on the phone."
                    }
                    steps += NextStepAction(
                        id = "mf_step1_autopwn",
                        stepBadge = "Step 1 · Read card",
                        title = "Crack Keys & Dump Card",
                        subtitle = replaces?.let { "$it " }.orEmpty() + prngNote,
                        command = "hf mf autopwn $sizeFlag -f ${SmartKeyring.SMART_DICT_NAME}",
                        // asks first: the dump it saves takes the place of the one waiting to be written
                        isDestructive = replaces != null,
                        warning = replaces,
                        placementPrompt = "Keep the MIFARE Classic card steady on the HF (flat) antenna.",
                        isPrimary = primaryAvailable && tag.magicType != MagicCardType.GEN1A
                    )
                    // after a write the read-back runs this very command: offered twice, one would drop the check
                    if (ctx.expected == null) steps += NextStepAction(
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
                    laterWrite?.let { steps += it }
                } else {
                    val dump = ctx.lastDumpFile!!
                    val safeDump = quoteArg(dump)
                    val keyArg = ctx.lastKeyFile?.takeIf { VaultActions.mayBeKeyFile(it, sectorsOf(tag.mifareSizeFlag)) }
                        ?.let { " -k ${quoteArg(it)}" }
                    // which write works depends on the blank, so that comes first: its check offers the right one
                    steps += NextStepAction(
                        id = "mf_step2_blank",
                        stepBadge = "Step 2 · Your blank",
                        title = "Check Your Blank Card",
                        subtitle = "Finds out what kind of blank you have and offers the write that works on it.",
                        command = "hf mf info",
                        placementPrompt = "Remove the original card and place your blank on the HF (flat) antenna.",
                        isPrimary = !written
                    )
                    steps += NextStepAction(
                        id = "mf_step2_cload",
                        stepBadge = "Step 2 · Clone (Gen1A)",
                        title = "Clone to Gen1A Magic Card",
                        subtitle = "Uses saved dump `$dump`. Best for Chinese Gen1A magic blanks." + blankIdNote(tag.uidOrId),
                        command = "hf mf cload ${loadSize(sizeFlag)}-f $safeDump",
                        placementPrompt = "Remove the original card and place a Gen1A magic blank on the HF (flat) antenna.",
                        isDestructive = true,
                        swapsCard = true
                    )
                    if (keyArg != null) steps += NextStepAction(
                        id = "mf_step2_restore",
                        stepBadge = "Step 2 · Clone (Gen2 / CUID)",
                        title = "Restore to Gen2 / CUID Blank",
                        subtitle = "Writes dump `$dump` onto a Gen2 / CUID or standard card. A card that is not " +
                            "magic keeps its own ID (block 0)." + blankIdNote(tag.uidOrId),
                        command = "hf mf restore $sizeFlag -f $safeDump$keyArg",
                        placementPrompt = "Remove the original card and place a Gen2 / CUID magic blank on the HF (flat) antenna.",
                        isDestructive = true,
                        swapsCard = true
                    )
                    steps += NextStepAction(
                        id = "mf_step2_gload",
                        stepBadge = "Step 2 · Clone (Gen4 GTU)",
                        title = "Load to Gen4 GTU / GDM Blank",
                        subtitle = "Writes dump `$dump` onto a Gen4 GTU/GDM magic card." + blankIdNote(tag.uidOrId),
                        command = "hf mf gload $sizeFlag -f $safeDump",
                        placementPrompt = "Remove the original card and place a Gen4 GTU magic blank on the HF (flat) antenna.",
                        isDestructive = true,
                        swapsCard = true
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
                if (dump == null) {
                    val replaces = replacesSaved(ctx, tag)
                    steps += NextStepAction(
                        id = "mfu_dump",
                        stepBadge = "Step 1 · Dump",
                        title = "Dump All Tag Pages",
                        subtitle = replaces?.let { "$it " }.orEmpty() + "Read every memory page and save a copy on this phone.",
                        command = "hf mfu dump",
                        placementPrompt = "Keep the ${tag.title} tag on the HF (flat) antenna.",
                        isPrimary = !written && replaces == null,
                        isDestructive = replaces != null,
                        warning = replaces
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
                    if (pendingNtag != null) steps += NextStepAction(
                        id = "mfu_write_pending",
                        stepBadge = "Saved tag ready",
                        title = "Write ${pendingNtag.title} to This Tag",
                        subtitle = "$NOT_A_BLANK Copies the data pages of `${pendingNtag.dumpFile}`; this tag keeps its own ID (UID).",
                        command = "hf mfu restore -f ${quoteArg(pendingNtag.dumpFile)}",
                        placementPrompt = "Keep this blank NTAG/Ultralight steady on the HF (flat) antenna.",
                        isDestructive = true,
                        warning = NOT_A_BLANK
                    )
                } else {
                    val safeDump = quoteArg(dump)
                    steps += NextStepAction(
                        id = "mfu_restore",
                        stepBadge = "Step 2 · Clone",
                        title = "Write Dump to Blank Tag",
                        subtitle = "Copies the data pages of `$dump` onto a compatible NTAG/Ultralight. The blank keeps its own ID (UID).",
                        command = "hf mfu restore -f $safeDump",
                        placementPrompt = "Remove the original tag and place a blank NTAG/Ultralight on the HF antenna.",
                        isPrimary = !written,
                        isDestructive = true,
                        swapsCard = true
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
                val dump = ctx.lastDumpFile?.let(::quoteArg)
                if (dump != null) {
                    steps += viewStep("iclass_view", "hf iclass view -f $dump", primary = true)
                    steps += NextStepAction(
                        id = "iclass_emulate",
                        stepBadge = "Emulate",
                        title = "Simulate This Card on the Proxmark",
                        subtitle = "Loads the dump into the reader and answers as the card.",
                        command = "hf iclass eload -f $dump; hf iclass sim -t 3"
                    )
                    steps += NextStepAction(
                        id = "iclass_restore",
                        stepBadge = "Write",
                        title = "Restore Dump to a Blank Card",
                        subtitle = "Writes blocks 6 to 18, where the access data is, using standard key 0.",
                        command = "hf iclass restore -f $dump --first 6 --last 18 --ki 0",
                        placementPrompt = "Remove the original card and place a writable iCLASS card on the HF (flat) antenna.",
                        isDestructive = true,
                        swapsCard = true
                    )
                }
                steps += NextStepAction(
                    id = "iclass_dump",
                    stepBadge = "Step 1 · Dump",
                    title = "Dump iCLASS Legacy Memory",
                    subtitle = "Authenticate with standard key index 0 and dump blocks.",
                    command = "hf iclass dump --ki 0",
                    isPrimary = dump == null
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
                val dump = ctx.lastDumpFile?.let(::quoteArg)
                if (dump != null) {
                    steps += viewStep("hf15_view", "hf 15 view -f $dump", primary = true)
                    steps += NextStepAction(
                        id = "hf15_emulate",
                        stepBadge = "Emulate",
                        title = "Simulate This Tag on the Proxmark",
                        subtitle = "Loads the dump into the reader and answers as the tag, until you stop it.",
                        command = "hf 15 eload -f $dump; hf 15 sim -u ${tag.uidOrId}"
                    )
                    steps += NextStepAction(
                        id = "hf15_restore",
                        stepBadge = "Write",
                        title = "Restore Dump to a Blank Tag",
                        subtitle = "Writes the data blocks. The tag keeps its own ID (UID).",
                        command = "hf 15 restore -f $dump",
                        placementPrompt = "Remove the original tag and place a writable ISO 15693 tag on the HF (flat) antenna.",
                        isDestructive = true,
                        swapsCard = true
                    )
                }
                steps += NextStepAction(
                    id = "hf15_dump",
                    stepBadge = "Step 1 · Dump",
                    title = "Dump ISO 15693 Blocks",
                    subtitle = "Read all data blocks from this NFC-V tag.",
                    command = "hf 15 dump",
                    isPrimary = dump == null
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
                    command = "hf 14a sim -t ${simType(tag)} --uid ${tag.uidOrId}"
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
                            placementPrompt = "Keep the tag flat on the LF (coil) antenna.",
                            isPrimary = true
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
                        isPrimary = !unread && !written,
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
                        isPrimary = !written,
                        isDestructive = true
                    )
                } else {
                    // a Paxton copy goes on a Hitag 2, not on this
                    val pendingLf = ctx.lastCloneableLfTag?.takeIf { it.cloneTarget == "T5577" }
                    if (pendingLf?.cloneCommand != null) {
                        steps += NextStepAction(
                            id = "t55_write_last_lf",
                            stepBadge = "Ready · 1-Tap Clone",
                            title = "Write ${pendingLf.title} to This T5577",
                            subtitle = "Clones your previously scanned ${pendingLf.summaryBadge} onto this T5577. " +
                                "A T5577 that already opens something is overwritten.",
                            command = pendingLf.cloneCommand,
                            placementPrompt = "Keep this blank T5577 steady on the LF (coil) antenna.",
                            isPrimary = !written,
                            isDestructive = true
                        )
                    }
                    steps += NextStepAction(
                        id = "t55_dump",
                        stepBadge = "Inspect",
                        title = "Dump T5577 Blocks",
                        subtitle = "Read pages 0 and 1 (all 32-bit blocks) before writing.",
                        command = "lf t55xx dump",
                        isPrimary = !written && pendingLf == null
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
                        isPrimary = !written,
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
            // PAXTON keeps its own case below (Hitag 2 target).
            TagFamily.NEXWATCH,
            TagFamily.MOTOROLA -> {
                tag.cloneCommand?.let { cloneCmd ->
                    steps += NextStepAction(
                        id = "lf_clone_${tag.family.name}",
                        stepBadge = "Step 1 · Clone to Blank",
                        title = "Clone ${tag.title} to ${tag.cloneTarget}",
                        subtitle = "Writes ${tag.summaryBadge} directly onto a rewritable ${tag.cloneTarget} blank.",
                        command = cloneCmd,
                        placementPrompt = "1. Remove the original ${tag.title} card.\n2. Place a blank ${tag.cloneTarget} fob/card on the ${tag.frequency.antennaHint}.",
                        isPrimary = !written,
                        isDestructive = true,
                        swapsCard = true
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
                        isPrimary = ctx.lastDumpFile == null || tag.family != TagFamily.LEGIC && tag.family != TagFamily.TOPAZ
                    )
                }
                val saved = ctx.lastDumpFile?.let(::quoteArg)
                if (saved != null && tag.family == TagFamily.TOPAZ) {
                    steps += viewStep("topaz_view", "hf topaz view -f $saved", primary = true)
                    steps += NextStepAction(
                        id = "topaz_emulate",
                        stepBadge = "Emulate",
                        title = "Simulate This Tag on the Proxmark",
                        subtitle = "Answers as the saved tag, until you stop it.",
                        command = "hf topaz sim -f $saved"
                    )
                }
                if (saved != null && tag.family == TagFamily.LEGIC) {
                    steps += viewStep("legic_view", "hf legic view -f $saved", primary = true)
                    steps += NextStepAction(
                        id = "legic_restore",
                        stepBadge = "Write",
                        title = "Restore Dump to a LEGIC Card",
                        subtitle = "Writes the dump back to a card of the same size. The card keeps its own ID.",
                        command = "hf legic restore -f $saved",
                        placementPrompt = "Place the LEGIC card to be written on the HF (flat) antenna.",
                        isDestructive = true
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
                        isPrimary = !written,
                        isDestructive = true,
                        swapsCard = true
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
        }

        val result = ctx.ev1Dump?.let { forEv1(steps, it) } ?: steps
        return withCardKeys(ctx, writeAgain(ctx, result))
    }

    private fun withCardKeys(ctx: WorkflowContext, steps: List<NextStepAction>): List<NextStepAction> {
        val last = ctx.lastCommand ?: return steps
        if (!last.startsWith("hf mf restore ") || ctx.lastWriteSucceeded || " -k " !in last || " --ka" in last) return steps
        return steps + NextStepAction(
            id = "mf_restore_ka",
            stepBadge = "The blank has its own keys",
            title = "Write Again With This Card's Keys (--ka)",
            subtitle = "Only if this blank already holds these keys, such as after an unfinished copy. " +
                "A blank with other keys has to be read first.",
            command = "$last --ka",
            placementPrompt = "Keep the same blank on the HF (flat) antenna.",
            isDestructive = true
        )
    }

    /** After a read-back that does not match, the card to write is still the one that was copied. */
    private fun writeAgain(ctx: WorkflowContext, steps: List<NextStepAction>): List<NextStepAction> {
        val tag = ctx.detectedTag ?: return steps
        if (ctx.verify?.outcome != VerifyOutcome.MISMATCH || tag.frequency == TagFrequency.HF_13_56) return steps
        val source = ctx.lastCloneableLfTag ?: return steps
        val command = source.cloneCommand?.takeIf { it != tag.cloneCommand } ?: return steps
        val again = NextStepAction(
            id = "lf_write_again",
            stepBadge = "Try again",
            title = "Write ${source.title} Again",
            subtitle = "The card read back is not the copy. Writes ${source.summaryBadge} once more.",
            command = command,
            placementPrompt = "Keep the blank ${source.cloneTarget} on the ${source.frequency.antennaHint}.",
            isPrimary = true,
            isDestructive = true
        )
        // the old ID read back is not something to copy from here
        return listOf(again) + steps.filter { it.command != command && it.command != tag.cloneCommand }
            .map { it.copy(isPrimary = false) }
    }

    private val ev1SavedRe = Regex("""Saved 1152 bytes to binary file `(.+?)`""")

    /**
     * An EV1 1K dump has two sectors more than a 1K card: `cload` refuses the file (fileutils.c,
     * load_dump_check_len), `gload` needs `--1k+` and the emulator the 2K size, as in the vault.
     */
    private fun forEv1(steps: List<NextStepAction>, name: String): List<NextStepAction> =
        steps.filterNot { it.command.startsWith("hf mf cload ") && name in it.command && it.id != "mf_write_pending_gen1a" }
            .map { step -> if (step.id != "mf_write_pending_gen1a" || name !in step.command) step else NextStepAction(
                id = "mf_ev1_gen1a",
                stepBadge = "Wrong blank",
                title = "This Dump Cannot Go on a Gen1A Blank",
                subtitle = "It is from an EV1 card, which has more sectors. Use a Gen2 / CUID or Gen4 blank.",
                command = "hf mf info",
                placementPrompt = "Place a Gen2 / CUID or Gen4 blank on the HF (flat) antenna."
            ) }.map { step ->
            if (name !in step.command) step else step.copy(
                command = step.command
                    .replace(Regex("^hf mf gload --1k "), "hf mf gload --1k+ ")
                    .replace(Regex("^hf mf eload "), "hf mf eload --2k -q 72 ")
                    .replace("; hf mf sim --1k ", "; hf mf sim --2k "),
                subtitle = if (step.command.startsWith("hf mf restore ")) {
                    step.subtitle + " Sectors 16 and 17 of this EV1 dump are not restored."
                } else step.subtitle
            )
        }

    private fun viewStep(id: String, command: String, primary: Boolean = false) = NextStepAction(
        id = id,
        stepBadge = "Inspect",
        title = "View Saved Dump",
        subtitle = "Read what was saved from this tag. No reader needed.",
        command = command,
        isPrimary = primary
    )

    private fun phoneVerifyStep(target: DetectedTag, primary: Boolean) = NextStepAction(
        id = "verify_phone_nfc_${target.family.name}",
        stepBadge = "Check with phone",
        title = "Verify Clone on Phone NFC",
        subtitle = "Hold the written card to your phone to read its ID back.",
        command = "Phone NFC → Identify & Verify",
        placementPrompt = "Hold the newly written card against the back of your phone.",
        isPrimary = primary,
        phoneNfcKind = PhoneNfcStepKind.IDENTIFY_VERIFY
    )

    private fun suggestPhoneNfcNextSteps(ctx: WorkflowContext, tag: DetectedTag?, written: Boolean): List<NextStepAction> {
        val steps = mutableListOf<NextStepAction>()
        val dump = ctx.lastDumpFile
        val target = ctx.expected ?: tag
        if (target != null && (ctx.lastWriteSucceeded || ctx.expected != null)) {
            steps += phoneVerifyStep(target, primary = true)
        }
        if (tag == null) return steps
        when (tag.family) {
            TagFamily.MIFARE_CLASSIC -> {
                val pendingHf = ctx.lastHfDump?.takeIf {
                    it.family == TagFamily.MIFARE_CLASSIC &&
                        isAnotherCard(it, tag)
                }
                if (dump == null && pendingHf != null) {
                    val warning = idMismatch(pendingHf.uidOrId, tag.uidOrId) ?: NOT_A_BLANK
                    // offered, but not pushed: a phone cannot tell a blank from a card in use
                    steps += NextStepAction(
                        id = "phone_mfc_write_pending",
                        stepBadge = "Saved card ready",
                        title = "Write ${pendingHf.title} to This Blank",
                        subtitle = "$warning Writes saved dump `${pendingHf.dumpFile}` (UID ${pendingHf.uidOrId}) onto a Gen2/CUID blank.",
                        command = "Phone NFC → Write Gen2/CUID (${pendingHf.dumpFile})",
                        placementPrompt = "Hold this blank Gen2 / CUID card against the back of your phone.",
                        isDestructive = true,
                        phoneNfcKind = PhoneNfcStepKind.WRITE_MIFARE_CLASSIC,
                        fileArg = pendingHf.dumpFile,
                        warning = warning
                    )
                }
                if (dump == null) {
                    val replaces = replacesSaved(ctx, tag)
                    steps += NextStepAction(
                        id = "phone_mfc_dump",
                        stepBadge = "Phone NFC · Dump",
                        title = "Dictionary Dump via Phone NFC",
                        subtitle = replaces?.let { "$it " }.orEmpty() +
                            "Tests custom_keys.dic & bundled .dic keys natively on your phone (fast resumable mode).",
                        command = "Phone NFC → MIFARE Classic Dump",
                        placementPrompt = "Hold the MIFARE Classic card against the back of your phone.",
                        isPrimary = !written && replaces == null,
                        isDestructive = replaces != null,
                        warning = replaces,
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
                        isPrimary = !written,
                        isDestructive = true,
                        swapsCard = true,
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
                    // offered, but not pushed: a phone cannot tell a blank from a card in use
                    steps += NextStepAction(
                        id = "phone_ntag_write_pending",
                        stepBadge = "Saved tag ready",
                        title = "Write ${pendingNtag.title} to This Tag",
                        subtitle = "$NOT_A_BLANK Copies the user pages of `${pendingNtag.dumpFile}`; the tag keeps its own ID (UID).",
                        command = "Phone NFC → Write NTAG (${pendingNtag.dumpFile})",
                        placementPrompt = "Hold this blank NTAG / Ultralight tag against the back of your phone.",
                        isDestructive = true,
                        phoneNfcKind = PhoneNfcStepKind.WRITE_NTAG,
                        fileArg = pendingNtag.dumpFile,
                        warning = NOT_A_BLANK
                    )
                }
                if (dump == null) {
                    val replaces = replacesSaved(ctx, tag)
                    steps += NextStepAction(
                        id = "phone_ntag_dump",
                        stepBadge = "Phone NFC · Dump",
                        title = "Dump NTAG / Ultralight Pages",
                        subtitle = replaces?.let { "$it " }.orEmpty() +
                            "Reads full page map via GET_VERSION + READ and saves a dump.",
                        command = "Phone NFC → NTAG Full Dump",
                        placementPrompt = "Hold the ${tag.title} tag against the back of your phone.",
                        isPrimary = !written && replaces == null,
                        isDestructive = replaces != null,
                        warning = replaces,
                        phoneNfcKind = PhoneNfcStepKind.DUMP_NTAG
                    )
                } else {
                    steps += NextStepAction(
                        id = "phone_ntag_write",
                        stepBadge = "Phone NFC · Write",
                        title = "Write Dump to Blank NTAG",
                        subtitle = "Copies the user pages of `$dump`. The blank keeps its own ID (UID).",
                        command = "Phone NFC → Write NTAG ($dump)",
                        placementPrompt = "Hold a blank NTAG / Ultralight tag against the back of your phone.",
                        isPrimary = !written,
                        isDestructive = true,
                        swapsCard = true,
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
                    title = "Check a bank or transit card",
                    subtitle = "Reads DESFire HW/SW/AIDs and EMV contactless PPSE/AID/masked PAN via ISO-DEP.",
                    command = "Phone NFC → DESFire & EMV Probe",
                    placementPrompt = "Hold the ISO-DEP / DESFire / payment card against the back of your phone.",
                    isPrimary = true,
                    phoneNfcKind = PhoneNfcStepKind.PROBE_DESFIRE_EMV
                )
            }
            TagFamily.ISO15693 -> {
                if (dump != null) {
                    steps += NextStepAction(
                        id = "phone_15693_open",
                        stepBadge = "Saved",
                        title = "Look at the Saved Dump",
                        subtitle = "Opens `${dump.substringAfterLast('/')}`.",
                        command = "Phone NFC → Open Dump",
                        isPrimary = !written,
                        phoneNfcKind = PhoneNfcStepKind.OPEN_VAULT_DUMP,
                        fileArg = dump
                    )
                }
                steps += NextStepAction(
                    id = "phone_15693_dump",
                    stepBadge = "Phone NFC · Dump",
                    title = "Dump ISO 15693 (NfcV) Blocks",
                    subtitle = "Reads ICODE / ST25TV / Tag-it system info and memory blocks into a dump.",
                    command = "Phone NFC → ISO 15693 Dump",
                    placementPrompt = "Hold the ISO 15693 tag against the back of your phone.",
                    isPrimary = dump == null,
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
                } else {
                    steps += NextStepAction(
                        id = "phone_needs_reader",
                        stepBadge = "Needs a Proxmark",
                        title = "A Phone Can Only Read This Card's ID",
                        subtitle = "Connect a Proxmark to read what the ${tag.family.label} card holds.",
                        command = tag.infoCommand ?: "hf search"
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
