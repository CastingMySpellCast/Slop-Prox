package dev.proxmark.pocket.tools

import dev.proxmark.pocket.commands.CommandLineBuilder

/**
 * Reads what the Iceman client printed: which tag it found, what the Proxmark has, what it saved and
 * whether a write went through. Every format here is the client's own (cmdlf*.c, cmdhf*.c, cmdhw.c).
 */
internal object TagParser {
    /** [DetectedTag.uidOrId] after a `lf t55xx detect` that could not read anything. */
    const val T55XX_UNREAD = "T55XX-UNREAD"

    // "[+] ", "[=] ", "[-] ", "[!] ", "[!!] ", "[#] " or "[?] " in front of a log line
    private val logPrefixRe = Regex("""^\s*\[(?:\+|=|-|!{1,2}|#|\?)] ?""")

    // the client's prompt, which a terminal capture has in front of the first line it printed
    private val promptRe = Regex("""^\s*\[[^\]\n]*] pm3 --> """)

    // The client's print buffer holds 2048 characters; a script or a long dump can print more on a line.
    private const val MAX_LINE = 4096

    /** [text] with each line cut to [MAX_LINE]: several line patterns cost the square of a line's length. */
    fun boundLines(text: String): String {
        if (text.length <= MAX_LINE) return text
        val out = StringBuilder()
        var start = 0
        for (i in text.indices) {
            // a progress line is redrawn after a carriage return
            if (text[i] == '\n' || text[i] == '\r') {
                out.append(text, start, minOf(i, start + MAX_LINE)).append(text[i])
                start = i + 1
            }
        }
        return out.append(text, start, minOf(text.length, start + MAX_LINE)).toString()
    }

    private fun logLines(text: String): List<String> =
        text.lineSequence().map { logPrefixRe.replaceFirst(promptRe.replaceFirst(it, ""), "").trimEnd() }.toList()

    private fun compactHex(raw: String): String = raw.filter { it.isLetterOrDigit() }.uppercase()
    private fun spacedHex(raw: String): String = compactHex(raw).chunked(2).joinToString(" ")
    private fun decimal(value: String): String = value.trimStart('0').ifEmpty { "0" }

    // `hf 14a info` with several tags in the field prints one block per tag after this header (cmdhf14a.c)
    private val tagHeaderRe = Regex("""\bTag\s+\d+\s*/\s*(\d+)\s+\|\s+UID\b[^\n]*""")

    /** Several tags: describe one of them, never a mix of their lines. */
    private fun firstTag(text: String): String =
        text.split(tagHeaderRe).drop(1).firstOrNull { block ->
            logLines(block).any { uidRe.containsMatchIn(it.trimStart()) }
        } ?: text

    /** How many tags `hf 14a info` found, 1 when it did not say. */
    private fun tagCount(text: String): Int = tagHeaderRe.find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 1

    /**
     * [command] is what printed [output]. After an `lf` command nothing is read as a 13.56 MHz card:
     * `lf hitag reader` prints a bare "UID...." line.
     */
    fun parseTag(output: String, command: String = ""): DetectedTag? {
        val words = command.trim().lowercase().split(' ').filter { it.isNotEmpty() }
        val lf = words.firstOrNull() == "lf"
        if (output.isBlank()) return null
        val cleanText = firstTag(output)
        val lines = logLines(cleanText)
        val chip = parseChipset(lines)
        val tag = parseLf(lines)?.let { if (chip != null) it.copy(chipset = chip.first) else it }
            ?: parseEm4x05(cleanText)
            ?: parseEm4x70(cleanText, lines)
            // `hf legic view` of a file prints the same table, so only `info` means a card
            ?: parseLegicInfo(words, cleanText)
            ?: parseT55xx(cleanText, lines)
            // before the HF formats: the UID line under "Chipset... Hitag" is not an ISO 14443 UID
            ?: chip?.let { chipTag(it.first, it.second) }
            ?: if (lf) hitagTag(words, lines) else namedByReader(words, lines) ?: parseHf(lines)
        val count = tagCount(output)
        if (tag == null || count < 2) return tag
        return tag.copy(
            fields = tag.fields + ("Tags in field" to "$count. This is the first; test them one at a time."),
            tagsInField = count
        )
    }

    // ---------------------------------------------------------------- LF

    private class LfContext(private val lines: List<String>, private val index: Int) {
        /** First match of [re] in the lines printed right after the matched one. */
        fun next(re: Regex, window: Int = 4): MatchResult? =
            lines.asSequence().drop(index + 1).take(window).firstNotNullOfOrNull { re.find(it.trimStart()) }

        /** Matches of [re] in the lines printed before the matched one, in printed order. */
        fun before(re: Regex, window: Int = 24): List<MatchResult> =
            lines.subList(maxOf(0, index - window), index).mapNotNull { re.find(it.trimStart()) }

        fun any(text: String): Boolean = lines.any { it.contains(text) }
    }

    private class LfRule(val line: Regex, val read: (MatchResult, LfContext) -> DetectedTag?)

    private fun lf(
        family: TagFamily,
        reader: String,
        id: String,
        badge: String,
        fields: List<Pair<String, String>>,
        clone: String? = null,
        sim: String? = null,
        raw: String? = null,
        title: String = family.label,
        frequency: TagFrequency = TagFrequency.LF_125,
        cloneTarget: String = "T5577"
    ) = DetectedTag(
        family = family,
        frequency = frequency,
        title = title,
        summaryBadge = badge,
        uidOrId = id,
        fields = fields,
        cloneCommand = clone,
        simCommand = sim,
        rawHex = raw,
        readCommand = reader,
        infoCommand = reader,
        cloneTarget = cloneTarget
    )

    /**
     * What `lf jablotron clone|sim --cn` takes: the 40 data bits of the 64-bit frame, between the FFFF preamble
     * and the checksum (cmdlfjablotron.c getJablotronBits). Null unless [raw] is a whole frame.
     */
    internal fun jablotronData(raw: String): String? =
        raw.takeIf { it.length == 16 && it.startsWith("FFFF", ignoreCase = true) }?.substring(4, 14)?.uppercase()

    private val AWID_BUILDABLE = setOf("26", "34", "37", "40", "50")

    private val hidNameRe = Regex("""^\[([A-Za-z0-9_-]{2,16}) *] """)

