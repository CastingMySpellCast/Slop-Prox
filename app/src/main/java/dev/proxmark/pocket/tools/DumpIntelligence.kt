package dev.proxmark.pocket.tools

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

enum class IntelSeverity { INFO, GOOD, WARN }

data class DumpIntelFinding(
    val severity: IntelSeverity,
    val label: String,
    val detail: String
)

data class DumpIntelReport(
    val cardSummary: String,
    val cloneRecommendation: String,
    val defaultKeySectors: Int,
    val customKeySectors: Int,
    val totalSectors: Int,
    val valueBlockCount: Int,
    val hasMad: Boolean,
    val extractedStrings: List<String>,
    val findings: List<DumpIntelFinding>
)

/**
 * Fast, 100% offline post-dump intelligence analyzer that runs locally on the smartphone CPU
 * in < 5 ms right after `hf mf autopwn`, `hf mfu dump`, or Phone NFC dump completes.
 */
object DumpIntelligence {
    private val knownDefaultKeys = setOf(
        "FFFFFFFFFFFF",
        "A0A1A2A3A4A5",
        "D3F7D3F7D3F7",
        "000000000000",
        "B0B1B2B3B4B5",
        "AABBCCDDEEFF"
    )

    /**
     * [analyze] for a saved file. The file says what it is: a LEGIC 1K is as long as a MIFARE one, so nothing is
     * reported for another family or for a file only its length points at.
     */
    fun analyzeFile(file: File): DumpIntelReport? {
        val identity = DumpType.identify(file)
        if (identity.isGuess) return null
        val dump = DumpInspector.readDump(file) ?: return null
        val bytes = dump.bytes
        return when (identity.kind) {
            DumpKind.MIFARE_CLASSIC -> DumpInspector.inspectBytes(bytes)?.let { analyzeMifareClassic(bytes, it, dump.unknown) }
            DumpKind.MIFARE_ULTRALIGHT -> {
                val pages = DumpInterop.stripIcemanMfuHeaderIfPresent(bytes)
                // a phone read that stopped early is a shorter file, with nothing in it to mark the rest
                DumpInspector.inspectNtagBytes(pages, anySize = true)?.let {
                    analyzeNtag(pages, it, dump.unknown, cutShort = "-partial" in file.name || DumpGaps.cutShort(file))
                }
            }
            else -> null
        }
    }

    fun analyze(bytes: ByteArray): DumpIntelReport? {
        if (bytes.isEmpty()) return null
        val mfc = DumpInspector.inspectBytes(bytes)
        if (mfc != null) return analyzeMifareClassic(bytes, mfc)
        val rawNtag = DumpInterop.stripIcemanMfuHeaderIfPresent(bytes)
        val ntag = DumpInspector.inspectNtagBytes(rawNtag)
        if (ntag != null) return analyzeNtag(rawNtag, ntag)
        return null
    }

