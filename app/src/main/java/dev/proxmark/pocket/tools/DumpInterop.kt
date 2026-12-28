package dev.proxmark.pocket.tools

import java.io.File
import org.json.JSONObject

data class FlipperRfidCard(
    val keyType: String,
    val dataHex: String,
    val compactHex: String,
    val cloneCommand: String?,
    val simCommand: String?
)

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
    private val validNtagBodySizes = setOf(64, 80, 164, 180, 192, 540, 924)
    private val validMfcKeyBinSizes = setOf(60, 192, 384, 480) // Mini (5), 1K (16), 2K (32), 4K (40) * 12 B

    fun stripIcemanMfuHeaderIfPresent(bytes: ByteArray): ByteArray {
        val bodyLen = bytes.size - ICEMAN_MFU_PREFIX_BYTES
        if (bytes.size > ICEMAN_MFU_PREFIX_BYTES && bodyLen in validNtagBodySizes) {
            return bytes.copyOfRange(ICEMAN_MFU_PREFIX_BYTES, bytes.size)
        }
        return bytes
    }

    /** Parses upstream Iceman JSON dump files (`mfc v2`, `mfc v3`, `mfu`, `t55x7`, `t5555`) into raw card bytes. */
    fun parseIcemanJson(text: String): ByteArray? = runCatching {
        val root = JSONObject(text)
        val blocksObj = root.optJSONObject("blocks") ?: return@runCatching null
        val indexed = mutableListOf<Pair<Int, ByteArray>>()
        val keys = blocksObj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val idx = k.toIntOrNull() ?: continue
            val hex = blocksObj.optString(k, "").trim()
            if (hex.isEmpty() || hex.length % 2 != 0) continue
            val parsed = DumpInspector.parseHexBytes(hex, hex.length / 2) ?: continue
            indexed += idx to parsed
        }
        if (indexed.isEmpty()) return@runCatching null
        indexed.sortBy { it.first }
        val blockSize = indexed.first().second.size
        if (blockSize != 16 && blockSize != 4) return@runCatching null
        val maxIdx = indexed.last().first
        val out = ByteArray((maxIdx + 1) * blockSize)
        for ((idx, blk) in indexed) {
            if (blk.size == blockSize) {
                System.arraycopy(blk, 0, out, idx * blockSize, blockSize)
            }
        }
        out
    }.getOrNull()

    /** Parses Flipper Zero `.nfc` files (MIFARE Classic `Block N:` or NTAG/Ultralight `Page N:`) into raw bytes. */
    fun parseFlipperNfc(text: String): ByteArray? {
        if (!text.contains("Flipper NFC", ignoreCase = true)) return null
        val blockRe = Regex("""^Block\s+(\d+)\s*:\s*(.+)$""", RegexOption.IGNORE_CASE)
        val pageRe = Regex("""^Page\s+(\d+)\s*:\s*(.+)$""", RegexOption.IGNORE_CASE)
        val blocks = mutableListOf<Pair<Int, ByteArray>>()
        val pages = mutableListOf<Pair<Int, ByteArray>>()

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            blockRe.matchEntire(line)?.let { m ->
                val idx = m.groupValues[1].toIntOrNull() ?: return@let
                val normalized = m.groupValues[2].replace("?", "0")
                DumpInspector.parseHexBytes(normalized, 16)?.let { blocks += idx to it }
            }
            pageRe.matchEntire(line)?.let { m ->
                val idx = m.groupValues[1].toIntOrNull() ?: return@let
                val normalized = m.groupValues[2].replace("?", "0")
                DumpInspector.parseHexBytes(normalized, 4)?.let { pages += idx to it }
            }
        }

        if (blocks.isNotEmpty()) {
            blocks.sortBy { it.first }
            val count = blocks.last().first + 1
            val targetBlocks = when {
                count <= 20 -> 20
                count <= 64 -> 64
                count <= 128 -> 128
                else -> 256
            }
            val out = ByteArray(targetBlocks * 16)
            for ((idx, blk) in blocks) {
                if (idx in 0 until targetBlocks) System.arraycopy(blk, 0, out, idx * 16, 16)
            }
            return out
        }

        if (pages.isNotEmpty()) {
            pages.sortBy { it.first }
            val count = pages.last().first + 1
            val out = ByteArray(count * 4)
            for ((idx, pg) in pages) {
                if (idx in 0 until count) System.arraycopy(pg, 0, out, idx * 4, 4)
            }
            return out
        }
        return null
    }

    /** Parses Flipper Zero `.rfid` LF key files into structured credentials with ready-to-run Proxmark3 clone/sim commands. */
    fun parseFlipperRfid(text: String): FlipperRfidCard? {
        if (!text.contains("Flipper RFID", ignoreCase = true)) return null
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
        if (!compact.all { it in '0'..'9' || it in 'A'..'F' }) return null

        val (clone, sim) = flipperCommands(kt.lowercase(), compact)

        return FlipperRfidCard(
            keyType = kt,
            dataHex = d,
            compactHex = compact,
            cloneCommand = clone,
            simCommand = sim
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
    fun parseMctText(text: String): ByteArray? {
        if (!text.contains("+Sector:", ignoreCase = true)) return null
        val sectorRe = Regex("""^\+Sector:\s*(\d+)$""", RegexOption.IGNORE_CASE)
        val sectors = LinkedHashMap<Int, MutableList<ByteArray>>()
        var currentSector: Int? = null

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val m = sectorRe.matchEntire(line)
            if (m != null) {
                currentSector = m.groupValues[1].toIntOrNull()
                if (currentSector != null) sectors.getOrPut(currentSector) { mutableListOf() }
                continue
            }
            val sec = currentSector ?: continue
            val cleaned = line.replace("-", "0").replace("?", "0")
            DumpInspector.parseHexBytes(cleaned, 16)?.let { blk ->
                sectors.getOrPut(sec) { mutableListOf() }.add(blk)
            }
        }
        if (sectors.isEmpty()) return null
        val maxSec = sectors.keys.maxOrNull() ?: return null
        val totalBytes = when {
            maxSec < 5 -> 320
            maxSec < 16 -> 1024
            maxSec < 32 -> 2048
            else -> 4096
        }
        val out = ByteArray(totalBytes)
        for ((sec, blks) in sectors) {
            val startBlk = if (sec < 32) sec * 4 else 128 + (sec - 32) * 16
            blks.forEachIndexed { idx, data ->
                val off = (startBlk + idx) * 16
                if (off + 16 <= out.size) System.arraycopy(data, 0, out, off, 16)
            }
        }
        return out
    }

    /** Exports MIFARE Classic, NTAG/Ultralight, or T5577 bytes into upstream RRG/Iceman JSON format. */
    fun toIcemanJson(bytes: ByteArray): String? {
        val structured = DumpInspector.inspectAnyBytes(bytes) ?: return null
        return buildString {
            appendLine("{")
            appendLine("  \"Created\": \"proxmark3\",")
            when (structured) {
                is StructuredDump.Mifare -> {
                    val s = structured.summary
                    appendLine("  \"FileType\": \"mfc v2\",")
                    appendLine("  \"Card\": {")
                    appendLine("    \"UID\": \"${s.uidHex.replace(" ", "")}\",")
                    appendLine("    \"ATQA\": \"${s.atqaHex.replace(" ", "")}\",")
                    appendLine("    \"SAK\": \"${s.sakHex}\"")
                    appendLine("  },")
                    appendLine("  \"blocks\": {")
                    val blkCount = bytes.size / 16
                    for (i in 0 until blkCount) {
                        val comma = if (i + 1 < blkCount) "," else ""
                        appendLine("    \"$i\": \"${DumpInspector.hexCompact(bytes, i * 16, 16)}\"$comma")
                    }
                    appendLine("  },")
                    appendLine("  \"SectorKeys\": {")
                    s.sectors.forEachIndexed { idx, sec ->
                        val comma = if (idx + 1 < s.sectors.size) "," else ""
                        val acc = sec.accessBytes.replace(" ", "") + sec.userByte
                        appendLine("    \"${sec.index}\": {")
                        appendLine("      \"KeyA\": \"${sec.keyA}\",")
                        appendLine("      \"KeyB\": \"${sec.keyB}\",")
                        appendLine("      \"AccessConditions\": \"$acc\"")
                        appendLine("    }$comma")
                    }
                    appendLine("  }")
                }
                is StructuredDump.Ntag -> {
                    val s = structured.summary
                    appendLine("  \"FileType\": \"mfu\",")
                    appendLine("  \"Card\": {")
                    appendLine("    \"UID\": \"${s.uidHex.replace(" ", "")}\"")
                    appendLine("  },")
                    appendLine("  \"blocks\": {")
                    for (p in 0 until s.pageCount) {
                        val comma = if (p + 1 < s.pageCount) "," else ""
                        appendLine("    \"$p\": \"${DumpInspector.hexCompact(bytes, p * 4, 4)}\"$comma")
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
                        appendLine("    \"$b\": \"${DumpInspector.hexCompact(bytes, b * 4, 4)}\"$comma")
                    }
                    appendLine("  }")
                }
                is StructuredDump.FlipperRfid -> return null
            }
            append("}")
        }
    }

    /** Exports MIFARE Classic or NTAG/Ultralight bytes into Flipper Zero `.nfc` v4 text format. */
    fun toFlipperNfc(bytes: ByteArray): String? {
        return when (val structured = DumpInspector.inspectAnyBytes(bytes)) {
            is StructuredDump.Mifare -> {
                val s = structured.summary
                val mfcType = when (bytes.size) {
                    320 -> "MINI"
                    1024 -> "1K"
                    2048 -> "2K"
                    else -> "4K"
                }
                buildString {
                    appendLine("Filetype: Flipper NFC device")
                    appendLine("Version: 4")
                    appendLine("Device type: Mifare Classic")
                    appendLine("UID: ${s.uidHex}")
                    appendLine("ATQA: ${s.atqaHex}")
                    appendLine("SAK: ${s.sakHex}")
                    appendLine("Mifare Classic type: $mfcType")
                    appendLine("Data format version: 2")
                    val totalBlocks = bytes.size / 16
                    for (i in 0 until totalBlocks) {
                        appendLine("Block $i: ${DumpInspector.hexSpaced(bytes, i * 16, 16)}")
                    }
                }.trimEnd()
            }
            is StructuredDump.Ntag -> {
                val s = structured.summary
                buildString {
                    appendLine("Filetype: Flipper NFC device")
                    appendLine("Version: 4")
                    appendLine("Device type: NTAG/Ultralight")
                    appendLine("UID: ${s.uidHex}")
                    appendLine("ATQA: 00 44")
                    appendLine("SAK: 00")
                    appendLine("Pages total: ${s.pageCount}")
                    appendLine("Pages read: ${s.pageCount}")
                    for (p in 0 until s.pageCount) {
                        appendLine("Page $p: ${DumpInspector.hexSpaced(bytes, p * 4, 4)}")
                    }
                }.trimEnd()
            }
            else -> null
        }
    }

    /** Exports MIFARE Classic bytes into MIFARE Classic Tool (`.mct`) format. */
    fun toMctText(bytes: ByteArray): String? {
        val summary = DumpInspector.inspectBytes(bytes) ?: return null
        return buildString {
            for (sec in summary.sectors) {
                appendLine("+Sector: ${sec.index}")
                for ((blk, _) in sec.dataBlocks) {
                    appendLine(DumpInspector.hexCompact(bytes, blk * 16, 16))
                }
                appendLine(DumpInspector.hexCompact(bytes, sec.trailerBlock * 16, 16))
            }
        }.trimEnd()
    }

    fun exportBytes(bytes: ByteArray, format: DumpExportFormat): ByteArray? = when (format) {
        DumpExportFormat.BIN -> bytes
        DumpExportFormat.EML -> {
            val rowWidth = if (DumpInspector.inspectBytes(bytes) != null) 16 else 4
            DumpInspector.toEmlString(bytes, rowWidth).toByteArray(Charsets.UTF_8)
        }
        DumpExportFormat.ICEMAN_JSON -> toIcemanJson(bytes)?.toByteArray(Charsets.UTF_8)
        DumpExportFormat.FLIPPER_NFC -> toFlipperNfc(bytes)?.toByteArray(Charsets.UTF_8)
        DumpExportFormat.MCT -> toMctText(bytes)?.toByteArray(Charsets.UTF_8)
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
        if (!file.isFile || file.length() > 128_000L) return emptyList()
        val ext = file.extension.lowercase()
        if (ext == "dic") return KeyDictionaryStore.read(file).keys

        if (ext == "bin" && file.length().toInt() in validMfcKeyBinSizes) {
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
