package dev.proxmark.pocket.nfc

import dev.proxmark.pocket.tools.DumpInspector
import dev.proxmark.pocket.tools.KeyDictionaryStore
import java.io.ByteArrayOutputStream
import java.io.File

data class NtagVersionInfo(
    val chipName: String,
    val totalPages: Int,
    val firstUserPage: Int,
    val lastUserPage: Int,
    val rawHex: String
)

data class DesfireVersionInfo(
    val chipName: String,
    val storageBytes: Int,
    val hwVersion: String,
    val swVersion: String,
    val uidHex: String,
    val productionInfo: String
)

data class EmvAppInfo(
    val aidHex: String,
    val label: String
)

data class EmvCardInfo(
    val apps: List<EmvAppInfo>,
    val panMasked: String?,
    val expiry: String?,
    val cardholderName: String?
)

data class Iso15693SystemInfo(
    val uidHex: String,
    val blockCount: Int,
    val blockSize: Int,
    val dsfid: Int?,
    val afi: Int?
)

data class BerTlvNode(
    val tag: Int,
    val value: ByteArray,
    val children: List<BerTlvNode> = emptyList()
)

enum class NdefDraftKind(val label: String, val primaryLabel: String, val primaryHint: String) {
    URL("URL / Link", "URL", "https://proxmark.org"),
    TEXT("Plain Text", "Text", "Badge #42 — Lab access"),
    WIFI("Wi-Fi Login", "Network SSID", "Corp-Guest-5G")
}

/**
 * Pure Kotlin NFC protocol codecs, frame builders, BER-TLV / DESFire / EMV / NTAG / ISO-15693
 * parsers, and MIFARE Classic key dictionary loader for native Android NFC operations.
 */
object PhoneNfcProtocol {
    val DESFIRE_GET_VERSION_1 = hexToBytes("9060000000")!!
    val DESFIRE_MORE = hexToBytes("90AF000000")!!
    val DESFIRE_GET_AIDS = hexToBytes("906A000000")!!
    val EMV_SELECT_PPSE = hexToBytes("00A404000E325041592E5359532E444446303100")!!
    val NDEF_T4T_AID = hexToBytes("D2760000850101")!!

    private val defaultPriorityKeysHex = listOf(
        "FFFFFFFFFFFF",
        "A0A1A2A3A4A5",
        "D3F7D3F7D3F7",
        "000000000000",
        "B0B1B2B3B4B5",
        "4D3A99C351DD",
        "1A982C7E459A",
        "AABBCCDDEEFF",
        "714C5C886E97",
        "587EE5F9350F",
        "A0478CC39091",
        "533CB6C723F6",
        "8FD0A4F256E9"
    )