    private fun analyzeMifareClassic(
        bytes: ByteArray,
        mfc: MifareDumpSummary,
        unknown: Set<Int> = emptySet()
    ): DumpIntelReport {
        fun read(range: IntRange) = range.none { it in unknown }
        val totalSectors = mfc.sectors.size
        var defaultSectors = 0
        var customSectors = 0
        var readableKeyBCount = 0
        var lockedTrailers = 0
        var valueBlocks = 0
        var nonEmptyDataBlocks = 0
        var hasMad = false

        for (sec in mfc.sectors) {
            val kA = sec.keyA.uppercase(Locale.US)
            val kB = sec.keyB.uppercase(Locale.US)
            val aDef = kA in knownDefaultKeys
            val bDef = kB in knownDefaultKeys
            val at = sec.trailerBlock * 16
            val keysRead = read(at until at + 6) && read(at + 10 until at + 16)
            if (keysRead) { if (aDef && bDef) defaultSectors++ else customSectors++ }
            if (sec.index == 0 && kA == "A0A1A2A3A4A5" && read(at until at + 6)) hasMad = true

            // Inspect trailer access bits C1/C2/C3 for trailer block
            val trailerOffset = sec.trailerBlock * 16
            if (trailerOffset + 16 <= bytes.size && read(trailerOffset + 6 until trailerOffset + 9)) {
                val b7 = bytes[trailerOffset + 7].toInt() and 0xFF
                val b8 = bytes[trailerOffset + 8].toInt() and 0xFF
                val c1 = (b7 ushr 7) and 1
                val c2 = (b8 ushr 3) and 1
                val c3 = (b8 ushr 7) and 1
                val bits = (c1 shl 2) or (c2 shl 1) or c3
                // MIFARE Classic Table 7: Key B is readable under Key A in configs 000, 010, 001
                if (bits == 0b000 || bits == 0b010 || bits == 0b001) readableKeyBCount++
                // Permanently locked trailer configs: 010, 110, 111 (no key/access writes allowed)
                if (bits == 0b010 || bits == 0b110 || bits == 0b111) lockedTrailers++
            }

            // Inspect data blocks for MIFARE Value Blocks (purse/balance) and payload density
            for (absBlk in sec.startBlock until sec.trailerBlock) {
                if (absBlk == 0) continue
                val off = absBlk * 16
                if (off + 16 > bytes.size || !read(off until off + 16)) continue
                if (isMifareValueBlock(bytes, off)) valueBlocks++
                var nonZero = false
                for (i in 0 until 16) {
                    if (bytes[off + i].toInt() != 0) {
                        nonZero = true
                        break
                    }
                }
                if (nonZero) nonEmptyDataBlocks++
            }
        }

        val strings = extractPrintableStrings(bytes, skipSectorTrailers = true, mfc = mfc)
        val uidBytes = mfc.uidHex.replace(" ", "").length / 2
        val unreadBlocks = unknown.map { it / 16 }.distinct().size
        val cloneRec = when {
            unknown.isNotEmpty() ->
                "Not all of this card was read ($unreadBlocks of ${bytes.size / 16} blocks have gaps), so a copy " +
                    "would be incomplete. Read it again with all its keys before cloning."
            uidBytes == 7 ->
                "This card has a 7-byte ID. A copy needs a \"magic\" blank card that takes a 7-byte ID, sold as " +
                    "Gen2/CUID or Gen4. The common Gen1A blank only takes 4-byte IDs."
            customSectors > 0 ->
                "A copy needs a \"magic\" blank card, whose ID can be changed (sold as Gen1A or Gen2/CUID). " +
                    "$customSectors sector(s) of this card use their own keys, which are copied too."
            else ->
                "A copy needs a \"magic\" blank card, whose ID can be changed (sold as Gen1A or Gen2/CUID). " +
                    "This card uses the usual factory keys."
        }

        val findings = buildList {
            if (unknown.isNotEmpty()) {
                add(
                    DumpIntelFinding(
                        severity = IntelSeverity.WARN,
                        label = "${unknown.size} bytes were never read",
                        detail = "Blocks or keys are missing from this dump; nothing here is judged from them."
                    )
                )
            }
            if (defaultSectors > 0) {
                add(
                    DumpIntelFinding(
                        severity = if (defaultSectors == totalSectors) IntelSeverity.WARN else IntelSeverity.INFO,
                        label = "$defaultSectors/$totalSectors sectors use factory/default keys",
                        detail = if (customSectors > 0) "$customSectors sector(s) hold non-default keys (auto-harvested to custom_keys.dic)."
                        else "All sectors use widely known default keys."
                    )
                )
            } else if (customSectors == totalSectors) {
                add(
                    DumpIntelFinding(
                        severity = IntelSeverity.GOOD,
                        label = "All $totalSectors sectors use custom keys",
                        detail = "Recovered keys are saved and prioritized automatically for future cards."
                    )
                )
            }
            if (readableKeyBCount > 0) {
                add(
                    DumpIntelFinding(
                        severity = IntelSeverity.INFO,
                        label = "Key B readable under Key A on $readableKeyBCount sector(s)",
                        detail = "Standard transport/read-B access bits allow reading Key B directly after Key A auth."
                    )
                )
            }
            if (lockedTrailers > 0) {
                add(
                    DumpIntelFinding(
                        severity = IntelSeverity.WARN,
                        label = "$lockedTrailers permanently locked sector trailer(s)",
                        detail = "Careful writing trailers onto standard/Gen2 blanks — locked trailers cannot be altered later."
                    )
                )
            }
            if (valueBlocks > 0) {
                add(
                    DumpIntelFinding(
                        severity = IntelSeverity.GOOD,
                        label = "$valueBlocks MIFARE Value / Purse block(s) found",
                        detail = "Valid 32-bit signed counter/balance blocks with intact inverted checksums."
                    )
                )
            }
            if (hasMad) {
                add(
                    DumpIntelFinding(
                        severity = IntelSeverity.INFO,
                        label = "MAD (MIFARE Application Directory) present",
                        detail = "Sector 0 uses MAD key A0A1A2A3A4A5 (commonly NDEF-formatted or multi-app badge)."
                    )
                )
            }
            if (strings.isNotEmpty()) {
                add(
                    DumpIntelFinding(
                        severity = IntelSeverity.INFO,
                        label = "Embedded text / NDEF hints",
                        detail = strings.take(3).joinToString(" · ")
                    )
                )
            } else {
                add(
                    DumpIntelFinding(
                        severity = IntelSeverity.INFO,
                        label = "$nonEmptyDataBlocks populated data block(s)",
                        detail = "Binary/encoded payload data across ${mfc.cardSizeLabel}."
                    )
                )
            }
        }

        return DumpIntelReport(
            cardSummary = "${mfc.cardSizeLabel} · UID ${mfc.uidHex}",
            cloneRecommendation = cloneRec,
            defaultKeySectors = defaultSectors,
            customKeySectors = customSectors,
            totalSectors = totalSectors,
            valueBlockCount = valueBlocks,
            hasMad = hasMad,
            extractedStrings = strings,
            findings = findings
        )
    }

