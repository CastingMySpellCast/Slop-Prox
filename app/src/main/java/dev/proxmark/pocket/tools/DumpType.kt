package dev.proxmark.pocket.tools

import java.io.File
import java.util.Locale
import org.json.JSONObject

/** What a vault file holds, at the granularity the client has commands for. */
enum class DumpKind(val label: String) {
    MIFARE_CLASSIC("MIFARE Classic"),
    MIFARE_ULTRALIGHT("Ultralight / NTAG"),
    DESFIRE("MIFARE DESFire"),
    DESFIRE_KEYS("DESFire keys"),
    MIFARE_PLUS_KEYS("MIFARE Plus keys"),
    NTAG424("NTAG 424"),
    ICLASS("iCLASS / PicoPass"),
    ISO15693("ISO 15693"),
    ISO14B("ISO 14443-B"),
    LEGIC("LEGIC Prime"),
    FELICA("FeliCa"),
    TOPAZ("Topaz"),
    FUDAN("Fudan"),
    XEROX("Xerox"),
    CEPAS("CEPAS"),
    CALYPSO("Calypso"),
    CHINA_TRANSIT("China transit"),
    CRYPTORF("CryptoRF"),
    LTO("LTO"),
    T55XX("T55x7"),
    T5555("T5555 / Q5"),
    EM4X05("EM4205 / EM4305"),
    EM4X69("EM4469 / EM4569"),
    EM4X50("EM4x50"),
    HITAG1("Hitag 1"),
    HITAG2("Hitag 2"),
    HITAGS("Hitag S"),
    HITAGU("Hitag µ"),
    HITAG3("Hitag 3"),
    HITAGAES("Hitag AES"),
    HITAGPRO("Hitag Pro"),
    HID_CREDENTIAL("HID credential"),
    NDEF("NDEF"),
    MIFARE_KEY_FILE("Key file"),
    KEY_DICTIONARY("Key dictionary"),
    NONCES("Nonces"),
    FLIPPER_RFID("Flipper LF key"),
    TAGINFO("TagInfo scan"),
    PM3_SAMPLES("Signal samples"),
    TRACE("Trace"),
    SCRIPT("Script"),
    SETTINGS("Client settings"),
    UNKNOWN("Unrecognised")
}

/** How certain an identification is; [SIZE] means nothing but the length pointed at the type. */
enum class IdentitySource(val label: String) {
    FILE_TYPE("JSON FileType"),
    FILE_FORMAT("file format"),
    FILE_NAME("client file name"),
    CONTENT("content"),
    SIZE("size only"),
    NONE("not identified")
}

data class DumpIdentity(
    val kind: DumpKind,
    val source: IdentitySource,
    val fileType: String? = null
) {
    val isGuess: Boolean get() = source == IdentitySource.SIZE
}

/** Identifies vault files the way the client would: JSON `FileType`, extension, its own names, then content. */
object DumpType {

    private const val MAX_CONTENT_BYTES = 4L * 1024 * 1024
    private val mifareSizes = setOf(320, 1024, 1152, 2048, 4096)
    // 6 byte keys A and B for 5, 16, 17 (FM11RF08S), 18, 32 or 40 sectors
    private val keyTableSizes = setOf(60, 192, 204, 216, 384, 480)
    fun isKeyTableSize(bytes: Long): Boolean = bytes in 0..480 && bytes.toInt() in keyTableSizes
    /** Lengths of the client's ISO 15693 memory structure, the only `.bin` form it reads. */
    val ISO15693_STRUCT_SIZES = setOf(2139, 2235, 2236, 2331, 2332)