    private val lfRules: List<LfRule> = listOf(
        // cmdlfem410x.c printEM410x
        LfRule(Regex("""^EM ?410x( XL)? ID:? ([0-9A-Fa-f]{10,22})(?: Electra (\d+))?""")) { m, _ ->
            val id = m.groupValues[2].uppercase()
            val electra = m.groupValues[3]
            when {
                m.groupValues[1].isNotEmpty() || id.length > 10 -> lf(
                    TagFamily.EM410X, "lf em 410x reader", id, "XL ID $id",
                    listOf("Protocol" to "EM410x XL", "Tag ID" to id, "Copy" to "The client cannot clone or simulate 88-bit XL IDs"),
                    title = "EM410x XL (125 kHz)"
                )
                electra.isNotEmpty() -> electraTag(id, electra, null)
                else -> lf(
                    TagFamily.EM410X, "lf em 410x reader", id, "ID $id",
                    listOf("Protocol" to "EM410x", "Tag ID" to id, "Frequency" to "125 kHz"),
                    clone = "lf em 410x clone --id $id",
                    sim = "lf em 410x sim --id $id",
                    title = "EM410x (125 kHz)"
                )
            }
        },
        // cmdlfelectra.c
        LfRule(Regex("""^Electra - EM ID: ([0-9A-Fa-f]{10}) Electra: (\d+).*?Raw: ([0-9A-Fa-f]{32})""")) { m, _ ->
            electraTag(m.groupValues[1].uppercase(), m.groupValues[2], m.groupValues[3].uppercase())
        },
        // cmdlfhid.c demodHID prints the matching Wiegand formats, then "raw: " with 24 hex digits
        LfRule(Regex("""^raw: ([0-9a-f]{24})$""")) { m, ctx -> hidTag(m.groupValues[1].uppercase(), ctx) },
        LfRule(Regex("""^AWID - len: (\d+) FC: (\d+) Card: (\d+)(?:.*?Raw: ([0-9A-Fa-f]+))?""")) { m, _ ->
            val (bits, fc, cn, raw) = m.destructured
            lf(
                TagFamily.AWID, "lf awid reader", "$bits:$fc:$cn", "FC $fc · CN $cn",
                buildList {
                    add("Format" to "$bits-bit"); add("Facility Code" to fc); add("Card Number" to cn)
                    if (raw.isNotEmpty()) add("Raw Hex" to raw.uppercase())
                },
                // the client builds these formats only
                clone = "lf awid clone --fmt $bits --fc $fc --cn $cn".takeIf { bits in AWID_BUILDABLE },
                sim = "lf awid sim --fmt $bits --fc $fc --cn $cn".takeIf { bits in AWID_BUILDABLE },
                raw = raw.uppercase().ifEmpty { null },
                title = "AWID ($bits-bit)"
            )
        },
        LfRule(Regex("""^AWID - len: (\d+) -unknown- \((\d+)\).*?Raw: ([0-9A-Fa-f]+)""")) { m, _ ->
            val (bits, cn, raw) = m.destructured
            lf(
                TagFamily.AWID, "lf awid reader", raw.uppercase(), "$bits-bit · unknown format",
                listOf("Format" to "$bits-bit (unknown)", "Card" to cn, "Raw Hex" to raw.uppercase()),
                raw = raw.uppercase(), title = "AWID ($bits-bit)"
            )
        },
        LfRule(Regex("""^Indala \(len (\d+)\)\s+Raw: ([0-9A-Fa-f]{8,56})""")) { m, ctx ->
            val raw = m.groupValues[2].uppercase()
            val fmt = ctx.next(Regex("""^Fmt (\d+) FC: (\d+) Card: (\d+)"""))
            lf(
                TagFamily.INDALA, "lf indala reader", raw,
                fmt?.let { "FC ${it.groupValues[2]} · CN ${it.groupValues[3]}" } ?: "Raw $raw",
                buildList {
                    add("Protocol" to "Indala PSK (${m.groupValues[1]} bit)")
                    fmt?.let { add("Facility Code" to it.groupValues[2]); add("Card Number" to it.groupValues[3]) }
                    add("Raw Hex" to raw)
                },
                clone = "lf indala clone -r $raw",
                sim = "lf indala sim -r $raw",
                raw = raw,
                title = "Indala (125 kHz)"
            )
        },
        LfRule(Regex("""^Motorola - fmt: (\d+) FC: (\d+) Card: (\d+), Raw: ([0-9A-Fa-f]{16})""")) { m, _ ->
            val (fmt, fc, cn, raw) = m.destructured
            lf(
                TagFamily.MOTOROLA, "lf motorola reader", raw.uppercase(), "FC $fc · CN $cn",
                listOf("Format" to "$fmt-bit", "Facility Code" to fc, "Card Number" to cn, "Raw Hex" to raw.uppercase()),
                clone = "lf motorola clone --raw ${raw.uppercase()}",
                raw = raw.uppercase()
            )
        },
        LfRule(Regex("""^IO Prox - XSF\((\d+)\)([0-9A-Fa-f]{2}):(\d+)(?:, Raw: ([0-9A-Fa-f]{16}))?""")) { m, _ ->
            val (version, facilityHex, card, rawText) = m.destructured
            val raw = rawText.uppercase().ifEmpty { null }
            val facility = facilityHex.toInt(16).toString()
            val numbers = "--vn ${decimal(version)} --fc $facility --cn ${decimal(card)}"
            lf(
                TagFamily.IOPROX, "lf io reader", raw ?: "$version:$facility:$card",
                "XSF($version)$facilityHex:$card",
                buildList {
                    add("Version" to decimal(version)); add("Facility Code" to facility); add("Card Number" to decimal(card))
                    raw?.let { add("Raw Hex" to it) }
                },
                clone = if (raw != null) "lf io clone -r $raw" else "lf io clone $numbers",
                sim = if (raw != null) "lf io sim -r $raw" else "lf io sim $numbers",
                raw = raw,
                title = "Kantech IOProx"
            )
        },
        LfRule(Regex("""^Paradox - ID: ([0-9A-Fa-f]+) FC: (\d+) Card: (\d+)(?:.*?Raw: ([0-9A-Fa-f]{24}))?""")) { m, _ ->
            val (id, fc, cn, rawText) = m.destructured
            val raw = rawText.uppercase().ifEmpty { null }
            // the raw frame carries the checksum, so the copy is exact
            val args = if (raw != null) "-r $raw" else "--fc $fc --cn $cn"
            lf(
                TagFamily.PARADOX, "lf paradox reader", "$fc:$cn", "FC $fc · CN $cn",
                buildList {
                    add("Facility Code" to fc); add("Card Number" to cn); add("ID" to id)
                    raw?.let { add("Raw Hex" to it) }
                },
                clone = "lf paradox clone $args",
                sim = "lf paradox sim $args",
                raw = raw,
                title = "Paradox (125 kHz)"
            )
        },
        LfRule(Regex("""^Pyramid - len: (\d+),? (?:Anytime Fitness, ID: ([0-9A-Fa-f]+)|FC: (\d+) Card: (\d+)|-unknown- Card: (\d+))(?:.*?Raw: ([0-9A-Fa-f]{32}))?""")) { m, _ ->
            val bits = m.groupValues[1]
            val anytime = m.groupValues[2]
            val fc = m.groupValues[3]
            val cn = m.groupValues[4].ifEmpty { m.groupValues[5] }
            val raw = m.groupValues[6].uppercase().ifEmpty { null }
            val args = when {
                fc.isNotEmpty() && bits == "26" -> "--fc $fc --cn $cn"
                fc.isNotEmpty() && bits == "35" -> "--fmt 35 --fc $fc --cn $cn"
                raw != null -> "-r $raw"
                else -> null
            }
            lf(
                TagFamily.PYRAMID, "lf pyramid reader",
                when {
                    fc.isNotEmpty() -> "$bits:$fc:$cn"
                    else -> raw ?: anytime.ifEmpty { cn }
                },
                if (fc.isNotEmpty()) "FC $fc · CN $cn" else "ID ${anytime.ifEmpty { cn }}",
                buildList {
                    add("Format" to "$bits-bit")
                    if (fc.isNotEmpty()) { add("Facility Code" to fc); add("Card Number" to cn) }
                    if (anytime.isNotEmpty()) add("Anytime Fitness ID" to anytime)
                    raw?.let { add("Raw Hex" to it) }
                },
                clone = args?.let { "lf pyramid clone $it" },
                sim = args?.let { "lf pyramid sim $it" },
                raw = raw,
                title = "Farpointe / Pyramid ($bits-bit)"
            )
        },
        LfRule(Regex("""^Viking - Card ([0-9A-Fa-f]{8})\b""")) { m, _ ->
            val id = m.groupValues[1].uppercase()
            lf(
                TagFamily.VIKING, "lf viking reader", id, "ID $id", listOf("Tag ID" to id),
                clone = "lf viking clone --cn $id",
                sim = "lf viking sim --cn $id",
                title = "Viking (125 kHz)"
            )
        },
        // cmdlffdxb.c prints the fields on their own lines below the header
        LfRule(Regex("""^FDX-B / ISO 11784/5""")) { _, ctx -> fdxbTag(ctx) },
        LfRule(Regex("""^FDX-A FECAVA Destron: ([0-9A-Fa-f]{10})""")) { m, _ ->
            val id = m.groupValues[1].uppercase()
            lf(
                TagFamily.DESTRON, "lf destron reader", id, "ID $id", listOf("UID" to id),
                clone = "lf destron clone --uid $id",
                sim = "lf destron sim --uid $id",
                title = "FDX-A Destron"
            )
        },
        LfRule(Regex("""^AVID ID: (\d{3})\*(\d{3})\*(\d{3})""")) { m, _ ->
            val (a, b, c) = m.destructured
            val id = "$a*$b*$c"
            lf(
                TagFamily.AVID, "lf avid reader", id, "ID $id", listOf("AVID number" to id),
                clone = "lf avid clone --id $id",
                sim = "lf avid sim --id $id"
            )
        },
        LfRule(Regex("""^GALLAGHER - Region: (\d+) Facility: (\d+) Card No\.: (\d+) Issue Level: (\d+)""")) { m, ctx ->
            val (region, facility, card, issue) = m.destructured
            val raw = ctx.next(Regex("""^Raw: ([0-9A-Fa-f]{24})"""))?.groupValues?.get(1)?.uppercase()
            val args = if (raw != null) "-r $raw" else "--rc $region --fc $facility --cn $card --il $issue"
            lf(
                TagFamily.GALLAGHER, "lf gallagher reader", raw ?: "$region:$facility:$card:$issue",
                "FC $facility · CN $card",
                buildList {
                    add("Region" to region); add("Facility Code" to facility)
                    add("Card Number" to card); add("Issue Level" to issue)
                    raw?.let { add("Raw Hex" to it) }
                },
                clone = "lf gallagher clone $args",
                sim = "lf gallagher sim $args",
                raw = raw
            )
        },
        LfRule(Regex("""^Noralsy - Card: (\d+), Year: (\d+)""")) { m, _ ->
            val (card, year) = m.destructured
            lf(
                TagFamily.NORALSY, "lf noralsy reader", "$card:$year", "Card $card · $year",
                listOf("Card Number" to card, "Year" to year),
                clone = "lf noralsy clone --cn $card --year $year",
                sim = "lf noralsy sim --cn $card --year $year"
            )
        },
        LfRule(Regex("""^Presco Site code: (\d+) User code: (\d+) Full code: ([0-9A-Fa-f]{8})""")) { m, _ ->
            val (site, user, full) = m.destructured
            lf(
                TagFamily.PRESCO, "lf presco reader", full.uppercase(), "Site $site · User $user",
                listOf("Site Code" to site, "User Code" to user, "Full Code" to full.uppercase()),
                clone = "lf presco clone -c ${full.uppercase()}",
                sim = "lf presco sim -c ${full.uppercase()}"
            )
        },
        LfRule(Regex("""^Securakey(?: Short - CN: (\d+)| - len: (\d+) FC: (0x[0-9A-Fa-f]+) Card: (\d+)), Raw: ([0-9A-Fa-f]+)""")) { m, _ ->
            val short = m.groupValues[1]
            val card = short.ifEmpty { m.groupValues[4] }
            val raw = m.groupValues[5].uppercase()
            lf(
                TagFamily.SECURAKEY, "lf securakey reader", raw,
                if (short.isNotEmpty()) "CN $card" else "FC ${m.groupValues[3]} · CN $card",
                buildList {
                    if (short.isEmpty()) { add("Format" to "${m.groupValues[2]}-bit"); add("Facility Code" to m.groupValues[3]) }
                    add("Card Number" to card); add("Raw Hex" to raw)
                },
                clone = "lf securakey clone --raw $raw",
                sim = "lf securakey sim --raw $raw",
                raw = raw
            )
        },
        LfRule(Regex("""^Visa2000 - Card (\d+)""")) { m, _ ->
            val card = m.groupValues[1]
            lf(
                TagFamily.VISA2000, "lf visa2000 reader", card, "Card $card", listOf("Card Number" to card),
                clone = "lf visa2000 clone --cn $card",
                sim = "lf visa2000 sim --cn $card"
            )
        },
        LfRule(Regex("""^Jablotron - Card: ([0-9A-Fa-f]+), Raw: ([0-9A-Fa-f]+)""")) { m, ctx ->
            // "Card:" is the client's decimal reading of the data, printed in hex (printed with "%PRIx64"): the
            // identifier to show, but not what `--cn` takes
            val card = m.groupValues[1].uppercase().let { if (it.length % 2 == 1) "0$it" else it }
            val printed = ctx.next(Regex("""^Printed: (\S+)"""))?.groupValues?.get(1)
            lf(
                TagFamily.JABLOTRON, "lf jablotron reader", card, printed ?: "Card $card",
                buildList {
                    add("Card ID" to card)
                    printed?.let { add("Printed" to it) }
                    add("Raw Hex" to m.groupValues[2].uppercase())
                },
                clone = jablotronData(m.groupValues[2])?.let { "lf jablotron clone --cn $it" },
                sim = jablotronData(m.groupValues[2])?.let { "lf jablotron sim --cn $it" },
                raw = m.groupValues[2].uppercase()
            )
        },
        LfRule(Regex("""^G-Prox-II - (?:Len: (\d+) FC: (\d+) Card: (\d+)|Unknown len: (\d+)) xor: (\d+), Raw: ([0-9A-Fa-f]+)""")) { m, _ ->
            // the undecoded ("Unknown len") variant has no FC/Card, and `lf gproxii clone/sim` take no
            // raw-bytes option at all (only --xor --fmt --fc --cn) -- nothing useful to offer, so don't
            // report a tag for it and let a later, more specific line in the same output win instead.
            if (m.groupValues[1].isEmpty()) return@LfRule null
            val len = m.groupValues[1]
            val fc = m.groupValues[2]
            val cn = m.groupValues[3]
            val xor = m.groupValues[5]
            val raw = m.groupValues[6].uppercase()
            lf(
                TagFamily.GPROXII, "lf gproxii reader", raw, "FC $fc · CN $cn",
                listOf("Format" to "$len-bit", "Facility Code" to fc, "Card Number" to cn, "XOR" to xor, "Raw Hex" to raw),
                clone = "lf gproxii clone --xor $xor --fmt $len --fc $fc --cn $cn",
                sim = "lf gproxii sim --xor $xor --fmt $len --fc $fc --cn $cn",
                raw = raw
            )
        },
        LfRule(Regex("""^NEDAP \((64b|128b)\) - ID: (\d+) subtype: (\d+) customer code: (\d+) / 0x[0-9A-Fa-f]+(?: Raw: ([0-9A-Fa-f]+))?""")) { m, _ ->
            val (size, id, subtype, customer, rawText) = m.destructured
            val raw = rawText.uppercase().ifEmpty { null }
            val args = "--st $subtype --cc $customer --id ${decimal(id)}" + if (size == "128b") " --long" else ""
            lf(
                TagFamily.NEDAP, "lf nedap reader", "$customer:$id", "ID $id · CC $customer",
                buildList {
                    add("Card ID" to id); add("Customer Code" to customer); add("Subtype" to subtype); add("Length" to size)
                    raw?.let { add("Raw Hex" to it) }
                },
                clone = "lf nedap clone $args",
                sim = "lf nedap sim $args",
                raw = raw
            )
        },
        LfRule(Regex("""^PAC/Stanley - Card: ([^,\s]+), Raw: ([0-9A-Fa-f]{32})""")) { m, _ ->
            val card = m.groupValues[1]
            val raw = m.groupValues[2].uppercase()
            lf(
                // `cardid` (pac_buf_to_cardid) is a decoded ASCII string, not a plain decimal --
                // it cannot feed `--cn <dec>`, so the raw bits are this tag's real identifier.
                TagFamily.PAC, "lf pac reader", raw, "Card $card", listOf("Card ID" to card, "Raw Hex" to raw),
                clone = "lf pac clone --raw $raw",
                sim = "lf pac sim --raw $raw",
                raw = raw
            )
        },
        // known (55-bit) format adds " - Wiegand: <hex> parity ( ok|fail )" before the raw bytes;
        // any other length is "(unsupported format)" -- watchnet_print_result in cmdlfwatchnet.c.
        LfRule(
            Regex("""^WatchNET - len: (\d+)(?: FC: (\d+) CN: (\d+) - Wiegand: [0-9A-Fa-f]+ parity \( \w+ \))?(?: \(unsupported format\))?, Raw: ([0-9A-Fa-f]{24})""")
        ) { m, _ ->
            val (bits, fc, cn, rawText) = m.destructured
            val raw = rawText.uppercase()
            val args = if (fc.isNotEmpty()) "--fc $fc --cn $cn" else "--raw $raw"
            lf(
                TagFamily.WATCHNET, "lf watchnet reader", raw,
                if (fc.isNotEmpty()) "FC $fc · CN $cn" else "Raw $raw",
                buildList {
                    add("Format" to "$bits-bit")
                    if (fc.isNotEmpty()) { add("Facility Code" to fc); add("Card Number" to cn) }
                    add("Raw Hex" to raw)
                },
                clone = "lf watchnet clone $args",
                sim = "lf watchnet sim $args",
                raw = raw
            )
        },
        LfRule(Regex("""^ICT - Type: (.+?), (?:Decoded \((\d+) bits\): ([0-9A-Fa-f]+), )?Raw: ([0-9A-Fa-f]{56})""")) { m, _ ->
            val type = m.groupValues[1]
            val raw = m.groupValues[4].uppercase()
            val decoded = m.groupValues[3].uppercase()
            lf(
                TagFamily.ICT, "lf ict reader", raw, "$type ${decoded.ifEmpty { "" }}".trim(),
                buildList {
                    add("Type" to type)
                    if (decoded.isNotEmpty()) add("Decoded (${m.groupValues[2]} bit)" to decoded)
                    add("Raw Hex" to raw)
                },
                clone = "lf ict clone --raw $raw",
                sim = "lf ict sim --raw $raw",
                raw = raw
            )
        },
        LfRule(Regex("""^IDTECK Tag Found: Card ID (\d+) \( 0x([0-9A-Fa-f]+) \) Raw: ([0-9A-Fa-f]{16})""")) { m, _ ->
            val card = m.groupValues[1]
            val raw = m.groupValues[3].uppercase()
            lf(
                // the decimal Card ID, not the raw bytes, is this tag's stable identifier
                TagFamily.IDTECK, "lf idteck reader", card, "Card $card",
                listOf("Card ID" to card, "Raw Hex" to raw),
                clone = "lf idteck clone --raw $raw",
                sim = "lf idteck sim --raw $raw",
                raw = raw
            )
        },
        LfRule(Regex("""^KERI - Internal ID: (\d+), Raw: ([0-9A-Fa-f]{16})""")) { m, ctx ->
            val id = m.groupValues[1]
            val ms = ctx.next(Regex("""^Descrambled MS - FC: (\d+) Card: (\d+)"""))
            keriTag(
                m.groupValues[2].uppercase(), "Internal ID $id",
                listOfNotNull(
                    "Internal ID" to id,
                    ms?.let { "MS facility code" to it.groupValues[1] },
                    ms?.let { "MS card number" to it.groupValues[2] }
                ),
                args = "-t i --cn $id"
            )
        },
        LfRule(Regex("""^Scrambled MS - FC: (\d+) Card: (\d+), Raw: ([0-9A-Fa-f]{16})""")) { m, _ ->
            val (fc, cn, raw) = m.destructured
            keriTag(raw.uppercase(), "FC $fc · CN $cn", listOf("Facility Code" to fc, "Card Number" to cn), args = "-t m --fc $fc --cn $cn")
        },
        LfRule(Regex("""^KERI NXT - Raw: ([0-9A-Fa-f]{32})""")) { m, _ ->
            val raw = m.groupValues[1].uppercase()
            keriTag(raw, "NXT", listOf("Type" to "NXT"), args = "-t n --raw $raw")
        },
        LfRule(Regex("""^NexWatch raw id : 0x([0-9A-Fa-f]+)""")) { m, ctx -> nexWatchTag(m.groupValues[1], ctx) },
        LfRule(Regex("""^Trovan animal ID ([0-9A-Fa-f]{2})-([0-9A-Fa-f]{4})-([0-9A-Fa-f]{4})""")) { m, _ ->
            val (a, b, c) = m.destructured
            val id = "$a$b$c".uppercase()
            lf(
                TagFamily.TROVAN, "lf trovan reader", id, "ID $a-$b-$c", listOf("Animal ID" to "$a-$b-$c"),
                clone = "lf trovan clone --id $id"
            )
        },
        LfRule(Regex("""^Paxton Net2\.+ (\d+)(?: \( (.+?) \))?""")) { m, _ ->
            val card = m.groupValues[1]
            lf(
                TagFamily.PAXTON, "lf paxton reader", card, "Net2 $card",
                listOfNotNull("Net2 card number" to card, m.groupValues[2].ifEmpty { null }?.let { "Form" to it }),
                clone = "lf paxton clone --id ${decimal(card)}",
                sim = "lf paxton sim --id ${decimal(card)}",
                title = "Paxton Net2",
                cloneTarget = "Hitag2"
            )
        },
        LfRule(Regex("""^Paxton Switch2\. (\d+)(?: \( (.+?) \))?""")) { m, _ ->
            val card = m.groupValues[1]
            lf(
                TagFamily.PAXTON, "lf paxton reader", card, "Switch2 $card",
                listOfNotNull("Switch2 card number" to card, m.groupValues[2].ifEmpty { null }?.let { "Kind" to it }),
                title = "Paxton Switch2"
            )
        },
        LfRule(Regex("""^COTAG - Card number (\d+)\s+\( 0x([0-9A-Fa-f]+) \)""")) { m, _ ->
            val card = m.groupValues[1]
            lf(TagFamily.COTAG, "lf cotag reader", card, "Card $card", listOf("Card Number" to card))
        },
        // lf search only says "EM4x50 ID" and the serial number
        LfRule(Regex("""^Serial: ((?:[0-9A-Fa-f]{2} ){3}[0-9A-Fa-f]{2})$""")) { m, ctx ->
            if (!ctx.any("EM4x50")) return@LfRule null
            val serial = compactHex(m.groupValues[1])
            lf(TagFamily.EM4X50, "lf em 4x50 info", serial, "Serial $serial", listOf("Serial" to serial))
        }
    )

