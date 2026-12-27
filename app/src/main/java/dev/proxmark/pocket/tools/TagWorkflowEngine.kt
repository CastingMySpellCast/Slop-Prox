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

data class DetectedTag(
    val family: TagFamily,
    val frequency: TagFrequency,
    val title: String,
    val summaryBadge: String,
    val uidOrId: String,
    val fields: List<Pair<String, String>> = emptyList(),
    val mifareSizeFlag: String? = null, // "--1k", "--2k", "--4k", "--mini"
    val prngStrength: String? = null,   // "Weak", "Static", "Hardened"
    val magicType: MagicCardType? = null,
    val passwordLocked: Boolean = false,
    val cloneCommand: String? = null,
    val simCommand: String? = null,
    val rawHex: String? = null
)

data class NextStepAction(
    val id: String,
    val stepBadge: String,
    val title: String,
    val subtitle: String,
    val command: String,
    val placementPrompt: String? = null,
    val isPrimary: Boolean = false,
    val isDestructive: Boolean = false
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
    val lastDumpFile: String? = null,
    val lastKeyFile: String? = null,
    val lastTraceProtocol: String? = null,
    val hasRawLfSamples: Boolean = false,
    val lastCommand: String? = null,
    val capabilities: DeviceCapabilities = DeviceCapabilities()
) {
    fun nextSteps(): List<NextStepAction> = TagWorkflowEngine.suggestNextSteps(this)
}

/**
 * Parses real RRG/Iceman console output into a structured DetectedTag + capture artifacts
 * and computes contextual "If This → Then That" next steps with pre-filled commands.
 */
object TagWorkflowEngine {
    // HF patterns
    private val uidRe = Regex("""UID\s*:\s*([0-9A-Fa-f]{2}(?:[\s:][0-9A-Fa-f]{2}){2,9})""")
    private val atqaRe = Regex("""ATQA\s*:\s*([0-9A-Fa-f]{2}\s+[0-9A-Fa-f]{2})""")
    private val sakRe = Regex("""SAK\s*:\s*([0-9A-Fa-f]{2})""")
    private val csnRe = Regex("""CSN\s*:\s*([0-9A-Fa-f]{2}(?:\s+[0-9A-Fa-f]{2}){7})""")
    private val idmRe = Regex("""IDm\s*:\s*([0-9A-Fa-f ]{16,24})""")
    private val prngRe = Regex("""Prng detection\s*[:.]+\s*(\w+)""", RegexOption.IGNORE_CASE)