    private val fileTypes = mapOf(
        "mfc v2" to DumpKind.MIFARE_CLASSIC,
        "mfc v3" to DumpKind.MIFARE_CLASSIC,
        "mfc" to DumpKind.MIFARE_CLASSIC,
        "fudan" to DumpKind.FUDAN,
        "mfu" to DumpKind.MIFARE_ULTRALIGHT,
        "mfdes v1" to DumpKind.DESFIRE,
        "mfdes" to DumpKind.DESFIRE_KEYS,
        "mfdes v2" to DumpKind.DESFIRE_KEYS,
        "mfpkeys" to DumpKind.MIFARE_PLUS_KEYS,
        "iclass" to DumpKind.ICLASS,
        "15693" to DumpKind.ISO15693,
        "15693 v2" to DumpKind.ISO15693,
        "15693 v3" to DumpKind.ISO15693,
        "15693 v4" to DumpKind.ISO15693,
        "15693 v5" to DumpKind.ISO15693,
        "14b v2" to DumpKind.ISO14B,
        "14b ct" to DumpKind.ISO14B,
        "14b" to DumpKind.ISO14B,
        "legic" to DumpKind.LEGIC,
        "legic v2" to DumpKind.LEGIC,
        "topaz" to DumpKind.TOPAZ,
        "lto" to DumpKind.LTO,
        "cryptorf" to DumpKind.CRYPTORF,
        "cepas" to DumpKind.CEPAS,
        "china-transit" to DumpKind.CHINA_TRANSIT,
        "t55x7" to DumpKind.T55XX,
        "t5555" to DumpKind.T5555,
        "EM4205/EM4305" to DumpKind.EM4X05,
        "EM4469/EM4569" to DumpKind.EM4X69,
        "EM4X50" to DumpKind.EM4X50,
        "hitag1" to DumpKind.HITAG1,
        "hitag2" to DumpKind.HITAG2,
        "hitags" to DumpKind.HITAGS,
        "hitagu" to DumpKind.HITAGU,
        "hitag3" to DumpKind.HITAG3,
        "hitagaes" to DumpKind.HITAGAES,
        "hitagpro" to DumpKind.HITAGPRO,
        "hid credential" to DumpKind.HID_CREDENTIAL,
        "ndef" to DumpKind.NDEF,
        "fm11rf08s_nonces" to DumpKind.NONCES,
        "fm11rf08s_nonces_with_data" to DumpKind.NONCES,
        "settings" to DumpKind.SETTINGS
    )

    /** Prefixes the client gives the files it writes (`hf mf dump` etc.). Longest match wins. */
    private val namePrefixes = listOf(
        "hf-mfdes-" to DumpKind.DESFIRE,
        "hf-mfu-" to DumpKind.MIFARE_ULTRALIGHT,
        "hf-mfp-" to DumpKind.MIFARE_CLASSIC,
        "hf-mf-" to DumpKind.MIFARE_CLASSIC,
        "hf-ntag424-" to DumpKind.NTAG424,
        "hf-iclass-" to DumpKind.ICLASS,
        "hf-15-" to DumpKind.ISO15693,
        "hf-14b-" to DumpKind.ISO14B,
        "hf-legic-" to DumpKind.LEGIC,
        "hf-felica-" to DumpKind.FELICA,
        "hf-topaz-" to DumpKind.TOPAZ,
        "hf-fudan-" to DumpKind.FUDAN,
        "hf-xerox-" to DumpKind.XEROX,
        "hf-cepas-" to DumpKind.CEPAS,
        "hf-calypso-" to DumpKind.CALYPSO,
        "hf-gp-transit-" to DumpKind.CHINA_TRANSIT,
        "hf-cryptorf-" to DumpKind.CRYPTORF,
        "hf-lto-" to DumpKind.LTO,
        "lf-t55xx" to DumpKind.T55XX,
        "lf-4x05-" to DumpKind.EM4X05,
        "lf-4469-" to DumpKind.EM4X69,
        "lf-4369-" to DumpKind.EM4X69,
        "lf-4x50-" to DumpKind.EM4X50,
        "lf-hitags-" to DumpKind.HITAGS,
        "lf-hitag-" to DumpKind.HITAG2,
        "lf-htu-" to DumpKind.HITAGU,
        "lf-ht3-" to DumpKind.HITAG3,
        "lf-htaes-" to DumpKind.HITAGAES,
        "lf-htpro-" to DumpKind.HITAGPRO
    )

    fun identify(file: File): DumpIdentity {
        val small = file.isFile && file.length() <= MAX_CONTENT_BYTES
        val extension = file.extension.lowercase(Locale.US)
        val bytes = if (small && extension !in setOf("pm3", "trace", "lua", "cmd", "py")) {
            runCatching { file.readBytes() }.getOrNull()
        } else null
        val sibling = if (extension == "json") null else File(file.absoluteFile.parentFile, "${file.nameWithoutExtension}.json")
        val siblingType = sibling?.takeIf { it.isFile && it.length() <= MAX_CONTENT_BYTES }
            ?.let { runCatching { jsonFileType(it.readText()) }.getOrNull() }
        return identify(file.name, bytes, siblingType)
    }