    private fun parseLf(lines: List<String>): DetectedTag? {
        for (index in lines.indices) {
            val line = lines[index].trimStart()
            if (line.isEmpty()) continue
            val context = LfContext(lines, index)
            for (rule in lfRules) {
                val match = rule.line.find(line) ?: continue
                rule.read(match, context)?.let { return it }
            }
        }
        return null
    }

    private fun electraTag(id: String, number: String, raw: String?): DetectedTag = lf(
        TagFamily.ELECTRA, "lf electra reader", id, "ID $id · Electra $number",
        buildList {
            add("EM ID" to id)
            add("Electra number" to number)
            // lf electra clone always writes 1991, the number on original fobs
            if (number != "1991") add("Copy" to "A clone carries Electra number 1991, not $number")
            raw?.let { add("Raw Hex" to it) }
        },
        clone = "lf electra clone --id $id",
        sim = "lf electra sim --id $id",
        raw = raw
    )

    private fun hidTag(raw: String, ctx: LfContext): DetectedTag {
        val formats = ctx.before(Regex("""^\[[A-Za-z0-9_-]{2,16} *] .*"""))
            .map { it.value }
            .filter { it.contains("CN: ") || it.contains("FC: ") || it.contains("parity") }
        val best = formats.firstOrNull { it.contains("parity ( ok )") } ?: formats.firstOrNull()
        val fmt = best?.let { hidNameRe.find(it)?.groupValues?.get(1) }
        fun number(label: String) = best?.let { Regex("""\b$label: (\d+)""").find(it)?.groupValues?.get(1) }
        val fc = number("FC")
        val cn = number("CN")
        val others = formats.mapNotNull { hidNameRe.find(it)?.groupValues?.get(1) }.filter { it != fmt }.distinct()
        return lf(
            TagFamily.HID_PROX, "lf hid reader", raw,
            listOfNotNull(fmt, fc?.let { "FC $it" }, cn?.let { "CN $it" }, raw.takeIf { fmt == null }?.let { "Raw $it" })
                .joinToString(" · "),
            buildList {
                fmt?.let { add("Format" to it) }
                fc?.let { add("Facility Code" to it) }
                cn?.let { add("Card Number" to it) }
                number("Issue")?.let { add("Issue Level" to it) }
                number("OEM")?.let { add("OEM" to it) }
                add("Raw Hex" to raw)
                if (others.isNotEmpty()) add("Also matches" to others.joinToString(", "))
            },
            clone = "lf hid clone -r $raw",
            sim = "lf hid sim -r $raw",
            raw = raw,
            title = if (fmt != null) "HID Prox ($fmt)" else "HID Prox"
        )
    }

