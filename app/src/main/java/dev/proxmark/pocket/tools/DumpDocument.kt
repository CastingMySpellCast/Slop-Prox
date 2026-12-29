package dev.proxmark.pocket.tools

import java.io.File
import java.util.Locale
import org.json.JSONObject

/**
 * A dump as the editor works on it: the card bytes plus whatever the source file carried beyond them,
 * so that saving does not drop metadata and unread bytes are never mistaken for zeros.
 */
class DumpDocument(
    val sourceName: String,
    val kind: DumpKind,
    val bytes: ByteArray,
    /** The client's 56-byte `mfu_dump_t` header: version, signature, counters and tearing flags. */
    val mfuHeader: ByteArray? = null,
    /** The source JSON, kept so that `$.Card` and other fields the editor does not show survive a save. */
    val json: String? = null,
    /** Offsets in [bytes] that the source never read. */
    val unknown: Set<Int> = emptySet(),
    /** Those of [unknown] that the file holds as 00 rather than marks as unread. */
    val zeroFilled: Set<Int> = emptySet()
) {
    private val isUltralight get() = kind == DumpKind.MIFARE_ULTRALIGHT
    private val isMifare get() = kind == DumpKind.MIFARE_CLASSIC
    private val rowWidth get() = if (isMifare) 16 else 4

    /** Block (or page) numbers containing unread bytes. */
    val unknownRows: List<Int> get() = unknown.map { it / rowWidth }.distinct().sorted()

    val formats: List<DumpExportFormat>
        get() = when (kind) {
            // Flipper has no 2K card type
            DumpKind.MIFARE_CLASSIC -> DumpExportFormat.entries.filter { it != DumpExportFormat.FLIPPER_NFC || bytes.size != 2048 }
            DumpKind.MIFARE_ULTRALIGHT -> listOf(
                DumpExportFormat.BIN, DumpExportFormat.ICEMAN_JSON,
                DumpExportFormat.FLIPPER_NFC, DumpExportFormat.EML
            )
            DumpKind.T55XX -> listOf(DumpExportFormat.BIN, DumpExportFormat.ICEMAN_JSON)
            else -> emptyList()
        }

    /** The format of the source file, so that a saved copy loses nothing the source had. */
    val sourceFormat: DumpExportFormat
        get() = when (sourceName.substringAfterLast('.').lowercase(Locale.US)) {
            "json" -> DumpExportFormat.ICEMAN_JSON
            "eml" -> DumpExportFormat.EML
            "nfc" -> DumpExportFormat.FLIPPER_NFC
            "mct" -> DumpExportFormat.MCT
            else -> DumpExportFormat.BIN
        }

    /** Flipper has no EV1 type, so an 18 sector dump goes out as a 1K. */
    fun cutsSectors(format: DumpExportFormat): Boolean =
        isMifare && bytes.size == 1152 && format == DumpExportFormat.FLIPPER_NFC

    /** True when [format] has no way to say that a byte was not read. */
    fun hidesUnknown(format: DumpExportFormat): Boolean =
        unknown.isNotEmpty() && format != DumpExportFormat.ICEMAN_JSON &&
            (format != DumpExportFormat.FLIPPER_NFC || isUltralight) && format != DumpExportFormat.MCT

    /** Returns a copy holding [updated]; bytes in [edited] were set by the user and are no longer unknown. */
    fun edited(updated: ByteArray, edited: IntRange): DumpDocument = DumpDocument(
        sourceName, kind, updated, mfuHeader, json, unknown.filterNot { it in edited && setBy(updated, it) }.toSet(),
        zeroFilled
    )

    /** A copy holding [updated], in which the user typed the bytes at [offsets], whatever their values. */
    fun typed(updated: ByteArray, offsets: Set<Int>): DumpDocument =
        DumpDocument(sourceName, kind, updated, mfuHeader, json, unknown - offsets, zeroFilled - offsets)

    /**
     * A block or page, and each field of a sector trailer, is applied as a whole. One left as it was stays
     * unknown, so that the zeros shown for something never read are not taken for the card's data.
     */
    private fun setBy(updated: ByteArray, offset: Int): Boolean {
        var start = offset - offset % rowWidth
        var field = 0 until rowWidth
        if (isMifare && DumpInterop.isMifareKeyOffset(start)) {
            field = when (offset - start) {
                in 0..5 -> 0..5
                in 6..9 -> 6..9
                else -> 10..15
            }
        }
        return field.any { start + it < bytes.size && updated[start + it] != bytes[start + it] }
    }

    /**
     * Bytes as written to formats that cannot express unknown values: unread keys become `FF`, the
     * client's filler for keys it does not have, and everything else stays 0.
     */
    fun filledBytes(): ByteArray {
        if (!isMifare || unknown.isEmpty()) return bytes
        val out = bytes.copyOf()
        for (offset in unknown) {
            if (DumpInterop.isMifareKeyOffset(offset)) out[offset] = 0xFF.toByte()
        }
        return out
    }

    fun export(format: DumpExportFormat): ByteArray? {
        if (format !in formats) return null
        val data = filledBytes()
        // an all zero trailer standing in for an unread one would lock its sector when written
        if (isMifare) {
            for (access in zeroFilled.filter { isAccessStart(it) && it + 4 <= data.size }) {
                if ((access until access + 4).all { data[it] == 0.toByte() }) FACTORY_ACCESS.copyInto(data, access)
            }
        }
        return when (format) {
            DumpExportFormat.BIN -> mfuHeader?.let { headerFor(it, data) + data } ?: data
            DumpExportFormat.EML -> DumpInspector.toEmlString(data, rowWidth).toByteArray(Charsets.UTF_8)
            DumpExportFormat.ICEMAN_JSON -> toJson(data)?.toByteArray(Charsets.UTF_8)
            DumpExportFormat.FLIPPER_NFC ->
                DumpInterop.toFlipperNfc(bytes, unknown, mfuHeader, kind)?.toByteArray(Charsets.UTF_8)
            DumpExportFormat.MCT -> DumpInterop.toMctText(bytes, unknown)?.toByteArray(Charsets.UTF_8)
        }
    }

    private fun isAccessStart(offset: Int): Boolean {
        val block = offset / 16
        val trailer = if (block < 128) block % 4 == 3 else block % 16 == 15
        return trailer && offset % 16 == 6
    }

    private fun headerFor(header: ByteArray, data: ByteArray): ByteArray =
        header.copyOf().also { it[11] = (data.size / 4 - 1).toByte() }

    private fun toJson(data: ByteArray): String? {
        val original = json?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (original == null) {
            return DumpInterop.toIcemanJson(
                data, mfuHeader.takeIf { isUltralight }, unknown, kind = kind, standIns = zeroFilled
            )
        }
        if (unknown.isEmpty()) original.remove(DumpInterop.UNREAD_FIELD)
        else original.put(DumpInterop.UNREAD_FIELD, DumpInterop.formatRanges(unknown))
        val source = DumpInterop.parseIcemanJsonDetailed(json)
        val before = source?.bytes ?: ByteArray(0)
        patchBlocks(original, data, before, source?.unknown.orEmpty() - unknown)
        val card = original.optJSONObject("Card")
        when {
            isMifare -> patchMifare(original, card, data, before)
            isUltralight && card != null && data.size >= 8 && changed(data, before, 0, 8) && card.has("UID") ->
                card.put("UID", hex(data, 0, 3) + hex(data, 4, 4))
            kind == DumpKind.T55XX && card != null && changed(data, before, 0, 4) && card.has("ConfigBlock") ->
                card.put("ConfigBlock", hex(data, 0, 4))
        }
        return original.toString(2)
    }

    private fun patchBlocks(root: JSONObject, data: ByteArray, before: ByteArray, nowRead: Set<Int>) {
        val blocks = root.optJSONObject("blocks") ?: JSONObject().also { root.put("blocks", it) }
        val width = rowWidth
        for (index in 0 until data.size / width) {
            val key = index.toString()
            // Blocks the file lacked are added: the client stops loading at the first gap.
            if (!blocks.has(key) || changed(data, before, index * width, width) ||
                (index * width until (index + 1) * width).any { it in nowRead }
            ) {
                blocks.put(key, row(data, index * width, width))
            }
        }
    }

    private fun patchMifare(root: JSONObject, card: JSONObject?, data: ByteArray, before: ByteArray) {
        if (card != null && changed(data, before, 0, 16)) {
            DumpInspector.mifareIdentity(data.copyOfRange(0, 16))?.let { identity ->
                if (card.has("UID")) card.put("UID", hex(identity.uid, 0, identity.uid.size))
                if (card.has("SAK")) card.put("SAK", "%02X".format(identity.sak))
                if (card.has("ATQA")) card.put("ATQA", hex(identity.atqa, 0, 2))
            }
        }
        val sectorKeys = root.optJSONObject("SectorKeys") ?: return
        val summary = DumpInspector.inspectBytes(data) ?: return
        for (sector in summary.sectors) {
            val offset = sector.trailerBlock * 16
            val entry = sectorKeys.optJSONObject(sector.index.toString()) ?: continue
            if (!changed(data, before, offset, 16)) continue
            entry.put("KeyA", hex(data, offset, 6))
            entry.put("KeyB", hex(data, offset + 10, 6))
            if (changed(data, before, offset + 6, 4)) {
                entry.put("AccessConditions", hex(data, offset + 6, 4))
                // The descriptions belong to the old access bytes; `hf mf view` derives them anyway.
                entry.remove("AccessConditionsText")
            }
        }
    }

    /** Hex for the JSON, keeping `??` on bytes that are still unread. */
    private fun row(data: ByteArray, offset: Int, length: Int): String = (offset until offset + length).joinToString("") {
        if (it in unknown && it !in zeroFilled && !(isMifare && DumpInterop.isMifareKeyOffset(it))) "??" else hex(data, it, 1)
    }

    private fun changed(data: ByteArray, before: ByteArray, offset: Int, length: Int): Boolean =
        (offset until offset + length).any { it >= before.size || data[it] != before[it] }

    private fun hex(data: ByteArray, offset: Int, length: Int): String = DumpInspector.hexCompact(data, offset, length)

    /** What a field says for [length] bytes at [offset]: the bytes, and which of them the user typed. */
    class Field(val bytes: ByteArray, val typed: Set<Int>) {
        fun into(target: ByteArray, offset: Int) = bytes.copyInto(target, offset)
    }

    /**
     * Reads a hex field over [length] bytes at [offset]. `??` stands for a byte that was never read and keeps
     * it unread; it is not accepted anywhere else. Null when the field is not that.
     */
    fun field(offset: Int, length: Int, text: String): Field? {
        val hex = text.replace(" ", "")
        if (hex.length != length * 2 || offset < 0 || offset + length > bytes.size) return null
        val out = bytes.copyOfRange(offset, offset + length)
        val typed = HashSet<Int>()
        for (i in 0 until length) {
            val pair = hex.substring(i * 2, i * 2 + 2)
            if (pair == "??") {
                if (offset + i !in unknown) return null
                continue
            }
            out[i] = (DumpInspector.parseHexBytes(pair, 1) ?: return null)[0]
            typed += offset + i
        }
        return Field(out, typed)
    }

    companion object {
        private val EDITABLE = setOf(DumpKind.MIFARE_CLASSIC, DumpKind.MIFARE_ULTRALIGHT, DumpKind.T55XX)
        /** Formats that describe a card, whatever their fields say about its type. */
        internal val CARD_ONLY_FORMATS = setOf("json", "nfc", "mct")

        /**
         * Loads MIFARE Classic, Ultralight and T55x7 dumps; other types have no editable form. An unidentified
         * file is taken for a dump only when its format can hold nothing else: the length of a binary proves
         * nothing, and a key file read as a card could be written to one.
         */
        fun load(file: File, identity: DumpIdentity = DumpType.identify(file)): DumpDocument? {
            val kind = identity.kind.takeIf { it != DumpKind.UNKNOWN }
            if (kind != null && kind !in EDITABLE) return null
            if (!file.isFile || file.length() > 524_288L) return null
            val extension = file.extension.lowercase(Locale.US)
            val text by lazy { file.readText() }
            var header: ByteArray? = null
            var json: String? = null
            val parsed: ParsedDump = runCatching {
                when (extension) {
                    "bin", "mfd", "dump", "eml" -> {
                        val raw = if (extension == "eml") DumpInspector.parseEmlBytes(text) else file.readBytes()
                        raw?.let { all ->
                            val length = DumpInterop.mfuHeaderLength(all)
                            if (length > 0 && kind != DumpKind.MIFARE_CLASSIC) header = all.copyOfRange(0, length)
                            ParsedDump(if (header != null) all.copyOfRange(length, all.size) else all)
                        }
                    }
                    "json" -> {
                        json = text
                        DumpInterop.parseIcemanJsonDetailed(text)?.also { dump ->
                            header = mfuHeaderFromJson(text, dump.bytes.size)
                        }
                    }
                    "nfc" -> DumpInterop.parseFlipperNfcDetailed(text)?.also { dump ->
                        header = mfuHeaderFromFlipper(text, dump.bytes.size)
                    }
                    "mct" -> DumpInterop.parseMctDetailed(text)
                    else -> null
                }
            }.getOrNull() ?: return null
            if (kind == null && extension !in CARD_ONLY_FORMATS) return null
            val resolved = kind ?: when (DumpInspector.inspectAnyBytes(parsed.bytes)) {
                is StructuredDump.Mifare -> DumpKind.MIFARE_CLASSIC
                is StructuredDump.Ntag -> DumpKind.MIFARE_ULTRALIGHT
                is StructuredDump.T55xx -> DumpKind.T55XX
                else -> return null
            }
            val zeros = if (resolved == DumpKind.MIFARE_CLASSIC) {
                val gaps = DumpGaps.unread(file).filter { it < parsed.bytes.size }
                DumpInspector.unreadClassic(parsed.bytes) + gaps - parsed.unknown
            } else emptySet()
            return DumpDocument(
                file.name, resolved, parsed.bytes,
                header.takeIf { resolved == DumpKind.MIFARE_ULTRALIGHT }, json, parsed.unknown + zeros, zeros
            )
        }

        private val FACTORY_ACCESS = byteArrayOf(0xFF.toByte(), 0x07, 0x80.toByte(), 0x69)

        private fun mfuHeaderFromJson(text: String, size: Int): ByteArray? {
            val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
            if (root.optString("FileType") != "mfu") return null
            val card = root.optJSONObject("Card") ?: return null
            val header = ByteArray(56)
            fun put(name: String, offset: Int, length: Int): Boolean {
                val value = DumpInspector.parseHexBytes(card.optString(name), length) ?: return false
                value.copyInto(header, offset)
                return true
            }
            var found = put("Version", 0, 8)
            found = put("TBO_0", 8, 2) || found
            found = put("TBO_1", 10, 1) || found
            found = put("Signature", 12, 32) || found
            for (i in 0..2) {
                found = put("Counter$i", 44 + i * 4, 3) || found
                found = put("Tearing$i", 47 + i * 4, 1) || found
            }
            header[11] = (size / 4 - 1).toByte()
            return header.takeIf { found }
        }

        private fun mfuHeaderFromFlipper(text: String, size: Int): ByteArray? {
            fun value(label: String): String? =
                Regex("(?im)^$label:\\s*(.+?)\\s*$").find(text)?.groupValues?.get(1)
            val header = ByteArray(56)
            var found = false
            fun put(label: String, offset: Int, length: Int) {
                val bytes = value(label)?.let { DumpInspector.parseHexBytes(it, length) } ?: return
                bytes.copyInto(header, offset)
                found = true
            }
            put("Mifare version", 0, 8)
            put("Signature", 12, 32)
            for (i in 0..2) {
                value("Counter $i")?.toIntOrNull()?.let { count ->
                    for (byte in 0..2) header[44 + i * 4 + byte] = (count ushr (8 * byte)).toByte()
                    found = true
                }
                put("Tearing $i", 47 + i * 4, 1)
            }
            header[11] = (size / 4 - 1).toByte()
            return header.takeIf { found }
        }
    }
}