    fun identify(name: String, bytes: ByteArray?, siblingFileType: String? = null): DumpIdentity {
        val lower = name.lowercase(Locale.US)
        val extension = lower.substringAfterLast('.', "")
        fun format(kind: DumpKind) = DumpIdentity(kind, IdentitySource.FILE_FORMAT)
        when (extension) {
            "pm3" -> return format(DumpKind.PM3_SAMPLES)
            "trace" -> return format(DumpKind.TRACE)
            "lua", "cmd", "py" -> return format(DumpKind.SCRIPT)
            "dic" -> return format(DumpKind.KEY_DICTIONARY)
            "ndef" -> return format(DumpKind.NDEF)
            "mct" -> return format(DumpKind.MIFARE_CLASSIC)
            "picopass" -> return format(DumpKind.ICLASS)
            "json" -> return identifyJson(bytes?.toString(Charsets.UTF_8).orEmpty())
            "nfc" -> return identifyFlipperNfc(bytes?.toString(Charsets.UTF_8).orEmpty())
            // Flipper's LF keys and Bruce's tag files share the extension.
            "rfid" -> {
                val text = bytes?.toString(Charsets.UTF_8).orEmpty()
                return if (text.contains("Flipper RFID", ignoreCase = true)) format(DumpKind.FLIPPER_RFID)
                else identifyFlipperNfc(text)
            }
            // NXP TagInfo exports; any other text of these types is not card memory, whatever its length.
            "xml", "txt" -> {
                val text = bytes?.toString(Charsets.UTF_8).orEmpty()
                return if (isTagInfo(extension, text)) DumpIdentity(DumpKind.TAGINFO, IdentitySource.CONTENT)
                else DumpIdentity(DumpKind.UNKNOWN, IdentitySource.NONE)
            }
        }

        if (bytes != null && isKeyFileName(lower) && bytes.size in keyTableSizes) {
            return DumpIdentity(DumpKind.MIFARE_KEY_FILE, IdentitySource.FILE_NAME)
        }
        siblingFileType?.let { type ->
            fileTypes[type]?.let { return DumpIdentity(it, IdentitySource.FILE_TYPE, type) }
        }
        if ("-nonces" in lower) return DumpIdentity(DumpKind.NONCES, IdentitySource.FILE_NAME)
        namePrefixes.firstOrNull { lower.startsWith(it.first) }?.let { (_, kind) ->
            // A client key file for another family (MFP, iCLASS) is not a dump of that family.
            if (isKeyFileName(lower)) return DumpIdentity(DumpKind.UNKNOWN, IdentitySource.FILE_NAME)
            // Hitag 1 has 64 pages where Hitag 2 has 8, and both are written as `lf-hitag-`.
            if (kind == DumpKind.HITAG2 && bytes != null && bytes.size == 256) {
                return DumpIdentity(DumpKind.HITAG1, IdentitySource.FILE_NAME)
            }
            return DumpIdentity(kind, IdentitySource.FILE_NAME)
        }
        if (bytes == null) return DumpIdentity(DumpKind.UNKNOWN, IdentitySource.NONE)
        if (extension == "eml") return identifyEml(bytes.toString(Charsets.UTF_8))
        return identifyBinary(bytes)
    }

    /**
     * `hf-mf-<UID>-key.bin`, `-key-001.bin`, and the `-key-<suffix>.bin` of `autopwn --suffix`. A name ending
     * in `-key` is a key file whatever came before it: earlier versions wrote `-dump-key.bin`.
     */
    fun isKeyFileName(lower: String): Boolean {
        val stem = lower.substringBeforeLast('.')
        return Regex("""(^|[-_])keys?([-_](?!dump)[a-z0-9]+)?$""").containsMatchIn(stem)
    }

    fun jsonFileType(text: String): String? =
        runCatching { JSONObject(text).optString("FileType").takeIf { it.isNotBlank() } }.getOrNull()

    private fun identifyJson(text: String): DumpIdentity {
        val root = runCatching { JSONObject(text) }.getOrNull()
            ?: return DumpIdentity(DumpKind.UNKNOWN, IdentitySource.NONE)
        val type = root.optString("FileType")
        fileTypes[type]?.let { return DumpIdentity(it, IdentitySource.FILE_TYPE, type) }
        return when {
            type.isNotBlank() -> DumpIdentity(DumpKind.UNKNOWN, IdentitySource.FILE_TYPE, type)
            root.has("systems") -> DumpIdentity(DumpKind.FELICA, IdentitySource.CONTENT)
            root.optString("type") == "calypso-dump" -> DumpIdentity(DumpKind.CALYPSO, IdentitySource.CONTENT)
            else -> DumpIdentity(DumpKind.UNKNOWN, IdentitySource.NONE)
        }
    }

