package dev.proxmark.pocket.tools

import dev.proxmark.pocket.terminal.AnsiParser

enum class TagFrequency(val label: String, val antennaHint: String) {
    HF_13_56("HF · 13.56 MHz", "HF (flat) antenna"),
    LF_125("LF · 125 kHz", "LF (coil) antenna"),
    LF_134("LF · 134 kHz", "LF (coil) antenna")
}

enum class TagFamily(val label: String) {
    MIFARE_CLASSIC("MIFARE Classic"),
    NTAG_ULTRALIGHT("NTAG / Ultralight"),
    DESFIRE("MIFARE DESFire"),
    MIFARE_PLUS("MIFARE Plus"),
    ISO14443A_OTHER("ISO 14443-A"),
    ISO14443B("ISO 14443-B"),
    ISO15693("ISO 15693"),
    ICLASS("HID iCLASS"),
    FELICA("FeliCa"),
    EM410X("EM410x"),
    HID_PROX("HID Prox"),
    AWID("AWID"),
    INDALA("Indala"),
    IOPROX("IOProx"),
    PARADOX("Paradox"),
    PYRAMID("Pyramid"),
    VIKING("Viking"),
    FDXB("FDX-B"),
    T55XX("T55xx Rewritable")
}

enum class MagicCardType(val label: String) {
    GEN1A("Gen1A Magic"),
    GEN2_CUID("Gen2 / CUID Magic"),
    GEN4("Gen4 Ultimate Magic")
}

/** Native Android Phone NFC action attached to a guided step when operating without a Proxmark. */
enum class PhoneNfcStepKind {
    DUMP_MIFARE_CLASSIC,
    WRITE_MIFARE_CLASSIC,
    DUMP_NTAG,
    WRITE_NTAG,
    PROBE_DESFIRE_EMV,
    DUMP_ISO15693,
    OPEN_VAULT_DUMP
}

data class DetectedTag(
    val family: TagFamily,
    val frequency: TagFrequency,
    val title: String,
    val summaryBadge: String,
    val uidOrId: String,
    val fields: List<Pair<String, String>> = emptyList(),
    val mifareSizeFlag: String? = null, // "--1k", "--2k", "--4k", "--mini"
    val prngStrength: String? = null,   // "Weak", "Static", "Hard"
    val magicType: MagicCardType? = null,
    val passwordLocked: Boolean = false,
    val cloneCommand: String? = null,
    val simCommand: String? = null,
    val rawHex: String? = null
)

data class HfDumpArtifact(
    val family: TagFamily,
    val title: String,
    val uidOrId: String,
    val dumpFile: String,
    val keyFile: String? = null,
    val mifareSizeFlag: String? = null
)

data class NextStepAction(
    val id: String,
    val stepBadge: String,
    val title: String,
    val subtitle: String,
    val command: String,
    val placementPrompt: String? = null,
    val isPrimary: Boolean = false,
    val isDestructive: Boolean = false,
    val phoneNfcKind: PhoneNfcStepKind? = null,
    val fileArg: String? = null
)

data class DeviceCapabilities(
    val isPm5: Boolean = false,
    val hasRdv4Flash: Boolean = false,
    val hasRdv4Smartcard: Boolean = false,
    val checkedRdv4Addons: Boolean = false,
    val detected: Boolean = false
)

data class WorkflowContext(
    val detectedTag: DetectedTag? = null,
    val lastCloneableLfTag: DetectedTag? = null,
    val lastHfDump: HfDumpArtifact? = null,
    val lastDumpFile: String? = null,
    val lastKeyFile: String? = null,
    val lastTraceProtocol: String? = null,
    val hasRawLfSamples: Boolean = false,
    val lastWriteSucceeded: Boolean = false,
    val lastCommand: String? = null,
    val capabilities: DeviceCapabilities = DeviceCapabilities()
) {
    fun nextSteps(connected: Boolean = true): List<NextStepAction> =
        TagWorkflowEngine.suggestNextSteps(this, connected)
}

/**
 * Parses real RRG/Iceman console output into a structured DetectedTag + capture artifacts
 * and computes contextual "If This → Then That" next steps with pre-filled commands.
 */
object TagWorkflowEngine {
    // HF patterns (supports both colon `UID:` and upstream dot-padded `UID.......` / `PUPI.....` / `CSN...` / `IDm....`)
    private val uidRe = Regex("""\bUID\s*(?::|\.{2,})\s*([0-9A-Fa-f]{2}(?:[\s:][0-9A-Fa-f]{2}){2,9}|[0-9A-Fa-f]{8,20})""")
    private val pupiRe = Regex("""\bPUPI\s*(?::|\.{2,})\s*([0-9A-Fa-f]{2}(?:[\s:][0-9A-Fa-f]{2}){3}|[0-9A-Fa-f]{8})""")
    private val atqaRe = Regex("""\bATQA\s*:\s*([0-9A-Fa-f]{2}\s+[0-9A-Fa-f]{2})""")
    private val sakRe = Regex("""\bSAK\s*:\s*([0-9A-Fa-f]{2})""")
    private val csnRe = Regex("""\bCSN\s*(?::|\.{2,})\s*([0-9A-Fa-f]{2}(?:\s+[0-9A-Fa-f]{2}){7}|[0-9A-Fa-f]{16})""")
    private val idmRe = Regex("""\bIDm\s*(?::|\.{2,})\s*([0-9A-Fa-f]{2}(?:\s+[0-9A-Fa-f]{2}){7}|[0-9A-Fa-f]{16})""")
    private val prngRe = Regex("""Prng\s+detection\s*[:.]+\s*(\w+)""", RegexOption.IGNORE_CASE)

