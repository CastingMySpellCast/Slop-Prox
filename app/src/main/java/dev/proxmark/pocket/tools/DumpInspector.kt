package dev.proxmark.pocket.tools

import java.io.File
import kotlin.math.max

enum class AccessBitsPreset(
    val label: String,
    val hex3: String,
    val summary: String
) {
    FACTORY("Factory Transport", "FF0780", "Key A/B full R/W (default)"),
    MAD_NDEF("MAD / NDEF", "787788", "Read Key A/B · Write Key B"),
    TRAILER_KEY_B("Protect Trailer (Key B)", "7F0788", "Data R/W A/B · Trailer Key B only"),
    VALUE_BLOCK("Value / Counter", "08778F", "Read/Dec A/B · Write/Inc Key B")
}

data class MifareSector(
    val index: Int,
    val startBlock: Int,
    val dataBlocks: List<Pair<Int, String>>,
    val trailerBlock: Int,
    val keyA: String,
    val accessBytes: String,
    val accessValid: Boolean,
    val accessSummary: String,
    val userByte: String,
    val keyB: String
)

data class MifareDumpSummary(
    val cardSizeLabel: String,
    val totalBytes: Int,
    val uidHex: String,
    val bccValid: Boolean?,
    val sakHex: String,
    val atqaHex: String,
    val sectors: List<MifareSector>
)

/** UID, SAK and ATQA (block order) as block 0 lays them out for 4- and 7-byte cards. */
class MifareIdentity(val uid: ByteArray, val sak: Int, val atqa: ByteArray)

data class NtagPage(
    val index: Int,
    val role: String,
    val hex: String,
    val ascii: String
)

data class NtagDumpSummary(
    val cardLabel: String,
    val totalBytes: Int,
    val pageCount: Int,
    val uidHex: String,
    val bcc0Valid: Boolean,
    val bcc1Valid: Boolean,
    val staticLockHex: String,
    val capabilityContainerHex: String,
    val ndefPreview: String?,
    val pages: List<NtagPage>,
    /** False when the bytes the two check bytes cover were not all read. */
    val bccRead: Boolean = true
)

data class T55xxConfig(
    val rawHex: String,
    val bitrateLabel: String,
    val modulationLabel: String,
    val maxBlock: Int,
    val passwordMode: Boolean,
    val sequenceTerminator: Boolean,
    val xMode: Boolean,
    val aorMode: Boolean,
    val porDelay: Boolean
)

data class T55xxBlock(
    val page: Int,
    val block: Int,
    val index: Int,
    val role: String,
    val hex: String
)

data class T55xxDumpSummary(
    val cardLabel: String,
    val totalBytes: Int,
    val config: T55xxConfig,
    val blocks: List<T55xxBlock>
)

sealed interface StructuredDump {
    val label: String
    val totalBytes: Int

    data class Mifare(val summary: MifareDumpSummary) : StructuredDump {
        override val label: String = summary.cardSizeLabel
        override val totalBytes: Int = summary.totalBytes
    }

    data class Ntag(val summary: NtagDumpSummary) : StructuredDump {
        override val label: String = summary.cardLabel
        override val totalBytes: Int = summary.totalBytes
    }

    data class T55xx(val summary: T55xxDumpSummary) : StructuredDump {
        override val label: String = summary.cardLabel
        override val totalBytes: Int = summary.totalBytes
    }

    data class FlipperRfid(val card: FlipperRfidCard) : StructuredDump {
        override val label: String = "Flipper RFID (${card.keyType})"
        override val totalBytes: Int = card.compactHex.length / 2
    }
}

data class DiffRow(
    val rowIndex: Int,
    val offsetHex: String,
    val bytesA: ByteArray?,
    val bytesB: ByteArray?,
    val changedByteIndices: Set<Int>,
    /** Positions in the row that one side never read, so there is nothing to compare. */
    val unreadA: Set<Int> = emptySet(),
    val unreadB: Set<Int> = emptySet()
) {
    val hasDifference: Boolean get() = changedByteIndices.isNotEmpty()
}

data class DumpDiffResult(
    val nameA: String,
    val nameB: String,
    val sizeA: Int,
    val sizeB: Int,
    val rowWidth: Int,
    val differingBytes: Int,
    val differingRows: Int,
    val rows: List<DiffRow>,
    /** Bytes left out because one side never read them. */
    val unreadBytes: Int = 0
) {
    val identical: Boolean get() = sizeA == sizeB && differingBytes == 0 && unreadBytes == 0
}

