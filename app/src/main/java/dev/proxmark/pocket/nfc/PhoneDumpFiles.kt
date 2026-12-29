package dev.proxmark.pocket.nfc

import dev.proxmark.pocket.tools.DumpInterop
import dev.proxmark.pocket.tools.SafeFiles
import java.io.File
import java.util.Locale

/**
 * Where phone reads are saved. Nothing is ever overwritten (a second read becomes `name-001`), and an
 * incomplete read gets `-partial` in its name so that it cannot pass for the card's dump.
 */
object PhoneDumpFiles {

    class Saved(val dump: File?, val keys: File?, val complete: Boolean)

    private fun uidTag(uidCompact: String) =
        uidCompact.uppercase(Locale.US).filter { it in "0123456789ABCDEF" }.ifEmpty { "unknown" }

    private fun kind(complete: Boolean) = if (complete) "dump" else "partial"

    fun saveClassic(
        pm3Dir: File,
        uidCompact: String,
        sakHex: String?,
        atqaHex: String?,
        result: ClassicDumpResult
    ): Saved {
        val complete = result.unknown.isEmpty()
        if (!result.anythingRead) return Saved(null, null, false)
        val stem = "hf-mf-${uidTag(uidCompact)}-phone"
        val dump = if (complete) {
            SafeFiles.writeNew(pm3Dir, "$stem-dump.bin", result.bytes)
        } else {
            val card = buildMap {
                if (uidCompact.isNotBlank()) put("UID", uidTag(uidCompact))
                // The phone shows ATQA high byte first; the client's files hold it as the card sends it.
                atqaHex?.filter { !it.isWhitespace() }?.takeIf { it.length == 4 }
                    ?.let { put("ATQA", it.substring(2) + it.substring(0, 2)) }
                sakHex?.filter { !it.isWhitespace() }?.takeIf { it.length == 2 }?.let { put("SAK", it) }
            }
            // A .bin cannot say which bytes were not read; the client stops loading this JSON at them.
            val json = DumpInterop.toIcemanJson(result.bytes, unknown = result.unknown, card = card)
                ?: return Saved(null, null, false)
            SafeFiles.writeNew(pm3Dir, "$stem-partial.json", json.toByteArray(Charsets.UTF_8))
        }
        val keys = SafeFiles.writeNew(pm3Dir, "$stem-key.bin", result.keyFile())
        return Saved(dump, keys, complete)
    }

    fun saveType2(pm3Dir: File, uidCompact: String, result: Type2DumpResult): File? {
        if (result.pages.isEmpty()) return null
        val name = "hf-mfu-${uidTag(uidCompact)}-phone-${kind(result.complete)}.bin"
        return SafeFiles.writeNew(pm3Dir, name, result.file())
    }

    fun saveIso15693(pm3Dir: File, uidCompact: String, result: Iso15693DumpResult): File? {
        val json = result.json() ?: return null
        val name = "hf-15-${uidTag(uidCompact)}-phone-${kind(result.complete)}.json"
        return SafeFiles.writeNew(pm3Dir, name, json.toByteArray(Charsets.UTF_8))
    }
}