    private fun fdxbTag(ctx: LfContext): DetectedTag? {
        fun field(re: String): MatchResult? = ctx.next(Regex(re), window = 24)
        val animal = field("""^Animal code\.+ (\d+) (\d+)""")
        val country = animal?.groupValues?.get(1) ?: field("""^Country code\.+ (\d+)""")?.groupValues?.get(1)
        val national = animal?.groupValues?.get(2)
            ?: field("""^National ID code\.+ (\d+)""")?.groupValues?.get(1)
        if (country == null || national == null) return null
        val animalBit = field("""^Animal bit\.+ (True|False)""")?.groupValues?.get(1) == "True"
        val dataBlock = field("""^Data block flag\.+ (True|False)""")?.groupValues?.get(1) == "True"
        val trailer = field("""^Trailer\.+ 0x([0-9A-Fa-f]{6})""")?.groupValues?.get(1)?.uppercase()
        val temperature = field("""^temperature\.+ (.+)""")?.groupValues?.get(1)

        val args = buildString {
            append("--country ${decimal(country)} --national ${decimal(national)}")
            if (animalBit) append(" --animal")
            if (trailer != null && (dataBlock || trailer != "000000")) {
                append(" --extended $trailer")
                if (!dataBlock) append(" --no-datablock")
            }
        }
        return lf(
            TagFamily.FDXB, "lf fdxb reader", "$country-$national", "Country $country · ID ${decimal(national)}",
            buildList {
                add("Country Code" to country)
                add("National ID" to national)
                add("Animal bit" to if (animalBit) "Yes" else "No")
                temperature?.let { add("Temperature" to it) }
            },
            clone = "lf fdxb clone $args",
            sim = "lf fdxb sim $args",
            title = "FDX-B (134.2 kHz)",
            frequency = TagFrequency.LF_134
        )
    }

    // `lf keri clone/sim` need `-t <m|i|n>` plus that type's own flags -- a bare `--raw` fits none
    // of the three usage examples, so each call site below passes its own type-specific args.
    private fun keriTag(raw: String, badge: String, fields: List<Pair<String, String>>, args: String): DetectedTag = lf(
        TagFamily.KERI, "lf keri reader", raw, badge, fields + ("Raw Hex" to raw),
        clone = "lf keri clone $args",
        sim = "lf keri sim $args",
        raw = raw
    )

    private fun nexWatchTag(rawId: String, ctx: LfContext): DetectedTag {
        fun field(re: String) = ctx.next(Regex(re), window = 8)?.groupValues?.get(1)
        val raw = field("""^Raw : ([0-9A-Fa-f]{24})""")?.uppercase()
        val number = field("""^88bit id : (\d+)""")
        val kind = field("""^fingerprint : (.+)""")
        return lf(
            TagFamily.NEXWATCH, "lf nexwatch reader", raw ?: rawId.uppercase(),
            listOfNotNull(kind, number?.let { "ID $it" }).joinToString(" · ").ifEmpty { "Raw $rawId" },
            listOfNotNull(
                number?.let { "88-bit ID" to it },
                kind?.let { "Fingerprint" to it },
                field("""^mode : (\w+)""")?.let { "Mode" to it },
                raw?.let { "Raw Hex" to it }
            ),
            clone = raw?.let { "lf nexwatch clone -r $it" },
            sim = raw?.let { "lf nexwatch sim -r $it" },
            raw = raw
        )
    }

    // ---------------------------------------------------------------- T55xx and chip types

    private val t55xxChipRe = Regex("""Chip\s+type\s*[.:]+\s*(Q5/T5555|T55x7|T5555|Q5)""", RegexOption.IGNORE_CASE)
    // cmdlfem4x05.c CmdEM4x05Info: PrintAndLogEx(SUCCESS, "Chip type..... %s", em_get_card_str(...)).
    private val em4x05ChipRe = Regex("""Chip\s+type\s*[.:]+\s*(EM4305|EM4469|EM4205|EM4369)""", RegexOption.IGNORE_CASE)
    private val em4x05SerialRe = Regex("""Serialno\s*[.:]+\s*([0-9A-Fa-f]{8})""", RegexOption.IGNORE_CASE)
    private val t55xxModRe = Regex("""Modulation\s*[.:]+\s*([A-Za-z0-9/_ -]+)""", RegexOption.IGNORE_CASE)
    private val t55xxRateRe = Regex("""Bit\s+rate\s*[.:]+\s*([^\n]+)""", RegexOption.IGNORE_CASE)
    private val t55xxBlock0Re = Regex("""Block0\s*[.:]+\s*([0-9A-Fa-f]{8})""", RegexOption.IGNORE_CASE)
    private val t55xxPwdRe = Regex("""Password\s+(?:set|mode)\s*[.:]+\s*(Yes|No)""", RegexOption.IGNORE_CASE)
    // cmdlft55xx.c spaces this differently from command to command: "found valid password [ 51243648 ]",
    // "found valid password : [ ... ]" and "found valid password: [ ... ]"
    private val t55xxFoundPwdRe =
        Regex("""found\s+valid\s+password\s*:?\s*\[\s*([0-9A-Fa-f]{8})\s*]""", RegexOption.IGNORE_CASE)
    // `lf t55xx detect` when no downlink mode and modulation combination reads the tag, which is what
    // a password protected T5577 looks like until it is unlocked
    private val t55xxUndetectedRe =
        Regex("""Could\s+not\s+detect\s+modulation\s+automatically""", RegexOption.IGNORE_CASE)
    // every simple LF credential family (AVID, DESTRON, ELECTRA, GALLAGHER, GPROXII, ICT, IDTECK,
    // JABLOTRON, KERI, MOTOROLA, NEDAP, NEXWATCH, NORALSY, PAC, PAXTON, PRESCO, SECURAKEY, VISA2000,
    // WATCHNET, TROVAN) already has a regex and a reader command above, built through the `lf(...)`
    // helper — no separate table needed here.

    /** The password `lf t55xx chk` or `bruteforce` printed, 8 hex digits. */
    fun extractT55xxPassword(clean: String): String? =
        t55xxFoundPwdRe.find(clean)?.groupValues?.get(1)?.uppercase()

    // `lf t55xx detect` read nothing. A password protected T5577 looks like that, and so do an empty
    // antenna and other tags: offer the password check and claim nothing about the tag.
    private fun unreadT55xx(text: String): DetectedTag? {
        if (!t55xxUndetectedRe.containsMatchIn(text)) return null
        val password = extractT55xxPassword(text)
        return DetectedTag(
            family = TagFamily.T55XX,
            frequency = TagFrequency.LF_125,
            title = "T55xx Not Read",
            summaryBadge = "No answer: no tag, not a T5577, or password locked",
            uidOrId = T55XX_UNREAD,
            fields = listOfNotNull(
                "Status" to "No modulation found: password locked, out of place, or not a T55xx",
                password?.let { "Found Password" to it }
            ),
            passwordLocked = true,
            t55xxPassword = password,
            readCommand = "lf t55xx detect",
            infoCommand = "lf t55xx detect"
        )
    }

