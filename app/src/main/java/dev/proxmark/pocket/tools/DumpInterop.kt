package dev.proxmark.pocket.tools

import java.io.File
import org.json.JSONObject

data class FlipperRfidCard(
    val keyType: String,
    val dataHex: String,
    val compactHex: String,
    val cloneCommand: String?,
    val simCommand: String?,
    val note: String? = null
)

/** Card bytes plus the offsets the source file marked as unread; those bytes hold 0 in [bytes]. */
class ParsedDump(val bytes: ByteArray, val unknown: Set<Int> = emptySet())

enum class DumpExportFormat(val label: String, val extension: String) {
    BIN("Binary (.bin)", "bin"),
    ICEMAN_JSON("Iceman (.json)", "json"),
    EML("Emulator (.eml)", "eml"),
    FLIPPER_NFC("Flipper (.nfc)", "nfc"),
    MCT("MCT (.mct)", "mct")
}

/**
 * Cross-ecosystem dump import/export and recovered key extractor supporting:
 * - Upstream RRG/Iceman `.json` dumps (`mfc v2`, `mfc v3`, `mfu`, `t55x7`, `t5555`)
 * - Upstream 56-byte-prefixed MFU binary dumps (`mfu_dump_t`)
 * - Flipper Zero `.nfc` (MIFARE Classic + NTAG/Ultralight) & `.rfid` (LF 125 kHz) files
 * - MIFARE Classic Tool `.mct` sector dumps
 * - Automatic extraction of recovered 6-byte MIFARE Classic keys from dumps & `*-key.bin` files
 */
object DumpInterop {
    private const val ICEMAN_MFU_PREFIX_BYTES = 56
    /** JSON field listing byte offsets that were never read, for the ones `??` cannot mark. The client ignores it. */
    const val UNREAD_FIELD = "PocketUnreadBytes"
    private val mifareDumpSizes = setOf(320, 1024, 1152, 2048, 4096)
    /** Far beyond any Flipper key: keeps a hostile file from filling the memory or the screen. */
    private const val MAX_RFID_TEXT = 65_536
    private const val MAX_RFID_DATA = 256
    private val validNtagBodySizes = setOf(64, 80, 164, 168, 180, 192, 224, 240, 304, 540, 924, 936)

    /** Length of the client's `mfu_dump_t` header at the start of [bytes], or 0 when there is none. */
    fun mfuHeaderLength(bytes: ByteArray): Int {
        val body = bytes.size - ICEMAN_MFU_PREFIX_BYTES
        if (body <= 0 || body % 4 != 0) return 0
        val bccAfterHeader = DumpType.hasUltralightBcc(bytes, ICEMAN_MFU_PREFIX_BYTES)
        val pagesFieldMatches = (bytes[11].toInt() and 0xFF) == body / 4 - 1
        val present = (pagesFieldMatches && (bccAfterHeader || !DumpType.hasUltralightBcc(bytes))) ||
            (body in validNtagBodySizes && bccAfterHeader)
        // A MIFARE Classic dump whose manufacturer byte 11 happens to fit is not an Ultralight with a header.
        if (bytes.size in mifareDumpSizes && !bccAfterHeader) return 0
        return if (present) ICEMAN_MFU_PREFIX_BYTES else 0
    }

    fun stripIcemanMfuHeaderIfPresent(bytes: ByteArray): ByteArray {
        val header = mfuHeaderLength(bytes)
        return if (header > 0) bytes.copyOfRange(header, bytes.size) else bytes
    }

    /** Parses upstream Iceman JSON dump files (`mfc v2`, `mfc v3`, `mfu`, `t55x7`, `t5555`) into raw card bytes. */
    fun parseIcemanJson(text: String): ByteArray? = parseIcemanJsonDetailed(text)?.bytes

