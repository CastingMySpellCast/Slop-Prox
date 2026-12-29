package dev.proxmark.pocket

import android.app.Activity
import android.content.Context
import android.nfc.NdefMessage
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.MifareClassic
import android.nfc.tech.MifareUltralight
import android.nfc.tech.Ndef
import android.nfc.tech.NfcA
import dev.proxmark.pocket.tools.DumpInspector

data class PhoneNfcScanResult(
    val uidHex: String,
    val uidCompact: String,
    val atqaHex: String?,
    val sakHex: String?,
    val techNames: List<String>,
    val cardTypeHint: String,
    val ndefPreview: String?
)

/**
 * Optional Android built-in NFC reader helper (`NfcAdapter.enableReaderMode`).
 *
 * Lets users quickly identify ISO 14443-A / MIFARE / NTAG / NDEF cards against the back of
 * the phone—even while the Proxmark reader is disconnected—and feed the UID/ATQA/SAK directly
 * into Guided Workflow & Tag Wallet.
 */
object PhoneNfcScanner {
    fun isAvailable(context: Context): Boolean =
        runCatching { NfcAdapter.getDefaultAdapter(context) != null }.getOrDefault(false)

    fun isEnabled(context: Context): Boolean =
        runCatching { NfcAdapter.getDefaultAdapter(context)?.isEnabled == true }.getOrDefault(false)

    fun enableReaderMode(
        activity: Activity,
        onTag: (PhoneNfcScanResult) -> Unit
    ): () -> Unit {
        val adapter = runCatching { NfcAdapter.getDefaultAdapter(activity) }.getOrNull() ?: return {}
        if (!adapter.isEnabled) return {}
        val flags = NfcAdapter.FLAG_READER_NFC_A or
            NfcAdapter.FLAG_READER_NFC_B or
            NfcAdapter.FLAG_READER_NFC_F or
            NfcAdapter.FLAG_READER_NFC_V
        runCatching {
            adapter.enableReaderMode(
                activity,
                { tag ->
                    val parsed = parseTag(tag)
                    activity.runOnUiThread { onTag(parsed) }
                },
                flags,
                null
            )
        }
        return {
            runCatching { adapter.disableReaderMode(activity) }
        }
    }

    fun parseTag(tag: Tag): PhoneNfcScanResult {
        val techs = tag.techList.orEmpty().map { it.substringAfterLast('.') }
        val raw = tag.id ?: ByteArray(0)
        // Android hands over an ISO 15693 UID as it is sent, E0 last; the client writes it E0 first.
        val id = if ("NfcV" in techs && raw.size == 8 && raw[7] == 0xE0.toByte()) raw.reversedArray() else raw
        val uidHex = if (id.isNotEmpty()) DumpInspector.hexSpaced(id, 0, id.size) else ""
        val uidCompact = if (id.isNotEmpty()) DumpInspector.hexCompact(id, 0, id.size) else ""
        val nfcA = runCatching { NfcA.get(tag) }.getOrNull()
        val atqaBytes = nfcA?.atqa
        val atqaHex = if (atqaBytes != null && atqaBytes.size >= 2) {
            // Android NfcA.atqa is LSB-first; display MSB-first to match Proxmark3 `hf 14a` conventions.
            "%02X %02X".format(atqaBytes[1].toInt() and 0xFF, atqaBytes[0].toInt() and 0xFF)
        } else null
        val sakHex = nfcA?.sak?.let { "%02X".format(it.toInt() and 0xFF) }

        val mfcSize = runCatching { MifareClassic.get(tag)?.size }.getOrNull()
        val ulType = runCatching { MifareUltralight.get(tag)?.type }.getOrNull()
        val ndefPreview = runCatching {
            Ndef.get(tag)?.cachedNdefMessage?.let { extractNdefPreview(it) }
        }.getOrNull()

        val hint = inferCardType(sakHex, techs, mfcSize, ulType)
        return PhoneNfcScanResult(
            uidHex = uidHex,
            uidCompact = uidCompact,
            atqaHex = atqaHex,
            sakHex = sakHex,
            techNames = techs,
            cardTypeHint = hint,
            ndefPreview = ndefPreview
        )
    }