    fun hexToBytes(raw: String): ByteArray? {
        val clean = raw.replace(Regex("[\\s:,-]"), "").uppercase()
        if (clean.isEmpty() || clean.length % 2 != 0) return null
        if (!clean.all { it in '0'..'9' || it in 'A'..'F' }) return null
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    fun bytesToSpacedHex(bytes: ByteArray, offset: Int = 0, len: Int = bytes.size - offset): String {
        if (len <= 0) return ""
        val end = (offset + len).coerceAtMost(bytes.size)
        return (offset until end).joinToString(" ") { "%02X".format(bytes[it].toInt() and 0xFF) }
    }

    fun bytesToCompactHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02X".format(it.toInt() and 0xFF) }

    fun describeStatusWord(sw1: Int, sw2: Int): String {
        val sw = ((sw1 and 0xFF) shl 8) or (sw2 and 0xFF)
        return when {
            sw == 0x9000 -> "9000 OK"
            sw == 0x9100 -> "9100 DESFire OK"
            sw == 0x91AF -> "91AF DESFire Additional Frame"
            sw == 0x91AE -> "91AE DESFire Auth Error"
            sw == 0x919D -> "919D DESFire Permission Denied"
            sw == 0x91A0 -> "91A0 DESFire App Not Found"
            (sw and 0xFF00) == 0x6100 -> "%04X More bytes available (%d)".format(sw, sw2 and 0xFF)
            sw == 0x6300 -> "6300 Verification failed"
            sw == 0x6700 -> "6700 Wrong length"
            sw == 0x6982 -> "6982 Security status not satisfied"
            sw == 0x6985 -> "6985 Conditions of use not satisfied"
            sw == 0x6A80 -> "6A80 Incorrect data parameters"
            sw == 0x6A81 -> "6A81 Function not supported"
            sw == 0x6A82 -> "6A82 File or application not found"
            sw == 0x6A86 -> "6A86 Incorrect P1/P2"
            sw == 0x6D00 -> "6D00 INS not supported"
            sw == 0x6E00 -> "6E00 CLA not supported"
            else -> "%04X".format(sw)
        }
    }

    /** Loads prioritized deduplicated 6-byte MIFARE Classic keys from `custom_keys.dic`, chosen dict, and defaults. */
    fun loadPrioritizedMfcKeys(dictDir: File, selectedDictName: String? = null, maxKeys: Int = 2500): List<ByteArray> {
        val seen = LinkedHashSet<String>()
        defaultPriorityKeysHex.forEach { seen.add(it) }

        fun ingestFile(f: File) {
            if (!f.isFile || seen.size >= maxKeys) return
            for (key in KeyDictionaryStore.read(f).keys) {
                if (seen.size >= maxKeys) break
                seen.add(key)
            }
        }

        ingestFile(File(dictDir, "custom_keys.dic"))
        if (!selectedDictName.isNullOrBlank()) {
            val chosen = if (selectedDictName.endsWith(".dic", true)) selectedDictName else "$selectedDictName.dic"
            ingestFile(File(dictDir, chosen))
        }
        ingestFile(File(dictDir, "mfc_default_keys.dic"))
        return seen.mapNotNull { hexToBytes(it) }.filter { it.size == 6 }
    }

    /** Parses NXP NTAG / Ultralight EV1 8-byte `GET_VERSION` (`0x60`) reply. */
    fun parseGetVersion(resp: ByteArray): NtagVersionInfo? {
        if (resp.size < 8) return null
        val vendor = resp[1].toInt() and 0xFF
        val type = resp[2].toInt() and 0xFF
        val storage = resp[6].toInt() and 0xFF
        val hex = bytesToSpacedHex(resp, 0, 8)
        if (vendor != 0x04) {
            return NtagVersionInfo("Type 2 Tag (Vendor %02X)".format(vendor), 45, 4, 39, hex)
        }
        return when {
            type == 0x04 && storage == 0x0F -> NtagVersionInfo("NTAG213", 45, 4, 39, hex)
            type == 0x04 && storage == 0x11 -> NtagVersionInfo("NTAG215", 135, 4, 129, hex)
            type == 0x04 && storage == 0x13 -> NtagVersionInfo("NTAG216", 231, 4, 225, hex)
            type == 0x03 && storage == 0x0B -> NtagVersionInfo("MIFARE Ultralight EV1 (MF0UL11)", 20, 4, 15, hex)
            type == 0x03 && storage == 0x0E -> NtagVersionInfo("MIFARE Ultralight EV1 (MF0UL21)", 41, 4, 35, hex)
            type == 0x04 && storage == 0x12 -> NtagVersionInfo("NTAG210 / 212", 41, 4, 35, hex)
            else -> {
                val approxPages = when (storage) {
                    0x0B -> 20
                    0x0E -> 41
                    0x0F -> 45
                    0x11 -> 135
                    0x13 -> 231
                    else -> 45
                }
                NtagVersionInfo("NXP Type 2 (type=%02X stor=%02X)".format(type, storage), approxPages, 4, (approxPages - 6).coerceAtLeast(4), hex)
            }
        }
    }

    fun buildPwdAuth(pwdHex: String): ByteArray? {
        val pwd = hexToBytes(pwdHex) ?: return null
        if (pwd.size != 4) return null
        return byteArrayOf(0x1B) + pwd
    }

    fun buildFastRead(startPage: Int, endPage: Int): ByteArray =
        byteArrayOf(0x3A, (startPage and 0xFF).toByte(), (endPage and 0xFF).toByte())

    /** Builds an NFC Forum URI NDEF record payload (`TNF_WELL_KNOWN`, type `'U'`). */
    fun buildUriNdefPayload(url: String): ByteArray {
        val trimmed = url.trim()
        val prefixes = listOf(
            0x01 to "http://www.",
            0x02 to "https://www.",
            0x03 to "http://",
            0x04 to "https://",
            0x05 to "tel:",
            0x06 to "mailto:"
        )
        for ((code, prefix) in prefixes) {
            if (trimmed.startsWith(prefix, ignoreCase = true)) {
                return byteArrayOf(code.toByte()) + trimmed.substring(prefix.length).toByteArray(Charsets.UTF_8)
            }
        }
        return byteArrayOf(0x00) + trimmed.toByteArray(Charsets.UTF_8)
    }

    /** Builds an NFC Forum Text NDEF record payload (`TNF_WELL_KNOWN`, type `'T'`). */
    fun buildTextNdefPayload(text: String, lang: String = "en"): ByteArray {
        val langBytes = lang.take(63).toByteArray(Charsets.US_ASCII)
        val textBytes = text.toByteArray(Charsets.UTF_8)
        return byteArrayOf(langBytes.size.toByte()) + langBytes + textBytes
    }

    /** Builds a WSC TLV payload for `application/vnd.wfa.wsc` Wi-Fi tap-to-connect NDEF tags. */
    fun buildWifiWscPayload(ssid: String, passphrase: String): ByteArray {
        fun tlv(type: Int, value: ByteArray): ByteArray {
            val out = ByteArray(4 + value.size)
            out[0] = ((type shr 8) and 0xFF).toByte()
            out[1] = (type and 0xFF).toByte()
            out[2] = ((value.size shr 8) and 0xFF).toByte()
            out[3] = (value.size and 0xFF).toByte()
            System.arraycopy(value, 0, out, 4, value.size)
            return out
        }

        val ssidBytes = ssid.toByteArray(Charsets.UTF_8)
        val keyBytes = passphrase.toByteArray(Charsets.UTF_8)
        val authType = if (keyBytes.isEmpty()) byteArrayOf(0x00, 0x01) else byteArrayOf(0x00, 0x20) // Open vs WPA2-Personal
        val encType = if (keyBytes.isEmpty()) byteArrayOf(0x00, 0x01) else byteArrayOf(0x00, 0x08) // None vs AES

        val credBody = ByteArrayOutputStream().apply {
            write(tlv(0x1026, byteArrayOf(0x01)))         // Network Index
            write(tlv(0x1045, ssidBytes))                 // SSID
            write(tlv(0x1003, authType))                  // Authentication Type
            write(tlv(0x100F, encType))                   // Encryption Type
            if (keyBytes.isNotEmpty()) write(tlv(0x1027, keyBytes)) // Network Key
            write(tlv(0x1020, ByteArray(6) { 0xFF.toByte() }))      // MAC Address (broadcast)
        }.toByteArray()

        return tlv(0x100E, credBody) // Credential container
    }

    /** Builds a single-record NDEF binary message without requiring Android's `NdefMessage` class (works on JVM & Android). */
    fun buildSingleRecordNdefBytes(tnf: Int, type: ByteArray, payload: ByteArray): ByteArray {
        val sr = payload.size < 256
        val header = (0x80 or 0x40 or (if (sr) 0x10 else 0) or (tnf and 0x07)).toByte()
        val out = ByteArrayOutputStream()
        out.write(header.toInt())
        out.write(type.size and 0xFF)
        if (sr) {
            out.write(payload.size and 0xFF)
        } else {
            out.write((payload.size shr 24) and 0xFF)
            out.write((payload.size shr 16) and 0xFF)
            out.write((payload.size shr 8) and 0xFF)
            out.write(payload.size and 0xFF)
        }
        out.write(type)
        out.write(payload)
        return out.toByteArray()
    }

    fun buildNdefMessageBytes(kind: NdefDraftKind, primaryValue: String, secondaryValue: String = ""): ByteArray =
        when (kind) {
            NdefDraftKind.URL -> buildSingleRecordNdefBytes(
                tnf = 0x01,
                type = byteArrayOf('U'.code.toByte()),
                payload = buildUriNdefPayload(primaryValue)
            )
            NdefDraftKind.TEXT -> buildSingleRecordNdefBytes(
                tnf = 0x01,
                type = byteArrayOf('T'.code.toByte()),
                payload = buildTextNdefPayload(primaryValue)
            )
            NdefDraftKind.WIFI -> buildSingleRecordNdefBytes(
                tnf = 0x02,
                type = "application/vnd.wfa.wsc".toByteArray(Charsets.US_ASCII),
                payload = buildWifiWscPayload(primaryValue, secondaryValue)
            )
        }

    /** Wraps raw NDEF message bytes into an NFC Forum Type 2 Tag TLV (`03 <len> <msg> FE`). */
    fun wrapType2NdefTlv(ndefBytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x03)
        if (ndefBytes.size < 0xFF) {
            out.write(ndefBytes.size)
        } else {
            out.write(0xFF)
            out.write((ndefBytes.size shr 8) and 0xFF)
            out.write(ndefBytes.size and 0xFF)
        }
        out.write(ndefBytes)
        out.write(0xFE)
        return out.toByteArray()
    }