    // The bare EM4305/4469/4205/4369 chip, from `lf em 4x05 info` -- distinct from a T55xx chip
    // (the two regexes' value sets are disjoint, so there is no ambiguity between them).
    private fun parseEm4x05(text: String): DetectedTag? {
        val chip = em4x05ChipRe.find(text)?.groupValues?.get(1)?.uppercase() ?: return null
        val serial = em4x05SerialRe.find(text)?.groupValues?.getOrNull(1)?.uppercase()
        return lf(
            TagFamily.EM4X05, "lf em 4x05 info", serial ?: chip,
            serial?.let { "Serial $it" } ?: "Blank / no serial reported",
            listOfNotNull("Chip" to chip, serial?.let { "Serial" to it }),
            title = "$chip Chip"
        )
    }

    private val em4x70IdRe = Regex("""^Tag ID:\s+((?:[0-9A-Fa-f]{2} ?){4})""")

    /** `lf em 4x70 info`: a table ending in "Tag ID:    AA BB CC DD" and the lock bits (cmdlfem4x70.c). */
    private fun parseEm4x70(text: String, lines: List<String>): DetectedTag? {
        if ("Lockbit 0:" !in text) return null
        val id = lines.firstNotNullOfOrNull { em4x70IdRe.find(it.trimStart()) }?.groupValues?.get(1) ?: return null
        return chipTag("EM4x70", compactHex(id))
    }

    // cmdhflegic.c prints the three on one line
    private val legicInfoRe =
        Regex("""MCD:\s*([0-9A-Fa-f]{2})\s+MSN:\s*((?:[0-9A-Fa-f]{2} ){2}[0-9A-Fa-f]{2})\s+MCC:""")

    private fun parseLegicInfo(words: List<String>, text: String): DetectedTag? {
        if (words.take(3) != listOf("hf", "legic", "info")) return null
        val match = legicInfoRe.find(dev.proxmark.pocket.terminal.AnsiParser.stripAnsi(text)) ?: return null
        val (mcd, msn) = match.destructured
        val id = compactHex(mcd + msn)
        return hf(
            TagFamily.LEGIC, id, "UID ${spacedHex(id)}", listOf("MCD" to mcd, "MSN" to msn),
            reader = "hf legic reader", info = "hf legic info"
        )
    }

    private fun parseT55xx(text: String, lines: List<String>): DetectedTag? {
        val chip = t55xxChipRe.find(text)?.groupValues?.get(1) ?: return unreadT55xx(text)
        val password = extractT55xxPassword(text)
        val mod = t55xxModRe.find(text)?.groupValues?.get(1)?.trim() ?: "Unknown"
        val rate = t55xxRateRe.find(text)?.groupValues?.get(1)?.trim() ?: "Unknown"
        val block0 = t55xxBlock0Re.find(text)?.groupValues?.get(1)?.uppercase()
        val locked = t55xxPwdRe.find(text)?.groupValues?.get(1).equals("Yes", ignoreCase = true)
        return DetectedTag(
            family = TagFamily.T55XX,
            frequency = TagFrequency.LF_125,
            title = "$chip Rewritable Blank",
            summaryBadge = if (locked) "Password Locked · $mod" else "Writable · $mod",
            uidOrId = chip,
            fields = listOfNotNull(
                "Chip" to chip,
                "Modulation" to mod,
                "Bit Rate" to rate,
                block0?.let { "Block 0" to it },
                "Password" to if (locked) "Enabled (locked)" else "None",
                password?.let { "Found Password" to it }
            ),
            passwordLocked = locked,
            t55xxPassword = password,
            readCommand = "lf t55xx detect",
            infoCommand = "lf t55xx info",
            chipset = parseChipset(lines)?.first
        )
    }

    /** `lf search` names the chip it can talk to: "Chipset... X", with a UID line for Hitag. */
    private fun parseChipset(lines: List<String>): Pair<String, String?>? {
        val index = lines.indexOfFirst { it.trimStart().startsWith("Chipset... ") }
        if (index < 0) return null
        val name = lines[index].trimStart().removePrefix("Chipset... ").trim()
        val uid = lines.asSequence().drop(index + 1).take(4)
            .firstNotNullOfOrNull { Regex("""^UID\.+ ([0-9A-Fa-f]{8})""").find(it.trimStart()) }
            ?.groupValues?.get(1)?.uppercase()
        return name to uid
    }

    private fun chipTag(name: String, uid: String?): DetectedTag? {
        val (family, reader) = when {
            name.startsWith("T55") -> TagFamily.T55XX to "lf t55xx detect"
            name.startsWith("EM4x05") -> TagFamily.EM4X05 to "lf em 4x05 info"
            name.startsWith("EM4x50") -> TagFamily.EM4X50 to "lf em 4x50 info"
            name.startsWith("EM4x70") -> TagFamily.EM4X70 to "lf em 4x70 info"
            name.startsWith("Hitag", ignoreCase = true) -> TagFamily.HITAG to "lf hitag info"
            else -> return null
        }
        return DetectedTag(
            family = family,
            frequency = TagFrequency.LF_125,
            title = "$name chip",
            summaryBadge = uid?.let { "UID $it" } ?: "No ID read",
            uidOrId = uid ?: name,
            fields = listOfNotNull("Chip" to name, uid?.let { "UID" to it }),
            readCommand = reader,
            infoCommand = reader,
            chipset = name
        )
    }

    private val hitagUidRe = Regex("""^UID\.{2,} ((?:[0-9A-Fa-f]{2}){4,6})$""")

    /** `lf hitag reader` and `info`, and the same of the S, µ, PRO, AES and HITAG3 commands. */
    private fun hitagTag(words: List<String>, lines: List<String>): DetectedTag? {
        // the client takes abbreviations: `lf hit reader`
        if (words.getOrNull(1)?.startsWith("hit") != true) return null
        val uid = lines.firstNotNullOfOrNull { hitagUidRe.find(it.trimStart()) }?.groupValues?.get(1)?.uppercase()
            ?: return null
        val variant = words.getOrNull(2)?.takeIf { it in setOf("hts", "htu", "htpro", "htaes", "ht3") }
        val name = when (variant) {
            "hts" -> "Hitag S"
            "htu" -> "Hitag µ"
            "htpro" -> "Hitag PRO"
            "htaes" -> "HITAG AES"
            "ht3" -> "HITAG3"
            else -> "Hitag 2"
        }
        val reader = if (variant == null) "lf hitag info" else "lf hitag $variant reader"
        return chipTag(name, uid)?.copy(readCommand = reader, infoCommand = reader)
    }

    // ---------------------------------------------------------------- HF

    // these readers print a UID and nothing that says what kind of tag it is
    private fun namedByReader(words: List<String>, lines: List<String>): DetectedTag? {
        if (words.firstOrNull() != "hf") return null
        val kind = words.getOrNull(1)
        if (kind !in setOf("xerox", "lto", "cryptorf")) return null
        val text = HfText(lines)
        val uid = text.uid() ?: return null
        val compact = compactHex(uid)
        if (kind == "cryptorf") return iso14b(text, compact, "UID")
        return hf(
            if (kind == "lto") TagFamily.LTO else TagFamily.XEROX, compact, "UID ${spacedHex(uid)}",
            listOf("UID" to spacedHex(uid)), reader = "hf $kind reader", info = "hf $kind info"
        )
    }

    private const val HEX_ID = """((?:[0-9A-Fa-f]{2}[ :]){2,9}[0-9A-Fa-f]{2}|[0-9A-Fa-f]{8,20})"""
    private val uidRe = Regex("""^UID\s*(?::|\.{2,})\s*$HEX_ID""")
    private val pupiRe = Regex("""^PUPI\s*(?::|\.{2,})\s*((?:[0-9A-Fa-f]{2} ?){4})""")
    private val atqaRe = Regex("""^ATQA\s*:\s*([0-9A-Fa-f]{2} ?[0-9A-Fa-f]{2})""")
    private val sakRe = Regex("""^SAK\s*:\s*([0-9A-Fa-f]{2})""")
    private val csnRe = Regex("""^(?:iCLASS / Picopass )?CSN\s*(?::|\.{2,})\s*((?:[0-9A-Fa-f]{2} ?){8})(?![0-9A-Fa-f])""")
    private val idmRe = Regex("""^IDm\s*(?::|\.{2,})\s*((?:[0-9A-Fa-f]{2} ?){8})(?![0-9A-Fa-f])""")
    private val validRe = Regex("""^Valid .+ found""")

    private class HfText(val lines: List<String>) {
        private val body = lines.map { it.trimStart() }
        val all: String = body.joinToString("\n")

        fun find(re: Regex): MatchResult? = body.firstNotNullOfOrNull { re.find(it) }
        fun has(pattern: String): Boolean = Regex(pattern).containsMatchIn(all)
        fun lineMatches(pattern: String): Boolean = find(Regex(pattern)) != null
        fun value(pattern: String): String? = find(Regex(pattern))?.groupValues?.get(1)?.trim()
        fun uid(): String? = find(uidRe)?.groupValues?.get(1)

        /** The lines `hf search` printed for the hit that matches [marker], or everything. */
        fun section(marker: String): HfText {
            val re = Regex(marker)
            val end = body.indexOfFirst { validRe.containsMatchIn(it) && re.containsMatchIn(it) }
            if (end < 0) return this
            val start = (end - 1 downTo 0).firstOrNull { validRe.containsMatchIn(body[it]) }?.plus(1) ?: 0
            return HfText(lines.subList(start, end + 1))
        }
    }

    private fun hf(
        family: TagFamily,
        id: String,
        badge: String,
        fields: List<Pair<String, String>>,
        reader: String,
        info: String = reader,
        title: String = family.label
    ) = DetectedTag(
        family = family,
        frequency = TagFrequency.HF_13_56,
        title = title,
        summaryBadge = badge,
        uidOrId = id,
        fields = fields,
        readCommand = reader,
        infoCommand = info
    )

    private fun parseHf(lines: List<String>): DetectedTag? {
        val text = HfText(lines)
        return parseIclass(text)
            ?: parseFelica(text)
            ?: parseSpecialHf(text)
            ?: parseByUid(text)
    }