object DumpDiff {
    fun diff(
        nameA: String,
        bytesA: ByteArray,
        nameB: ByteArray,
        rowWidth: Int = 16
    ): DumpDiffResult = diff(nameA, bytesA, "Comparison", nameB, rowWidth)

    fun diff(
        nameA: String,
        bytesA: ByteArray,
        nameB: String,
        bytesB: ByteArray,
        rowWidth: Int = 16,
        unknownA: Set<Int> = emptySet(),
        unknownB: Set<Int> = emptySet()
    ): DumpDiffResult {
        var unread = 0
        val width = rowWidth.coerceIn(4, 16)
        val maxLen = max(bytesA.size, bytesB.size)
        val rowCount = if (maxLen == 0) 0 else (maxLen + width - 1) / width
        val rows = ArrayList<DiffRow>(rowCount)
        var diffBytes = 0
        var diffRows = 0

        for (r in 0 until rowCount) {
            val start = r * width
            val endA = minOf(start + width, bytesA.size)
            val endB = minOf(start + width, bytesB.size)
            val sliceA = if (start < bytesA.size) bytesA.copyOfRange(start, endA) else null
            val sliceB = if (start < bytesB.size) bytesB.copyOfRange(start, endB) else null
            val rowLen = max(sliceA?.size ?: 0, sliceB?.size ?: 0)
            val changed = LinkedHashSet<Int>()
            for (i in 0 until rowLen) {
                val a = sliceA?.getOrNull(i)
                val b = sliceB?.getOrNull(i)
                if (a != null && b != null && (start + i in unknownA || start + i in unknownB)) {
                    unread++
                } else if (a != b) {
                    changed.add(i)
                    diffBytes++
                }
            }
            if (changed.isNotEmpty()) diffRows++
            rows += DiffRow(
                rowIndex = r,
                offsetHex = "%04X".format(start),
                bytesA = sliceA,
                bytesB = sliceB,
                changedByteIndices = changed,
                unreadA = (0 until rowLen).filter { start + it in unknownA }.toSet(),
                unreadB = (0 until rowLen).filter { start + it in unknownB }.toSet()
            )
        }

        return DumpDiffResult(
            nameA = nameA,
            nameB = nameB,
            sizeA = bytesA.size,
            sizeB = bytesB.size,
            rowWidth = width,
            differingBytes = diffBytes,
            differingRows = diffRows,
            rows = rows,
            unreadBytes = unread
        )
    }
}

/**
 * Pure-Kotlin structural decoder & editor for MIFARE Classic, NTAG213/215/216 / Ultralight,
 * and T5577/T55xx dumps across `.bin`/`.mfd`/`.eml`, Iceman `.json`, Flipper `.nfc`/`.rfid`,
 * and MIFARE Classic Tool `.mct` formats.
 */
object DumpInspector {
    private val mifareSizes = mapOf(
        320 to "MIFARE Classic Mini (320 B · 5 sectors)",
        1024 to "MIFARE Classic 1K (1024 B · 16 sectors)",
        1152 to "MIFARE Classic EV1 1K (1152 B · 18 sectors)",
        2048 to "MIFARE Classic 2K (2048 B · 32 sectors)",
        4096 to "MIFARE Classic 4K (4096 B · 40 sectors)"
    )

    private val ntagSizes = mapOf(
        64 to "MIFARE Ultralight (64 B · 16 pages)",
        80 to "MIFARE Ultralight EV1 MF0UL11 (80 B · 20 pages)",
        164 to "MIFARE Ultralight EV1 MF0UL21 (164 B · 41 pages)",
        168 to "NTAG203 (168 B · 42 pages)",
        180 to "NTAG213 (180 B · 45 pages)",
        192 to "MIFARE Ultralight C (192 B · 48 pages)",
        224 to "MIFARE Ultralight AES (224 B · 56 pages)",
        240 to "NTAG223 DNA (240 B · 60 pages)",
        304 to "NTAG224 DNA (304 B · 76 pages)",
        540 to "NTAG215 (540 B · 135 pages)",
        924 to "NTAG216 (924 B · 231 pages)",
        936 to "NTAG I2C (936 B · 234 pages)"
    )

    private val t55xxSizes = mapOf(
        32 to "T5577 Page 0 Dump (32 B · 8 blocks)",
        48 to "T5577 Full Dump (48 B · Page 0 + Page 1)"
    )

    fun readDumpBytes(file: File): ByteArray? = readDump(file)?.bytes

