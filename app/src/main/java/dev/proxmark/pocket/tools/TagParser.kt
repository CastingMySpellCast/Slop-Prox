package dev.proxmark.pocket.tools

/**
 * Verbatim upstream RRG/Iceman console output parser extracted from [TagWorkflowEngine]
 * for LF credentials, HF tags, hardware capability flags, and saved dump/key artifacts.
 */
internal object TagParser {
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
    // cmdlfem4x05.c CmdEM4x05Info: PrintAndLogEx(SUCCESS, "Chip type..... %s", em_get_card_str(...)).
    private val em4x05ChipRe = Regex("""Chip\s+type\s*[.:]+\s*(EM4305|EM4469|EM4205|EM4369)""", RegexOption.IGNORE_CASE)
    private val em4x05SerialRe = Regex("""Serialno\s*[.:]+\s*([0-9A-Fa-f]{8})""", RegexOption.IGNORE_CASE)
    private val t55xxModRe = Regex("""Modulation\s*[.:]+\s*([A-Za-z0-9/_ -]+)""", RegexOption.IGNORE_CASE)
    private val t55xxRateRe = Regex("""Bit\s+rate\s*[.:]+\s*([^\n]+)""", RegexOption.IGNORE_CASE)
    private val t55xxPwdRe = Regex("""Password\s+(?:set|mode)\s*[.:]+\s*(Yes|No)""", RegexOption.IGNORE_CASE)
    // upstream cmdlft55xx.c prints this on a cracked password, spacing/case/colon vary by call site
    private val t55xxFoundPwdRe = Regex("""found\s+valid\s+password\s*:?\s*\[\s*([0-9A-Fa-f]{8})\s*\]""", RegexOption.IGNORE_CASE)