    /** Parses the 3 concatenated 7-byte DESFire `GET_VERSION` data parts (total 28 bytes). */
    fun parseDesfireVersion(part1: ByteArray, part2: ByteArray, part3: ByteArray): DesfireVersionInfo? {
        if (part1.size < 7 || part2.size < 7 || part3.size < 14) return null
        val hwMajor = part1[3].toInt() and 0xFF
        val hwMinor = part1[4].toInt() and 0xFF
        val storageCode = part1[5].toInt() and 0xFF
        val storageBytes = 1 shl (storageCode shr 1)
        val swMajor = part2[3].toInt() and 0xFF
        val swMinor = part2[4].toInt() and 0xFF
        val uidHex = bytesToSpacedHex(part3, 0, 7)
        val prodWeek = "%02X".format(part3[12].toInt() and 0xFF)
        val prodYear = "20%02X".format(part3[13].toInt() and 0xFF)

        val gen = when (hwMajor) {
            0x00 -> "MIFARE DESFire (D40)"
            0x01 -> "MIFARE DESFire EV1"
            0x12 -> "MIFARE DESFire EV2"
            0x33 -> "MIFARE DESFire EV3"
            else -> "MIFARE DESFire (HW $hwMajor.$hwMinor)"
        }
        val sizeLabel = if (storageBytes >= 1024) "${storageBytes / 1024}K" else "${storageBytes}B"
        return DesfireVersionInfo(
            chipName = "$gen $sizeLabel",
            storageBytes = storageBytes,
            hwVersion = "$hwMajor.$hwMinor",
            swVersion = "$swMajor.$swMinor",
            uidHex = uidHex,
            productionInfo = "Week $prodWeek / $prodYear"
        )
    }