    private fun parseIclass(text: HfText): DetectedTag? {
        val csn = text.find(csnRe)?.groupValues?.get(1) ?: return null
        val compact = compactHex(csn)
        // only `hf iclass info` says which kind it is
        val credential = Regex("""\biCLASS (legacy|SE)\b""", RegexOption.IGNORE_CASE).find(text.all)
            ?.groupValues?.get(1)?.lowercase()
        val (title, mode) = when (credential) {
            "legacy" -> "HID iCLASS Legacy" to "Legacy"
            "se" -> "HID iCLASS SE" to "SE"
            else -> "HID iCLASS / PicoPass" to "Unknown until hf iclass info"
        }
        return hf(
            TagFamily.ICLASS, compact, "CSN ${spacedHex(csn)}",
            listOfNotNull(
                "CSN" to spacedHex(csn),
                "Mode" to mode,
                text.value("""^Card type\.+ (.+)""")?.let { "Card type" to it }
            ),
            reader = "hf iclass reader", info = "hf iclass info", title = title
        )
    }

    private fun parseFelica(text: HfText): DetectedTag? {
        val idm = text.find(idmRe)?.groupValues?.get(1)
        val seac = text.has("FeliCa SEAC")
        if (idm == null && !seac) return null
        val compact = idm?.let { compactHex(it) } ?: "SEAC"
        val spaced = idm?.let { spacedHex(it) }
        return hf(
            TagFamily.FELICA, compact, spaced?.let { "IDm $it" } ?: "SEAC",
            listOfNotNull(spaced?.let { "IDm" to it }, "SEAC".takeIf { seac }?.let { "Type" to "FeliCa SEAC" }),
            reader = "hf felica reader", info = "hf felica info", title = "FeliCa (ISO 18092)"
        )
    }

    // families with their own output, checked before ISO 14443
    private fun parseSpecialHf(text: HfText): DetectedTag? {
        if (text.has("""Topaz tag found|`hf topaz""") || text.lineMatches("""^ATQA: 0C 00""")) {
            val section = text.section("Topaz")
            val uid = section.uid() ?: return null
            return hf(
                TagFamily.TOPAZ, compactHex(uid), "UID ${spacedHex(uid)}", listOf("UID" to spacedHex(uid)),
                reader = "hf topaz reader", info = "hf topaz info"
            )
        }
        if (text.has("""LTO-CM|LTO Cartridge""")) {
            val uid = text.section("LTO").uid() ?: return null
            return hf(
                TagFamily.LTO, compactHex(uid), "UID ${spacedHex(uid)}", listOf("UID" to spacedHex(uid)),
                reader = "hf lto reader", info = "hf lto info"
            )
        }
        if (text.has("""Thinfilm tag found|Decoded NFC URL""")) {
            val section = text.section("Thinfilm")
            val url = section.value("""^Decoded NFC URL : (.+)""")
            val data = section.value("""^Raw data : ([0-9A-Fa-f ]+)""")?.let { compactHex(it) }
            val maker = section.value("""^Manufacturer : (.+)""")
            val id = data ?: url ?: maker ?: return null
            return hf(
                TagFamily.THINFILM, id, url ?: maker ?: id,
                listOfNotNull(maker?.let { "Manufacturer" to it }, url?.let { "URL" to it }, data?.let { "Data" to it }),
                reader = "hf thinfilm info"
            )
        }
        if (text.has("LEGIC Prime") || (text.lineMatches("""^MCD: """) && text.lineMatches("""^MSN: """))) {
            val section = text.section("LEGIC")
            val mcd = section.value("""^MCD: ([0-9A-Fa-f]{2})""")
            val msn = section.value("""^MSN: ((?:[0-9A-Fa-f]{2} ?){3})""")
            val id = compactHex(mcd.orEmpty() + msn.orEmpty()).ifEmpty { return null }
            return hf(
                TagFamily.LEGIC, id, "UID ${spacedHex(id)}",
                listOfNotNull(
                    "MCD" to mcd.orEmpty(),
                    "MSN" to msn.orEmpty(),
                    section.value("""^TYPE: (.+)""")?.let { "Type" to it }
                ),
                reader = "hf legic reader", info = "hf legic info"
            )
        }
        if (text.has("TEXKOM tag found") || text.lineMatches("""^TYPE\.+ (?:TK13|TK17|MMBIT)""")) {
            val section = text.section("TEXKOM")
            val uid = section.uid() ?: return null
            return hf(
                TagFamily.TEXKOM, compactHex(uid), "UID ${spacedHex(uid)}",
                listOfNotNull("UID" to spacedHex(uid), section.value("""^TYPE\.+ (.+)""")?.let { "Type" to it }),
                reader = "hf texkom reader"
            )
        }
        if (text.has("Fuji/Xerox")) {
            val uid = text.section("Xerox").uid() ?: return null
            return hf(
                TagFamily.XEROX, compactHex(uid), "UID ${spacedHex(uid)}", listOf("UID" to spacedHex(uid)),
                reader = "hf xerox reader", info = "hf xerox info"
            )
        }
        return null
    }

    private fun parseByUid(text: HfText): DetectedTag? {
        val atqa = text.find(atqaRe)?.groupValues?.get(1)?.uppercase()
        val sak = text.find(sakRe)?.groupValues?.get(1)?.uppercase()
        val noAnticollision = atqa == null && sak == null

        if (noAnticollision) {
            text.find(pupiRe)?.groupValues?.get(1)?.let { pupi ->
                return iso14b(text, compactHex(pupi), "PUPI")
            }
        }
        val uid = text.uid() ?: return null
        val compact = compactHex(uid)

        if (noAnticollision) {
            if (text.has("""ISO 14443-B""") || text.lineMatches("""^(?:ATQB|CHIPID)\s*[.:]""")) {
                return iso14b(text, compact, "UID")
            }
            if (text.has("""ISO ?15693""") || text.lineMatches("""^TYPE MATCH """) ||
                (compact.length == 16 && compact.startsWith("E0"))
            ) {
                return hf(
                    TagFamily.ISO15693, compact, "UID ${spacedHex(uid)}",
                    listOfNotNull("UID" to spacedHex(uid), text.value("""^TYPE MATCH (.+)""")?.let { "Type" to it }),
                    reader = "hf 15 reader", info = "hf 15 info", title = "ISO 15693 (NFC-V)"
                )
            }
            if (text.has("FeliCa")) {
                return hf(
                    TagFamily.FELICA, compact, "IDm ${spacedHex(uid)}", listOf("IDm" to spacedHex(uid)),
                    reader = "hf felica reader", info = "hf felica info", title = "FeliCa (ISO 18092)"
                )
            }
        }
        return iso14a(text, uid, atqa, sak)
    }

    private fun iso14b(text: HfText, id: String, label: String): DetectedTag {
        val shortRange = text.lineMatches("""^(?:Chip:|CHIPID)""") && id.length == 16
        return hf(
            TagFamily.ISO14443B, id, "$label ${spacedHex(id)}",
            listOfNotNull(
                label to spacedHex(id),
                text.value("""^ATQB\s*[.:]+\s*(.+)""")?.let { "ATQB" to it },
                text.value("""^Chip: (.+)""")?.let { "Chip" to it }
            ),
            reader = "hf 14b reader", info = "hf 14b info",
            title = if (shortRange) "ISO 14443-B (ST25TB / SRx)" else "ISO 14443-B"
        )
    }

    // `hf 14a info` lists what SAK and ATQA allow under this header
    private fun possibleTypes(lines: List<String>): List<String> {
        val header = lines.indexOfFirst { it.trim() == "Possible types:" }
        if (header < 0) return emptyList()
        return lines.drop(header + 1)
            .takeWhile { it.startsWith("   ") && it.isNotBlank() }
            .map { it.trim() }
    }

    private val applicationHints = listOf(
        "emv" to "EMV",
        "hf seos" to "SEOS",
        "hf fido" to "FIDO",
        "hf emrtd" to "eMRTD",
        "hf calypso" to "Calypso",
        "hf tesla" to "Tesla",
        "hf cipurse" to "CIPURSE",
        "hf aliro" to "Aliro",
        "hf vas" to "Apple Wallet",
        "hf gst" to "Google Wallet",
        "nfc type4a" to "NDEF Type 4",
        "hf gp" to "GlobalPlatform",
        "hf ksx6924" to "KS X 6924"
    )

    private val classicSaks = setOf("08", "18", "09", "19", "88", "28", "38")