    // LF patterns (matched against verbatim upstream RRG/Iceman PrintAndLogEx output)
    private val em410xRe = Regex("""EM\s*410x\s+ID\s*:?\s*([0-9A-Fa-f]{8,16})""", RegexOption.IGNORE_CASE)
    private val hidBracketRe = Regex("""\[\s*([A-Za-z0-9_-]{2,16})\s*\]\s+([^\n]+)""")
    private val hidFcRe = Regex("""\bFC\s*[:=]\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val hidCnRe = Regex("""\bCN\s*[:=]\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val hidRawRe = Regex("""(?:Raw|HID\s+Prox\s+ID)\s*[:=]\s*([0-9A-Fa-f]{8,24})""", RegexOption.IGNORE_CASE)
    private val awidRe = Regex(
        """AWID[^\n]*?(?:len\s*:\s*(\d+)|(\d+)-bit)?[^\n]*?FC\s*[:=]\s*(\d+)[^\n]*?(?:Card|CN)\s*[:=]\s*(\d+)""",
        RegexOption.IGNORE_CASE
    )
    private val indalaRe = Regex("""Indala[^\n]*?Raw\s*[:=]\s*([0-9A-Fa-f]{8,56})""", RegexOption.IGNORE_CASE)
    private val ioProxRawRe = Regex("""IO\s*Prox[^\n]*?Raw\s*[:=]\s*([0-9A-Fa-f]{8,24})""", RegexOption.IGNORE_CASE)
    private val ioProxXsfRe = Regex("""IO\s*Prox[^\n]*?XSF\([^)]+\)\s*([0-9A-Fa-f]{6,24})""", RegexOption.IGNORE_CASE)
    private val paradoxRe = Regex("""Paradox[^\n]*?FC\s*[:=]\s*(\d+)[^\n]*?Card\s*[:=]\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val pyramidRe = Regex("""Pyramid[^\n]*?FC\s*[:=]\s*(\d+)[^\n]*?Card\s*[:=]\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val vikingRe = Regex("""Viking(?:\s*-\s*Card|\s+ID\s*[:=]?)\s*([0-9A-Fa-f]{8})""", RegexOption.IGNORE_CASE)
    private val fdxbAnimalIdRe = Regex("""Animal\s+ID\s*[:=]\s*(\d+)\s*-\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val fdxbCountryRe = Regex("""Country\s*Code\s*[:=]\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val fdxbNationalRe = Regex("""National\s+Code\s*[:=]\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val fdxbInlineRe = Regex("""FDX-B[^\n]*?(?:Country|CC)\s*[:=]\s*(\d+)[^\n]*?(?:ID|National)\s*[:=]\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val t55xxChipRe = Regex("""Chip type\s*[.:]+\s*(T55x7|T5555|Q5)""", RegexOption.IGNORE_CASE)
    private val t55xxModRe = Regex("""Modulation\s*[.:]+\s*([A-Za-z0-9/_ -]+)""", RegexOption.IGNORE_CASE)
    private val t55xxRateRe = Regex("""Bit rate\s*[.:]+\s*([^\n]+)""", RegexOption.IGNORE_CASE)
    private val t55xxPwdRe = Regex("""Password\s+(?:set|mode)\s*[.:]+\s*(Yes|No)""", RegexOption.IGNORE_CASE)

    // Hardware capability patterns (upstream cmdhw.c hw version / hw status)
    private val extFlashRe = Regex("""(?:External\s+flash|Flash\s+Memory)\s*[.:]+\s*(present|absent|not\s+present)""", RegexOption.IGNORE_CASE)
    private val smartcardRe = Regex("""Smartcard(?:\s+reader|\s+module)?\s*[.:]+\s*(present|absent|not\s+present)""", RegexOption.IGNORE_CASE)

    // Saved artifacts
    private val savedFileRe = Regex("""(?:Saved|Wrote)[^\n`']*?(?:to\s+|file\s+)[`']?([^\s`'",)]+\.(?:bin|eml|json|mfd|trace))[`']?""", RegexOption.IGNORE_CASE)
    private val keyFileRe = Regex("""([A-Za-z0-9_./-]+key[A-Za-z0-9_.-]*\.(?:bin|dic))""", RegexOption.IGNORE_CASE)
    private val dumpFileRe = Regex("""([A-Za-z0-9_./-]+dump[A-Za-z0-9_.-]*\.(?:bin|eml|json|mfd))""", RegexOption.IGNORE_CASE)

    private fun quoteArg(arg: String): String =
        if (arg.any { it.isWhitespace() } && !arg.startsWith("\"")) "\"$arg\"" else arg

    fun ingest(current: WorkflowContext, command: String, rawOutput: String): WorkflowContext {
        val clean = AnsiParser.stripAnsi(rawOutput)
        val cmd = command.trim().lowercase()

        var next = current.copy(lastCommand = command.trim())

        // Update hardware capability flags from hw status / hw version / pm5 bwm output.
        if (cmd.startsWith("hw status") || cmd.startsWith("hw version") || cmd.startsWith("pm5 bwm")) {
            val flashMatch = extFlashRe.find(clean)
            val smartMatch = smartcardRe.find(clean)
            val flashState = flashMatch?.groupValues?.getOrNull(1)?.lowercase()
            val smartState = smartMatch?.groupValues?.getOrNull(1)?.lowercase()

            val hasFlash = when (flashState) {
                "present" -> true
                "absent", "not present" -> false
                else -> current.capabilities.hasRdv4Flash
            }
            val hasSmart = when (smartState) {
                "present" -> true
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

        // Detect newly saved dump / key files.
        val foundDump = dumpFileRe.findAll(clean).lastOrNull()?.groupValues?.getOrNull(1)
            ?: savedFileRe.findAll(clean)
                .map { it.groupValues[1] }
                .lastOrNull { !it.endsWith(".trace", ignoreCase = true) && !it.contains("key", ignoreCase = true) }
        val foundKey = keyFileRe.findAll(clean).lastOrNull()?.groupValues?.getOrNull(1)
        if (foundDump != null) next = next.copy(lastDumpFile = foundDump)
        if (foundKey != null) next = next.copy(lastKeyFile = foundKey)

        // Parse tag detection results.
        val detected = parseTag(clean)
        if (detected != null) {
            val lfCloneable = if (detected.cloneCommand != null && detected.frequency != TagFrequency.HF_13_56) {
                detected
            } else {
                next.lastCloneableLfTag
            }
            // If we scanned a brand-new card with a different UID, reset old dump/key associations unless this command created them.
            val sameCard = current.detectedTag?.uidOrId.equals(detected.uidOrId, ignoreCase = true) &&
                current.detectedTag?.family == detected.family
            next = next.copy(
                detectedTag = detected,
                lastCloneableLfTag = lfCloneable,
                lastDumpFile = if (sameCard || foundDump != null) next.lastDumpFile else null,
                lastKeyFile = if (sameCard || foundKey != null) next.lastKeyFile else null
            )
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
            val bits = m.groupValues[1].ifBlank { m.groupValues[2] }.ifBlank { "26" }
            val fc = m.groupValues[3]
            val cn = m.groupValues[4]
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
            val fc = m.groupValues[1]
            val cn = m.groupValues[2]
            return DetectedTag(
                family = TagFamily.PYRAMID,
                frequency = TagFrequency.LF_125,
                title = "Farpointe / Pyramid",
                summaryBadge = "FC $fc · CN $cn",
                uidOrId = "$fc:$cn",
                fields = listOf("Facility Code" to fc, "Card Number" to cn),
                cloneCommand = "lf pyramid clone --fc $fc --cn $cn",
                simCommand = "lf pyramid sim --fc $fc --cn $cn"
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
            val csn = m.groupValues[1].trim().uppercase()
            val legacy = !cleanText.contains("SE ", ignoreCase = true) && !cleanText.contains("Seos", ignoreCase = true)
            return DetectedTag(
                family = TagFamily.ICLASS,
                frequency = TagFrequency.HF_13_56,
                title = if (legacy) "HID iCLASS Legacy" else "HID iCLASS SE / PicoPass",
                summaryBadge = "CSN $csn",
                uidOrId = csn.replace(" ", ""),
                fields = listOf("CSN" to csn, "Mode" to if (legacy) "Legacy" else "SE / Elite")
            )
        }

        idmRe.find(cleanText)?.let { m ->
            val idm = m.groupValues[1].trim().uppercase()
            return DetectedTag(
                family = TagFamily.FELICA,
                frequency = TagFrequency.HF_13_56,
                title = "FeliCa (ISO 18092)",
                summaryBadge = "IDm $idm",
                uidOrId = idm.replace(" ", ""),
                fields = listOf("IDm" to idm)
            )
        }

        val uidMatch = uidRe.find(cleanText)
        if (uidMatch != null) {
            val uidSpaced = uidMatch.groupValues[1].trim().uppercase().replace(":", " ")
            val uidCompact = uidSpaced.replace(" ", "")
            val atqa = atqaRe.find(cleanText)?.groupValues?.getOrNull(1)?.trim()?.uppercase()
            val sak = sakRe.find(cleanText)?.groupValues?.getOrNull(1)?.trim()?.uppercase()
            val prng = prngRe.find(cleanText)?.groupValues?.getOrNull(1)?.replaceFirstChar { it.uppercase() }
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

            // ISO 15693
            if (cleanText.contains("ISO 15693", ignoreCase = true) || cleanText.contains("ISO15693", ignoreCase = true)) {
                return DetectedTag(
                    family = TagFamily.ISO15693,
                    frequency = TagFrequency.HF_13_56,
                    title = "ISO 15693 (NFC-V)",
                    summaryBadge = "UID $uidSpaced",
                    uidOrId = uidCompact,
                    fields = fields
                )
            }

            // ISO 14443-B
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

            // MIFARE Classic (SAK 08, 18, 09, 19, 88 or text mention)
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

    fun suggestNextSteps(ctx: WorkflowContext): List<NextStepAction> {
        val steps = mutableListOf<NextStepAction>()
        val tag = ctx.detectedTag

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

        when (tag.family) {
            TagFamily.MIFARE_CLASSIC -> {
                val sizeFlag = tag.mifareSizeFlag ?: "--1k"
                val hasDump = !ctx.lastDumpFile.isNullOrBlank()
                if (!hasDump) {
                    val prngNote = when (tag.prngStrength?.lowercase()) {
                        "weak" -> "Weak PRNG detected — nested/autopwn will recover keys very quickly."
                        "static" -> "Static nonce detected — staticnested will recover keys quickly."
                        "hardened" -> "Hardened PRNG — autopwn will run dictionary + hardnested automatically."
                        else -> "Runs default dictionary, darkside, nested, staticnested, and hardnested automatically and saves the full dump."
                    }
                    steps += NextStepAction(
                        id = "mf_step1_autopwn",
                        stepBadge = "Step 1 · Crack & Dump",
                        title = "Crack Keys & Dump Card",
                        subtitle = prngNote,
                        command = "hf mf autopwn $sizeFlag -f mfc_default_keys",
                        placementPrompt = "Keep the MIFARE Classic card steady on the HF (flat) antenna.",
                        isPrimary = true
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
                        isPrimary = true,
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
                        title = "Simulate Card on Proxmark",
                        subtitle = "Emulate UID ${tag.uidOrId} directly from Proxmark HF antenna.",
                        command = "hf mf sim $sizeFlag -u ${tag.uidOrId}"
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
                if (dump == null) {
                    steps += NextStepAction(
                        id = "mfu_dump",
                        stepBadge = "Step 1 · Dump",
                        title = "Dump All Tag Pages",
                        subtitle = "Read every memory page and save a copy to your Vault.",
                        command = "hf mfu dump",
                        placementPrompt = "Keep the ${tag.title} tag on the HF (flat) antenna.",
                        isPrimary = true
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
                        isPrimary = true,
                        isDestructive = true
                    )
                    steps += NextStepAction(
                        id = "mfu_sim",
                        stepBadge = "Emulate",
                        title = "Simulate Tag on Proxmark",
                        subtitle = "Emulate the dumped NTAG/Ultralight from the HF antenna.",
                        command = "hf mfu sim -t 7"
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
                        isPrimary = true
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
                            isPrimary = true,
                            isDestructive = true
                        )
                    }
                    steps += NextStepAction(
                        id = "t55_dump",
                        stepBadge = "Inspect",
                        title = "Dump T5577 Blocks",
                        subtitle = "Read pages 0 and 1 (all 32-bit blocks) before writing.",
                        command = "lf t55xx dump",
                        isPrimary = pendingLf == null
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
                        isPrimary = true,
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