    /** The card bytes of [file] and which of them it never read. */
    /**
     * What a MIFARE Classic dump holds as 00 because the client never read it. `hf mf dump` and autopwn
     * leave a sector they could not open as zeros, and no real sector trailer is all zeros: such a trailer,
     * and every empty block of its sector, is unread.
     */
    fun unreadClassic(bytes: ByteArray): Set<Int> {
        if (bytes.size !in setOf(320, 1024, 1152, 2048, 4096)) return emptySet()
        fun empty(block: Int) = (block * 16 until block * 16 + 16).all { bytes[it] == 0.toByte() }
        val unread = HashSet<Int>()
        // a file without a single trailer is not a partial read: nothing says what it is
        var anyRead = false
        var first = 0
        while (first < bytes.size / 16) {
            val count = if (first < 128) 4 else 16
            if (!empty(first + count - 1)) {
                anyRead = true
            } else {
                (first until first + count).filter(::empty).forEach { block ->
                    unread += block * 16 until block * 16 + 16
                }
            }
            first += count
        }
        return if (anyRead) unread else emptySet()
    }

    fun readDump(file: File): ParsedDump? {
        val parsed = parseDump(file) ?: return null
        if (DumpType.identify(file).kind != DumpKind.MIFARE_CLASSIC) return parsed
        val gaps = DumpGaps.unread(file).filter { it < parsed.bytes.size }
        return ParsedDump(parsed.bytes, parsed.unknown + unreadClassic(parsed.bytes) + gaps)
    }

    private fun parseDump(file: File): ParsedDump? {
        if (!file.isFile || file.length() > 524_288L) return null
        return runCatching {
            when (file.extension.lowercase()) {
                "bin", "mfd", "dump" -> ParsedDump(DumpInterop.stripIcemanMfuHeaderIfPresent(file.readBytes()))
                "eml" -> parseEmlBytes(file.readText())?.let { ParsedDump(it) }
                "json" -> DumpInterop.parseIcemanJsonDetailed(file.readText())
                "nfc" -> DumpInterop.parseFlipperNfcDetailed(file.readText())
                "mct" -> DumpInterop.parseMctDetailed(file.readText())
                else -> null
            }
        }.getOrNull()
    }

    /**
     * [dump] as it is shown: every value that rests on bytes in [unknown] reads `??`, so that the zeros
     * standing in for them are never taken for the card's data.
     */
    fun masked(dump: StructuredDump, unknown: Set<Int>): StructuredDump {
        if (unknown.isEmpty()) return dump
        fun any(range: IntRange) = range.any { it in unknown }
        fun spaced(shown: String, offset: Int) = shown.split(' ')
            .mapIndexed { i, byte -> if (offset + i in unknown) "??" else byte }.joinToString(" ")
        fun compact(shown: String, offset: Int) = shown.chunked(2)
            .mapIndexed { i, byte -> if (offset + i in unknown) "??" else byte }.joinToString("")
        return when (dump) {
            is StructuredDump.Mifare -> {
                val s = dump.summary
                val block0 = any(0 until 10)
                StructuredDump.Mifare(
                    s.copy(
                        uidHex = if (block0) spaced(s.uidHex, 0) else s.uidHex,
                        bccValid = s.bccValid.takeUnless { any(0 until 5) },
                        sakHex = if (block0) "??" else s.sakHex,
                        atqaHex = if (block0) "?? ??" else s.atqaHex,
                        sectors = s.sectors.map { sector ->
                            val at = sector.trailerBlock * 16
                            val access = any(at + 6 until at + 9)
                            sector.copy(
                                dataBlocks = sector.dataBlocks.map { (block, hex) -> block to spaced(hex, block * 16) },
                                keyA = compact(sector.keyA, at),
                                accessBytes = spaced(sector.accessBytes, at + 6),
                                userByte = compact(sector.userByte, at + 9),
                                keyB = compact(sector.keyB, at + 10),
                                accessValid = sector.accessValid || access,
                                accessSummary = if (access) "Access bits were not read" else sector.accessSummary
                            )
                        }
                    )
                )
            }
            is StructuredDump.Ntag -> {
                val s = dump.summary
                val uid = listOf(0, 1, 2, 4, 5, 6, 7)
                StructuredDump.Ntag(
                    s.copy(
                        uidHex = s.uidHex.split(' ').mapIndexed { i, byte -> if (uid[i] in unknown) "??" else byte }
                            .joinToString(" "),
                        bccRead = !any(0 until 9),
                        staticLockHex = spaced(s.staticLockHex, 10),
                        capabilityContainerHex = spaced(s.capabilityContainerHex, 12),
                        pages = s.pages.map { page ->
                            page.copy(
                                hex = spaced(page.hex, page.index * 4),
                                ascii = page.ascii.mapIndexed { i, c -> if (page.index * 4 + i in unknown) '?' else c }
                                    .joinToString("")
                            )
                        }
                    )
                )
            }
            is StructuredDump.T55xx -> {
                val s = dump.summary
                val config = if (!any(0 until 4)) s.config else T55xxConfig(
                    rawHex = compact(s.config.rawHex, 0), bitrateLabel = "bit rate not read",
                    modulationLabel = "modulation not read", maxBlock = 0, passwordMode = false,
                    sequenceTerminator = false, xMode = false, aorMode = false, porDelay = false
                )
                StructuredDump.T55xx(
                    s.copy(config = config, blocks = s.blocks.map { it.copy(hex = compact(it.hex, it.index * 4)) })
                )
            }
            is StructuredDump.FlipperRfid -> dump
        }
    }