    private fun analyzeNtag(
        raw: ByteArray,
        ntag: NtagDumpSummary,
        unknown: Set<Int> = emptySet(),
        cutShort: Boolean = false
    ): DumpIntelReport {
        val totalPages = ntag.pageCount
        val hasNdefTlv = raw.size >= 20 && raw[16] == 0x03.toByte()
        val hasStaticLock = raw.size >= 12 && ((raw[10].toInt() and 0xFF) != 0 || (raw[11].toInt() and 0xFF) != 0)
        val strings = extractPrintableStrings(raw, skipSectorTrailers = false, mfc = null)

        val cloneRec = if (unknown.isNotEmpty() || cutShort) {
            "Not all of this tag was read, so a copy would be incomplete. Read it again, with its password if it has one."
        } else if (hasStaticLock) {
            "Static lock bits are set on this tag, which makes parts of it read-only. Copy only its contents onto a " +
                "blank NTAG sticker, not its lock or settings pages."
        } else {
            "All $totalPages pages are here. It can be copied onto a blank NTAG sticker with the phone or the " +
                "Proxmark, or the Proxmark can act as this tag."
        }

        val findings = buildList {
            if (unknown.isNotEmpty()) {
                add(
                    DumpIntelFinding(
                        severity = IntelSeverity.WARN,
                        label = "${unknown.size} bytes were never read",
                        detail = "Pages are missing from this dump; they show as 00 elsewhere."
                    )
                )
            }
            add(
                DumpIntelFinding(
                    severity = IntelSeverity.INFO,
                    label = "$totalPages pages (${raw.size} bytes)",
                    detail = if (hasNdefTlv) "Starts with Type 2 NDEF TLV (0x03) at page 4." else "Raw user memory (no Type 2 NDEF TLV header at page 4)."
                )
            )
            if (hasStaticLock) {
                add(
                    DumpIntelFinding(
                        severity = IntelSeverity.WARN,
                        label = "Static lock bits non-zero (page 2)",
                        detail = "Keep config/lock pages unchecked when writing to reusable blanks."
                    )
                )
            }
            if (strings.isNotEmpty()) {
                add(
                    DumpIntelFinding(
                        severity = IntelSeverity.GOOD,
                        label = "Embedded text / URI data",
                        detail = strings.take(3).joinToString(" · ")
                    )
                )
            }
        }

        return DumpIntelReport(
            cardSummary = "${ntag.cardLabel} · UID ${ntag.uidHex}",
            cloneRecommendation = cloneRec,
            defaultKeySectors = 0,
            customKeySectors = 0,
            totalSectors = totalPages,
            valueBlockCount = 0,
            hasMad = false,
            extractedStrings = strings,
            findings = findings
        )
    }

    /** Verifies MIFARE Classic 16-byte Value Block format: val, ~val, val, addr, ~addr, addr, ~addr. */
    internal fun isMifareValueBlock(bytes: ByteArray, offset: Int): Boolean {
        if (offset + 16 > bytes.size) return false
        val buf = ByteBuffer.wrap(bytes, offset, 16).order(ByteOrder.LITTLE_ENDIAN)
        val v0 = buf.int
        val vInv = buf.int
        val v1 = buf.int
        if (v0 != v1 || v0 != vInv.inv()) return false
        val a0 = bytes[offset + 12].toInt() and 0xFF
        val a1 = bytes[offset + 13].toInt() and 0xFF
        val a2 = bytes[offset + 14].toInt() and 0xFF
        val a3 = bytes[offset + 15].toInt() and 0xFF
        return a0 == a2 && a1 == a3 && ((a0 xor a1) == 0xFF)
    }

    private fun extractPrintableStrings(
        bytes: ByteArray,
        skipSectorTrailers: Boolean,
        mfc: MifareDumpSummary?
    ): List<String> {
        val trailerBlocks: Set<Int> = if (skipSectorTrailers && mfc != null) {
            mfc.sectors.mapTo(HashSet()) { it.trailerBlock }
        } else emptySet()

        val found = LinkedHashSet<String>()
        val cur = StringBuilder()
        fun flush() {
            val s = cur.toString().trim()
            if (s.length >= 5 && s.any { it.isLetterOrDigit() }) {
                found.add(s.take(48))
            }
            cur.setLength(0)
        }
        for (idx in bytes.indices) {
            val blk = idx / 16
            if (blk == 0 && skipSectorTrailers) continue
            if (blk in trailerBlocks) {
                flush()
                continue
            }
            val c = bytes[idx].toInt() and 0xFF
            if (c in 32..126) {
                cur.append(c.toChar())
            } else {
                flush()
            }
        }
        flush()
        return found.take(6).toList()
    }
}