    // LF patterns (matched against verbatim upstream RRG/Iceman PrintAndLogEx output)
    private val em410xRe = Regex("""EM\s*410x(?:\s+XL)?\s+ID\s*:?\s*([0-9A-Fa-f]{8,22})""", RegexOption.IGNORE_CASE)
    private val hidBracketRe = Regex("""\[\s*([A-Za-z0-9_-]{2,16})\s*\]\s+([^\n]+)""")
    private val hidFcRe = Regex("""\bFC\s*[:=]\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val hidCnRe = Regex("""\bCN\s*[:=]\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val hidRawRe = Regex("""(?:Raw|HID\s+Prox\s+ID)\s*[:=]\s*([0-9A-Fa-f]{8,24})""", RegexOption.IGNORE_CASE)
    private val awidRe = Regex(
        """AWID[^\n]*?FC\s*[:=]\s*(\d+)[^\n]*?(?:Card|CN)\s*[:=]\s*(\d+)""",
        RegexOption.IGNORE_CASE
    )
    private val lineLenRe = Regex("""(?:len\s*[:=]\s*(\d+)|(\d+)-bit)""", RegexOption.IGNORE_CASE)
    private val indalaRe = Regex("""Indala[^\n]*?Raw\s*[:=]\s*([0-9A-Fa-f]{8,56})""", RegexOption.IGNORE_CASE)
    private val ioProxRawRe = Regex("""IO\s*Prox[^\n]*?Raw\s*[:=]\s*([0-9A-Fa-f]{8,24})""", RegexOption.IGNORE_CASE)
    private val ioProxXsfRe = Regex("""IO\s*Prox[^\n]*?XSF\([^)]+\)\s*([0-9A-Fa-f]{6,24})""", RegexOption.IGNORE_CASE)
    private val paradoxRe = Regex("""Paradox[^\n]*?FC\s*[:=]\s*(\d+)[^\n]*?Card\s*[:=]\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val pyramidRe = Regex(
        """Pyramid[^\n]*?FC\s*[:=]\s*(\d+)[^\n]*?Card\s*[:=]\s*(\d+)""",
        RegexOption.IGNORE_CASE
    )
    private val vikingRe = Regex("""Viking(?:\s*-\s*Card|\s+ID\s*[:=]?)\s*([0-9A-Fa-f]{8})""", RegexOption.IGNORE_CASE)
    private val fdxbAnimalIdRe = Regex("""Animal\s+ID\s*[:=]\s*(\d+)\s*-\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val fdxbCountryRe = Regex("""Country\s*Code\s*[:=]\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val fdxbNationalRe = Regex("""National\s*Code\s*[:=]\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val fdxbInlineRe = Regex("""FDX-B[^\n]*?(?:Country|CC)\s*[:=]\s*(\d+)[^\n]*?(?:ID|National)\s*[:=]\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val t55xxChipRe = Regex("""Chip\s+type\s*[.:]+\s*(Q5/T5555|T55x7|T5555|Q5)""", RegexOption.IGNORE_CASE)
    private val t55xxModRe = Regex("""Modulation\s*[.:]+\s*([A-Za-z0-9/_ -]+)""", RegexOption.IGNORE_CASE)
    private val t55xxRateRe = Regex("""Bit\s+rate\s*[.:]+\s*([^\n]+)""", RegexOption.IGNORE_CASE)
    private val t55xxPwdRe = Regex("""Password\s+(?:set|mode)\s*[.:]+\s*(Yes|No)""", RegexOption.IGNORE_CASE)

    // Hardware capability patterns (upstream cmdhw.c hw version / hw status)
    private val extFlashRe = Regex(
        """(?:External\s+flash(?:\s+memory)?|Flash\s+Memory)(?:\s*[.:]+\s*|\s+)(present|detected|absent|not\s+present)""",
        RegexOption.IGNORE_CASE
    )
    private val smartcardRe = Regex(
        """Smartcard(?:\s+reader|\s+module)?(?:\s*[.:]+\s*|\s+)(present|detected|absent|not\s+present)""",
        RegexOption.IGNORE_CASE
    )

    // Saved artifacts (upstream fileutils.c:583 `Saved 1024 bytes to binary file \`hf-mf-UID-dump.bin\``)
    private val savedFileRe = Regex("""(?:Saved|Wrote)[^\n`']*?(?:to\s+|file\s+)[`']?([^\s`'",)]+\.(?:bin|eml|json|mfd|trace))[`']?""", RegexOption.IGNORE_CASE)
    private val keyFileRe = Regex("""([A-Za-z0-9_./-]+key[A-Za-z0-9_.-]*\.(?:bin|dic))""", RegexOption.IGNORE_CASE)
    private val dumpFileRe = Regex("""([A-Za-z0-9_./-]+dump[A-Za-z0-9_.-]*\.(?:bin|eml|json|mfd))""", RegexOption.IGNORE_CASE)

    private val writeErrorRe = Regex("""\b(?:fail|failed|error|cannot|could\s+not|abort|timeout|no\s+tag|not\s+found)\b""", RegexOption.IGNORE_CASE)

    private fun quoteArg(arg: String): String =
        if (arg.any { it.isWhitespace() } && !arg.startsWith("\"")) "\"$arg\"" else arg

    private fun formatSpacedHex(raw: String): Pair<String, String> {
        val compact = raw.replace(" ", "").replace(":", "").uppercase()
        val spaced = compact.chunked(2).joinToString(" ")
        return spaced to compact
    }

    private fun isWriteCommand(lowerCmd: String): Boolean =
        lowerCmd.startsWith("hf mf cload") ||
            lowerCmd.startsWith("hf mf restore") ||
            lowerCmd.startsWith("hf mf csetuid") ||
            lowerCmd.startsWith("hf mfu restore") ||
            (lowerCmd.startsWith("lf ") && (lowerCmd.contains(" clone") || lowerCmd.startsWith("lf t55xx wipe") || lowerCmd.startsWith("lf t55xx write")))

    fun ingest(current: WorkflowContext, command: String, rawOutput: String): WorkflowContext {
        val clean = AnsiParser.stripAnsi(rawOutput)
        val cmd = command.trim().lowercase()

        var next = current.copy(lastCommand = command.trim(), lastWriteSucceeded = false)

        // Update hardware capability flags from hw status / hw version / pm5 bwm output.
        if (cmd.startsWith("hw status") || cmd.startsWith("hw version") || cmd.startsWith("pm5 bwm")) {
            val flashMatch = extFlashRe.find(clean)
            val smartMatch = smartcardRe.find(clean)
            val flashState = flashMatch?.groupValues?.getOrNull(1)?.lowercase()
            val smartState = smartMatch?.groupValues?.getOrNull(1)?.lowercase()

            val hasFlash = when (flashState) {
                "present", "detected" -> true
                "absent", "not present" -> false
                else -> current.capabilities.hasRdv4Flash
            }
            val hasSmart = when (smartState) {
                "present", "detected" -> true
                "absent", "not present" -> false
                else -> current.capabilities.hasRdv4Smartcard
            }
            val isPm5 = clean.contains("Proxmark5", ignoreCase = true) ||
                Regex("""Firmware\s*[.:]+\s*PM5\b""", RegexOption.IGNORE_CASE).containsMatchIn(clean) ||
                Regex("""Target\s*[.:]+\s*PM5\b""", RegexOption.IGNORE_CASE).containsMatchIn(clean) ||
                (cmd.startsWith("pm5 bwm") && clean.contains("BWM", ignoreCase = true)) ||
                current.capabilities.isPm5
            val checkedAddons = flashMatch != null || smartMatch != null ||
                cmd.startsWith("hw status") || current.capabilities.checkedRdv4Addons

            if (flashMatch != null || smartMatch != null || isPm5 || cmd.startsWith("hw status") || cmd.startsWith("hw version")) {
                next = next.copy(
                    capabilities = DeviceCapabilities(
                        isPm5 = isPm5,
                        hasRdv4Flash = hasFlash,
                        hasRdv4Smartcard = hasSmart,
                        checkedRdv4Addons = checkedAddons,
                        detected = true
                    )
                )
            }
        }

        // Capture sniff / raw buffer follow-up state.
        when {
            cmd.startsWith("hf 14a sniff") -> next = next.copy(lastTraceProtocol = "14a")
            cmd.startsWith("hf 14b sniff") -> next = next.copy(lastTraceProtocol = "14b")
            cmd.startsWith("hf 15 sniff") -> next = next.copy(lastTraceProtocol = "15")
            cmd.startsWith("hf iclass sniff") -> next = next.copy(lastTraceProtocol = "iclass")
            cmd.startsWith("hf felica sniff") -> next = next.copy(lastTraceProtocol = "felica")
            cmd.startsWith("lf sniff") -> next = next.copy(lastTraceProtocol = "raw")
            cmd.startsWith("lf read") -> next = next.copy(hasRawLfSamples = true)
        }

        // Detect newly saved dump / key files. Prefer `.bin` over `.json` when both are emitted
        // in the same command (e.g. `hf mf autopwn` / `hf mfu dump`), since `cload`/`restore`/`eload`
        // consume `.bin` natively.
        val dumpCandidates = buildList {
            dumpFileRe.findAll(clean).forEach { add(it.groupValues[1]) }
            savedFileRe.findAll(clean)
                .map { it.groupValues[1] }
                .filter { !it.endsWith(".trace", ignoreCase = true) && !it.contains("key", ignoreCase = true) }
                .forEach { add(it) }
        }
        val foundDump = dumpCandidates.lastOrNull { it.endsWith(".bin", ignoreCase = true) }
            ?: dumpCandidates.lastOrNull()
        val foundKey = keyFileRe.findAll(clean)
            .map { it.groupValues[1] }
            .let { seq ->
                val list = seq.toList()
                list.lastOrNull { it.endsWith(".bin", ignoreCase = true) } ?: list.lastOrNull()
            }
        if (foundDump != null) next = next.copy(lastDumpFile = foundDump)
        if (foundKey != null) next = next.copy(lastKeyFile = foundKey)

        // Track successful write/clone commands so Guided Flow surfaces a 1-tap Verify Clone step.
        if (isWriteCommand(cmd) && clean.isNotBlank() && !writeErrorRe.containsMatchIn(clean)) {
            next = next.copy(lastWriteSucceeded = true)
        }

        // Parse tag detection results.
        val detected = parseTag(clean)
        if (detected != null) {
            val lfCloneable = if (detected.cloneCommand != null && detected.frequency != TagFrequency.HF_13_56) {
                detected
            } else {
                next.lastCloneableLfTag
            }
            // If we scanned a brand-new card with a different UID, reset per-card dump/key associations
            // unless this command created them — while preserving `lastHfDump` for 2-card HF cloning!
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
            // Even when a dump command (`hf mf dump`, `hf mf csave`, `hf mfu dump`) does not reprint
            // UID headers, update `lastHfDump` from the active HF tag so 2-card clone stays ready.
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

        return next
    }

    fun parseTag(cleanText: String): DetectedTag? {
        // 1. Check LF protocols first when explicitly present in output.
        em410xRe.find(cleanText)?.let { m ->
            val id = m.groupValues[1].uppercase()
            return DetectedTag(
                family = TagFamily.EM410X,
                frequency = TagFrequency.LF_125,
                title = "EM410x (125 kHz)",
                summaryBadge = "ID $id",
                uidOrId = id,
                fields = listOf("Protocol" to "EM410x", "Tag ID" to id, "Frequency" to "125 kHz"),
                cloneCommand = "lf em 410x clone --id $id",
                simCommand = "lf em 410x sim --id $id"
            )
        }

        // HID Prox / Wiegand (upstream wiegand_formats.c prints `[H10301  ] HID H10301 26-bit ... FC: 101  CN: 4242` + `raw: ...`)
        if (!cleanText.contains("iCLASS", ignoreCase = true) && !cleanText.contains("CSN", ignoreCase = true)) {
            val hidFmtMatch = hidBracketRe.findAll(cleanText).firstOrNull { m ->
                val rest = m.groupValues[2]
                hidCnRe.containsMatchIn(rest) ||
                    rest.contains("HID", ignoreCase = true) ||
                    rest.contains("parity", ignoreCase = true)
            }
            val raw = hidRawRe.find(cleanText)?.groupValues?.getOrNull(1)?.uppercase()
            val isHidText = hidFmtMatch != null || cleanText.contains("HID Prox", ignoreCase = true)
            if (isHidText) {
                val fmt = hidFmtMatch?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
                val rest = hidFmtMatch?.groupValues?.getOrNull(2).orEmpty()
                val fc = hidFcRe.find(rest)?.groupValues?.getOrNull(1)
                    ?: hidFcRe.find(cleanText)?.groupValues?.getOrNull(1)
                val cn = hidCnRe.find(rest)?.groupValues?.getOrNull(1)
                    ?: hidCnRe.find(cleanText)?.groupValues?.getOrNull(1)
                if (raw != null || (fmt != null && cn != null)) {
                    val cloneCmd = when {
                        raw != null -> "lf hid clone -r $raw"
                        fmt != null && fc != null && cn != null -> "lf hid clone -w $fmt --fc $fc --cn $cn"
                        else -> null
                    }
                    val simCmd = when {
                        raw != null -> "lf hid sim -r $raw"
                        fmt != null && fc != null && cn != null -> "lf hid sim -w $fmt --fc $fc --cn $cn"
                        else -> null
                    }
                    val badge = listOfNotNull(
                        fmt,
                        fc?.let { "FC $it" },
                        cn?.let { "CN $it" },
                        raw?.takeIf { fc == null }?.let { "Raw $it" }
                    ).joinToString(" · ")
                    val fields = buildList {
                        fmt?.let { add("Format" to it) }
                        fc?.let { add("Facility Code" to it) }
                        cn?.let { add("Card Number" to it) }
                        raw?.let { add("Raw Hex" to it) }
                    }
                    return DetectedTag(
                        family = TagFamily.HID_PROX,
                        frequency = TagFrequency.LF_125,
                        title = if (fmt != null) "HID Prox ($fmt)" else "HID Prox",
                        summaryBadge = badge.ifBlank { "HID Prox 125 kHz" },
                        uidOrId = raw ?: "${fmt}_${fc}_${cn}",
                        fields = fields,
                        cloneCommand = cloneCmd,
                        simCommand = simCmd,
                        rawHex = raw
                    )
                }
            }
        }

        awidRe.find(cleanText)?.let { m ->
            val lenMatch = lineLenRe.find(m.value)
            val bits = (lenMatch?.groupValues?.getOrNull(1)?.ifBlank { lenMatch.groupValues.getOrNull(2) })
                ?.takeIf { it.isNotBlank() } ?: "26"
            val fc = m.groupValues[1]
            val cn = m.groupValues[2]
            return DetectedTag(
                family = TagFamily.AWID,
                frequency = TagFrequency.LF_125,
                title = "AWID ($bits-bit)",
                summaryBadge = "FC $fc · CN $cn",
                uidOrId = "$bits:$fc:$cn",
                fields = listOf("Format" to "$bits-bit", "Facility Code" to fc, "Card Number" to cn),
                cloneCommand = "lf awid clone --fmt $bits --fc $fc --cn $cn",
                simCommand = "lf awid sim --fmt $bits --fc $fc --cn $cn"
            )
        }

        indalaRe.find(cleanText)?.let { m ->
            val raw = m.groupValues[1].uppercase()
            return DetectedTag(
                family = TagFamily.INDALA,
                frequency = TagFrequency.LF_125,
                title = "Indala (125 kHz)",
                summaryBadge = "Raw $raw",
                uidOrId = raw,
                fields = listOf("Protocol" to "Indala PSK", "Raw Hex" to raw),
                cloneCommand = "lf indala clone -r $raw",
                simCommand = "lf indala sim -r $raw",
                rawHex = raw
            )
        }

        val ioRaw = ioProxRawRe.find(cleanText)?.groupValues?.getOrNull(1)
            ?: ioProxXsfRe.find(cleanText)?.groupValues?.getOrNull(1)
        if (ioRaw != null) {
            val code = ioRaw.uppercase()
            return DetectedTag(
                family = TagFamily.IOPROX,
                frequency = TagFrequency.LF_125,
                title = "Kantech IOProx",
                summaryBadge = "Raw $code",
                uidOrId = code,
                fields = listOf("Protocol" to "IOProx", "Raw Hex" to code),
                cloneCommand = "lf io clone -r $code",
                simCommand = "lf io sim -r $code",
                rawHex = code
            )
        }

        paradoxRe.find(cleanText)?.let { m ->
            val fc = m.groupValues[1]
            val cn = m.groupValues[2]
            return DetectedTag(
                family = TagFamily.PARADOX,
                frequency = TagFrequency.LF_125,
                title = "Paradox (125 kHz)",
                summaryBadge = "FC $fc · CN $cn",
                uidOrId = "$fc:$cn",
                fields = listOf("Facility Code" to fc, "Card Number" to cn),
                cloneCommand = "lf paradox clone --fc $fc --cn $cn",
                simCommand = "lf paradox sim --fc $fc --cn $cn"
            )
        }

        pyramidRe.find(cleanText)?.let { m ->
            val lenMatch = lineLenRe.find(m.value)
            val bits = (lenMatch?.groupValues?.getOrNull(1)?.ifBlank { lenMatch.groupValues.getOrNull(2) })
                ?.takeIf { it.isNotBlank() }
            val fc = m.groupValues[1]
            val cn = m.groupValues[2]
            // Upstream cmdlfpyramid.c supports --fmt 26 (default) or --fmt 35
            val fmtArg = if (bits == "35") " --fmt 35" else ""
            val fields = buildList {
                bits?.let { add("Format" to "$it-bit") }
                add("Facility Code" to fc)
                add("Card Number" to cn)
            }
            return DetectedTag(
                family = TagFamily.PYRAMID,
                frequency = TagFrequency.LF_125,
                title = if (bits != null) "Farpointe / Pyramid ($bits-bit)" else "Farpointe / Pyramid",
                summaryBadge = "FC $fc · CN $cn",
                uidOrId = "${bits ?: "26"}:$fc:$cn",
                fields = fields,
                cloneCommand = "lf pyramid clone$fmtArg --fc $fc --cn $cn",
                simCommand = "lf pyramid sim$fmtArg --fc $fc --cn $cn"
            )
        }

        vikingRe.find(cleanText)?.let { m ->
            val id = m.groupValues[1].uppercase()
            return DetectedTag(
                family = TagFamily.VIKING,
                frequency = TagFrequency.LF_125,
                title = "Viking (125 kHz)",
                summaryBadge = "ID $id",
                uidOrId = id,
                fields = listOf("Tag ID" to id),
                cloneCommand = "lf viking clone --cn $id",
                simCommand = "lf viking sim --cn $id"
            )
        }

        if (cleanText.contains("FDX-B", ignoreCase = true) || cleanText.contains("ISO 11784", ignoreCase = true)) {
            val fdxbPair: Pair<String, String>? = fdxbAnimalIdRe.find(cleanText)?.let {
                it.groupValues[1] to it.groupValues[2]
            } ?: run {
                val cc = fdxbCountryRe.find(cleanText)?.groupValues?.getOrNull(1)
                val nat = fdxbNationalRe.find(cleanText)?.groupValues?.getOrNull(1)
                if (cc != null && nat != null) cc to nat else null
            } ?: fdxbInlineRe.find(cleanText)?.let {
                it.groupValues[1] to it.groupValues[2]
            }
            if (fdxbPair != null) {
                val (cc, id) = fdxbPair
                return DetectedTag(
                    family = TagFamily.FDXB,
                    frequency = TagFrequency.LF_134,
                    title = "FDX-B (134.2 kHz)",
                    summaryBadge = "Country $cc · ID $id",
                    uidOrId = "$cc-$id",
                    fields = listOf("Country Code" to cc, "National ID" to id),
                    cloneCommand = "lf fdxb clone --country $cc --national $id",
                    simCommand = "lf fdxb sim --country $cc --national $id"
                )
            }
        }

        t55xxChipRe.find(cleanText)?.let { m ->
            val chip = m.groupValues[1]
            val mod = t55xxModRe.find(cleanText)?.groupValues?.getOrNull(1)?.trim() ?: "Unknown"
            val rate = t55xxRateRe.find(cleanText)?.groupValues?.getOrNull(1)?.trim() ?: "Unknown"
            val locked = t55xxPwdRe.find(cleanText)?.groupValues?.getOrNull(1).equals("Yes", ignoreCase = true)
            return DetectedTag(
                family = TagFamily.T55XX,
                frequency = TagFrequency.LF_125,
                title = "$chip Rewritable Blank",
                summaryBadge = if (locked) "Password Locked · $mod" else "Writable · $mod",
                uidOrId = chip,
                fields = listOf(
                    "Chip" to chip,
                    "Modulation" to mod,
                    "Bit Rate" to rate,
                    "Password" to if (locked) "Enabled (locked)" else "None"
                ),
                passwordLocked = locked
            )
        }

        // 2. Check HF protocols.
        csnRe.find(cleanText)?.let { m ->
            val (csnSpaced, csnCompact) = formatSpacedHex(m.groupValues[1])
            val legacy = !cleanText.contains("SE ", ignoreCase = true) && !cleanText.contains("Seos", ignoreCase = true)
            return DetectedTag(
                family = TagFamily.ICLASS,
                frequency = TagFrequency.HF_13_56,
                title = if (legacy) "HID iCLASS Legacy" else "HID iCLASS SE / PicoPass",
                summaryBadge = "CSN $csnSpaced",
                uidOrId = csnCompact,
                fields = listOf("CSN" to csnSpaced, "Mode" to if (legacy) "Legacy" else "SE / Elite")
            )
        }

        idmRe.find(cleanText)?.let { m ->
            val (idmSpaced, idmCompact) = formatSpacedHex(m.groupValues[1])
            return DetectedTag(
                family = TagFamily.FELICA,
                frequency = TagFrequency.HF_13_56,
                title = "FeliCa (ISO 18092)",
                summaryBadge = "IDm $idmSpaced",
                uidOrId = idmCompact,
                fields = listOf("IDm" to idmSpaced)
            )
        }

        // Real upstream `hf 14b info` / `hf search` prints `PUPI..... 11 22 33 44` or `PUPI: 11 22 33 44`
        pupiRe.find(cleanText)?.let { m ->
            val (pupiSpaced, pupiCompact) = formatSpacedHex(m.groupValues[1])
            return DetectedTag(
                family = TagFamily.ISO14443B,
                frequency = TagFrequency.HF_13_56,
                title = "ISO 14443-B",
                summaryBadge = "PUPI $pupiSpaced",
                uidOrId = pupiCompact,
                fields = listOf("PUPI" to pupiSpaced)
            )
        }

        val uidMatch = uidRe.find(cleanText)
        if (uidMatch != null) {
            val (uidSpaced, uidCompact) = formatSpacedHex(uidMatch.groupValues[1])
            val atqa = atqaRe.find(cleanText)?.groupValues?.getOrNull(1)?.trim()?.uppercase()
            val sak = sakRe.find(cleanText)?.groupValues?.getOrNull(1)?.trim()?.uppercase()
            val rawPrng = prngRe.find(cleanText)?.groupValues?.getOrNull(1)?.lowercase()
            val prng = when (rawPrng) {
                "weak" -> "Weak"
                "static" -> "Static"
                "hard", "hardened" -> "Hard"
                else -> rawPrng?.replaceFirstChar { it.uppercase() }
            }
            val magic = when {
                cleanText.contains("Gen 1a", ignoreCase = true) || cleanText.contains("Gen1a", ignoreCase = true) ||
                    cleanText.contains("Chinese magic backdoor", ignoreCase = true) -> MagicCardType.GEN1A
                cleanText.contains("Gen 4", ignoreCase = true) || cleanText.contains("Gen4", ignoreCase = true) -> MagicCardType.GEN4
                cleanText.contains("Gen 2", ignoreCase = true) || cleanText.contains("CUID", ignoreCase = true) -> MagicCardType.GEN2_CUID
                else -> null
            }

            val fields = buildList {
                add("UID" to uidSpaced)
                atqa?.let { add("ATQA" to it) }
                sak?.let { add("SAK" to it) }
                prng?.let { add("PRNG" to it) }
                magic?.let { add("Magic" to it.label) }
            }

            // ISO 15693 (note upstream `hf 15` uses `UID....... E0 ...` with 8-byte UID starting E0)
            val isIso15693 = cleanText.contains("ISO 15693", ignoreCase = true) ||
                cleanText.contains("ISO15693", ignoreCase = true) ||
                cleanText.contains("ICODE", ignoreCase = true) ||
                (atqa == null && sak == null && uidCompact.length == 16 && uidCompact.startsWith("E0"))
            if (isIso15693) {
                return DetectedTag(
                    family = TagFamily.ISO15693,
                    frequency = TagFrequency.HF_13_56,
                    title = "ISO 15693 (NFC-V)",
                    summaryBadge = "UID $uidSpaced",
                    uidOrId = uidCompact,
                    fields = fields
                )
            }

            // ISO 14443-B (e.g. Phone NFC synthetic scan output)
            if (cleanText.contains("ISO 14443-B", ignoreCase = true) || cleanText.contains("ISO14443-B", ignoreCase = true)) {
                return DetectedTag(
                    family = TagFamily.ISO14443B,
                    frequency = TagFrequency.HF_13_56,
                    title = "ISO 14443-B",
                    summaryBadge = "UID $uidSpaced",
                    uidOrId = uidCompact,
                    fields = fields
                )
            }

            // FeliCa (e.g. Phone NFC synthetic scan output)
            if (cleanText.contains("FeliCa", ignoreCase = true)) {
                return DetectedTag(
                    family = TagFamily.FELICA,
                    frequency = TagFrequency.HF_13_56,
                    title = "FeliCa (ISO 18092)",
                    summaryBadge = "IDm $uidSpaced",
                    uidOrId = uidCompact,
                    fields = listOf("IDm" to uidSpaced)
                )
            }

            // DESFire
            if (cleanText.contains("DESFire", ignoreCase = true)) {
                return DetectedTag(
                    family = TagFamily.DESFIRE,
                    frequency = TagFrequency.HF_13_56,
                    title = "MIFARE DESFire",
                    summaryBadge = "UID $uidSpaced",
                    uidOrId = uidCompact,
                    fields = fields
                )
            }

            // MIFARE Plus
            if (cleanText.contains("MIFARE Plus", ignoreCase = true)) {
                return DetectedTag(
                    family = TagFamily.MIFARE_PLUS,
                    frequency = TagFrequency.HF_13_56,
                    title = "MIFARE Plus",
                    summaryBadge = "UID $uidSpaced",
                    uidOrId = uidCompact,
                    fields = fields
                )
            }

            // Ultralight / NTAG
            if (cleanText.contains("NTAG", ignoreCase = true) || cleanText.contains("Ultralight", ignoreCase = true) || sak == "00") {
                val sub = Regex("""(NTAG\s*\d+\w*|MIFARE\s+Ultralight(?:\s+(?:EV1|C|AES))?)""", RegexOption.IGNORE_CASE)
                    .find(cleanText)?.groupValues?.getOrNull(1) ?: "NTAG / Ultralight"
                return DetectedTag(
                    family = TagFamily.NTAG_ULTRALIGHT,
                    frequency = TagFrequency.HF_13_56,
                    title = sub,
                    summaryBadge = "UID $uidSpaced",
                    uidOrId = uidCompact,
                    fields = fields,
                    magicType = magic
                )
            }

            // MIFARE Classic (SAK 08, 18, 09, 19, 88, 28 or text mention)
            val isMifareClassic = cleanText.contains("MIFARE Classic", ignoreCase = true) ||
                sak in setOf("08", "18", "09", "19", "88", "28")
            if (isMifareClassic) {
                val (sizeName, sizeFlag) = when {
                    cleanText.contains("4K", ignoreCase = true) || sak == "18" -> "4K" to "--4k"
                    cleanText.contains("2K", ignoreCase = true) -> "2K" to "--2k"
                    cleanText.contains("Mini", ignoreCase = true) || sak == "09" -> "Mini" to "--mini"
                    else -> "1K" to "--1k"
                }
                val badge = listOfNotNull(
                    "UID $uidSpaced",
                    prng?.let { "$it PRNG" },
                    magic?.label
                ).joinToString(" · ")
                return DetectedTag(
                    family = TagFamily.MIFARE_CLASSIC,
                    frequency = TagFrequency.HF_13_56,
                    title = "MIFARE Classic $sizeName",
                    summaryBadge = badge,
                    uidOrId = uidCompact,
                    fields = fields,
                    mifareSizeFlag = sizeFlag,
                    prngStrength = prng,
                    magicType = magic
                )
            }

            // Generic ISO 14443-A
            return DetectedTag(
                family = TagFamily.ISO14443A_OTHER,
                frequency = TagFrequency.HF_13_56,
                title = "ISO 14443-A Tag",
                summaryBadge = "UID $uidSpaced",
                uidOrId = uidCompact,
                fields = fields,
                magicType = magic
            )
        }

        return null
    }

    private fun mfuSimType(title: String): Int = when {
        title.contains("AES", ignoreCase = true) -> 14
        title.contains("Ultralight C", ignoreCase = true) -> 13
        title.contains("NTAG", ignoreCase = true) || title.contains("EV1", ignoreCase = true) -> 7
        else -> 2
    }

    private fun verifyCommandFor(tag: DetectedTag): String = when (tag.family) {
        TagFamily.MIFARE_CLASSIC -> "hf mf info"
        TagFamily.NTAG_ULTRALIGHT -> "hf mfu info"
        TagFamily.EM410X -> "lf em 410x reader"
        TagFamily.HID_PROX -> "lf hid reader"
        TagFamily.AWID -> "lf awid reader"
        TagFamily.INDALA -> "lf indala reader"
        TagFamily.IOPROX -> "lf io reader"
        TagFamily.PARADOX -> "lf paradox reader"
        TagFamily.PYRAMID -> "lf pyramid reader"
        TagFamily.VIKING -> "lf viking reader"
        TagFamily.FDXB -> "lf fdxb reader"
        TagFamily.T55XX -> "lf t55xx detect"
        else -> if (tag.frequency == TagFrequency.HF_13_56) "hf search" else "lf search"
    }

    fun suggestNextSteps(ctx: WorkflowContext, connected: Boolean = true): List<NextStepAction> {
        val steps = mutableListOf<NextStepAction>()
        val tag = ctx.detectedTag

        // Standalone Phone NFC next steps when no Proxmark is connected!
        if (!connected && tag != null && tag.frequency == TagFrequency.HF_13_56) {
            return suggestPhoneNfcNextSteps(ctx, tag)
        }

        // If user just finished sniffing, surface trace dissection + save immediately at the top.
        ctx.lastTraceProtocol?.let { proto ->
            if (ctx.lastCommand?.contains("sniff", ignoreCase = true) == true) {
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
                    title = "Save Trace to Vault",
                    subtitle = "Store the capture in ~/.proxmark3/ for offline inspection.",
                    command = "trace save -f capture_${proto}.trace"
                )
                if (proto == "iclass") {
                    steps += NextStepAction(
                        id = "iclass_loclass_followup",
                        stepBadge = "Attack",
                        title = "Run iCLASS Loclass",
                        subtitle = "Recover iCLASS Elite/Legacy key from the captured MAC trace.",
                        command = "hf iclass loclass"
                    )
                }
            }
        }

        if (ctx.hasRawLfSamples && ctx.lastCommand?.lowercase()?.startsWith("lf read") == true) {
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
                subtitle = "Run LF protocol detectors across the captured samples.",
                command = "lf search -u"
            )
        }

        if (tag == null) return steps

        // Step 3 · Verify Clone right after a write/clone command completes cleanly.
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
        }

        when (tag.family) {
            TagFamily.MIFARE_CLASSIC -> {
                val sizeFlag = tag.mifareSizeFlag ?: "--1k"
                val hasDump = !ctx.lastDumpFile.isNullOrBlank()
                val pendingHf = ctx.lastHfDump?.takeIf {
                    it.family == TagFamily.MIFARE_CLASSIC &&
                        !it.uidOrId.equals(tag.uidOrId, ignoreCase = true)
                }

                // 2-card HF cloning: user dumped source card, swapped to a blank magic card, and scanned it!
                if (!hasDump && pendingHf != null) {
                    val safeDump = quoteArg(pendingHf.dumpFile)
                    val keyArg = pendingHf.keyFile?.let { " -k ${quoteArg(it)}" } ?: ""
                    val srcSize = pendingHf.mifareSizeFlag ?: sizeFlag
                    if (tag.magicType == MagicCardType.GEN1A) {
                        steps += NextStepAction(
                            id = "mf_write_pending_gen1a",
                            stepBadge = "Ready · 1-Tap Clone",
                            title = "Write ${pendingHf.title} to This Gen1A Blank",
                            subtitle = "Clones saved dump `${pendingHf.dumpFile}` (UID ${pendingHf.uidOrId}) onto this Gen1A card.",
                            command = "hf mf cload -f $safeDump",
                            placementPrompt = "Keep this Gen1A magic blank steady on the HF (flat) antenna.",
                            isPrimary = !ctx.lastWriteSucceeded,
                            isDestructive = true
                        )
                    } else {
                        steps += NextStepAction(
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
                    val primaryAvailable = !ctx.lastWriteSucceeded && pendingHf == null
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
                        "weak" -> "Weak PRNG detected — nested/autopwn will recover keys very quickly."
                        "static" -> "Static nonce detected — staticnested will recover keys quickly."
                        "hard", "hardened" -> "Hardened PRNG — autopwn will run dictionary + hardnested automatically."
                        else -> "Runs default dictionary, darkside, nested, staticnested, and hardnested automatically and saves the full dump."
                    }
                    steps += NextStepAction(
                        id = "mf_step1_autopwn",
                        stepBadge = "Step 1 · Crack & Dump",
                        title = "Crack Keys & Dump Card",
                        subtitle = prngNote,
                        command = "hf mf autopwn $sizeFlag -f mfc_default_keys",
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
                    val keyArg = ctx.lastKeyFile?.let { " -k ${quoteArg(it)}" } ?: ""
                    steps += NextStepAction(
                        id = "mf_step2_cload",
                        stepBadge = "Step 2 · Clone (Gen1A)",
                        title = "Clone to Gen1A Magic Card",
                        subtitle = "Uses saved dump `$dump`. Best for Chinese Gen1A magic blanks.",
                        command = "hf mf cload -f $safeDump",
                        placementPrompt = "Remove the original card and place a Gen1A magic blank on the HF (flat) antenna.",
                        isPrimary = !ctx.lastWriteSucceeded,
                        isDestructive = true
                    )
                    steps += NextStepAction(
                        id = "mf_step2_restore",
                        stepBadge = "Step 2 · Clone (Gen2 / CUID)",
                        title = "Restore to Gen2 / CUID Blank",
                        subtitle = "Writes dump `$dump` onto a Gen2 / CUID or standard card.",
                        command = "hf mf restore $sizeFlag -f $safeDump$keyArg",
                        placementPrompt = "Remove the original card and place a Gen2 / CUID magic blank on the HF (flat) antenna.",
                        isDestructive = true
                    )
                    steps += NextStepAction(
                        id = "mf_step2_sim",
                        stepBadge = "Emulate",
                        title = "Load & Simulate Dump on Proxmark",
                        subtitle = "Uploads `$dump` into emulator memory and emulates UID ${tag.uidOrId}.",
                        command = "hf mf eload -f $safeDump; hf mf sim $sizeFlag -u ${tag.uidOrId}"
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
                        subtitle = "Read every memory page and save a copy to your Vault.",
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
                    id = "iclass_sniff",
                    stepBadge = "Capture",
                    title = "Sniff Reader for Loclass",
                    subtitle = "Capture authentication nonces between a reader and card (tap Stop when done).",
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
                if (tag.passwordLocked) {
                    steps += NextStepAction(
                        id = "t55_chk_pwd",
                        stepBadge = "Step 1 · Unlock",
                        title = "Crack Default T55xx Passwords",
                        subtitle = "This T5577 chip has password mode enabled. Try default passwords first.",
                        command = "lf t55xx chk -f t55xx_default_pwds",
                        placementPrompt = "Keep the locked T5577 tag on the LF (coil) antenna.",
                        isPrimary = !ctx.lastWriteSucceeded
                    )
                    steps += NextStepAction(
                        id = "t55_wipe_locked",
                        stepBadge = "Reset",
                        title = "Wipe / Reset T5577",
                        subtitle = "Attempt factory reset of block 0 and memory blocks.",
                        command = "lf t55xx wipe",
                        placementPrompt = "Keep the T5577 tag on the LF (coil) antenna.",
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

            // All LF credential families (EM410x, HID Prox, AWID, Indala, IOProx, Paradox, Pyramid, Viking, FDX-B)
            TagFamily.EM410X,
            TagFamily.HID_PROX,
            TagFamily.AWID,
            TagFamily.INDALA,
            TagFamily.IOPROX,
            TagFamily.PARADOX,
            TagFamily.PYRAMID,
            TagFamily.VIKING,
            TagFamily.FDXB -> {
                tag.cloneCommand?.let { cloneCmd ->
                    steps += NextStepAction(
                        id = "lf_clone_${tag.family.name}",
                        stepBadge = "Step 1 · Clone to Blank",
                        title = "Clone ${tag.title} to T5577",
                        subtitle = "Writes ${tag.summaryBadge} directly onto a rewritable T5577 blank.",
                        command = cloneCmd,
                        placementPrompt = "1. Remove the original ${tag.title} card.\n2. Place a blank T5577 fob/card on the ${tag.frequency.antennaHint}.",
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
                steps += NextStepAction(
                    id = "lf_check_blank",
                    stepBadge = "Prepare Blank",
                    title = "Check Blank T5577 First",
                    subtitle = "Swap to your blank fob and verify it isn't password-locked before cloning.",
                    command = "lf t55xx detect"
                )
            }
        }

        return steps
    }

    /**
     * Native Android Phone NFC next steps when a card was scanned standalone (no Proxmark connected),
     * so every button shown in Guided Flow & Field Mode actually executes immediately on the phone.
     */
    private fun suggestPhoneNfcNextSteps(ctx: WorkflowContext, tag: DetectedTag): List<NextStepAction> {
        val steps = mutableListOf<NextStepAction>()
        val dump = ctx.lastDumpFile
        when (tag.family) {
            TagFamily.MIFARE_CLASSIC -> {
                val pendingHf = ctx.lastHfDump?.takeIf {
                    it.family == TagFamily.MIFARE_CLASSIC &&
                        !it.uidOrId.equals(tag.uidOrId, ignoreCase = true)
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
                        subtitle = "Tests custom_keys.dic & bundled .dic keys natively on your phone and saves to Vault.",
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
                        subtitle = "Writes saved dump `$dump` (including Block 0 UID) via your phone's NFC radio.",
                        command = "Phone NFC → Write Gen2/CUID ($dump)",
                        placementPrompt = "Hold a blank Gen2 / CUID card against the back of your phone.",
                        isPrimary = true,
                        isDestructive = true,
                        phoneNfcKind = PhoneNfcStepKind.WRITE_MIFARE_CLASSIC,
                        fileArg = dump
                    )
                    steps += NextStepAction(
                        id = "phone_mfc_inspect",
                        stepBadge = "Vault · Offline",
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
                        subtitle = "Reads full page map via GET_VERSION + FAST_READ and saves to Vault.",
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
                        stepBadge = "Vault · Offline",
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
                    subtitle = "Reads ICODE / ST25TV / Tag-it system info and memory blocks into Vault.",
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
                        stepBadge = "Vault · Offline",
                        title = "Inspect Saved Dump",
                        subtitle = "Open `$dump` in the offline Dump Editor.",
                        command = "Vault → $dump",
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