    fun inspectAnyFile(file: File): StructuredDump? {
        if (file.isFile && file.extension.equals("rfid", ignoreCase = true)) {
            runCatching { DumpInterop.parseFlipperRfid(file.readText()) }.getOrNull()?.let {
                return StructuredDump.FlipperRfid(it)
            }
        }
        val bytes = readDumpBytes(file) ?: return null
        val kind = DumpType.identify(file).kind
        if (kind == DumpKind.UNKNOWN && file.extension.lowercase() !in DumpDocument.CARD_ONLY_FORMATS) return null
        return inspectAs(bytes, kind)
    }

    /**
     * Decodes [bytes] the way the identified [kind] lays them out. Only an unidentified file falls
     * back to guessing from the length; other card families have no structured view.
     */
    fun inspectAs(bytes: ByteArray, kind: DumpKind): StructuredDump? = when (kind) {
        DumpKind.MIFARE_CLASSIC -> inspectBytes(bytes)?.let { StructuredDump.Mifare(it) }
        DumpKind.MIFARE_ULTRALIGHT -> inspectNtagBytes(DumpInterop.stripIcemanMfuHeaderIfPresent(bytes), anySize = true)
            ?.let { StructuredDump.Ntag(it) }
        DumpKind.T55XX -> inspectT55xxBytes(bytes)?.let { StructuredDump.T55xx(it) }
        DumpKind.UNKNOWN -> inspectAnyBytes(bytes)
        else -> null
    }

    fun inspectAnyBytes(bytes: ByteArray): StructuredDump? {
        inspectBytes(bytes)?.let { return StructuredDump.Mifare(it) }
        val ntagBytes = DumpInterop.stripIcemanMfuHeaderIfPresent(bytes)
        inspectNtagBytes(ntagBytes)?.let { return StructuredDump.Ntag(it) }
        inspectT55xxBytes(bytes)?.let { return StructuredDump.T55xx(it) }
        return null
    }