    private fun iso14a(text: HfText, uid: String, atqa: String?, sak: String?): DetectedTag {
        val spaced = spacedHex(uid)
        val compact = compactHex(uid)
        val types = possibleTypes(text.lines)
        val mfuType = text.value("""^TYPE: (.+)""")
        val hints = text.lines.filter { it.contains("Hint:") }
            .flatMap { line -> Regex("""`([^`]+)`""").findAll(line).map { it.groupValues[1].trim() }.toList() }
        // without a type list (phone scans, `hf mf info`) the whole text is the evidence
        val evidence = (types + listOfNotNull(mfuType)).joinToString("\n").ifEmpty { text.all }
        fun says(pattern: String) = Regex(pattern, RegexOption.IGNORE_CASE).containsMatchIn(evidence)
        fun hinted(command: String) = hints.any { it == command || it.startsWith("$command ") }

        val apps = applicationHints.filter { (command, _) -> hinted(command) }.map { it.second }.distinct()
        val plus = says("MIFARE Plus")
        val plusSl1 = plus && says("in SL1")
        val classicType = says("MIFARE Classic|MIFARE Mini")

        val family = when {
            hinted("hf ictel") || text.has("NTT IC Telephone") -> TagFamily.ICTEL
            says("NTAG ?424") || hinted("hf ntag424") -> TagFamily.NTAG424
            hinted("emv") && !hinted("hf mfdes") && !classicType -> TagFamily.EMV
            says("DESFire") || hinted("hf mfdes") -> TagFamily.DESFIRE
            hinted("hf seos") -> TagFamily.SEOS
            plus && !plusSl1 && !classicType && says("SL0|SL2|SL3") -> TagFamily.MIFARE_PLUS
            hinted("hf st25ta") || says("ST25TA") -> TagFamily.ST25TA
            classicType || plusSl1 || hinted("hf mf") -> TagFamily.MIFARE_CLASSIC
            says("NTAG|Ultralight") || hinted("hf mfu") || sak == "00" -> TagFamily.NTAG_ULTRALIGHT
            plus || hinted("hf mfp") -> TagFamily.MIFARE_PLUS
            sak in classicSaks -> TagFamily.MIFARE_CLASSIC
            else -> TagFamily.ISO14443A_OTHER
        }

        val magicLines = text.lines.mapNotNull {
            Regex("""^Magic capabilities\.\.\.\s+(.+)""").find(it.trimStart())?.groupValues?.get(1)?.trim()
        }
        val magic = when {
            magicLines.any { it.startsWith("Gen 1") } -> MagicCardType.GEN1A
            magicLines.any { it.startsWith("Gen 4 GTU") } -> MagicCardType.GEN4
            magicLines.any { it.startsWith("Gen 4 GDM") } -> MagicCardType.GDM
            magicLines.any { it.startsWith("Gen 3") } -> MagicCardType.GEN3
            magicLines.any { it.startsWith("Gen 2") } -> MagicCardType.GEN2_CUID
            else -> null
        }
        val prng = when {
            text.lineMatches("""^Static enc nonce\.+ yes""") || text.lineMatches("""^Card PRNG \.+ STATIC ENCRYPTED""") ->
                "Static encrypted"
            text.lineMatches("""^Static nonce\.+ yes""") || text.lineMatches("""^Card PRNG \.+ STATIC$""") -> "Static"
            else -> text.value("""^(?:Card PRNG \.+|Prng\.+) (weak|hard)$""")?.replaceFirstChar { it.uppercase() }
        }

        val fields = buildList {
            add("UID" to spaced)
            atqa?.let { add("ATQA" to spacedHex(it)) }
            sak?.let { add("SAK" to it) }
            (types.ifEmpty { listOfNotNull(mfuType) }).takeIf { it.isNotEmpty() }
                ?.let { add("Type" to it.joinToString(", ")) }
            if (plusSl1) add("Security level" to "SL1 (MIFARE Classic compatible)")
            prng?.let { add("PRNG" to it) }
            if (magicLines.isNotEmpty()) add("Magic" to magicLines.joinToString(", "))
            if (apps.isNotEmpty()) add("Applications" to apps.joinToString(", "))
        }

        val (sizeName, sizeFlag) = when {
            sak == "18" || sak == "38" || says("""\b4K\b""") -> "4K" to "--4k"
            sak == "19" || says("""\b2K\b""") -> "2K" to "--2k"
            sak == "09" || says("""\bMini\b""") -> "Mini" to "--mini"
            else -> "1K" to "--1k"
        }

        fun named(pattern: String) = Regex(pattern, RegexOption.IGNORE_CASE).find(evidence)?.value?.trim()
        val title = when (family) {
            TagFamily.MIFARE_CLASSIC ->
                if (plusSl1) "MIFARE Plus SL1 (Classic $sizeName)" else "MIFARE Classic $sizeName"
            TagFamily.NTAG_ULTRALIGHT ->
                named("""NTAG ?\d+\w*|MIFARE Ultralight(?: (?:EV1|C|AES))?""") ?: "NTAG / Ultralight"
            TagFamily.DESFIRE -> named("""MIFARE DESFire(?: (?:EV\d|Light))?""") ?: "MIFARE DESFire"
            TagFamily.MIFARE_PLUS -> named("""MIFARE Plus[^\n]*""") ?: "MIFARE Plus"
            TagFamily.ISO14443A_OTHER ->
                apps.firstOrNull()?.let { "ISO 14443-A ($it)" } ?: "ISO 14443-A Tag"
            else -> family.label
        }

        val (reader, info) = when (family) {
            TagFamily.MIFARE_CLASSIC -> "hf mf info" to "hf mf info"
            TagFamily.NTAG_ULTRALIGHT -> "hf mfu info" to "hf mfu info"
            TagFamily.DESFIRE -> "hf 14a reader" to "hf mfdes info"
            TagFamily.MIFARE_PLUS -> "hf 14a reader" to "hf mfp info"
            TagFamily.EMV -> "hf 14a reader" to "emv reader"
            TagFamily.SEOS -> "hf 14a reader" to "hf seos info"
            TagFamily.NTAG424 -> "hf 14a reader" to "hf ntag424 info"
            TagFamily.ST25TA -> "hf 14a reader" to "hf st25ta info"
            TagFamily.ICTEL -> "hf 14a reader" to "hf ictel info"
            else -> "hf 14a reader" to "hf 14a info"
        }

        val badge = listOfNotNull(
            "UID $spaced",
            prng?.let { "$it PRNG" }?.takeIf { family == TagFamily.MIFARE_CLASSIC },
            magic?.label
        ).joinToString(" · ")

        return DetectedTag(
            family = family,
            frequency = TagFrequency.HF_13_56,
            title = title,
            summaryBadge = badge,
            uidOrId = compact,
            fields = fields,
            mifareSizeFlag = sizeFlag.takeIf { family == TagFamily.MIFARE_CLASSIC },
            prngStrength = prng,
            magicType = magic,
            readCommand = reader,
            infoCommand = info,
            applications = apps
        )
    }

    // ---------------------------------------------------------------- writes, capabilities, files

    private val writeCommands = listOf(
        "hf mf cload", "hf mf restore", "hf mf csetuid", "hf mf csetblk", "hf mf wrbl", "hf mf wrsc",
        "hf mf gload", "hf mf gsetblk", "hf mf gen3uid", "hf mf gen3blk", "hf mf gdmsetblk", "hf mf wipe",
        "hf mf cwipe", "hf mfu restore", "hf mfu wrbl", "hf mfu setuid", "hf mfu wipe",
        "hf 15 restore", "hf legic restore", "hf 15 wrbl", "hf 15 csetuid", "hf iclass restore", "hf iclass wrbl",
        "lf t55xx wipe", "lf t55xx write", "lf t55xx restore",
        "lf em 4x05 write", "lf em 4x05 restore", "lf em 4x05 wipe", "lf em 4x50 wrbl",
        "lf hitag wrbl"
    )

    fun isWriteCommand(lowerCmd: String): Boolean =
        writeCommands.any { lowerCmd == it || lowerCmd.startsWith("$it ") } ||
            (lowerCmd.startsWith("lf ") && lowerCmd.split(' ').contains("clone"))

    // more that write, looked for only to catch them typed short
    private val otherWrites = listOf(
        "hf mf encodehid", "hf mf gchpwd", "hf mf gdmload", "hf mf gdmsetcfg", "hf mf gdmsethidblk",
        "hf mf gdmsetsig", "hf mf gdmsetuid", "hf mf gdmwipe", "hf mf gen3freeze", "hf mf madwrite",
        "hf mf ndefformat", "hf mf ndefwrite", "hf mf personalize", "hf mf setmod", "hf mf value",
        "hf mfu countertear", "hf mfu incr", "hf mfu ndefformat", "hf mfu ndefwrite", "hf mfu otptear",
        "hf mfu setkey", "hf mfu tamper", "nfc mf cformat", "nfc mf cwrite", "nfc type2 format", "nfc type2 write",
        "nfc type4a format", "nfc type4a write"
    )

    /** Whether [lowerCmd] may be a write typed short: the client takes any unambiguous start of a word. */
    fun mayBeShortWrite(lowerCmd: String): Boolean {
        val words = lowerCmd.split(' ').filter { it.isNotEmpty() }
        // `mad` reads: the client takes a whole name before the start of `madwrite`
        if (words.take(3) == listOf("hf", "mf", "mad")) return false
        return (writeCommands + otherWrites).any { command ->
            val named = command.split(' ')
            words.size >= named.size && named.indices.all { named[it].startsWith(words[it]) }
        }
    }

    // the client's own failure words, e.g. "Can't set magic card block" and "Write ( fail )"
    private val writeErrorRe = Regex(
        """\b(?:fail|failed|failure|error|cannot|can't|couldn't|could not|unable|abort|aborted|""" +
            """timeout|time out|timed out|no tag|not found|incomplete)\b""",
        RegexOption.IGNORE_CASE
    )

    // the client leaves blocks out and goes on: read-only sectors without --force, a short dump, no answer
    private val incompleteWriteRe = Regex(
        """skipping,\s+use|ends\s+before\s+block|time\s+out|all\s+zero\s+config\s+block|""" +
            // `hf mfu restore` leaving parts of the dump out; its "Config pages .. not restored" is normal
            """dump\s+is\s+bigger\s+than\s+the\s+tag|special\s+blocks\s+not\s+restored|""" +
            """uid\s+and\s+lock\s+bytes\s+not\s+restored""",
        RegexOption.IGNORE_CASE
    )
    // `hf mf restore` status table. Key B is tried first, so the last line of a block is its result.
    // a match starts at the first digit of a number only, or a long run of digits takes seconds
    private val restoreStatusRe = Regex("""(?<!\d)(\d++)\s*\|[^|\n]*\|\s*\(\s*(ok|fail)\s*\)""")

    fun hasWriteError(clean: String, lowerCmd: String = ""): Boolean {
        val said = clean.lines().filterNot { it.contains("Hint:") }
        if (said.any { incompleteWriteRe.containsMatchIn(it) }) return true
        if (!lowerCmd.startsWith("hf mf restore")) return said.any { writeErrorRe.containsMatchIn(it) }
        val blocks = restoreStatusRe.findAll(clean).associate { it.groupValues[1] to it.groupValues[2] }
        return blocks.isEmpty() || "fail" in blocks.values
    }