    /** Parses DESFire `GET_APPLICATION_IDS` response body (3 bytes per AID). */
    fun parseDesfireAids(data: ByteArray): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        while (i + 3 <= data.size) {
            out += "%02X%02X%02X".format(
                data[i].toInt() and 0xFF,
                data[i + 1].toInt() and 0xFF,
                data[i + 2].toInt() and 0xFF
            )
            i += 3
        }
        return out
    }

    /** Recursive BER-TLV parser for EMV PPSE / FCI / Record responses. */
    fun parseBerTlv(data: ByteArray, depth: Int = 0): List<BerTlvNode> {
        if (depth > 8) return emptyList()
        val nodes = mutableListOf<BerTlvNode>()
        var pos = 0
        while (pos < data.size) {
            while (pos < data.size && (data[pos] == 0x00.toByte() || data[pos] == 0xFF.toByte())) pos++
            if (pos >= data.size) break

            val first = data[pos++].toInt() and 0xFF
            val constructed = (first and 0x20) != 0
            var tag = first
            if ((first and 0x1F) == 0x1F) {
                while (pos < data.size) {
                    val b = data[pos++].toInt() and 0xFF
                    tag = (tag shl 8) or b
                    if ((b and 0x80) == 0) break
                }
            }
            if (pos >= data.size) break

            val lenByte = data[pos++].toInt() and 0xFF
            val length = if ((lenByte and 0x80) == 0) {
                lenByte
            } else {
                val count = lenByte and 0x7F
                if (count == 0 || count > 3 || pos + count > data.size) break
                var acc = 0
                repeat(count) { acc = (acc shl 8) or (data[pos++].toInt() and 0xFF) }
                acc
            }
            if (length < 0 || pos + length > data.size) break
            val value = data.copyOfRange(pos, pos + length)
            pos += length
            val children = if (constructed) parseBerTlv(value, depth + 1) else emptyList()
            nodes += BerTlvNode(tag, value, children)
        }
        return nodes
    }

    private fun flattenTlv(nodes: List<BerTlvNode>): List<BerTlvNode> {
        val out = mutableListOf<BerTlvNode>()
        for (n in nodes) {
            out += n
            if (n.children.isNotEmpty()) out += flattenTlv(n.children)
        }
        return out
    }

    /** Extracts EMV payment AIDs, masked PAN, expiry, and cardholder name from PPSE & record BER-TLV payloads. */
    fun extractEmvSummary(payloads: List<ByteArray>): EmvCardInfo {
        val apps = mutableListOf<EmvAppInfo>()
        var panRaw: String? = null
        var expiry: String? = null
        var holder: String? = null

        for (raw in payloads) {
            val trees = parseBerTlv(raw)
            val flat = flattenTlv(trees)

            // Look for Application Templates (tag 0x61) pairing 0x4F (AID) + 0x50 (Label)
            for (node in flat) {
                if (node.tag == 0x61) {
                    val aid = node.children.firstOrNull { it.tag == 0x4F }?.value?.let(::bytesToCompactHex)
                    val label = node.children.firstOrNull { it.tag == 0x50 }?.value
                        ?.let { String(it, Charsets.US_ASCII).trim() }.orEmpty()
                    if (!aid.isNullOrBlank() && apps.none { it.aidHex == aid }) {
                        apps += EmvAppInfo(aid, label.ifBlank { guessEmvBrand(aid) })
                    }
                }
                if (node.tag == 0x4F) {
                    val aid = bytesToCompactHex(node.value)
                    if (aid.length >= 10 && apps.none { it.aidHex == aid }) {
                        apps += EmvAppInfo(aid, guessEmvBrand(aid))
                    }
                }
                if (node.tag == 0x5A && panRaw == null) {
                    panRaw = bytesToCompactHex(node.value).trimEnd('F')
                }
                if (node.tag == 0x57 && (panRaw == null || expiry == null)) {
                    val track2 = bytesToCompactHex(node.value)
                    val sep = track2.indexOf('D')
                    if (sep >= 12) {
                        if (panRaw == null) panRaw = track2.substring(0, sep)
                        if (expiry == null && sep + 5 <= track2.length) {
                            val yymm = track2.substring(sep + 1, sep + 5)
                            expiry = "${yymm.substring(2, 4)}/${yymm.substring(0, 2)}"
                        }
                    }
                }
                if (node.tag == 0x5F24 && expiry == null && node.value.size >= 2) {
                    val hex = bytesToCompactHex(node.value)
                    if (hex.length >= 4) expiry = "${hex.substring(2, 4)}/${hex.substring(0, 2)}"
                }
                if (node.tag == 0x5F20 && holder == null) {
                    val txt = String(node.value, Charsets.US_ASCII).trim()
                    if (txt.isNotBlank() && txt != "/") holder = txt
                }
            }
        }

        val masked = panRaw?.let { p ->
            if (p.length >= 10) "${p.take(6)} •••• ${p.takeLast(4)}" else p
        }
        return EmvCardInfo(apps = apps, panMasked = masked, expiry = expiry, cardholderName = holder)
    }

    private fun guessEmvBrand(aid: String): String = when {
        aid.startsWith("A000000003") -> "Visa"
        aid.startsWith("A000000004") -> "Mastercard"
        aid.startsWith("A000000025") -> "American Express"
        aid.startsWith("A000000152") -> "Discover"
        aid.startsWith("A000000065") -> "JCB"
        aid.startsWith("A000000333") -> "UnionPay"
        else -> "EMV App"
    }

    /** Parses ISO 15693 `GET_SYSTEM_INFO` (`02 2B`) reply. */
    fun parseIso15693SystemInfo(resp: ByteArray): Iso15693SystemInfo? {
        if (resp.size < 10 || resp[0] != 0x00.toByte()) return null
        val infoFlags = resp[1].toInt() and 0xFF
        // UID is 8 bytes starting at offset 2 (LSB-first in ISO 15693)
        val uidBe = resp.copyOfRange(2, 10).reversedArray()
        var pos = 10
        val dsfid = if ((infoFlags and 0x01) != 0 && pos < resp.size) resp[pos++].toInt() and 0xFF else null
        val afi = if ((infoFlags and 0x02) != 0 && pos < resp.size) resp[pos++].toInt() and 0xFF else null
        var blockCount = 28
        var blockSize = 4
        if ((infoFlags and 0x04) != 0 && pos + 1 < resp.size) {
            blockCount = (resp[pos++].toInt() and 0xFF) + 1
            blockSize = (resp[pos].toInt() and 0x1F) + 1
        }
        return Iso15693SystemInfo(
            uidHex = bytesToSpacedHex(uidBe),
            blockCount = blockCount,
            blockSize = blockSize,
            dsfid = dsfid,
            afi = afi
        )
    }

    /** Fills the gaps in [blocks] that this key may read. A refused read ends the authentication on the card. */
    fun readBlocks(blocks: Array<ByteArray?>, authenticate: () -> Boolean, read: (Int) -> ByteArray?) {
        var authed = false
        for (i in blocks.indices) {
            if (blocks[i] != null) continue
            if (!authed && !authenticate()) return
            blocks[i] = read(i)?.takeIf { it.size == 16 }
            authed = blocks[i] != null
        }
    }

    /**
     * Writes with key type [first] (0 = A, 1 = B) or, when the card refuses that, with the other. A blank card
     * lets Key B authenticate and then refuses its writes. Returns the key type that worked, or null.
     */
    fun writeWithEitherKey(first: Int, authenticate: (Int) -> Boolean, write: () -> Boolean): Int? =
        intArrayOf(first, 1 - first).firstOrNull { authenticate(it) && write() }

    /** A card with a 4-byte UID stops answering if block 0 is written with a wrong check byte. */
    fun isSafeBlock0(block: ByteArray, uidLength: Int): Boolean =
        block.size == 16 && (uidLength != 4 ||
            block[4].toInt() == (block[0].toInt() xor block[1].toInt() xor block[2].toInt() xor block[3].toInt()))

    /** The last page a restore may write. Without GET_VERSION only the plain memory of the old cards is safe. */
    fun ntagLastWritePage(dumpPages: Int, version: NtagVersionInfo?, includeConfig: Boolean, ultralightC: Boolean): Int {
        val last = when {
            version == null -> if (ultralightC) 39 else 15
            includeConfig -> version.totalPages - 1
            else -> version.lastUserPage
        }
        return minOf(dumpPages - 1, last)
    }

    /** Writes each `<stem>.bin`, or `<stem>-001.bin` and so on, so that a new read never replaces an earlier one. */
    fun saveWithoutReplacing(dir: File, files: List<Pair<String, ByteArray>>): List<File> {
        dir.mkdirs()
        var n = 0
        while (true) {
            val suffix = if (n == 0) "" else "-%03d".format(n)
            val targets = files.map { File(dir, "${it.first}$suffix.bin") }
            if (targets.indices.all { !targets[it].exists() || targets[it].readBytes().contentEquals(files[it].second) }) {
                targets.forEachIndexed { i, file -> file.writeBytes(files[i].second) }
                return targets
            }
            n++
        }
    }

    fun isSafeMifareTrailer(block16: ByteArray): Boolean {
        if (block16.size != 16) return false
        return DumpInspector.isAccessBitsValid(
            block16[6].toInt() and 0xFF,
            block16[7].toInt() and 0xFF,
            block16[8].toInt() and 0xFF
        )
    }

    /**
     * Compact, high-hit Key B probe order after Key A has already read a MIFARE Classic sector:
     * 1) Raw bytes 10..15 from the read sector trailer (instant 1-shot verify whenever Key B is readable!)
     * 2) Key A itself (very common for Key A == Key B)
     * 3) Keys already discovered on other sectors of this card
     * 4) Top 6 common default keys
     */
    fun fastKeyBCandidates(
        keyA: ByteArray?,
        trailerKeyB: ByteArray?,
        discoveredUnique: Collection<String>
    ): List<ByteArray> {
        val seen = LinkedHashSet<String>()
        val out = mutableListOf<ByteArray>()
        fun addKey(k: ByteArray?) {
            if (k == null || k.size != 6) return
            val hex = bytesToCompactHex(k)
            if (seen.add(hex)) out.add(k)
        }
        if (trailerKeyB != null && trailerKeyB.size == 6 && trailerKeyB.any { it.toInt() != 0 }) {
            addKey(trailerKeyB)
        }
        addKey(keyA)
        for (h in discoveredUnique) addKey(hexToBytes(h))
        for (def in listOf("FFFFFFFFFFFF", "A0A1A2A3A4A5", "D3F7D3F7D3F7", "000000000000", "B0B1B2B3B4B5", "AABBCCDDEEFF")) {
            addKey(hexToBytes(def))
        }
        return out
    }
}

/**
 * Resumable MIFARE Classic Phone NFC dump state keyed by card UID.
 * If the user's hand moves mid-dump (`TagLostException`), tapping the same card again
 * resumes cleanly from the first unread sector instead of starting over from Sector 0.
 */
data class PartialMfcDumpState(
    val uidCompact: String,
    val sectorCount: Int,
    val dumpBytes: ByteArray,
    val keyBin: ByteArray,
    val foundKeyAHex: List<String?>,
    val foundKeyBHex: List<String?>,
    val completedSectors: BooleanArray,
    val discoveredKeys: Set<String>
) {
    val completedCount: Int get() = completedSectors.count { it }
    val isComplete: Boolean get() = completedSectors.isNotEmpty() && completedSectors.all { it }
    val nextRemainingSector: Int get() = completedSectors.indexOfFirst { !it }.let { if (it < 0) sectorCount else it }

    fun canResumeFor(uid: String, sectors: Int, totalBytes: Int): Boolean =
        uid.isNotBlank() &&
            uid.equals(uidCompact, ignoreCase = true) &&
            sectors == sectorCount &&
            totalBytes == dumpBytes.size &&
            !isComplete
}