    fun parseEmlBytes(text: String): ByteArray? {
        val hex = text.removePrefix("\uFEFF").lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .joinToString("")
            .replace(" ", "")
        if (hex.isEmpty() || hex.length % 2 != 0) return null
        if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        return ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    fun parseHexBytes(raw: String, expectedBytes: Int): ByteArray? {
        val cleaned = raw.trim()
            .replace(" ", "")
            .replace(":", "")
            .replace("-", "")
        if (cleaned.length != expectedBytes * 2) return null
        if (!cleaned.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        return ByteArray(expectedBytes) { i ->
            cleaned.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    fun toEmlString(bytes: ByteArray, rowWidth: Int = 16): String = buildString {
        for (row in bytes.indices step rowWidth) {
            val end = minOf(row + rowWidth, bytes.size)
            appendLine(hexCompact(bytes, row, end - row))
        }
    }.trimEnd()

    /** Upstream `pm3_save_mf_dump`: 4-byte UIDs need a matching BCC, 7-byte UIDs the ATQA size bits. */
    fun mifareIdentity(block0: ByteArray): MifareIdentity? {
        if (block0.size < 10) return null
        fun at(i: Int) = block0[i].toInt() and 0xFF
        return when {
            (at(0) xor at(1) xor at(2) xor at(3)) == at(4) && (at(6) and 0xC0) == 0 ->
                MifareIdentity(block0.copyOfRange(0, 4), at(5), block0.copyOfRange(6, 8))
            // ATQA's high byte is 00 on every 7-byte MIFARE Classic; a 4-byte card has factory data there
            (at(8) and 0xC0) == 0x40 && at(9) == 0 ->
                MifareIdentity(block0.copyOfRange(0, 7), at(7), block0.copyOfRange(8, 10))
            else -> null
        }
    }

    /** Why readers could fail to select a card given this UID and SAK. */
    fun identityWarnings(uid: ByteArray, sak: Int): List<String> = buildList {
        if (sak and 0x04 != 0) add("A SAK with bit 04 tells readers the UID is incomplete. The card may not be selectable.")
        if (uid.isNotEmpty() && uid[0] == 0x88.toByte()) {
            add("A UID starting with 88 is read as the start of a longer one. The card may not be selectable.")
        }
    }

    fun computeBcc(uid4: ByteArray): Byte {
        require(uid4.size >= 4) { "4-byte UID required for BCC" }
        return ((uid4[0].toInt() xor uid4[1].toInt() xor uid4[2].toInt() xor uid4[3].toInt()) and 0xFF).toByte()
    }

    fun withUpdatedBlock(bytes: ByteArray, blockIndex: Int, hex16: String): ByteArray? {
        if (bytes.size !in mifareSizes) return null
        val totalBlocks = bytes.size / 16
        if (blockIndex !in 0 until totalBlocks) return null
        val parsed = parseHexBytes(hex16, 16) ?: return null
        val copy = bytes.copyOf()
        System.arraycopy(parsed, 0, copy, blockIndex * 16, 16)
        return copy
    }

    /**
     * Updates Manufacturer Block 0's 4-byte UID and automatically recalculates BCC (byte 4),
     * optionally updating SAK (byte 5) and ATQA (bytes 6..7).
     */
    fun withUpdatedUid4(
        bytes: ByteArray,
        uid4Hex: String,
        sakHex: String? = null,
        atqaHex: String? = null
    ): ByteArray? {
        if (bytes.size !in mifareSizes) return null
        if (mifareIdentity(bytes)?.uid?.size == 7) return null
        val uid = parseHexBytes(uid4Hex, 4) ?: return null
        val sak = sakHex?.takeIf { it.isNotBlank() }?.let { parseHexBytes(it, 1) ?: return null }
        val atqa = atqaHex?.takeIf { it.isNotBlank() }?.let { parseHexBytes(it, 2) ?: return null }
        val copy = bytes.copyOf()
        System.arraycopy(uid, 0, copy, 0, 4)
        copy[4] = computeBcc(uid)
        if (sak != null) copy[5] = sak[0]
        if (atqa != null) {
            copy[6] = atqa[0]
            copy[7] = atqa[1]
        }
        return copy
    }

    /** The 7-byte counterpart of [withUpdatedUid4]: no BCC, SAK at byte 7, ATQA at bytes 8..9. */
    fun withUpdatedUid7(bytes: ByteArray, uid7Hex: String, sakHex: String? = null, atqaHex: String? = null): ByteArray? {
        if (bytes.size !in mifareSizes || mifareIdentity(bytes)?.uid?.size != 7) return null
        val uid = parseHexBytes(uid7Hex, 7) ?: return null
        val sak = sakHex?.takeIf { it.isNotBlank() }?.let { parseHexBytes(it, 1) ?: return null }
        val atqa = atqaHex?.takeIf { it.isNotBlank() }?.let { parseHexBytes(it, 2) ?: return null }
        if (atqa != null && ((atqa[0].toInt() and 0xC0) != 0x40 || atqa[1].toInt() != 0)) return null
        val copy = bytes.copyOf()
        System.arraycopy(uid, 0, copy, 0, 7)
        if (sak != null) copy[7] = sak[0]
        if (atqa != null) System.arraycopy(atqa, 0, copy, 8, 2)
        return copy
    }

    /**
     * Updates a MIFARE Classic sector trailer (Key A, Access Bits, User Byte, Key B).
     * Rejects invalid access-bit complements so users cannot accidentally permanently lock a sector.
     */
    fun withUpdatedSectorTrailer(
        bytes: ByteArray,
        sectorIndex: Int,
        keyAHex: String,
        accessHex3: String,
        userByteHex: String,
        keyBHex: String
    ): ByteArray? {
        val summary = inspectBytes(bytes) ?: return null
        val sector = summary.sectors.getOrNull(sectorIndex) ?: return null
        val keyA = parseHexBytes(keyAHex, 6) ?: return null
        val acc = parseHexBytes(accessHex3, 3) ?: return null
        val user = parseHexBytes(userByteHex, 1) ?: return null
        val keyB = parseHexBytes(keyBHex, 6) ?: return null
        if (!isAccessBitsValid(acc[0].toInt() and 0xFF, acc[1].toInt() and 0xFF, acc[2].toInt() and 0xFF)) {
            return null
        }
        val copy = bytes.copyOf()
        val off = sector.trailerBlock * 16
        System.arraycopy(keyA, 0, copy, off, 6)
        System.arraycopy(acc, 0, copy, off + 6, 3)
        copy[off + 9] = user[0]
        System.arraycopy(keyB, 0, copy, off + 10, 6)
        return copy
    }

    fun withUpdatedNtagPage(bytes: ByteArray, pageIndex: Int, hex4: String): ByteArray? {
        if (bytes.size % 4 != 0) return null
        val totalPages = bytes.size / 4
        if (pageIndex !in 0 until totalPages) return null
        val parsed = parseHexBytes(hex4, 4) ?: return null
        val copy = bytes.copyOf()
        System.arraycopy(parsed, 0, copy, pageIndex * 4, 4)
        return copy
    }

    fun withUpdatedT55xxBlock(bytes: ByteArray, blockIndex: Int, hex4: String): ByteArray? {
        if (bytes.size !in t55xxSizes) return null
        val totalBlocks = bytes.size / 4
        if (blockIndex !in 0 until totalBlocks) return null
        val parsed = parseHexBytes(hex4, 4) ?: return null
        val copy = bytes.copyOf()
        System.arraycopy(parsed, 0, copy, blockIndex * 4, 4)
        return copy
    }

    fun inspectBytes(bytes: ByteArray): MifareDumpSummary? {
        val label = mifareSizes[bytes.size] ?: return null
        val block0 = bytes.copyOfRange(0, 16)
        val identity = mifareIdentity(block0)
        // A block 0 that fits neither layout is shown with the 4-byte offsets, flagged by a null BCC.
        val bccMatches = computeBcc(block0) == block0[4]
        val uid = identity?.uid ?: block0.copyOfRange(0, 4)
        val uidHex = hexSpaced(uid, 0, uid.size)
        val sakHex = "%02X".format(identity?.sak ?: (block0[5].toInt() and 0xFF))
        val atqaHex = identity?.let { hexSpaced(it.atqa, 0, 2) } ?: hexSpaced(block0, 6, 2)

        val sectorCount = when (bytes.size) {
            320 -> 5
            1024 -> 16
            1152 -> 18
            2048 -> 32
            else -> 40
        }

        val sectors = ArrayList<MifareSector>(sectorCount)
        var blockCursor = 0
        for (sec in 0 until sectorCount) {
            val blocksInSector = if (sec < 32) 4 else 16
            val dataBlocks = ArrayList<Pair<Int, String>>(blocksInSector - 1)
            for (b in 0 until blocksInSector - 1) {
                val blkIdx = blockCursor + b
                dataBlocks += blkIdx to hexSpaced(bytes, blkIdx * 16, 16)
            }
            val trailerBlk = blockCursor + blocksInSector - 1
            val tOff = trailerBlk * 16
            val keyA = hexCompact(bytes, tOff, 6)
            val b6 = bytes[tOff + 6].toInt() and 0xFF
            val b7 = bytes[tOff + 7].toInt() and 0xFF
            val b8 = bytes[tOff + 8].toInt() and 0xFF
            val userByte = "%02X".format(bytes[tOff + 9].toInt() and 0xFF)
            val keyB = hexCompact(bytes, tOff + 10, 6)

            val accessValid = isAccessBitsValid(b6, b7, b8)
            val accessSummary = if (accessValid) {
                describeAccessBits(b6, b7, b8)
            } else {
                "Invalid access bits (sector locked/corrupt)"
            }

            sectors += MifareSector(
                index = sec,
                startBlock = blockCursor,
                dataBlocks = dataBlocks,
                trailerBlock = trailerBlk,
                keyA = keyA,
                accessBytes = "%02X %02X %02X".format(b6, b7, b8),
                accessValid = accessValid,
                accessSummary = accessSummary,
                userByte = userByte,
                keyB = keyB
            )
            blockCursor += blocksInSector
        }

        return MifareDumpSummary(
            cardSizeLabel = label,
            totalBytes = bytes.size,
            uidHex = uidHex,
            bccValid = if (uid.size == 4) bccMatches else null,
            sakHex = sakHex,
            atqaHex = atqaHex,
            sectors = sectors
        )
    }

    fun inspectNtagBytes(bytes: ByteArray, anySize: Boolean = false): NtagDumpSummary? {
        // Dumps of protected or partly read tags stop early, so their length matches no chip.
        val label = ntagSizes[bytes.size]
            ?: if (anySize && bytes.size % 4 == 0 && bytes.size in 16..1024) {
                "Ultralight / NTAG (${bytes.size} B · ${bytes.size / 4} pages)"
            } else {
                return null
            }
        val pageCount = bytes.size / 4
        // 7-byte UID spans page 0 bytes 0..2 and page 1 bytes 0..3.
        val uidBytes = byteArrayOf(
            bytes[0], bytes[1], bytes[2],
            bytes[4], bytes[5], bytes[6], bytes[7]
        )
        val bcc0Calc = (0x88 xor (bytes[0].toInt() and 0xFF) xor (bytes[1].toInt() and 0xFF) xor (bytes[2].toInt() and 0xFF)) and 0xFF
        val bcc1Calc = ((bytes[4].toInt() and 0xFF) xor (bytes[5].toInt() and 0xFF) xor (bytes[6].toInt() and 0xFF) xor (bytes[7].toInt() and 0xFF)) and 0xFF
        val bcc0Valid = bcc0Calc == (bytes[3].toInt() and 0xFF)
        val bcc1Valid = bcc1Calc == (bytes[8].toInt() and 0xFF)
        val staticLock = hexSpaced(bytes, 10, 2)
        val cc = hexSpaced(bytes, 12, 4)

        val layout = MfuLayout.forPageCount(pageCount)
        val userEndPage = layout?.userLast ?: (pageCount - 1)

        val pages = ArrayList<NtagPage>(pageCount)
        for (p in 0 until pageCount) {
            val off = p * 4
            val role = layout?.role(p) ?: when (p) {
                0 -> "UID0–2 / BCC0"
                1 -> "UID3–6"
                2 -> "BCC1 / Int / Lock"
                3 -> "CC (NDEF)"
                else -> "Page"
            }
            pages += NtagPage(
                index = p,
                role = role,
                hex = hexSpaced(bytes, off, 4),
                ascii = asciiPreview(bytes, off, 4)
            )
        }

        // Extract readable ASCII runs from user pages (e.g. NDEF URI/Text payloads)
        val userStart = 16
        val userEnd = minOf((userEndPage + 1) * 4, bytes.size)
        val ndefPreview = if (userEnd > userStart) {
            val runs = Regex("[\\x20-\\x7E]{4,}")
                .findAll(String(bytes, userStart, userEnd - userStart, Charsets.ISO_8859_1))
                .map { it.value.trim() }
                .filter { it.length >= 4 }
                .take(4)
                .toList()
            runs.joinToString(" · ").takeIf { it.isNotBlank() }
        } else null

        return NtagDumpSummary(
            cardLabel = label,
            totalBytes = bytes.size,
            pageCount = pageCount,
            uidHex = hexSpaced(uidBytes, 0, 7),
            bcc0Valid = bcc0Valid,
            bcc1Valid = bcc1Valid,
            staticLockHex = staticLock,
            capabilityContainerHex = cc,
            ndefPreview = ndefPreview,
            pages = pages
        )
    }

    fun inspectT55xxBytes(bytes: ByteArray): T55xxDumpSummary? {
        val label = t55xxSizes[bytes.size] ?: return null
        val blockCount = bytes.size / 4
        val block0Word = ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)
        val config = decodeT55x7Config(block0Word)

        val blocks = ArrayList<T55xxBlock>(blockCount)
        for (i in 0 until blockCount) {
            val page = if (i < 8) 0 else 1
            val blk = if (i < 8) i else i - 8
            val role = when {
                page == 0 && blk == 0 -> "Config (Block 0)"
                page == 0 && blk == 7 -> if (config.passwordMode) "Password (Block 7)" else "User / Password"
                page == 0 -> "Data (P0 B$blk)"
                page == 1 && blk == 0 -> "Traceability 1"
                page == 1 && blk == 1 -> "Traceability 2"
                else -> "Manufacturer (P1 B$blk)"
            }
            blocks += T55xxBlock(
                page = page,
                block = blk,
                index = i,
                role = role,
                hex = hexCompact(bytes, i * 4, 4)
            )
        }
        return T55xxDumpSummary(
            cardLabel = label,
            totalBytes = bytes.size,
            config = config,
            blocks = blocks
        )
    }

    /** Decodes Atmel/Microchip T5577 Block 0 configuration word using upstream `include/protocols.h` bitmasks. */
    fun decodeT55x7Config(word: Int): T55xxConfig {
        val bitrate = when (word and 0x001C_0000) {
            0x0000_0000 -> "RF/8"
            0x0004_0000 -> "RF/16"
            0x0008_0000 -> "RF/32"
            0x000C_0000 -> "RF/40"
            0x0010_0000 -> "RF/50"
            0x0014_0000 -> "RF/64"
            0x0018_0000 -> "RF/100"
            0x001C_0000 -> "RF/128"
            else -> "RF/?"
        }
        val mod = when (word and 0x0001_F000) {
            0x0000_0000 -> "Direct / NRZ"
            0x0000_1000 -> "PSK1"
            0x0000_2000 -> "PSK2"
            0x0000_3000 -> "PSK3"
            0x0000_4000 -> "FSK1"
            0x0000_5000 -> "FSK2"
            0x0000_6000 -> "FSK1a"
            0x0000_7000 -> "FSK2a"
            0x0000_8000 -> "Manchester"
            0x0001_0000 -> "Biphase"
            0x0001_8000 -> "Diphase"
            else -> "Mod 0x%02X".format((word ushr 12) and 0x1F)
        }
        val maxBlock = (word ushr 5) and 0x07
        return T55xxConfig(
            rawHex = "%08X".format(word),
            bitrateLabel = bitrate,
            modulationLabel = mod,
            maxBlock = maxBlock,
            passwordMode = (word and 0x0000_0010) != 0,
            sequenceTerminator = (word and 0x0000_0008) != 0,
            xMode = (word and 0x0002_0000) != 0,
            aorMode = (word and 0x0000_0200) != 0,
            porDelay = (word and 0x0000_0001) != 0
        )
    }

    /** Validates MIFARE Classic inverted complement nibbles in bytes 6, 7, 8. */
    fun isAccessBitsValid(b6: Int, b7: Int, b8: Int): Boolean {
        val c1Inv = b6 and 0x0F
        val c2Inv = (b6 ushr 4) and 0x0F
        val c1 = (b7 ushr 4) and 0x0F
        val c3Inv = b7 and 0x0F
        val c2 = b8 and 0x0F
        val c3 = (b8 ushr 4) and 0x0F
        return ((c1 xor c1Inv) == 0x0F) && ((c2 xor c2Inv) == 0x0F) && ((c3 xor c3Inv) == 0x0F)
    }

    private fun describeAccessBits(b6: Int, b7: Int, b8: Int): String {
        if (b6 == 0xFF && b7 == 0x07 && b8 == 0x80) return "Factory transport (Key A/B R/W)"
        if (b6 == 0x78 && b7 == 0x77 && b8 == 0x88) return "Read-only Key A · Write Key B (MAD/NDEF)"
        if (b6 == 0x7F && b7 == 0x07 && b8 == 0x88) return "Data R/W A/B · Trailer Key B only"
        if (b6 == 0x08 && b7 == 0x77 && b8 == 0x8F) return "Value block · Read/Dec A/B · Write Key B"
        val c1 = (b7 ushr 4) and 0x0F
        val c2 = b8 and 0x0F
        val c3 = (b8 ushr 4) and 0x0F
        val bits = (0..3).joinToString(" ") { grp ->
            val a = (c1 ushr grp) and 1
            val b = (c2 ushr grp) and 1
            val c = (c3 ushr grp) and 1
            "$a$b$c"
        }
        return "Valid C1C2C3: $bits"
    }

    private fun asciiPreview(bytes: ByteArray, offset: Int, len: Int): String =
        buildString(len) {
            for (i in offset until offset + len) {
                val c = bytes[i].toInt() and 0xFF
                append(if (c in 32..126) c.toChar() else '.')
            }
        }

    fun hexCompact(bytes: ByteArray, offset: Int, len: Int): String =
        buildString(len * 2) {
            for (i in offset until offset + len) {
                append("%02X".format(bytes[i].toInt() and 0xFF))
            }
        }

    fun hexSpaced(bytes: ByteArray, offset: Int, len: Int): String =
        buildString(len * 3) {
            for (i in offset until offset + len) {
                if (i > offset) append(' ')
                append("%02X".format(bytes[i].toInt() and 0xFF))
            }
        }
}