    // `hw version` of RDV4 builds
    private val extFlashRe = Regex(
        """External\s+flash(?:\s+memory)?\s*[.:]+\s*(present|detected|absent|not\s+present)""",
        RegexOption.IGNORE_CASE
    )
    private val smartcardRe = Regex(
        """Smartcard(?:\s+reader|\s+module)?\s*[.:]+\s*(present|detected|absent|not\s+present)""",
        RegexOption.IGNORE_CASE
    )

    // `hw status` prints a section per part, from the firmware
    private fun statusSection(lines: List<String>, header: String, result: Regex): String? {
        val index = lines.indexOfFirst { it.trimStart().startsWith(header, ignoreCase = true) }
        if (index < 0) return null
        return lines.asSequence().drop(index + 1).take(4)
            .firstNotNullOfOrNull { result.find(it) }?.groupValues?.get(1)
    }


    fun parseCapabilities(current: DeviceCapabilities, lowerCmd: String, clean: String): DeviceCapabilities? {
        if (!lowerCmd.startsWith("hw status") && !lowerCmd.startsWith("hw version") && !lowerCmd.startsWith("pm5 bwm")) {
            return null
        }
        val lines = logLines(clean)
        val flashState = extFlashRe.find(clean)?.groupValues?.get(1)?.lowercase()
            ?: statusSection(lines, "Flash memory", Regex("""Init\.+\s*(ok|failed)""", RegexOption.IGNORE_CASE))?.lowercase()
        // "v3.11 ( ok )", "v3.11 ( Outdated )", "v3.11" (PM5) or "( fail )" when there is no module
        val smartState = smartcardRe.find(clean)?.groupValues?.get(1)?.lowercase()
            ?: statusSection(lines, "Smart card module", Regex("""version\.+\s*(.+)"""))
                ?.let { if ("fail" in it.lowercase()) "fail" else "ok" }

        val hasFlash = when (flashState) {
            "present", "detected", "ok" -> true
            "absent", "not present", "failed" -> false
            else -> current.hasRdv4Flash
        }
        val hasSmart = when (smartState) {
            "present", "detected", "ok" -> true
            "absent", "not present", "fail" -> false
            else -> current.hasRdv4Smartcard
        }
        val isPm5 = clean.contains("Proxmark5", ignoreCase = true) ||
            Regex("""Firmware\s*[.:]+\s*PM5\b""", RegexOption.IGNORE_CASE).containsMatchIn(clean) ||
            Regex("""Target\s*[.:]+\s*PM5\b""", RegexOption.IGNORE_CASE).containsMatchIn(clean) ||
            (lowerCmd.startsWith("pm5 bwm") && clean.contains("BWM", ignoreCase = true)) ||
            current.isPm5
        val checkedAddons = flashState != null || smartState != null ||
            lowerCmd.startsWith("hw status") || current.checkedRdv4Addons

        if (flashState == null && smartState == null && !isPm5 &&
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

    // Files count only where the client says it saved or loaded them. A file name anywhere else, in a
    // "Loaded ... from" line, a view or help text, says nothing about the card on the antenna.

    // fileutils.c: Saved 1024 bytes to binary file `hf-mf-UID-dump.bin` (an .eml is a "text file")
    private val savedBytesRe =
        Regex("""Saved\s+(\d{1,12}+)\s+bytes\s+to\s+(?:binary|text)\s+file\s+`([^`\n]+)`""", RegexOption.IGNORE_CASE)
    // fileutils.c: Saved to json file /path/name.json -- unquoted, so the path runs to the end of the line
    private val savedJsonRe = Regex(
        """Saved\s+to\s+json\s+file\s+`?([^`\n]{1,1024}?\.json)`?[ \t]*$""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
    )
    // the fm11rf08s_recovery script
    private val dataDumpedRe = Regex("""Data has been dumped to\s+`([^`\n]+)`""", RegexOption.IGNORE_CASE)
    // the fm11rf08s_full script names the file, writes it, then says whether that worked. Nothing from
    // hf_mf_tnp3_dump is listed here: it saves the blocks decrypted, which is not what a card holds.
    private val cardDataDumpedRe = Regex(
        """Dump card data to file\.\.\.[ \t]+([^\n]{1,1024}?\.bin)[ \t]*\n""" +
            """(?:[^\n]*Bad data exists[^\n]*\n)?[^\n]*Save file operations \( ok \)"""
    )
    // fileutils.c: "Found keys have been dumped to `hf-mf-UID-key.bin`", after `chk` and `autopwn`
    private val keysDumpedRe = Regex("""Found keys have been dumped to\s+`([^`\n]+\.bin)`""", RegexOption.IGNORE_CASE)
    // fileutils.c: the key file a dump or check was given
    private val keysLoadedRe = Regex("""Loaded binary key file\s+`([^`\n]+)`""", RegexOption.IGNORE_CASE)
    // the client's name for the key files it saves with the plain "Saved" line (`--sk`, static encrypted recovery)
    private val keyFileNameRe = Regex(
        """^hf-mf-[0-9a-f]{8}(?:[0-9a-f]{6}|[0-9a-f]{12})?-key(?:-[^/]*)?\.bin$""", RegexOption.IGNORE_CASE
    )
    // saves that are not a card's memory: client settings, nonces, reader captures and key files
    private val notADumpRe = Regex(
        """^preferences\.json$|-nonces|keyroll|^(?:hf|lf)-[a-z0-9]{1,12}-[0-9a-f]{8,20}-keys?[-.]""",
        RegexOption.IGNORE_CASE
    )
    // commands whose files are not a card to write: settings, flash, samples, NDEF and MAD data,
    // passport files, loclass and DESFire keys and decrypted copies
    private val notACardCommandRe = Regex(
        """^(?:prefs|hw|mem|data|trace|mad|nfc|""" +
            """hf (?:emrtd|fido|mfdes chk|seos managekeys|iclass (?:managekeys|loclass|decrypt)))\b|\bndefread\b"""
    )
    private val dumpExtensions = setOf("bin", "eml", "json", "mfd")

    private fun baseName(path: String): String = path.substringAfterLast('/')

    // A name goes onto later command lines, and these lines can be forged by text a card holds. The client
    // splits a line at every ";", quoted or not, so such a name would carry a second command with it.
    private fun canBeNamed(path: String): Boolean =
        !CommandLineBuilder.unsafe(path) && '"' !in path && CommandLineBuilder.quote(path) != null

    /**
     * Extracts `(dumpFile, keyFile)` from what [lowerCmd] says it saved, preferring `.bin` over `.json`
     * when both are saved in one command.
     */
    fun extractSavedArtifacts(clean: String, lowerCmd: String = ""): Pair<String?, String?> {
        fun paths(re: Regex) = re.findAll(clean).map { it.range.first to it.groupValues[1] }
        val saved = savedBytesRe.findAll(clean).toList()

        val written = (
            paths(keysDumpedRe) + saved.asSequence()
                .filter { it.groupValues[1].toLongOrNull()?.let(DumpType::isKeyTableSize) == true }
                .filter { keyFileNameRe.matches(baseName(it.groupValues[2])) }
                .map { it.range.first to it.groupValues[2] }
            ).sortedBy { it.first }.map { it.second }.filter(::canBeNamed).toList()
        // a write is given keys to put on the card, which are not read off it
        val loaded = if (isWriteCommand(lowerCmd)) emptyList() else paths(keysLoadedRe).map { it.second }.filter(::canBeNamed).toList()

        val dumps = if (lowerCmd.split(';').all { notACardCommandRe.containsMatchIn(it.trim()) }) emptyList() else {
            (saved.asSequence().map { it.range.first to it.groupValues[2] } +
                paths(savedJsonRe) + paths(dataDumpedRe) + paths(cardDataDumpedRe))
                .sortedBy { it.first }
                .map { it.second }
                .filter { it.substringAfterLast('.').lowercase() in dumpExtensions }
                .filter { it !in written && !notADumpRe.containsMatchIn(baseName(it)) && canBeNamed(it) }
                .toList()
        }
        val foundDump = dumps.lastOrNull { it.endsWith(".bin", ignoreCase = true) } ?: dumps.lastOrNull()
        return foundDump to (written.lastOrNull() ?: loaded.lastOrNull())
    }

    // the client names what it reads off a card `hf-<technology>-<UID>-...`
    private val namedUidRe = Regex("""^hf-[a-z0-9]{1,12}-((?:[0-9a-f]{2}){4,10})(?=[-.])""", RegexOption.IGNORE_CASE)

    /**
     * ISO 14443-3: a 4 byte UID that starts with 08 is a random ID, a new one at each selection, so it
     * neither names a card nor tells two cards apart.
     */
    fun isRandomId(uid: String): Boolean = uid.length == 8 && uid.startsWith("08")

    /** The UID in the name the client gave a file it read off a card. */
    fun namedUid(path: String): String? = namedUidRe.find(baseName(path))?.groupValues?.get(1)?.uppercase()

    /** False when the name of the file at [path] says it was not read off [card]. */
    fun mayBeFrom(path: String, card: DetectedTag?): Boolean {
        if (card == null) return true
        val name = baseName(path)
        val hf = card.frequency == TagFrequency.HF_13_56
        if (name.startsWith("lf-", ignoreCase = true)) return !hf
        if (!name.startsWith("hf-", ignoreCase = true)) return true
        if (!hf) return false
        val named = namedUidRe.find(name)?.groupValues?.get(1)?.uppercase() ?: return true
        val uid = card.uidOrId.uppercase()
        if (uid == named || uid.any { it !in "0123456789ABCDEF" }) return true
        // the command that saved the file selected the card again and was given another random ID
        if (isRandomId(uid) && isRandomId(named)) return true
        // `esave`, `csave` and `--sk` name a 7 byte card after the first four bytes of block 0
        if (named.length == 8 && uid.startsWith(named) && name.startsWith("hf-mf-", ignoreCase = true)) return true
        // a phone, and the client for Topaz and Xerox, print some UIDs in the other byte order
        return uid.chunked(2).asReversed().joinToString("") == named
    }
}