    // Additional simple LF credential families (verbatim upstream client/src/cmdlf*.c PrintAndLogEx(SUCCESS, ...) formats).
    private val avidRe = Regex("""AVID\s+ID\s*:\s*(\d{3})\*(\d{3})\*(\d{3})""", RegexOption.IGNORE_CASE)
    private val destronRe = Regex("""FDX-A\s+FECAVA\s+Destron\s*:\s*([0-9A-Fa-f]{10})""", RegexOption.IGNORE_CASE)
    private val electraRe = Regex("""Electra\s*-\s*EM\s+ID\s*:\s*([0-9A-Fa-f]{10})""", RegexOption.IGNORE_CASE)
    private val gallagherRe = Regex(
        """GALLAGHER\s*-\s*Region\s*:\s*(\d+)\s+Facility\s*:\s*(\d+)\s+Card\s+No\.\s*:\s*(\d+)\s+Issue\s+Level\s*:\s*(\d+)""",
        RegexOption.IGNORE_CASE
    )
    private val gProxIiRe = Regex(
        """G-Prox-II\s*-\s*Len\s*:\s*(\d+)\s*FC\s*:\s*(\d+)\s+Card\s*:\s*(\d+)\s+xor\s*:\s*(\d+)""",
        RegexOption.IGNORE_CASE
    )
    private val ictRe = Regex(
        """ICT\s*-\s*Type\s*:\s*\S+.*?Raw\s*:\s*([0-9A-Fa-f]{8})([0-9A-Fa-f]{8})([0-9A-Fa-f]{8})([0-9A-Fa-f]{8})([0-9A-Fa-f]{8})([0-9A-Fa-f]{8})([0-9A-Fa-f]{8})""",
        RegexOption.IGNORE_CASE
    )
    private val idteckRe = Regex(
        """IDTECK\s+Tag\s+Found\s*:\s*Card\s+ID\s+(\d+)[^\n]*?Raw\s*:\s*([0-9A-Fa-f]{8})([0-9A-Fa-f]{8})""",
        RegexOption.IGNORE_CASE
    )
    private val jablotronRe = Regex("""Jablotron\s*-\s*Card\s*:\s*([0-9A-Fa-f]{1,10})""", RegexOption.IGNORE_CASE)
    private val keriMsRe = Regex("""Scrambled\s+MS\s*-\s*FC\s*:\s*(\d+)\s+Card\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val keriNxtRe = Regex(
        """KERI\s+NXT\s*-\s*Raw\s*:\s*([0-9A-Fa-f]{8})([0-9A-Fa-f]{8})([0-9A-Fa-f]{8})([0-9A-Fa-f]{8})""",
        RegexOption.IGNORE_CASE
    )
    private val keriInternalRe = Regex("""KERI\s*-\s*Internal\s+ID\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val motorolaRe = Regex(
        """Motorola\s*-\s*fmt\s*:\s*\d+\s+FC\s*:\s*(\d+)\s+Card\s*:\s*(\d+),\s*Raw\s*:\s*([0-9A-Fa-f]{8})([0-9A-Fa-f]{8})""",
        RegexOption.IGNORE_CASE
    )
    private val nedapRe = Regex(
        """NEDAP\s*\((\d+)b?\)\s*-\s*ID\s*:\s*(\d+)\s+subtype\s*:\s*(\d+)\s+customer\s+code\s*:\s*(\d+)""",
        RegexOption.IGNORE_CASE
    )
    private val nexwatchRe = Regex("""NexWatch\s+raw\s+id\s*:\s*0x([0-9A-Fa-f]{1,8})""", RegexOption.IGNORE_CASE)
    private val noralsyRe = Regex("""Noralsy\s*-\s*Card\s*:\s*(\d+),\s*Year\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val pacRe = Regex(
        """PAC/Stanley\s*-\s*Card\s*:\s*\S+,\s*Raw\s*:\s*([0-9A-Fa-f]{8})([0-9A-Fa-f]{8})([0-9A-Fa-f]{8})([0-9A-Fa-f]{8})""",
        RegexOption.IGNORE_CASE
    )
    private val paxtonNet2Re = Regex("""Paxton\s+Net2\.+\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val prescoRe = Regex("""Presco[^\n]*?Full\s+code\s*:\s*([0-9A-Fa-f]{8})""", RegexOption.IGNORE_CASE)
    private val securakeyShortRe = Regex(
        """Securakey\s+Short\s*-\s*CN\s*:\s*\d+,\s*Raw\s*:\s*([0-9A-Fa-f]{8})([0-9A-Fa-f]{8})""",
        RegexOption.IGNORE_CASE
    )
    private val securakeyStdRe = Regex(
        """Securakey\s*-\s*len\s*:[^\n]*?Raw\s*:\s*([0-9A-Fa-f]{8})([0-9A-Fa-f]{8})([0-9A-Fa-f]{8})""",
        RegexOption.IGNORE_CASE
    )
    private val visa2000Re = Regex("""Visa2000\s*-\s*Card\s+(\d+)""", RegexOption.IGNORE_CASE)
    private val watchnetKnownRe = Regex(
        """WatchNET\s*-\s*len\s*:\s*55\s+FC\s*:\s*(\d+)\s+CN\s*:\s*(\d+)""",
        RegexOption.IGNORE_CASE
    )
    private val trovanRe = Regex("""Trovan\s+animal\s+ID\s+([0-9A-Fa-f]{2})-([0-9A-Fa-f]{4})-([0-9A-Fa-f]{4})""", RegexOption.IGNORE_CASE)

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
    // cmdhfmf.c:7209/7257 "Can't set magic card block: N" on a failed Gen1a cload; also matches "cannot"/"can not".
    private val writeErrorRe = Regex(
        """\b(?:fail|failed|error|can'?t|cannot|can\s+not|could\s+not|abort|timeout|no\s+tag|not\s+found)\b""",
        RegexOption.IGNORE_CASE
    )

    private fun formatSpacedHex(raw: String): Pair<String, String> {
        val compact = raw.replace(" ", "").replace(":", "").uppercase()
        val spaced = compact.chunked(2).joinToString(" ")
        return spaced to compact
    }

    fun isWriteCommand(lowerCmd: String): Boolean =
        lowerCmd.startsWith("hf mf cload") ||
            lowerCmd.startsWith("hf mf restore") ||
            lowerCmd.startsWith("hf mf csetuid") ||
            lowerCmd.startsWith("hf mf gload") || // Gen4 GTU/GDM full-dump write, added alongside MagicCardType.GEN3/GEN4 support
            lowerCmd.startsWith("hf mfu restore") ||
            lowerCmd.startsWith("lf em 4x05 restore") ||
            lowerCmd.startsWith("lf em 4x05 wipe") ||
            lowerCmd.startsWith("lf em 4x05 write") ||
            (lowerCmd.startsWith("lf ") && (lowerCmd.contains(" clone") || lowerCmd.startsWith("lf t55xx wipe") || lowerCmd.startsWith("lf t55xx write")))

    fun hasWriteError(clean: String): Boolean = writeErrorRe.containsMatchIn(clean)

    fun parseCapabilities(current: DeviceCapabilities, lowerCmd: String, clean: String): DeviceCapabilities? {
        if (!lowerCmd.startsWith("hw status") && !lowerCmd.startsWith("hw version") && !lowerCmd.startsWith("pm5 bwm")) {
            return null
        }
        val flashMatch = extFlashRe.find(clean)
        val smartMatch = smartcardRe.find(clean)
        val flashState = flashMatch?.groupValues?.getOrNull(1)?.lowercase()
        val smartState = smartMatch?.groupValues?.getOrNull(1)?.lowercase()

        val hasFlash = when (flashState) {
            "present", "detected" -> true
            "absent", "not present" -> false
            else -> current.hasRdv4Flash
        }
        val hasSmart = when (smartState) {
            "present", "detected" -> true
            "absent", "not present" -> false
            else -> current.hasRdv4Smartcard
        }
        val isPm5 = clean.contains("Proxmark5", ignoreCase = true) ||
            Regex("""Firmware\s*[.:]+\s*PM5\b""", RegexOption.IGNORE_CASE).containsMatchIn(clean) ||
            Regex("""Target\s*[.:]+\s*PM5\b""", RegexOption.IGNORE_CASE).containsMatchIn(clean) ||
            (lowerCmd.startsWith("pm5 bwm") && clean.contains("BWM", ignoreCase = true)) ||
            current.isPm5
        val checkedAddons = flashMatch != null || smartMatch != null ||
            lowerCmd.startsWith("hw status") || current.checkedRdv4Addons

        if (flashMatch == null && smartMatch == null && !isPm5 &&
            !lowerCmd.startsWith("hw status") && !lowerCmd.startsWith("hw version")
        ) {
            return null
        }
        return DeviceCapabilities(
            isPm5 = isPm5,
            hasRdv4Flash = hasFlash,
            hasRdv4Smartcard = hasSmart,
            checkedRdv4Addons = checkedAddons,
            detected = true
        )
    }

    /** Extracts `(dumpFile, keyFile)`, preferring `.bin` over `.json` when both are saved in one command. */
    fun extractSavedArtifacts(clean: String): Pair<String?, String?> {
        val dumpCandidates = buildList {
            dumpFileRe.findAll(clean).forEach { add(it.groupValues[1]) }
            savedFileRe.findAll(clean)
                .map { it.groupValues[1] }
                .filter { !it.endsWith(".trace", ignoreCase = true) && !it.contains("key", ignoreCase = true) }
                .forEach { add(it) }
        }
        val foundDump = dumpCandidates.lastOrNull { it.endsWith(".bin", ignoreCase = true) }
            ?: dumpCandidates.lastOrNull()
        // fileutils.c:4446 "Loaded N keys from dictionary file `mfc_default_keys.dic`" also matches keyFileRe;
        // skip any line that is loading a dictionary rather than saving a per-card key file.
        val foundKey = clean.lineSequence()
            .filterNot { it.contains("dictionary", ignoreCase = true) }
            .flatMap { line -> keyFileRe.findAll(line).map { it.groupValues[1] } }
            .toList()
            .let { list -> list.lastOrNull { it.endsWith(".bin", ignoreCase = true) } ?: list.lastOrNull() }
        return foundDump to foundKey
    }

    /** `lf t55xx chk`/`lf t55xx bruteforce` success line, any of the spacing/case/colon variants upstream prints. */
    fun extractT55xxPassword(clean: String): String? =
        t55xxFoundPwdRe.find(clean)?.groupValues?.getOrNull(1)?.uppercase()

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

        avidRe.find(cleanText)?.let { m ->
            val id = "${m.groupValues[1]}*${m.groupValues[2]}*${m.groupValues[3]}"
            return DetectedTag(
                family = TagFamily.AVID,
                frequency = TagFrequency.LF_125,
                title = "AVID (125 kHz)",
                summaryBadge = "ID $id",
                uidOrId = id,
                fields = listOf("Protocol" to "AVID", "Tag ID" to id),
                cloneCommand = "lf avid clone --id $id",
                simCommand = "lf avid sim --id $id"
            )
        }

        destronRe.find(cleanText)?.let { m ->
            val uid = m.groupValues[1].uppercase()
            return DetectedTag(
                family = TagFamily.DESTRON,
                frequency = TagFrequency.LF_125,
                title = "FDX-A FECAVA Destron",
                summaryBadge = "UID $uid",
                uidOrId = uid,
                fields = listOf("Protocol" to "FDX-A Destron", "UID" to uid),
                cloneCommand = "lf destron clone --uid $uid",
                simCommand = "lf destron sim --uid $uid",
                rawHex = uid
            )
        }

        electraRe.find(cleanText)?.let { m ->
            val id = m.groupValues[1].uppercase()
            return DetectedTag(
                family = TagFamily.ELECTRA,
                frequency = TagFrequency.LF_125,
                title = "Electra (125 kHz)",
                summaryBadge = "EM ID $id",
                uidOrId = id,
                fields = listOf("Protocol" to "Electra", "EM Tag ID" to id),
                cloneCommand = "lf electra clone --id $id",
                simCommand = "lf electra sim --id $id",
                rawHex = id
            )
        }

        gallagherRe.find(cleanText)?.let { m ->
            val (region, facility, card, issue) = m.destructured
            return DetectedTag(
                family = TagFamily.GALLAGHER,
                frequency = TagFrequency.LF_125,
                title = "Gallagher (125 kHz)",
                summaryBadge = "FC $facility · CN $card",
                uidOrId = "$region:$facility:$card:$issue",
                fields = listOf(
                    "Region Code" to region, "Facility Code" to facility,
                    "Card No." to card, "Issue Level" to issue
                ),
                cloneCommand = "lf gallagher clone --rc $region --fc $facility --cn $card --il $issue",
                simCommand = "lf gallagher sim --rc $region --fc $facility --cn $card --il $issue"
            )
        }

        gProxIiRe.find(cleanText)?.let { m ->
            val (len, fc, card, xorKey) = m.destructured
            return DetectedTag(
                family = TagFamily.GPROXII,
                frequency = TagFrequency.LF_125,
                title = "Guardall G-Prox II ($len-bit)",
                summaryBadge = "FC $fc · CN $card",
                uidOrId = "$len:$fc:$card:$xorKey",
                fields = listOf("Format" to "$len-bit", "Facility Code" to fc, "Card Number" to card, "XOR" to xorKey),
                cloneCommand = "lf gproxii clone --xor $xorKey --fmt $len --fc $fc --cn $card",
                simCommand = "lf gproxii sim --xor $xorKey --fmt $len --fc $fc --cn $card"
            )
        }

        idteckRe.find(cleanText)?.let { m ->
            val card = m.groupValues[1]
            val raw = (m.groupValues[2] + m.groupValues[3]).uppercase()
            return DetectedTag(
                family = TagFamily.IDTECK,
                frequency = TagFrequency.LF_125,
                title = "Idteck (125 kHz)",
                summaryBadge = "Card $card",
                uidOrId = card,
                fields = listOf("Card ID" to card, "Raw Hex" to raw),
                cloneCommand = "lf idteck clone --raw $raw",
                simCommand = "lf idteck sim --raw $raw",
                rawHex = raw
            )
        }

        // ICT's own raw blocks (7x32-bit) are printed for both decoded and unrecognized tag types.
        ictRe.find(cleanText)?.let { m ->
            val raw = (1..7).joinToString("") { m.groupValues[it] }.uppercase()
            return DetectedTag(
                family = TagFamily.ICT,
                frequency = TagFrequency.LF_125,
                title = "ICT (125 kHz)",
                summaryBadge = "Raw $raw",
                uidOrId = raw,
                fields = listOf("Protocol" to "ICT", "Raw Hex" to raw),
                cloneCommand = "lf ict clone --raw $raw",
                simCommand = "lf ict sim --raw $raw",
                rawHex = raw
            )
        }

        jablotronRe.find(cleanText)?.let { m ->
            val cardHex = m.groupValues[1].let { if (it.length % 2 == 1) "0$it" else it }.uppercase()
            return DetectedTag(
                family = TagFamily.JABLOTRON,
                frequency = TagFrequency.LF_125,
                title = "Jablotron (125 kHz)",
                summaryBadge = "Card $cardHex",
                uidOrId = cardHex,
                fields = listOf("Card" to cardHex),
                cloneCommand = "lf jablotron clone --cn $cardHex",
                simCommand = "lf jablotron sim --cn $cardHex"
            )
        }

        keriMsRe.find(cleanText)?.let { m ->
            val fc = m.groupValues[1]
            val card = m.groupValues[2]
            return DetectedTag(
                family = TagFamily.KERI,
                frequency = TagFrequency.LF_125,
                title = "KERI (Scrambled MS)",
                summaryBadge = "FC $fc · Card $card",
                uidOrId = "ms:$fc:$card",
                fields = listOf("Type" to "Scrambled MS", "Facility Code" to fc, "Card" to card),
                cloneCommand = "lf keri clone -t m --fc $fc --cn $card",
                simCommand = "lf keri sim -t m --fc $fc --cn $card"
            )
        }

        keriNxtRe.find(cleanText)?.let { m ->
            val raw = (1..4).joinToString("") { m.groupValues[it] }.uppercase()
            return DetectedTag(
                family = TagFamily.KERI,
                frequency = TagFrequency.LF_125,
                title = "KERI NXT",
                summaryBadge = "Raw $raw",
                uidOrId = "nxt:$raw",
                fields = listOf("Type" to "NXT", "Raw Hex" to raw),
                cloneCommand = "lf keri clone -t n --raw $raw",
                simCommand = "lf keri sim -t n --raw $raw",
                rawHex = raw
            )
        }

        keriInternalRe.find(cleanText)?.let { m ->
            val id = m.groupValues[1]
            return DetectedTag(
                family = TagFamily.KERI,
                frequency = TagFrequency.LF_125,
                title = "KERI (Internal ID)",
                summaryBadge = "ID $id",
                uidOrId = "internal:$id",
                fields = listOf("Type" to "Internal ID", "Internal ID" to id),
                cloneCommand = "lf keri clone -t i --cn $id",
                simCommand = "lf keri sim -t i --cn $id"
            )
        }

        motorolaRe.find(cleanText)?.let { m ->
            val fc = m.groupValues[1]
            val card = m.groupValues[2]
            val raw = (m.groupValues[3] + m.groupValues[4]).uppercase()
            return DetectedTag(
                family = TagFamily.MOTOROLA,
                frequency = TagFrequency.LF_125,
                title = "Motorola (125 kHz)",
                summaryBadge = "FC $fc · Card $card",
                uidOrId = raw,
                fields = listOf("Facility Code" to fc, "Card" to card, "Raw Hex" to raw),
                cloneCommand = "lf motorola clone --raw $raw",
                // `lf motorola sim` re-broadcasts whatever is already on the antenna buffer; it takes no identity flags.
                simCommand = "lf motorola sim",
                rawHex = raw
            )
        }

        nedapRe.find(cleanText)?.let { m ->
            val bits = m.groupValues[1]
            val id = m.groupValues[2].toIntOrNull()?.toString() ?: m.groupValues[2]
            val subtype = m.groupValues[3]
            val customerCode = m.groupValues[4]
            val longArg = if (bits == "128") " --long" else ""
            return DetectedTag(
                family = TagFamily.NEDAP,
                frequency = TagFrequency.LF_125,
                title = "Nedap ($bits-bit)",
                summaryBadge = "ID $id · CC $customerCode",
                uidOrId = "$subtype:$customerCode:$id",
                fields = listOf(
                    "Format" to "$bits-bit", "ID" to id, "Subtype" to subtype, "Customer Code" to customerCode
                ),
                cloneCommand = "lf nedap clone --st $subtype --cc $customerCode --id $id$longArg",
                simCommand = "lf nedap sim --st $subtype --cc $customerCode --id $id$longArg"
            )
        }

        noralsyRe.find(cleanText)?.let { m ->
            val card = m.groupValues[1]
            val year = m.groupValues[2]
            return DetectedTag(
                family = TagFamily.NORALSY,
                frequency = TagFrequency.LF_125,
                title = "Noralsy (125 kHz)",
                summaryBadge = "Card $card · Year $year",
                uidOrId = card,
                fields = listOf("Card" to card, "Year" to year),
                cloneCommand = "lf noralsy clone --cn $card --year $year",
                simCommand = "lf noralsy sim --cn $card --year $year"
            )
        }

        pacRe.find(cleanText)?.let { m ->
            val raw = (1..4).joinToString("") { m.groupValues[it] }.uppercase()
            return DetectedTag(
                family = TagFamily.PAC,
                frequency = TagFrequency.LF_125,
                title = "PAC/Stanley (125 kHz)",
                summaryBadge = "Raw $raw",
                uidOrId = raw,
                fields = listOf("Protocol" to "PAC/Stanley", "Raw Hex" to raw),
                cloneCommand = "lf pac clone --raw $raw",
                simCommand = "lf pac sim --raw $raw",
                rawHex = raw
            )
        }

        // Paxton Net2 fobs/cards are themselves Hitag 2 tags, so this clones onto a blank Hitag 2, not a T5577.
        paxtonNet2Re.find(cleanText)?.let { m ->
            val id = m.groupValues[1]
            return DetectedTag(
                family = TagFamily.PAXTON,
                frequency = TagFrequency.LF_125,
                title = "Paxton Net2 (Hitag 2)",
                summaryBadge = "ID $id",
                uidOrId = id,
                fields = listOf("Protocol" to "Paxton Net2", "Card Number" to id),
                cloneCommand = "lf paxton clone --id $id",
                simCommand = "lf paxton sim --id $id"
            )
        }

        prescoRe.find(cleanText)?.let { m ->
            val fullCode = m.groupValues[1].uppercase()
            return DetectedTag(
                family = TagFamily.PRESCO,
                frequency = TagFrequency.LF_125,
                title = "Presco (125 kHz)",
                summaryBadge = "Code $fullCode",
                uidOrId = fullCode,
                fields = listOf("Full Code" to fullCode),
                cloneCommand = "lf presco clone -c $fullCode",
                simCommand = "lf presco sim -c $fullCode"
            )
        }

        securakeyShortRe.find(cleanText)?.let { m ->
            val raw = (m.groupValues[1] + m.groupValues[2]).uppercase()
            return DetectedTag(
                family = TagFamily.SECURAKEY,
                frequency = TagFrequency.LF_125,
                title = "Securakey Short",
                summaryBadge = "Raw $raw",
                uidOrId = raw,
                fields = listOf("Type" to "Short", "Raw Hex" to raw),
                cloneCommand = "lf securakey clone --raw $raw",
                simCommand = "lf securakey sim --raw $raw",
                rawHex = raw
            )
        }

        securakeyStdRe.find(cleanText)?.let { m ->
            val raw = (1..3).joinToString("") { m.groupValues[it] }.uppercase()
            return DetectedTag(
                family = TagFamily.SECURAKEY,
                frequency = TagFrequency.LF_125,
                title = "Securakey (125 kHz)",
                summaryBadge = "Raw $raw",
                uidOrId = raw,
                fields = listOf("Raw Hex" to raw),
                cloneCommand = "lf securakey clone --raw $raw",
                simCommand = "lf securakey sim --raw $raw",
                rawHex = raw
            )
        }

        visa2000Re.find(cleanText)?.let { m ->
            val card = m.groupValues[1]
            return DetectedTag(
                family = TagFamily.VISA2000,
                frequency = TagFrequency.LF_125,
                title = "Visa2000 (125 kHz)",
                summaryBadge = "Card $card",
                uidOrId = card,
                fields = listOf("Card" to card),
                cloneCommand = "lf visa2000 clone --cn $card",
                simCommand = "lf visa2000 sim --cn $card"
            )
        }

        watchnetKnownRe.find(cleanText)?.let { m ->
            val fc = m.groupValues[1]
            val card = m.groupValues[2]
            return DetectedTag(
                family = TagFamily.WATCHNET,
                frequency = TagFrequency.LF_125,
                title = "WatchNET (125 kHz)",
                summaryBadge = "FC $fc · CN $card",
                uidOrId = "$fc:$card",
                fields = listOf("Facility Code" to fc, "Card Number" to card),
                cloneCommand = "lf watchnet clone --fc $fc --cn $card",
                simCommand = "lf watchnet sim --fc $fc --cn $card"
            )
        }

        trovanRe.find(cleanText)?.let { m ->
            val id = (m.groupValues[1] + m.groupValues[2] + m.groupValues[3]).uppercase()
            return DetectedTag(
                family = TagFamily.TROVAN,
                frequency = TagFrequency.LF_125,
                title = "Trovan Animal ID",
                summaryBadge = "ID $id",
                uidOrId = id,
                fields = listOf("Protocol" to "Trovan", "Animal ID" to id),
                // upstream has no `lf trovan sim`.
                cloneCommand = "lf trovan clone --id $id",
                rawHex = id
            )
        }

        // NexWatch's reader only prints the 32-bit scrambled id, not the 12-byte raw frame `clone -r`/`sim -r`
        // need, so this is identified but intentionally left without a clone/sim command (see not_done notes).
        nexwatchRe.find(cleanText)?.let { m ->
            val raw = m.groupValues[1].uppercase()
            return DetectedTag(
                family = TagFamily.NEXWATCH,
                frequency = TagFrequency.LF_125,
                title = "NexWatch (125 kHz)",
                summaryBadge = "Raw 0x$raw",
                uidOrId = raw,
                fields = listOf("Scrambled Raw" to raw)
            )
        }

        // Bare EM4305/4469/4205/4369 chip, from `lf em 4x05 info` — distinct from a T55xx chip
        // (disjoint value sets in the two regexes, so there's no ambiguity between them).
        em4x05ChipRe.find(cleanText)?.let { m ->
            val chip = m.groupValues[1].uppercase()
            val serial = em4x05SerialRe.find(cleanText)?.groupValues?.getOrNull(1)?.uppercase()
            return DetectedTag(
                family = TagFamily.EM4X05,
                frequency = TagFrequency.LF_125,
                title = "$chip Chip",
                summaryBadge = serial?.let { "Serial $it" } ?: "Blank / no serial reported",
                uidOrId = serial ?: chip,
                fields = listOfNotNull(
                    "Chip" to chip,
                    serial?.let { "Serial" to it }
                )
            )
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
            // mifarehost.c:1744 mf_magic_print() / cmdhfmfu.c:1209-1211: "Magic capabilities... Gen 1a|Gen 1b|Gen 2 / CUID|Gen 3 / APDU|Gen 4 ..."
            val magic = when {
                cleanText.contains("Gen 1a", ignoreCase = true) || cleanText.contains("Gen1a", ignoreCase = true) ||
                    cleanText.contains("Gen 1b", ignoreCase = true) || cleanText.contains("Gen1b", ignoreCase = true) ||
                    cleanText.contains("Chinese magic backdoor", ignoreCase = true) -> MagicCardType.GEN1A
                cleanText.contains("Gen 4", ignoreCase = true) || cleanText.contains("Gen4", ignoreCase = true) -> MagicCardType.GEN4
                cleanText.contains("Gen 3", ignoreCase = true) || cleanText.contains("Gen3", ignoreCase = true) -> MagicCardType.GEN3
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
}