    /** The marks the client's TagInfo reader looks for. */
    private fun isTagInfo(extension: String, text: String): Boolean = when (extension) {
        "txt" -> "** TagInfo scan" in text
        else -> Regex("""<(scan|InfoDump)\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)
    }

    private fun identifyFlipperNfc(text: String): DumpIdentity {
        val device = Regex("""(?im)^Device type:\s*(.+?)\s*$""").find(text)?.groupValues?.get(1)?.lowercase(Locale.US)
        val kind = when {
            device == null -> null
            "mifare classic" in device -> DumpKind.MIFARE_CLASSIC
            "ntag" in device || "ultralight" in device -> DumpKind.MIFARE_ULTRALIGHT
            "picopass" in device -> DumpKind.ICLASS
            "15693" in device -> DumpKind.ISO15693
            else -> null
        }
        return if (kind != null) DumpIdentity(kind, IdentitySource.CONTENT)
        else DumpIdentity(DumpKind.UNKNOWN, IdentitySource.NONE)
    }

    private fun identifyEml(text: String): DumpIdentity {
        val rows = text.removePrefix("\uFEFF").lineSequence().map { it.trim().replace(" ", "") }
            .filter { it.isNotEmpty() && !it.startsWith("#") }.toList()
        val bytes = DumpInspector.parseEmlBytes(text) ?: return DumpIdentity(DumpKind.UNKNOWN, IdentitySource.NONE)
        val width = rows.map { it.length / 2 }.distinct().singleOrNull()
        return when {
            width == 16 && bytes.size in mifareSizes -> DumpIdentity(DumpKind.MIFARE_CLASSIC, IdentitySource.CONTENT)
            width == 8 && looksLikeIclass(bytes) -> DumpIdentity(DumpKind.ICLASS, IdentitySource.CONTENT)
            else -> identifyBinary(bytes)
        }
    }

    private fun identifyBinary(bytes: ByteArray): DumpIdentity {
        fun content(kind: DumpKind) = DumpIdentity(kind, IdentitySource.CONTENT)
        return when {
            DumpInterop.mfuHeaderLength(bytes) > 0 -> content(DumpKind.MIFARE_ULTRALIGHT)
            bytes.size in mifareSizes && MifareAccess.hasValidComplement(bytes.copyOfRange(48, 64)) ->
                content(DumpKind.MIFARE_CLASSIC)
            bytes.size % 4 == 0 && bytes.size in 44..1024 && hasUltralightBcc(bytes) -> content(DumpKind.MIFARE_ULTRALIGHT)
            looksLikeIclass(bytes) -> content(DumpKind.ICLASS)
            bytes.size in ISO15693_STRUCT_SIZES -> content(DumpKind.ISO15693)
            bytes.size in mifareSizes -> DumpIdentity(DumpKind.MIFARE_CLASSIC, IdentitySource.SIZE)
            bytes.size == 48 -> DumpIdentity(DumpKind.T55XX, IdentitySource.SIZE)
            else -> DumpIdentity(DumpKind.UNKNOWN, IdentitySource.NONE)
        }
    }

    /** NXP 7-byte UID: BCC0 = 0x88 ^ UID0..2, BCC1 = UID3 ^ .. ^ UID6. */
    fun hasUltralightBcc(bytes: ByteArray, offset: Int = 0): Boolean {
        if (bytes.size < offset + 9) return false
        fun at(i: Int) = bytes[offset + i].toInt() and 0xFF
        return (0x88 xor at(0) xor at(1) xor at(2)) == at(3) && (at(4) xor at(5) xor at(6) xor at(7)) == at(8)
    }

    /** Block 0 is the CSN, which HID's PicoPass parts end with `FF 12 xx`. */
    private fun looksLikeIclass(bytes: ByteArray): Boolean =
        bytes.size % 8 == 0 && bytes.size in 64..2048 &&
            (bytes[5].toInt() and 0xFF) == 0xFF && (bytes[6].toInt() and 0xFF) == 0x12
}
