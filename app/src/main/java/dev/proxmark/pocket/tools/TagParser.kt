package dev.proxmark.pocket.tools

/**
 * Verbatim upstream RRG/Iceman console output parser extracted from [TagWorkflowEngine]
 * for LF credentials, HF tags, hardware capability flags, and saved dump/key artifacts.
 */
internal object TagParser {
    /** [DetectedTag.uidOrId] after a `lf t55xx detect` that could not read anything. */
    const val T55XX_UNREAD = "T55XX-UNREAD"

    // HF patterns (supports both colon `UID:` and upstream dot-padded `UID.......` / `PUPI.....` / `CSN...` / `IDm....`)
    private val uidRe = Regex("""\bUID\s*(?::|\.{2,})\s*([0-9A-Fa-f]{2}(?:[\s:][0-9A-Fa-f]{2}){2,9}|[0-9A-Fa-f]{8,20})""")
    private val pupiRe = Regex("""\bPUPI\s*(?::|\.{2,})\s*([0-9A-Fa-f]{2}(?:[\s:][0-9A-Fa-f]{2}){3}|[0-9A-Fa-f]{8})""")
    private val atqaRe = Regex("""\bATQA\s*:\s*([0-9A-Fa-f]{2}\s+[0-9A-Fa-f]{2})""")
    private val sakRe = Regex("""\bSAK\s*:\s*([0-9A-Fa-f]{2})""")
    private val csnRe = Regex("""\bCSN\s*(?::|\.{2,})\s*([0-9A-Fa-f]{2}(?:\s+[0-9A-Fa-f]{2}){7}|[0-9A-Fa-f]{16})""")
    private val idmRe = Regex("""\bIDm\s*(?::|\.{2,})\s*([0-9A-Fa-f]{2}(?:\s+[0-9A-Fa-f]{2}){7}|[0-9A-Fa-f]{16})""")
    private val tagHeaderRe = Regex("""\bTag\s+\d+\s*/\s*\d+\s+\|\s+UID\b[^\n]*""")
    // `hf mf info`'s own line is `Prng............... weak` (cmdhfmf.c), with no
    // "detection" word; keep that word optional for the older lua-script phrasing
    // ("PRNG detection : WEAK nonce detected") some scripts still print under -d.
    private val prngRe = Regex("""Prng\s*(?:detection\s*)?[:.]+\s*(\w+)""", RegexOption.IGNORE_CASE)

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
    // upstream lf fdxb prints dot leaders: `Animal code......... 999 000000112233`
    private val fdxbAnimalIdRe = Regex("""Animal\s+(?:ID\s*[:=]|code\.{2,})\s*(\d+)(?:\s*-\s*|[ \t]+)(\d+)""", RegexOption.IGNORE_CASE)
    private val fdxbCountryRe = Regex("""Country\s*Code\s*(?:[:=]|\.{2,})\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val fdxbNationalRe = Regex("""National\s*(?:ID\s+)?Code\s*(?:[:=]|\.{2,})\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val fdxbInlineRe = Regex("""FDX-B[^\n]*?(?:Country|CC)\s*[:=]\s*(\d+)[^\n]*?(?:ID|National)\s*[:=]\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val t55xxChipRe = Regex("""Chip\s+type\s*[.:]+\s*(Q5/T5555|T55x7|T5555|Q5)""", RegexOption.IGNORE_CASE)
    private val t55xxModRe = Regex("""Modulation\s*[.:]+\s*([A-Za-z0-9/_ -]+)""", RegexOption.IGNORE_CASE)
    private val t55xxRateRe = Regex("""Bit\s+rate\s*[.:]+\s*([^\n]+)""", RegexOption.IGNORE_CASE)
    private val t55xxPwdRe = Regex("""Password\s+(?:set|mode)\s*[.:]+\s*(Yes|No)""", RegexOption.IGNORE_CASE)
    // cmdlft55xx.c prints this with inconsistent spacing across commands/versions:
    // "found valid password [ 51243648 ]" / "... password : [ ... ]" / "... password: [ ... ]"
    private val t55xxFoundPwdRe = Regex("""found\s+valid\s+password\s*:?\s*\[\s*([0-9A-Fa-f]{8})\s*\]""", RegexOption.IGNORE_CASE)
    // printed by `lf t55xx detect` when no downlink mode/modulation combination reads the tag,
    // which is what a password-protected T5577 looks like before it is unlocked
    private val t55xxUndetectedRe = Regex("""Could\s+not\s+detect\s+modulation\s+automatically""", RegexOption.IGNORE_CASE)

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
    // only a card's own binary key file: a .dic dictionary must never be restored as one
    private val keyFileRe = Regex("""([A-Za-z0-9_./-]*keys?(?:-\d+)?\.bin)""", RegexOption.IGNORE_CASE)
    private val dumpFileRe = Regex("""([A-Za-z0-9_./-]+dump[A-Za-z0-9_.-]*\.(?:bin|eml|json|mfd))""", RegexOption.IGNORE_CASE)
    private val writeErrorRe = Regex("""\b(?:fail|failed|error|cannot|can't|could\s+not|abort|timeout|no\s+tag|not\s+found)\b""", RegexOption.IGNORE_CASE)
    // the client leaves blocks out and goes on: read-only sectors without --force, a short dump, no answer
    private val incompleteWriteRe = Regex("""skipping,\s+use|ends\s+before\s+block|time\s+out""", RegexOption.IGNORE_CASE)
    // `hf mf restore` status table. Key B is tried first, so the last line of a block is its result.
    private val restoreStatusRe = Regex("""(\d+)\s*\|[^|\n]*\|\s*\(\s*(ok|fail)\s*\)""")

    private fun formatSpacedHex(raw: String): Pair<String, String> {
        val compact = raw.replace(" ", "").replace(":", "").uppercase()
        val spaced = compact.chunked(2).joinToString(" ")
        return spaced to compact
    }

    fun isWriteCommand(lowerCmd: String): Boolean =
        lowerCmd.startsWith("hf mf cload") ||
            lowerCmd.startsWith("hf mf restore") ||
            lowerCmd.startsWith("hf mf csetuid") ||
            lowerCmd.startsWith("hf mfu restore") ||
            (lowerCmd.startsWith("lf ") && (lowerCmd.contains(" clone") || lowerCmd.startsWith("lf t55xx wipe") || lowerCmd.startsWith("lf t55xx write")))

    fun hasWriteError(clean: String, lowerCmd: String = ""): Boolean {
        if (incompleteWriteRe.containsMatchIn(clean)) return true
        if (!lowerCmd.startsWith("hf mf restore")) return writeErrorRe.containsMatchIn(clean)
        val blocks = restoreStatusRe.findAll(clean).associate { it.groupValues[1] to it.groupValues[2] }
        return blocks.isEmpty() || "fail" in blocks.values
    }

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
        val foundKey = keyFileRe.findAll(clean)
            .map { it.groupValues[1] }
            .toList()
            .let { list -> list.lastOrNull { it.endsWith(".bin", ignoreCase = true) } ?: list.lastOrNull() }
        return foundDump to foundKey
    }

    /** `hf 14a info` tests several tags one after another: describe one of them, never a mix. */
    private fun firstTag(text: String): String =
        text.split(tagHeaderRe).drop(1).firstOrNull { uidRe.containsMatchIn(it) } ?: text

    fun parseTag(output: String): DetectedTag? {
        val cleanText = firstTag(output)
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

        t55xxChipRe.find(cleanText)?.let { m ->
            val chip = m.groupValues[1]
            val mod = t55xxModRe.find(cleanText)?.groupValues?.getOrNull(1)?.trim() ?: "Unknown"
            val rate = t55xxRateRe.find(cleanText)?.groupValues?.getOrNull(1)?.trim() ?: "Unknown"
            val locked = t55xxPwdRe.find(cleanText)?.groupValues?.getOrNull(1).equals("Yes", ignoreCase = true)
            val foundPwd = t55xxFoundPwdRe.find(cleanText)?.groupValues?.getOrNull(1)?.uppercase()
            return DetectedTag(
                family = TagFamily.T55XX,
                frequency = TagFrequency.LF_125,
                title = "$chip Rewritable Blank",
                summaryBadge = if (locked) "Password Locked · $mod" else "Writable · $mod",
                uidOrId = chip,
                fields = buildList {
                    add("Chip" to chip)
                    add("Modulation" to mod)
                    add("Bit Rate" to rate)
                    add("Password" to if (locked) "Enabled (locked)" else "None")
                    foundPwd?.let { add("Found Password" to it) }
                },
                passwordLocked = locked,
                t55xxPassword = foundPwd
            )
        }

        // `lf t55xx detect` read nothing. A password protected T5577 looks like that until it is
        // unlocked, and so do an empty antenna and other tags: offer the password check, claim nothing.
        if (t55xxUndetectedRe.containsMatchIn(cleanText)) {
            val foundPwd = t55xxFoundPwdRe.find(cleanText)?.groupValues?.getOrNull(1)?.uppercase()
            return DetectedTag(
                family = TagFamily.T55XX,
                frequency = TagFrequency.LF_125,
                title = "T55xx Not Read",
                summaryBadge = "No tag in place, or password locked",
                uidOrId = T55XX_UNREAD,
                fields = buildList {
                    add("Status" to "No modulation found: password locked, out of place, or not a T55xx")
                    foundPwd?.let { add("Found Password" to it) }
                },
                passwordLocked = true,
                t55xxPassword = foundPwd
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