    internal fun inferCardType(
        sakHex: String?,
        techNames: List<String>,
        mfcSizeBytes: Int?,
        ulType: Int?
    ): String = when {
        mfcSizeBytes == 4096 || sakHex == "18" -> "MIFARE Classic 4K"
        mfcSizeBytes == 2048 -> "MIFARE Classic 2K"
        mfcSizeBytes == 320 || sakHex == "09" -> "MIFARE Classic Mini"
        mfcSizeBytes == 1024 || sakHex == "08" || "MifareClassic" in techNames -> "MIFARE Classic 1K"
        ulType == MifareUltralight.TYPE_ULTRALIGHT_C -> "MIFARE Ultralight C"
        ulType == MifareUltralight.TYPE_ULTRALIGHT || sakHex == "00" -> "NTAG / MIFARE Ultralight"
        sakHex == "20" || "IsoDep" in techNames -> "ISO 14443-4 smartcard"
        "NfcV" in techNames -> "ISO 15693"
        "NfcB" in techNames -> "ISO 14443-B"
        "NfcF" in techNames -> "FeliCa"
        else -> "ISO 14443-A Tag"
    }

    internal fun extractNdefPreview(msg: NdefMessage): String? {
        val parts = mutableListOf<String>()
        for (rec in msg.records.orEmpty()) {
            val payload = rec.payload ?: continue
            if (payload.isEmpty()) continue
            val text = decodeNdefPayload(rec.tnf, rec.type ?: ByteArray(0), payload)
            if (!text.isNullOrBlank()) parts += text
        }
        return parts.joinToString(" · ").takeIf { it.isNotBlank() }
    }

    internal fun decodeNdefPayload(tnf: Short, type: ByteArray, payload: ByteArray): String? {
        if (tnf == android.nfc.NdefRecord.TNF_WELL_KNOWN && type.contentEquals(byteArrayOf('U'.code.toByte()))) {
            val prefix = uriPrefix(payload[0].toInt() and 0xFF)
            val body = String(payload, 1, payload.size - 1, Charsets.UTF_8)
            return (prefix + body).trim()
        }
        if (tnf == android.nfc.NdefRecord.TNF_WELL_KNOWN && type.contentEquals(byteArrayOf('T'.code.toByte()))) {
            val langLen = payload[0].toInt() and 0x3F
            val start = 1 + langLen
            if (start < payload.size) {
                return String(payload, start, payload.size - start, Charsets.UTF_8).trim()
            }
        }
        // binary, and it holds the password: only the network's name is shown
        if (String(type, Charsets.US_ASCII).equals("application/vnd.wfa.wsc", ignoreCase = true)) {
            val name = wifiName(payload)
            return if (name == null) "Wi-Fi network (password hidden)" else "Wi-Fi network: $name (password hidden)"
        }
        val ascii = String(payload, Charsets.UTF_8).filter { it.code in 32..126 }.trim()
        return ascii.takeIf { it.length >= 3 }
    }

    /** The SSID in Wi-Fi Simple Configuration data: attributes of two-byte type and length. */
    private fun wifiName(data: ByteArray): String? {
        var at = 0
        while (at + 4 <= data.size) {
            fun word(i: Int) = (data[i].toInt() and 0xFF shl 8) or (data[i + 1].toInt() and 0xFF)
            val type = word(at)
            val end = at + 4 + word(at + 2)
            if (end > data.size) return null
            val value = data.copyOfRange(at + 4, end)
            if (type == 0x1045) return String(value, Charsets.UTF_8)
            if (type == 0x100E) wifiName(value)?.let { return it }
            at = end
        }
        return null
    }

    private fun uriPrefix(code: Int): String = when (code) {
        0x01 -> "http://www."
        0x02 -> "https://www."
        0x03 -> "http://"
        0x04 -> "https://"
        0x05 -> "tel:"
        0x06 -> "mailto:"
        else -> ""
    }

    /** Formats a phone NFC tap into upstream-compatible output lines for [TagWorkflowEngine]. */
    fun toSyntheticScanOutput(scan: PhoneNfcScanResult): String = buildString {
        appendLine("[=] Scanned via Android Phone NFC (${scan.techNames.joinToString(", ").ifBlank { "NFC" }})")
        if (scan.uidHex.isNotBlank()) appendLine("[+]  UID: ${scan.uidHex}")
        scan.atqaHex?.let { appendLine("[+] ATQA: $it") }
        scan.sakHex?.let { appendLine("[+]  SAK: $it") }
        appendLine("[+] ${scan.cardTypeHint}")
        // one line whatever the tag holds; a caller that parses these lines leaves the NDEF text out
        scan.ndefPreview?.let { appendLine("[+] NDEF: ${it.replace(Regex("\\p{Cntrl}+"), " ")}") }
    }
}