    /** Like [parseIcemanJson], reporting blocks missing from the file as unknown. */
    fun parseIcemanJsonDetailed(text: String): ParsedDump? = runCatching {
        val root = JSONObject(text)
        val blocksObj = root.optJSONObject("blocks") ?: return@runCatching null
        val indexed = mutableListOf<Pair<Int, String>>()
        val keys = blocksObj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val idx = k.toIntOrNull()?.takeIf { it in 0..4095 } ?: continue
            val hex = blocksObj.optString(k, "").replace(" ", "")
            if (hex.isNotEmpty()) indexed += idx to hex
        }
        if (indexed.isEmpty()) return@runCatching null
        indexed.sortBy { it.first }
        val blockSize = indexed.first().second.length / 2
        if (blockSize !in setOf(4, 8, 16, 32)) return@runCatching null
        val parsed = assemble(indexed, blockSize, indexed.last().first + 1) ?: return@runCatching null
        val listed = parseRanges(root.optString(UNREAD_FIELD), parsed.bytes.size)
        if (listed.isEmpty()) return@runCatching parsed
        for (offset in listed) parsed.bytes[offset] = 0
        ParsedDump(parsed.bytes, parsed.unknown + listed)
    }.getOrNull()

    /** `54-59,64` for the given offsets. */
    fun formatRanges(offsets: Set<Int>): String {
        val runs = ArrayList<IntRange>()
        for (offset in offsets.sorted()) {
            val last = runs.lastOrNull()
            if (last != null && offset == last.last + 1) runs[runs.size - 1] = last.first..offset
            else runs += offset..offset
        }
        return runs.joinToString(",") { if (it.first == it.last) "${it.first}" else "${it.first}-${it.last}" }
    }

    fun parseRanges(text: String, size: Int): Set<Int> {
        // a BitSet, so that a file repeating a range over the whole dump thousands of times costs little
        val marked = java.util.BitSet()
        for (part in text.splitToSequence(',')) {
            val first = maxOf(0, part.substringBefore('-').trim().toIntOrNull() ?: continue)
            val last = minOf(part.substringAfter('-').trim().toIntOrNull() ?: continue, size - 1)
            if (first <= last) marked.set(first, last + 1)
        }
        return buildSet {
            var offset = marked.nextSetBit(0)
            while (offset >= 0) {
                add(offset)
                offset = marked.nextSetBit(offset + 1)
            }
        }
    }

    /** True for the Key A and Key B bytes of a MIFARE Classic sector trailer. */
    fun isMifareKeyOffset(offset: Int): Boolean {
        val block = offset / 16
        val trailer = if (block < 128) block % 4 == 3 else block % 16 == 15
        val inBlock = offset % 16
        return trailer && (inBlock < 6 || inBlock >= 10)
    }

    /** Parses Flipper Zero `.nfc` files (MIFARE Classic `Block N:` or NTAG/Ultralight `Page N:`) into raw bytes. */
    fun parseFlipperNfc(text: String): ByteArray? = parseFlipperNfcDetailed(text)?.bytes

    /** Like [parseFlipperNfc], reporting `??` bytes and absent blocks as unknown. */
    fun parseFlipperNfcDetailed(text: String): ParsedDump? {
        if (!text.contains("Flipper NFC", ignoreCase = true)) return null
        val rowRe = Regex("""^(Block|Page)\s+(\d+)\s*:\s*(.+)$""", RegexOption.IGNORE_CASE)
        val blocks = mutableListOf<Pair<Int, String>>()
        val pages = mutableListOf<Pair<Int, String>>()
        var pagesTotal = 0
        var pagesRead: Int? = null

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.startsWith("Pages total:", ignoreCase = true)) {
                pagesTotal = line.substringAfter(':').trim().toIntOrNull() ?: 0
            }
            if (line.startsWith("Pages read:", ignoreCase = true)) {
                pagesRead = line.substringAfter(':').trim().toIntOrNull()?.takeIf { it >= 0 }
            }
            val m = rowRe.matchEntire(line) ?: continue
            val idx = m.groupValues[2].toIntOrNull()?.takeIf { it in 0..4095 } ?: continue
            val target = if (m.groupValues[1].equals("Block", ignoreCase = true)) blocks else pages
            target += idx to m.groupValues[3].replace(" ", "")
        }

        if (blocks.isNotEmpty()) {
            val count = blocks.maxOf { it.first } + 1
            val targetBlocks = when {
                count <= 20 -> 20
                count <= 64 -> 64
                count <= 72 -> 72
                count <= 128 -> 128
                else -> 256
            }
            return assemble(blocks, 16, targetBlocks)
        }
        if (pages.isNotEmpty()) {
            val count = maxOf(pages.maxOf { it.first } + 1, pagesTotal.coerceAtMost(256))
            val dump = assemble(pages, 4, count) ?: return null
            // Flipper reads from page 0 on and writes zeros for the rest
            val read = pagesRead?.takeIf { it < count } ?: return dump
            return ParsedDump(dump.bytes, dump.unknown + (read * 4 until count * 4))
        }
        return null
    }

    /** Rows of hex with `??` or `--` for unread bytes; rows that are absent are unread too. */
    private fun assemble(rows: List<Pair<Int, String>>, width: Int, count: Int): ParsedDump? {
        val out = ByteArray(count * width)
        val unknown = HashSet<Int>((0 until count * width).toList())
        var parsed = 0
        for ((idx, hex) in rows) {
            if (idx !in 0 until count || hex.length != width * 2) continue
            val row = parseRow(hex) ?: continue
            parsed++
            for (i in 0 until width) {
                val value = row[i] ?: continue
                out[idx * width + i] = value
                unknown.remove(idx * width + i)
            }
        }
        return if (parsed == 0) null else ParsedDump(out, unknown)
    }

    private fun parseRow(hex: String): List<Byte?>? {
        val row = ArrayList<Byte?>(hex.length / 2)
        for (pair in hex.chunked(2)) {
            if (pair.any { it == '?' || it == '-' }) {
                row += null
            } else {
                row += (pair.toIntOrNull(16) ?: return null).toByte()
            }
        }
        return row
    }

    /** Parses Flipper Zero `.rfid` LF key files into structured credentials with ready-to-run Proxmark3 clone/sim commands. */
    fun parseFlipperRfid(text: String): FlipperRfidCard? {
        if (text.length > MAX_RFID_TEXT || !text.contains("Flipper RFID", ignoreCase = true)) return null
        var keyType: String? = null
        var data: String? = null
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.startsWith("Key type:", ignoreCase = true)) {
                keyType = line.substringAfter(':').trim()
            } else if (line.startsWith("Data:", ignoreCase = true)) {
                data = line.substringAfter(':').trim().uppercase()
            }
        }
        val kt = keyType?.takeIf { it.isNotBlank() } ?: return null
        val d = data?.takeIf { it.isNotBlank() } ?: return null
        val compact = d.replace(" ", "").replace(":", "")
        if (compact.length > MAX_RFID_DATA || !compact.all { it in '0'..'9' || it in 'A'..'F' }) return null

        val type = kt.lowercase()
        val (clone, sim) = flipperCommands(type, compact)
        val note = when {
            clone != null -> null
            "h10301" in type && compact.length != 6 -> "H10301 data should be 3 bytes."
            else -> "No client command takes Flipper's $kt data as stored. Read the tag with the Proxmark " +
                "or enter the facility and card numbers in the LF commands."
        }

        return FlipperRfidCard(
            keyType = kt,
            dataHex = d,
            compactHex = compact,
            cloneCommand = clone,
            simCommand = sim,
            note = note
        )
    }

    /**
     * Clone and sim commands for a Flipper key. Its Data field holds what the Flipper decoded,
     * which for AWID, Indala and ioProx is not the raw frame the client's --raw takes. The layouts
     * are those of lib/lfrfid/protocols in the Flipper firmware.
     */
    private fun flipperCommands(type: String, hex: String): Pair<String?, String?> {
        val none: Pair<String?, String?> = null to null
        fun both(command: String, args: String): Pair<String?, String?> =
            "$command clone $args" to "$command sim $args"
        // bits counted from the start of the data, most significant first
        val bits = hex.map { it.digitToInt(16).toString(2).padStart(4, '0') }.joinToString("")
        fun value(from: Int, length: Int) = bits.substring(from, from + length).toInt(2)

        return when {
            type.contains("em410") -> {
                // EM4100/32 and /16 are slower variants, and the client cannot simulate the second
                val clock = type.substringAfter('/', "")
                when (clock) {
                    "" -> both("lf em 410x", "--id $hex")
                    "32" -> both("lf em 410x", "--clk 32 --id $hex")
                    "16" -> "lf em 410x clone --clk 16 --id $hex" to null
                    else -> none
                }
            }
            type.contains("h10301") ->
                if (hex.length == 6) both("lf hid", "-w H10301 --fc ${value(0, 8)} --cn ${value(8, 16)}") else none
            // 4 bytes: 29 bits of a 64-bit frame that starts with the preamble a0000000 1
            type.contains("indala") ->
                if (hex.length == 8) {
                    val word = "1" + bits.substring(0, 27) + "00" + bits.substring(27, 29)
                    both("lf indala", "-r a0000000%08x".format(word.toLong(2)))
                } else {
                    none
                }
            // 9 bytes: the format length, then the Wiegand bits. Only 26-bit has known fields
            type.contains("awid") ->
                if (hex.length == 18 && value(0, 8) == 26) {
                    both("lf awid", "--fmt 26 --fc ${value(9, 8)} --cn ${value(17, 16)}")
                } else {
                    none
                }
            // 4 bytes: facility code, version, card number
            type.contains("ioprox") ->
                if (hex.length == 8) {
                    both("lf io", "--vn ${value(8, 8)} --fc ${value(0, 8)} --cn ${value(16, 16)}")
                } else {
                    none
                }
            else -> none
        }
    }

    /** Parses MIFARE Classic Tool (`.mct`) dumps (`+Sector: N` followed by 32-hex lines). */
    fun parseMctText(text: String): ByteArray? = parseMctDetailed(text)?.bytes

    /** Like [parseMctText], reporting `-` bytes and absent sectors or blocks as unknown. */
    fun parseMctDetailed(text: String): ParsedDump? {
        if (!text.contains("+Sector:", ignoreCase = true)) return null
        val sectorRe = Regex("""^\+Sector:\s*(\d+)$""", RegexOption.IGNORE_CASE)
        val sectors = LinkedHashMap<Int, MutableList<String>>()
        var currentSector: Int? = null

        // a Windows editor puts a byte order mark before the first line, which is sector 0's
        for (rawLine in text.removePrefix("\uFEFF").lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val m = sectorRe.matchEntire(line)
            if (m != null) {
                currentSector = m.groupValues[1].toIntOrNull()?.takeIf { it in 0..39 }
                if (currentSector != null) sectors.getOrPut(currentSector) { mutableListOf() }
                continue
            }
            val sec = currentSector ?: continue
            // A damaged line keeps its place and reads as unknown, or the blocks after it would move up.
            sectors.getValue(sec).add(line.replace(" ", ""))
        }
        if (sectors.isEmpty()) return null
        val maxSec = sectors.keys.maxOrNull() ?: return null
        // A 1K whose higher sectors could not be read lists only the low ones too: only a Mini says it is one.
        val block0 = sectors[0]?.firstOrNull()?.let(::parseRow)
        val mini = block0?.getOrNull(5)?.toInt()?.let { it and 0x7F == 0x09 } == true
        val totalBlocks = when {
            maxSec < 5 && mini -> 20
            maxSec < 16 -> 64
            maxSec < 18 -> 72
            maxSec < 32 -> 128
            else -> 256
        }
        val rows = ArrayList<Pair<Int, String>>()
        for ((sec, blks) in sectors) {
            val startBlk = if (sec < 32) sec * 4 else 128 + (sec - 32) * 16
            val size = if (sec < 32) 4 else 16
            blks.take(size).forEachIndexed { idx, data -> rows += startBlk + idx to data }
        }
        return assemble(rows, 16, totalBlocks)
    }

    /**
     * Exports MIFARE Classic, NTAG/Ultralight, or T5577 bytes into upstream RRG/Iceman JSON format. Bytes in
     * [unknown] are written as `??`, which the client refuses to load as data, except MIFARE keys, which
     * get the client's `FF` filler. [card] overrides the `$.Card` identity fields of a MIFARE Classic dump.
     * [kind] is the identified type; without it the layout is guessed from the length.
     */
    fun toIcemanJson(
        bytes: ByteArray,
        mfuHeader: ByteArray? = null,
        unknown: Set<Int> = emptySet(),
        card: Map<String, String> = emptyMap(),
        kind: DumpKind? = null,
        /** Unread bytes the source file held a value for: written as they are, so the client loads past them. */
        standIns: Set<Int> = emptySet()
    ): String? {
        val structured = structureOf(bytes, mfuHeader, kind) ?: return null
        val classic = structured is StructuredDump.Mifare
        fun row(offset: Int, length: Int) = buildString {
            for (i in offset until offset + length) {
                append(
                    when {
                        i !in unknown || i in standIns -> "%02X".format(bytes[i].toInt() and 0xFF)
                        classic && isMifareKeyOffset(i) -> "FF"
                        else -> "??"
                    }
                )
            }
        }
        return buildString {
            appendLine("{")
            appendLine("  \"Created\": \"proxmark3\",")
            if (unknown.isNotEmpty()) appendLine("  \"$UNREAD_FIELD\": \"${formatRanges(unknown)}\",")
            when (structured) {
                is StructuredDump.Mifare -> {
                    val s = structured.summary
                    appendLine("  \"FileType\": \"mfc v2\",")
                    appendLine("  \"Card\": {")
                    val block0Read = (0 until 16).none { it in unknown }
                    val identity = buildList {
                        for ((name, read) in listOf(
                            "UID" to s.uidHex.replace(" ", ""),
                            "ATQA" to s.atqaHex.replace(" ", ""),
                            "SAK" to s.sakHex
                        )) {
                            val value = card[name] ?: read.takeIf { block0Read }
                            if (value != null) add("    \"$name\": \"$value\"")
                        }
                    }
                    if (identity.isNotEmpty()) appendLine(identity.joinToString(",\n"))
                    appendLine("  },")
                    appendLine("  \"blocks\": {")
                    val blkCount = bytes.size / 16
                    for (i in 0 until blkCount) {
                        val comma = if (i + 1 < blkCount) "," else ""
                        appendLine("    \"$i\": \"${row(i * 16, 16)}\"$comma")
                    }
                    appendLine("  },")
                    appendLine("  \"SectorKeys\": {")
                    s.sectors.forEachIndexed { idx, sec ->
                        val comma = if (idx + 1 < s.sectors.size) "," else ""
                        val at = sec.trailerBlock * 16
                        appendLine("    \"${sec.index}\": {")
                        appendLine("      \"KeyA\": \"${row(at, 6)}\",")
                        appendLine("      \"KeyB\": \"${row(at + 10, 6)}\",")
                        appendLine("      \"AccessConditions\": \"${row(at + 6, 4)}\"")
                        appendLine("    }$comma")
                    }
                    appendLine("  }")
                }
                is StructuredDump.Ntag -> {
                    val s = structured.summary
                    appendLine("  \"FileType\": \"mfu\",")
                    appendLine("  \"Card\": {")
                    val uid = "    \"UID\": \"${s.uidHex.replace(" ", "")}\""
                    if (mfuHeader == null) {
                        appendLine(uid)
                    } else {
                        appendLine("$uid,")
                        appendLine(mfuHeaderFields(mfuHeader).joinToString(",\n") { "    \"${it.first}\": \"${it.second}\"" })
                    }
                    appendLine("  },")
                    appendLine("  \"blocks\": {")
                    for (p in 0 until s.pageCount) {
                        val comma = if (p + 1 < s.pageCount) "," else ""
                        appendLine("    \"$p\": \"${row(p * 4, 4)}\"$comma")
                    }
                    appendLine("  }")
                }
                is StructuredDump.T55xx -> {
                    val s = structured.summary
                    appendLine("  \"FileType\": \"t55x7\",")
                    appendLine("  \"Card\": {")
                    appendLine("    \"ConfigBlock\": \"${s.config.rawHex}\"")
                    appendLine("  },")
                    appendLine("  \"blocks\": {")
                    s.blocks.forEachIndexed { b, _ ->
                        val comma = if (b + 1 < s.blocks.size) "," else ""
                        appendLine("    \"$b\": \"${row(b * 4, 4)}\"$comma")
                    }
                    appendLine("  }")
                }
                is StructuredDump.FlipperRfid -> return null
            }
            append("}")
        }
    }

    private fun structureOf(bytes: ByteArray, mfuHeader: ByteArray?, kind: DumpKind?): StructuredDump? = when {
        // A partly read Ultralight matches no chip size, but its header or identification says what it is.
        mfuHeader != null || kind == DumpKind.MIFARE_ULTRALIGHT ->
            DumpInspector.inspectNtagBytes(bytes, anySize = true)?.let { StructuredDump.Ntag(it) }
        kind != null -> DumpInspector.inspectAs(bytes, kind)
        else -> DumpInspector.inspectAnyBytes(bytes)
    }

    /** The `$.Card` metadata upstream writes for a `mfu_dump_t` header. */
    fun mfuHeaderFields(header: ByteArray): List<Pair<String, String>> {
        fun hex(offset: Int, length: Int) = DumpInspector.hexCompact(header, offset, length)
        return buildList {
            add("Version" to hex(0, 8))
            add("TBO_0" to hex(8, 2))
            add("TBO_1" to hex(10, 1))
            add("Signature" to hex(12, 32))
            for (i in 0..2) {
                add("Counter$i" to hex(44 + i * 4, 3))
                add("Tearing$i" to hex(47 + i * 4, 1))
            }
        }
    }

    /** Exports MIFARE Classic or NTAG/Ultralight bytes into Flipper Zero `.nfc` v4 text format. */
    fun toFlipperNfc(
        bytes: ByteArray,
        unknown: Set<Int> = emptySet(),
        mfuHeader: ByteArray? = null,
        kind: DumpKind? = null
    ): String? {
        val structured = structureOf(bytes, mfuHeader, kind)
        fun row(offset: Int, width: Int) = (offset until offset + width).joinToString(" ") {
            if (it in unknown) "??" else "%02X".format(bytes[it].toInt() and 0xFF)
        }
        return when (structured) {
            is StructuredDump.Mifare -> {
                val s = structured.summary
                // Flipper loads MINI, 1K and 4K only, so a 2K cannot be written as it is
                val mfcType = when (bytes.size) {
                    320 -> "MINI"
                    1024, 1152 -> "1K"
                    4096 -> "4K"
                    else -> return null
                }
                buildString {
                    appendLine("Filetype: Flipper NFC device")
                    appendLine("Version: 4")
                    appendLine("Device type: Mifare Classic")
                    appendLine("UID: ${s.uidHex}")
                    // Flipper prints ATQA high byte first, block 0 stores it low byte first.
                    appendLine("ATQA: ${s.atqaHex.split(' ').reversed().joinToString(" ")}")
                    appendLine("SAK: ${s.sakHex}")
                    appendLine("Mifare Classic type: $mfcType")
                    appendLine("Data format version: 2")
                    for (i in 0 until bytes.size / 16) appendLine("Block $i: ${row(i * 16, 16)}")
                }.trimEnd()
            }
            is StructuredDump.Ntag -> {
                val s = structured.summary
                // Flipper's loader requires every one of these fields; what the dump lacks is written as zeros
                val header = mfuHeader ?: ByteArray(ICEMAN_MFU_PREFIX_BYTES)
                buildString {
                    appendLine("Filetype: Flipper NFC device")
                    appendLine("Version: 4")
                    appendLine("Device type: NTAG/Ultralight")
                    appendLine("UID: ${s.uidHex}")
                    appendLine("ATQA: 00 44")
                    appendLine("SAK: 00")
                    appendLine("Data format version: 2")
                    appendLine("NTAG/Ultralight type: ${flipperUltralightType(s.pageCount, header)}")
                    appendLine("Signature: ${DumpInspector.hexSpaced(header, 12, 32)}")
                    appendLine("Mifare version: ${DumpInspector.hexSpaced(header, 0, 8)}")
                    for (i in 0..2) {
                        val at = 44 + i * 4
                        val count = (header[at].toInt() and 0xFF) or
                            ((header[at + 1].toInt() and 0xFF) shl 8) or
                            ((header[at + 2].toInt() and 0xFF) shl 16)
                        appendLine("Counter $i: $count")
                        appendLine("Tearing $i: ${DumpInspector.hexCompact(header, at + 3, 1)}")
                    }
                    appendLine("Pages total: ${s.pageCount}")
                    // Flipper loads only hex here, so what was not read is said by the count alone: the pages
                    // from the first gap on count as unread
                    val read = (0 until s.pageCount).takeWhile { p -> (p * 4 until p * 4 + 4).none { it in unknown } }.size
                    appendLine("Pages read: $read")
                    for (p in 0 until s.pageCount) {
                        val hex = (p * 4 until p * 4 + 4).joinToString(" ") {
                            if (it in unknown) "00" else "%02X".format(bytes[it].toInt() and 0xFF)
                        }
                        appendLine("Page $p: $hex")
                    }
                    appendLine("Failed authentication attempts: 0")
                }.trimEnd()
            }
            else -> null
        }
    }

    /** The chip names Flipper's loader accepts, chosen by the version's storage byte or else the page count. */
    private fun flipperUltralightType(pages: Int, header: ByteArray): String {
        // GET_VERSION: byte 2 is 03 for Ultralight and 04 for NTAG, byte 6 the storage size
        val storage = header[6].toInt() and 0xFF
        val chip = when (header[2].toInt() and 0xFF) {
            0x03 -> mapOf(0x0B to "Mifare Ultralight 11", 0x0E to "Mifare Ultralight 21")[storage]
            0x04 -> mapOf(0x0F to "NTAG213", 0x11 to "NTAG215", 0x13 to "NTAG216")[storage]
            else -> null
        }
        return chip ?: when (pages) {
            20 -> "Mifare Ultralight 11"
            41 -> "Mifare Ultralight 21"
            42 -> "NTAG203"
            44, 48 -> "Mifare Ultralight C"
            45 -> "NTAG213"
            133, 135, 143 -> "NTAG215"
            231 -> "NTAG216"
            else -> "Mifare Ultralight"
        }
    }

    /** Exports MIFARE Classic bytes into MIFARE Classic Tool (`.mct`) format. */
    fun toMctText(bytes: ByteArray, unknown: Set<Int> = emptySet()): String? {
        val summary = DumpInspector.inspectBytes(bytes) ?: return null
        fun row(block: Int) = (block * 16 until block * 16 + 16).joinToString("") {
            if (it in unknown) "--" else "%02X".format(bytes[it].toInt() and 0xFF)
        }
        return buildString {
            for (sec in summary.sectors) {
                appendLine("+Sector: ${sec.index}")
                for ((blk, _) in sec.dataBlocks) appendLine(row(blk))
                appendLine(row(sec.trailerBlock))
            }
        }.trimEnd()
    }

    /** Extracts unique non-zero 6-byte MIFARE Classic keys from a dump's sector trailers. */
    fun extractKeysFromMifareBytes(bytes: ByteArray): List<String> {
        val summary = DumpInspector.inspectBytes(bytes) ?: return emptyList()
        val out = LinkedHashSet<String>()
        for (sec in summary.sectors) {
            if (sec.keyA != "000000000000") out.add(sec.keyA)
            if (sec.keyB != "000000000000") out.add(sec.keyB)
        }
        return out.toList()
    }

    /**
     * Extracts unique non-zero 6-byte MIFARE Classic keys from either:
     * - a MIFARE Classic dump (`.bin`/`.mfd`/`.eml`/`.json`/`.nfc`/`.mct`)
     * - an upstream `*-key.bin` keyfile (60 / 192 / 384 / 480 bytes)
     * - a `.dic` text keylist
     */
    fun extractKeysFromFile(file: File): List<String> {
        if (!file.isFile) return emptyList()
        val ext = file.extension.lowercase()
        // dictionaries are read line by line, and the bundled MIFARE one is larger than any dump
        if (ext == "dic") return if (file.length() > 4_000_000L) emptyList() else KeyDictionaryStore.read(file).keys
        if (file.length() > 128_000L) return emptyList()
        // Another family's dump can be exactly as long as a MIFARE one (a LEGIC 1K, say): its bytes are not keys.
        val kind = DumpType.identify(file).kind
        if (kind !in setOf(DumpKind.MIFARE_CLASSIC, DumpKind.MIFARE_KEY_FILE, DumpKind.UNKNOWN)) return emptyList()

        if (ext == "bin" && DumpType.isKeyTableSize(file.length())) {
            val raw = runCatching { file.readBytes() }.getOrNull() ?: return emptyList()
            val out = LinkedHashSet<String>()
            for (off in raw.indices step 6) {
                if (off + 6 <= raw.size) {
                    val key = DumpInspector.hexCompact(raw, off, 6)
                    if (key != "000000000000") out.add(key)
                }
            }
            return out.toList()
        }

        val dumpBytes = DumpInspector.readDumpBytes(file) ?: return emptyList()
        return extractKeysFromMifareBytes(dumpBytes)
    }
}
