package dev.proxmark.pocket.nfc

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.TagLostException
import android.nfc.tech.IsoDep
import android.nfc.tech.MifareClassic
import android.nfc.tech.MifareUltralight
import android.nfc.tech.Ndef
import android.nfc.tech.NdefFormatable
import android.nfc.tech.NfcA
import android.nfc.tech.NfcV
import dev.proxmark.pocket.PhoneNfcScanResult
import dev.proxmark.pocket.PhoneNfcScanner
import dev.proxmark.pocket.tools.DumpInterop
import dev.proxmark.pocket.tools.KeyDictionaryStore
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

data class PhoneNfcCapabilities(
    val hasNfcRadio: Boolean,
    val nfcEnabled: Boolean,
    val hasHce: Boolean,
    val hasMifareClassicSupport: Boolean
)

sealed interface PhoneNfcTask {
    val title: String
    val instruction: String

    data object Identify : PhoneNfcTask {
        override val title = "Identify Tag (Phone NFC)"
        override val instruction = "Hold any ISO 14443-A/B, MIFARE, NTAG, DESFire, EMV, or ISO 15693 tag against the back of your phone."
    }

    data class DumpMifareClassic(
        val dictName: String?,
        val exhaustiveKeyB: Boolean = false,
        val resumeState: PartialMfcDumpState? = null
    ) : PhoneNfcTask {
        override val title = if (resumeState != null && !resumeState.isComplete) {
            "Resume MIFARE Dump (${resumeState.completedCount}/${resumeState.sectorCount})"
        } else {
            "MIFARE Classic Dict Dump"
        }
        override val instruction = if (resumeState != null && !resumeState.isComplete) {
            "Hold the same card (UID ${resumeState.uidCompact}) steady to resume from Sector ${resumeState.nextRemainingSector + 1}."
        } else {
            "Keep the MIFARE Classic card steady on the back of your phone while sectors authenticate using your .dic keys."
        }
    }

    data class WriteMifareClassic(
        val sourceName: String,
        val dumpBytes: ByteArray,
        val writeBlock0Cuid: Boolean,
        val writeTrailers: Boolean,
        val dictName: String?,
        /** Byte offsets of [dumpBytes] that the source file marked as never read. */
        val unknown: Set<Int> = emptySet(),
        /** Also write trailers that lock the keys or access bits for good. */
        val allowIrreversible: Boolean = false
    ) : PhoneNfcTask {
        override val title = if (writeBlock0Cuid) "Clone MIFARE → Gen2/CUID" else "Write MIFARE Dump"
        override val instruction = if (writeBlock0Cuid) {
            "Place a blank Gen2 / CUID magic card steady against your phone’s NFC antenna until writing completes."
        } else {
            "Place the target MIFARE Classic card steady against your phone’s NFC antenna until writing completes."
        }
    }

    data class DumpNtagUltralight(val passwordHex: String?) : PhoneNfcTask {
        override val title = "Dump NTAG / Ultralight"
        override val instruction = "Hold the NTAG21x or MIFARE Ultralight tag against the back of your phone to save all its pages."
    }

    data class WriteNtagUltralight(
        val sourceName: String,
        val dumpBytes: ByteArray,
        val passwordHex: String?,
        val includeConfigPages: Boolean,
        /** Byte offsets of [dumpBytes] that the source file marked as never read. */
        val unknown: Set<Int> = emptySet(),
        /** The source's `mfu_dump_t` header, when [dumpBytes] does not start with it; it names the source chip. */
        val mfuHeader: ByteArray? = null
    ) : PhoneNfcTask {
        override val title = "Write NTAG / Ultralight"
        override val instruction = "Place a blank or unlocked NTAG / Ultralight tag steady against your phone’s NFC antenna."
    }

    data class WriteNdef(
        val kind: NdefDraftKind,
        val primaryValue: String,
        val secondaryValue: String = ""
    ) : PhoneNfcTask {
        override val title = "Write NDEF (${kind.label})"
        override val instruction = "Hold a writable NTAG, Ultralight, or NDEF-compatible tag against the back of your phone."
    }

    data object ProbeDesfireEmv : PhoneNfcTask {
        override val title = "DESFire & EMV Deep Probe"
        override val instruction = "Hold a DESFire EV1/EV2/EV3 badge or contactless EMV card steady against your phone’s NFC antenna."
    }

    data object DumpIso15693 : PhoneNfcTask {
        override val title = "Dump ISO 15693 (NfcV)"
        override val instruction = "Hold an ISO 15693 vicinity tag (ICODE SLIX, Tag-it, ST25TV) against your phone’s NFC antenna."
    }

    data class TransceiveApdu(val apduLines: List<String>) : PhoneNfcTask {
        override val title = "ISO-DEP Raw APDU Transceive"
        override val instruction = "Hold an ISO 14443-4 smartcard (DESFire, EMV, PIV, FIDO, Javacard) against your phone to execute APDUs."
    }
}

data class PhoneNfcOpResult(
    val ok: Boolean,
    val headline: String,
    val logText: String,
    val scan: PhoneNfcScanResult? = null,
    val savedDumpFile: File? = null,
    val savedKeyFile: File? = null,
    val syncedKeyCount: Int = 0,
    val partialMfcState: PartialMfcDumpState? = null,
    val tagLost: Boolean = false
)

/**
 * Full native Android NFC reader/writer/dumper/cloner/APDU engine built on [NfcAdapter.enableReaderMode].
 * All dumps and recovered keys are written straight into `~/.proxmark3/` so they integrate natively
 * with the Dump Editor, Dump Diff, Key Dictionaries, Tag Wallet, and Proxmark3 CLI.
 */
object PhoneNfcOperations {
    fun capabilities(context: Context): PhoneNfcCapabilities {
        val pm = context.packageManager
        val adapter = runCatching { NfcAdapter.getDefaultAdapter(context) }.getOrNull()
        return PhoneNfcCapabilities(
            hasNfcRadio = adapter != null,
            nfcEnabled = adapter?.isEnabled == true,
            hasHce = pm.hasSystemFeature(PackageManager.FEATURE_NFC_HOST_CARD_EMULATION),
            hasMifareClassicSupport = pm.hasSystemFeature("com.nxp.mifare") || adapter != null
        )
    }

    fun startReaderTask(
        activity: Activity,
        task: PhoneNfcTask,
        pm3Dir: File,
        /** Taken by the first tag, so that one attempt runs one operation however often the reader is armed. */
        handled: AtomicBoolean,
        onProgress: (String) -> Unit,
        onComplete: (PhoneNfcOpResult) -> Unit
    ): () -> Unit {
        val adapter = runCatching { NfcAdapter.getDefaultAdapter(activity) }.getOrNull() ?: return {}
        if (!adapter.isEnabled) return {}
        val flags = readerFlags(task)
        runCatching {
            adapter.enableReaderMode(
                activity,
                { tag ->
                    if (!handled.compareAndSet(false, true)) return@enableReaderMode
                    val postProgress: (String) -> Unit = { msg -> activity.runOnUiThread { onProgress(msg) } }
                    val result = runCatching {
                        executeOnTag(tag, task, pm3Dir, postProgress)
                    }.getOrElse(::failed)
                    activity.runOnUiThread { onComplete(result) }
                },
                flags,
                null
            )
        }
        return { runCatching { adapter.disableReaderMode(activity) } }
    }

    /** What an attempt that threw is reported as. */
    internal fun failed(error: Throwable): PhoneNfcOpResult {
        val gone = error is CardGone || error is TagLostException || error is SecurityException
        return PhoneNfcOpResult(
            ok = false,
            headline = if (gone) "Card moved off the antenna. Hold it steady and retry." else "NFC Error",
            logText = "[-] ${error.message ?: error::class.java.simpleName}\n",
            tagLost = gone
        )
    }

    /**
     * The NDEF check is what gives a tag its Ndef or NdefFormatable technology, so reading or writing NDEF
     * needs it.
     */
    internal fun readerFlags(task: PhoneNfcTask): Int {
        val needsNdef = task is PhoneNfcTask.Identify || task is PhoneNfcTask.WriteNdef
        return NfcAdapter.FLAG_READER_NFC_A or
            NfcAdapter.FLAG_READER_NFC_B or
            NfcAdapter.FLAG_READER_NFC_F or
            NfcAdapter.FLAG_READER_NFC_V or
            (if (needsNdef) 0 else NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK)
    }

    private fun executeOnTag(
        tag: Tag,
        task: PhoneNfcTask,
        pm3Dir: File,
        onProgress: (String) -> Unit
    ): PhoneNfcOpResult = when (task) {
        PhoneNfcTask.Identify -> runIdentify(tag, onProgress)
        is PhoneNfcTask.DumpMifareClassic -> runDumpMifareClassic(tag, task, pm3Dir, onProgress)
        is PhoneNfcTask.WriteMifareClassic -> runWriteMifareClassic(tag, task, pm3Dir, onProgress)
        is PhoneNfcTask.DumpNtagUltralight -> runDumpNtag(tag, task.passwordHex, pm3Dir, onProgress)
        is PhoneNfcTask.WriteNtagUltralight -> runWriteNtag(tag, task, onProgress)
        is PhoneNfcTask.WriteNdef -> runWriteNdef(tag, task, onProgress)
        PhoneNfcTask.ProbeDesfireEmv -> runProbeDesfireEmv(tag, onProgress)
        PhoneNfcTask.DumpIso15693 -> runDumpIso15693(tag, pm3Dir, onProgress)
        is PhoneNfcTask.TransceiveApdu -> runRawApdus(tag, task.apduLines, onProgress)
    }

    private fun runIdentify(tag: Tag, onProgress: (String) -> Unit): PhoneNfcOpResult {
        onProgress("Reading tag identity…")
        var scan = PhoneNfcScanner.parseTag(tag)
        // Read the NDEF message from the tag when discovery did not cache it.
        if (scan.ndefPreview == null) {
            runCatching {
                Ndef.get(tag)?.use { ndef ->
                    ndef.connect()
                    val msg = ndef.ndefMessage ?: ndef.cachedNdefMessage
                    msg?.let { PhoneNfcScanner.extractNdefPreview(it) }?.let { preview ->
                        scan = scan.copy(ndefPreview = preview)
                    }
                }
            }
        }
        val sb = StringBuilder(PhoneNfcScanner.toSyntheticScanOutput(scan))

        // Probe NXP GET_VERSION (0x60) for exact NTAG213/215/216 / EV1 identification
        if ("NfcA" in scan.techNames && scan.sakHex == "00") {
            runCatching {
                NfcA.get(tag)?.use { nfcA ->
                    nfcA.connect()
                    nfcA.timeout = 400
                    val ver = nfcA.transceive(byteArrayOf(0x60))
                    PhoneNfcProtocol.parseGetVersion(ver)?.let { info ->
                        scan = scan.copy(cardTypeHint = info.chipName)
                        val pages = if (info.totalPages > 0) " (${info.totalPages} pages · user ${info.firstUserPage}..${info.lastUserPage})" else ""
                        sb.appendLine("[+] Type 2 Chip: ${info.chipName}$pages")
                    }
                }
            }
        }

        // Quick DESFire / EMV probe on IsoDep tags
        if ("IsoDep" in scan.techNames) {
            runCatching {
                IsoDep.get(tag)?.use { iso ->
                    iso.connect()
                    iso.timeout = 1200
                    val df = probeDesfireOnOpenIsoDep(iso::transceive)
                    if (df != null) {
                        scan = scan.copy(cardTypeHint = df.first.chipName)
                        sb.appendLine("[+] ${df.first.chipName} (HW ${df.first.hwVersion}, SW ${df.first.swVersion}, ${df.first.productionInfo})")
                        if (df.second.isNotEmpty()) sb.appendLine("[+] DESFire AIDs: ${df.second.joinToString(", ")}")
                    } else {
                        val ppse = iso.transceive(PhoneNfcProtocol.EMV_SELECT_PPSE)
                        if (ppse.size >= 2 && (ppse[ppse.size - 2].toInt() and 0xFF) == 0x90) {
                            val emv = PhoneNfcProtocol.extractEmvSummary(listOf(ppse.copyOf(ppse.size - 2)))
                            if (emv.apps.isNotEmpty()) {
                                val appText = emv.apps.joinToString(", ") { "${it.label} (${it.aidHex})" }
                                scan = scan.copy(cardTypeHint = "EMV Contactless (${emv.apps.first().label})")
                                sb.appendLine("[+] EMV Apps: $appText")
                            }
                        }
                    }
                }
            }
        }

        return PhoneNfcOpResult(
            ok = true,
            headline = "${scan.cardTypeHint} (${scan.uidHex})",
            logText = sb.toString(),
            scan = scan
        )
    }

    private fun runDumpMifareClassic(
        tag: Tag,
        task: PhoneNfcTask.DumpMifareClassic,
        pm3Dir: File,
        onProgress: (String) -> Unit
    ): PhoneNfcOpResult {
        val scan = PhoneNfcScanner.parseTag(tag)
        val mfc = MifareClassic.get(tag)
            ?: return PhoneNfcOpResult(
                ok = false,
                headline = "MIFARE Classic Unsupported on Tag/Phone",
                logText = "[-] This tag is not MIFARE Classic, or this phone's NFC chipset does not expose Android MifareClassic Crypto1 support.\n" +
                    "[=] Detected: ${scan.cardTypeHint} (UID ${scan.uidHex}, techs: ${scan.techNames.joinToString()})\n",
                scan = scan
            )

        val dictDir = File(pm3Dir, "dictionaries").apply { mkdirs() }
        val keys = PhoneNfcProtocol.loadPrioritizedMfcKeys(dictDir, task.dictName)
        val sectorCount = mfc.sectorCount
        val totalBytes = mfc.size
        val resume = task.resumeState?.takeIf { it.canResumeFor(scan.uidCompact, sectorCount, totalBytes) }

        val sb = StringBuilder()
        if (resume != null) {
            sb.appendLine("[=] Resuming Phone NFC MIFARE Classic Dump: UID ${scan.uidHex} (${resume.completedCount}/$sectorCount already read)")
        } else {
            task.resumeState?.let { sb.appendLine("[!] This is not the card being resumed (UID ${it.uidCompact}).") }
            sb.appendLine("[=] Phone NFC MIFARE Classic Dump: UID ${scan.uidHex}, $sectorCount sectors ($totalBytes B)")
        }
        sb.appendLine(
            "[=] Testing up to ${keys.size} prioritized keys (${if (task.exhaustiveKeyB) "exhaustive Key B" else "fast smart-key mode"})…"
        )

        val result = mfc.use {
            val card = AndroidClassicCard(mfc)
            card.open()
            ClassicDumper.dump(card, keys, task.exhaustiveKeyB, resume, onProgress)
        }
        result.log.forEach { sb.appendLine(it) }
        val goneAt = result.goneAt
        if (goneAt != null) {
            sb.appendLine("[!] The card moved off the antenna at sector ${goneAt + 1}/$sectorCount. Hold it steady and tap Resume.")
        }

        val saved = PhoneDumpFiles.saveClassic(pm3Dir, scan.uidCompact, scan.sakHex, scan.atqaHex, result)
        var synced = 0
        if (result.discovered.isNotEmpty()) {
            val customDic = File(dictDir, "custom_keys.dic")
            if (!customDic.exists()) KeyDictionaryStore.createDictionary(dictDir, "custom_keys")
            synced = KeyDictionaryStore.addKeys(customDic, result.discovered.joinToString("\n")).first
        }
        val sectorsRead = result.sectorsRead
        if (saved.dump != null) {
            sb.appendLine("[+] Read $sectorsRead / $sectorCount sectors via Phone NFC")
            sb.appendLine("[+] Saved ${if (saved.complete) "dump" else "partial dump"} to `${saved.dump.name}`")
            saved.keys?.let { sb.appendLine("[+] Saved keys to `${it.name}` ($synced new key(s) added to custom_keys.dic)") }
        }
        if (saved.dump != null && !saved.complete) {
            sb.appendLine("[!] The dump is not complete: unread blocks are marked, and missing keys are FF in the key file.")
            if (goneAt == null) sb.appendLine("[=] Sectors with unknown keys need the Proxmark: run autopwn on this card.")
        }

        val headline = when {
            goneAt != null && saved.dump != null -> "Card moved at sector ${goneAt + 1}/$sectorCount. Tap Resume to finish."
            goneAt != null -> "Card moved off the antenna. Hold it steady and retry."
            saved.complete -> "Dumped all $sectorCount sectors to ${saved.dump?.name}"
            saved.dump != null -> "Partial dump ($sectorsRead/$sectorCount sectors) saved as ${saved.dump.name}"
            else -> "No sector opened with the dictionary keys"
        }

        return PhoneNfcOpResult(
            ok = saved.dump != null && goneAt == null,
            headline = headline,
            logText = sb.toString(),
            scan = scan,
            savedDumpFile = saved.dump,
            savedKeyFile = saved.keys,
            syncedKeyCount = synced,
            partialMfcState = resumeAfter(task.resumeState.takeIf { resume == null }, scan.uidCompact, result),
            tagLost = goneAt != null
        )
    }

    /**
     * What Resume continues from after a read. [other] is the progress on a different card than the one just
     * read; a card that gave up nothing does not replace it.
     */
    internal fun resumeAfter(
        other: PartialMfcDumpState?,
        uidCompact: String,
        result: ClassicDumpResult
    ): PartialMfcDumpState? =
        if (other != null && !result.anythingRead) other
        else result.resumeState(uidCompact).takeUnless { it.isComplete }

    private fun runWriteMifareClassic(
        tag: Tag,
        task: PhoneNfcTask.WriteMifareClassic,
        pm3Dir: File,
        onProgress: (String) -> Unit
    ): PhoneNfcOpResult {
        val scan = PhoneNfcScanner.parseTag(tag)
        val mfc = MifareClassic.get(tag)
            ?: return PhoneNfcOpResult(
                ok = false,
                headline = "Target is not MIFARE Classic",
                logText = "[-] Target tag does not support Android MifareClassic writes.\n",
                scan = scan
            )
        val dictDir = File(pm3Dir, "dictionaries").apply { mkdirs() }
        val plan = ClassicWritePlan(
            dump = task.dumpBytes,
            unknown = task.unknown,
            writeBlock0 = task.writeBlock0Cuid,
            writeTrailers = task.writeTrailers,
            allowIrreversible = task.allowIrreversible,
            targetUidLength = tag.id.size,
            keys = PhoneNfcProtocol.loadPrioritizedMfcKeys(dictDir, task.dictName)
        )
        val report = mfc.use {
            val card = AndroidClassicCard(mfc)
            card.open()
            ClassicWriter.write(card, plan, onProgress)
        }

        val sb = StringBuilder()
        sb.appendLine("[=] Writing `${task.sourceName}` → Target UID ${scan.uidHex} (Block0=${task.writeBlock0Cuid}, Trailers=${task.writeTrailers})")
        report.refusal?.let { sb.appendLine("[-] $it") }
        report.skipped.forEach { sb.appendLine("[!] Block ${it.block} skipped: ${it.reason}") }
        report.failed.forEach { sb.appendLine("[-] Block ${it.block} failed: ${it.reason}") }
        if (report.cardGone) {
            sb.appendLine("[!] The card moved off the antenna after ${report.written.size} block(s). Hold it steady and write again.")
        }
        sb.appendLine(
            "[+] Blocks written: ${report.written.size} · failed: ${report.failed.size} · " +
                "skipped: ${report.skipped.size} · block 0: ${report.block0}"
        )
        val headline = when {
            report.refusal != null -> "Nothing written: ${report.refusal}"
            report.cardGone -> "Card moved mid-write (${report.written.size} blocks written). Write again."
            report.failed.isNotEmpty() -> "Wrote ${report.written.size} blocks, ${report.failed.size} failed"
            report.written.isEmpty() -> "Nothing written"
            else -> "Wrote ${report.written.size} blocks" +
                if (report.skipped.isEmpty()) "" else ", ${report.skipped.size} skipped"
        }
        return PhoneNfcOpResult(
            ok = report.ok,
            headline = headline,
            logText = sb.toString(),
            scan = scan,
            tagLost = report.cardGone
        )
    }

    /** NfcA is preferred; some phones expose a Type 2 tag only as MifareUltralight. */
    private fun type2Card(tag: Tag): Pair<android.nfc.tech.TagTechnology, AndroidRawCard>? {
        NfcA.get(tag)?.let { tech -> return tech to AndroidRawCard(tech, tech::transceive) { tech.timeout = 800 } }
        MifareUltralight.get(tag)?.let { tech -> return tech to AndroidRawCard(tech, tech::transceive) { tech.timeout = 800 } }
        return null
    }

    /**
     * A MIFARE Classic, DESFire or bank card also speaks ISO 14443-A, and would pass for an old Ultralight
     * that refuses everything. Every Ultralight and NTAG answers selection with SAK 00.
     */
    internal fun notType2(scan: PhoneNfcScanResult): PhoneNfcOpResult? {
        if (scan.sakHex == null || scan.sakHex == "00") return null
        return PhoneNfcOpResult(
            ok = false,
            headline = "Not an NTAG or Ultralight: ${scan.cardTypeHint}",
            logText = "[-] ${scan.cardTypeHint} (SAK ${scan.sakHex}) is not an NTAG / Ultralight. Nothing was read or written.\n",
            scan = scan
        )
    }

    private fun runDumpNtag(
        tag: Tag,
        passwordHex: String?,
        pm3Dir: File,
        onProgress: (String) -> Unit
    ): PhoneNfcOpResult {
        val scan = PhoneNfcScanner.parseTag(tag)
        notType2(scan)?.let { return it }
        val (tech, card) = type2Card(tag)
            ?: return PhoneNfcOpResult(
                ok = false,
                headline = "Not an ISO 14443-A / NTAG Tag",
                logText = "[-] NTAG / Ultralight dump requires an NfcA tag.\n",
                scan = scan
            )
        val password = passwordHex?.takeIf { it.isNotBlank() }?.let {
            PhoneNfcProtocol.buildPwdAuth(it)?.copyOfRange(1, 5)
                ?: return PhoneNfcOpResult(
                    ok = false,
                    headline = "The password must be 4 bytes of hex",
                    logText = "[-] Enter 8 hex digits, or leave the password empty.\n",
                    scan = scan
                )
        }
        val result = tech.use {
            card.open()
            Type2Ops.dump(card, password, onProgress)
        }
        val file = PhoneDumpFiles.saveType2(pm3Dir, scan.uidCompact, result)
        val count = result.pages.size / 4
        val total = result.identity.layout?.pages
        val sb = StringBuilder()
        sb.appendLine("[=] ${result.identity.name}${total?.let { " ($it pages)" } ?: ""} · UID ${scan.uidHex}")
        result.notes.forEach { sb.appendLine("[!] $it") }
        if (result.cardGone) sb.appendLine("[!] The tag moved off the antenna after $count page(s). Hold it steady and retry.")
        if (file == null) {
            sb.appendLine("[-] Could not read pages from the tag.")
        } else {
            sb.appendLine("[+] Read $count pages")
            sb.appendLine("[+] Saved ${if (result.complete) "dump" else "partial dump"} to `${file.name}`")
            if (!result.complete && !result.cardGone && password == null) {
                sb.appendLine("[=] Protected pages need the tag's password.")
            }
        }
        return PhoneNfcOpResult(
            ok = result.complete,
            headline = when {
                file == null && result.cardGone -> "Tag moved off the antenna. Retry."
                file == null -> "Failed to read NTAG pages"
                result.complete -> "Dumped $count pages to ${file.name}"
                else -> "Partial dump ($count pages) saved as ${file.name}"
            },
            logText = sb.toString(),
            scan = scan,
            savedDumpFile = file,
            tagLost = result.cardGone
        )
    }

    private fun runWriteNtag(
        tag: Tag,
        task: PhoneNfcTask.WriteNtagUltralight,
        onProgress: (String) -> Unit
    ): PhoneNfcOpResult {
        val scan = PhoneNfcScanner.parseTag(tag)
        notType2(scan)?.let { return it }
        val (tech, card) = type2Card(tag)
            ?: return PhoneNfcOpResult(
                ok = false,
                headline = "Not a Type 2 NTAG/Ultralight Tag",
                logText = "[-] Target tag does not expose MifareUltralight/NfcA.\n",
                scan = scan
            )
        val password = task.passwordHex?.takeIf { it.isNotBlank() }?.let {
            PhoneNfcProtocol.buildPwdAuth(it)?.copyOfRange(1, 5)
                ?: return PhoneNfcOpResult(
                    ok = false,
                    headline = "The password must be 4 bytes of hex",
                    logText = "[-] Nothing was written. Enter 8 hex digits, or leave the password empty.\n",
                    scan = scan
                )
        }
        val header = DumpInterop.mfuHeaderLength(task.dumpBytes)
        val mfuHeader = task.mfuHeader ?: task.dumpBytes.copyOf(header).takeIf { header > 0 }
        val plan = Type2WritePlan(
            dump = task.dumpBytes.copyOfRange(header, task.dumpBytes.size),
            unknown = task.unknown,
            password = password,
            includeConfigPages = task.includeConfigPages,
            version = mfuHeader?.copyOf(8)
        )
        val report = tech.use {
            card.open()
            Type2Ops.write(card, plan, onProgress)
        }

        val sb = StringBuilder()
        sb.appendLine("[=] Writing `${task.sourceName}` → ${report.target} · UID ${scan.uidHex}")
        report.refusal?.let { sb.appendLine("[-] $it") }
        report.notes.forEach { sb.appendLine("[!] $it") }
        report.skipped.forEach { sb.appendLine("[!] Page ${it.page} skipped: ${it.reason}") }
        report.failed.forEach { sb.appendLine("[-] Page ${it.page} failed: ${it.reason}") }
        if (report.cardGone) {
            sb.appendLine("[!] The tag moved off the antenna after ${report.written.size} page(s). Hold it steady and write again.")
        }
        sb.appendLine("[+] Wrote ${report.written.size} page(s) · failed: ${report.failed.size}")
        return PhoneNfcOpResult(
            ok = report.ok,
            headline = type2Headline(report),
            logText = sb.toString(),
            scan = scan,
            tagLost = report.cardGone
        )
    }

    internal fun type2Headline(report: Type2WriteReport): String = when {
        report.refusal != null -> "Nothing written: ${report.refusal}"
        report.cardGone -> "Tag moved mid-write (${report.written.size} pages written). Write again."
        report.failed.isNotEmpty() -> "Wrote ${report.written.size} pages, ${report.failed.size} failed"
        report.leftOut.isNotEmpty() && report.unidentified ->
            "The tag could not be identified, so nothing past page 15 was written. Try again."
        report.leftOut.isNotEmpty() ->
            "Wrote ${report.written.size} pages; the tag is too small for pages " +
                "${report.leftOut.first()}..${report.leftOut.last()}"
        report.written.isEmpty() -> "Nothing written"
        report.skipped.isNotEmpty() -> "Wrote ${report.written.size} pages, ${report.skipped.size} skipped"
        else -> "Wrote ${report.written.size} pages"
    }

    private fun runWriteNdef(
        tag: Tag,
        task: PhoneNfcTask.WriteNdef,
        onProgress: (String) -> Unit
    ): PhoneNfcOpResult {
        val scan = PhoneNfcScanner.parseTag(tag)
        onProgress("Encoding NDEF message…")
        val record = when (task.kind) {
            NdefDraftKind.URL -> NdefRecord(
                NdefRecord.TNF_WELL_KNOWN,
                NdefRecord.RTD_URI,
                ByteArray(0),
                PhoneNfcProtocol.buildUriNdefPayload(task.primaryValue)
            )
            NdefDraftKind.TEXT -> NdefRecord(
                NdefRecord.TNF_WELL_KNOWN,
                NdefRecord.RTD_TEXT,
                ByteArray(0),
                PhoneNfcProtocol.buildTextNdefPayload(task.primaryValue)
            )
            NdefDraftKind.WIFI -> NdefRecord.createMime(
                "application/vnd.wfa.wsc",
                PhoneNfcProtocol.buildWifiWscPayload(task.primaryValue, task.secondaryValue)
            )
        }
        val msg = NdefMessage(arrayOf(record))
        val msgBytes = msg.toByteArray()

        // Set once the tag may have been changed, so that a failure after it is not reported as harmless.
        var writing = false
        val ndef = Ndef.get(tag)
        if (ndef != null) {
            try {
                ndef.use { n ->
                    n.connect()
                    if (!n.isWritable) {
                        return PhoneNfcOpResult(
                            ok = false,
                            headline = "Tag is Read-Only",
                            logText = "[-] Tag ${scan.uidHex} is write-protected. Nothing was written.\n",
                            scan = scan
                        )
                    }
                    if (msgBytes.size > n.maxSize) {
                        return PhoneNfcOpResult(
                            ok = false,
                            headline = "Payload Too Large",
                            logText = "[-] NDEF payload is ${msgBytes.size} bytes but tag capacity is ${n.maxSize} bytes.\n",
                            scan = scan
                        )
                    }
                    onProgress("Writing ${msgBytes.size} bytes NDEF…")
                    writing = true
                    n.writeNdefMessage(msg)
                }
            } catch (e: Exception) {
                return ndefWriteFailed(scan, e, writing)
            }
            return PhoneNfcOpResult(
                ok = true,
                headline = "Wrote ${task.kind.label} NDEF (${msgBytes.size} B)",
                logText = "[+] Wrote ${task.kind.label} NDEF (${msgBytes.size} bytes) to UID ${scan.uidHex}.\n",
                scan = scan.copy(ndefPreview = task.primaryValue)
            )
        }

        val formattable = NdefFormatable.get(tag)
        if (formattable != null) {
            try {
                formattable.use { f ->
                    f.connect()
                    onProgress("Formatting & writing NDEF…")
                    writing = true
                    f.format(msg)
                }
            } catch (e: Exception) {
                return ndefWriteFailed(scan, e, writing)
            }
            return PhoneNfcOpResult(
                ok = true,
                headline = "Formatted & wrote NDEF (${msgBytes.size} B)",
                logText = "[+] Formatted blank tag ${scan.uidHex} and wrote ${msgBytes.size} bytes NDEF.\n",
                scan = scan.copy(ndefPreview = task.primaryValue)
            )
        }

        return PhoneNfcOpResult(
            ok = false,
            headline = "Tag Does Not Support NDEF",
            logText = "[-] Tag ${scan.uidHex} (${scan.techNames.joinToString()}) is neither NDEF nor NdefFormatable.\n",
            scan = scan
        )
    }

    /** A failed NDEF write or format. [writing] says whether the tag may already have been changed. */
    internal fun ndefWriteFailed(scan: PhoneNfcScanResult, error: Exception, writing: Boolean): PhoneNfcOpResult {
        val gone = error is TagLostException || error is SecurityException
        val cause = when {
            gone -> "The tag moved off the antenna"
            else -> "The tag refused the write"
        }
        val state = if (writing) "it may now hold part of the message, or none" else "nothing was written"
        val next = if (writing) "Hold it steady and write again." else "Hold it steady and retry."
        return PhoneNfcOpResult(
            ok = false,
            headline = if (writing) "NDEF write did not finish. Write again." else "Nothing written: $cause",
            logText = "[-] $cause (${error.message ?: error::class.java.simpleName}); $state. $next\n",
            scan = scan,
            tagLost = gone
        )
    }

    private fun probeDesfireOnOpenIsoDep(transceive: (ByteArray) -> ByteArray): Pair<DesfireVersionInfo, List<String>>? {
        // The NDEF check can leave a DESFire application selected, and the AID list is read at card level.
        runCatching { transceive(PhoneNfcProtocol.DESFIRE_SELECT_PICC) }
        val r1 = runCatching { transceive(PhoneNfcProtocol.DESFIRE_GET_VERSION_1) }.getOrNull() ?: return null
        if (r1.size < 9 || (r1[r1.size - 2].toInt() and 0xFF) != 0x91 || (r1[r1.size - 1].toInt() and 0xFF) != 0xAF) return null
        val r2 = runCatching { transceive(PhoneNfcProtocol.DESFIRE_MORE) }.getOrNull() ?: return null
        if (r2.size < 9) return null
        val r3 = runCatching { transceive(PhoneNfcProtocol.DESFIRE_MORE) }.getOrNull() ?: return null
        if (r3.size < 16) return null
        val info = PhoneNfcProtocol.parseDesfireVersion(
            r1.copyOf(r1.size - 2),
            r2.copyOf(r2.size - 2),
            r3.copyOf(r3.size - 2)
        ) ?: return null

        val aids = mutableListOf<String>()
        val aidResp = runCatching { transceive(PhoneNfcProtocol.DESFIRE_GET_AIDS) }.getOrNull()
        if (aidResp != null && aidResp.size >= 2 && (aidResp[aidResp.size - 2].toInt() and 0xFF) == 0x91) {
            aids += PhoneNfcProtocol.parseDesfireAids(aidResp.copyOf(aidResp.size - 2))
        }
        return info to aids
    }

    private fun runProbeDesfireEmv(tag: Tag, onProgress: (String) -> Unit): PhoneNfcOpResult {
        val scan = PhoneNfcScanner.parseTag(tag)
        val iso = IsoDep.get(tag)
            ?: return PhoneNfcOpResult(
                ok = false,
                headline = "Not an ISO-DEP (14443-4) Card",
                logText = "[-] Tag ${scan.uidHex} does not expose IsoDep (techs: ${scan.techNames.joinToString()}).\n",
                scan = scan
            )
        return iso.use { card ->
            card.connect()
            card.timeout = 2000
            probeDesfireEmv(scan, onProgress, card::transceive)
        }
    }

    /** A card that leaves part way gives a report that says so, not one that reads as complete. */
    internal fun probeDesfireEmv(
        scan: PhoneNfcScanResult,
        onProgress: (String) -> Unit,
        transceive: (ByteArray) -> ByteArray
    ): PhoneNfcOpResult {
        var lost = false
        val send: (ByteArray) -> ByteArray = { command ->
            try {
                if (lost) throw TagLostException()
                transceive(command)
            } catch (e: Exception) {
                if (e is TagLostException || e is SecurityException) lost = true
                throw e
            }
        }
        val sb = StringBuilder()
        sb.appendLine("[=] ISO-DEP Deep Probe · UID ${scan.uidHex}")
        var headline = "ISO-DEP Card (${scan.uidHex})"

        onProgress("Checking MIFARE DESFire…")
        val df = probeDesfireOnOpenIsoDep(send)
        if (df != null) {
            headline = df.first.chipName
            sb.appendLine("[+] Chip: ${df.first.chipName}")
            sb.appendLine("[+] HW ${df.first.hwVersion} · SW ${df.first.swVersion} · ${df.first.productionInfo}")
            sb.appendLine("[+] 7-byte UID: ${df.first.uidHex}")
            sb.appendLine("[+] Applications (${df.second.size}): ${if (df.second.isEmpty()) "(none / PICC master only)" else df.second.joinToString(", ")}")
        }

        onProgress("Checking EMV Contactless PPSE…")
        val ppse = runCatching { send(PhoneNfcProtocol.EMV_SELECT_PPSE) }.getOrNull()
        if (ppse != null && ppse.size >= 2 && (ppse[ppse.size - 2].toInt() and 0xFF) == 0x90) {
            val payloads = mutableListOf(ppse.copyOf(ppse.size - 2))
            val initial = PhoneNfcProtocol.extractEmvSummary(payloads)
            for (app in initial.apps.take(3)) {
                val aidBytes = PhoneNfcProtocol.hexToBytes(app.aidHex) ?: continue
                val selectApp = byteArrayOf(0x00, 0xA4.toByte(), 0x04, 0x00, aidBytes.size.toByte()) + aidBytes + byteArrayOf(0x00)
                val selResp = runCatching { send(selectApp) }.getOrNull()
                if (selResp != null && selResp.size > 2) payloads += selResp.copyOf(selResp.size - 2)
                // Try GPO with empty PDOL + standard READ RECORD SFI 1..3, Rec 1..4
                runCatching {
                    val gpo = send(PhoneNfcProtocol.hexToBytes("80A8000002830000")!!)
                    if (gpo.size > 2) payloads += gpo.copyOf(gpo.size - 2)
                }
                for (sfi in 1..3) {
                    for (rec in 1..4) {
                        val p2 = ((sfi shl 3) or 0x04).toByte()
                        val rr = runCatching { send(byteArrayOf(0x00, 0xB2.toByte(), rec.toByte(), p2, 0x00)) }.getOrNull()
                        if (rr != null && rr.size > 2 && (rr[rr.size - 2].toInt() and 0xFF) == 0x90) {
                            payloads += rr.copyOf(rr.size - 2)
                        }
                    }
                }
            }
            val emv = PhoneNfcProtocol.extractEmvSummary(payloads)
            if (emv.apps.isNotEmpty()) {
                headline = "EMV: ${emv.apps.first().label}"
                emv.apps.forEach { sb.appendLine("[+] EMV App: ${it.label}  AID=${it.aidHex}") }
                emv.panMasked?.let { sb.appendLine("[+] PAN (masked): $it") }
                emv.expiry?.let { sb.appendLine("[+] Expiry: $it") }
                emv.cardholderName?.let { sb.appendLine("[+] Holder: $it") }
            }
        }
        if (lost) sb.appendLine("[!] The card moved off the antenna, so this report is incomplete. Hold it steady and retry.")
        return PhoneNfcOpResult(
            ok = !lost,
            headline = if (lost) "Card moved off the antenna. The probe is incomplete." else headline,
            logText = sb.toString(),
            scan = scan,
            tagLost = lost
        )
    }

    private fun runDumpIso15693(tag: Tag, pm3Dir: File, onProgress: (String) -> Unit): PhoneNfcOpResult {
        val scan = PhoneNfcScanner.parseTag(tag)
        val nfcV = NfcV.get(tag)
            ?: return PhoneNfcOpResult(
                ok = false,
                headline = "Not an ISO 15693 (NfcV) Tag",
                logText = "[-] Tag ${scan.uidHex} does not expose NfcV.\n",
                scan = scan
            )
        val result = nfcV.use {
            val card = AndroidRawCard(nfcV, nfcV::transceive)
            card.open()
            Iso15693Ops.dump(card, tag.id, onProgress)
        }
        val file = PhoneDumpFiles.saveIso15693(pm3Dir, scan.uidCompact, result)
        val sb = StringBuilder()
        sb.appendLine(
            "[=] ISO 15693 · UID ${PhoneNfcProtocol.bytesToSpacedHex(result.uid.reversedArray())} · " +
                "${result.declaredBlocks?.let { "$it blocks" } ?: "size not reported"} × ${result.blockSize} B"
        )
        for ((index, data) in result.blocks) {
            sb.appendLine("  Blk %02d: %s".format(Locale.US, index, PhoneNfcProtocol.bytesToSpacedHex(data)))
        }
        result.declaredBlocks?.let { declared ->
            val missing = (0 until declared).filter { it !in result.blocks }
            if (missing.isNotEmpty()) sb.appendLine("[!] Not read: blocks ${missing.joinToString()}")
        }
        if (result.cardGone) sb.appendLine("[!] The tag moved off the antenna. Hold it steady and retry.")
        if (result.declaredBlocks == null && !result.complete && !result.cardGone && file != null && result.leading < 256) {
            sb.appendLine("[!] Block ${result.leading} could not be read and the tag does not say its size: more may follow.")
        }
        if (result.declaredBlocks == null && result.leading >= 256) {
            sb.appendLine("[!] A phone read stops at 256 blocks and the tag does not say its size: a bigger tag has more.")
        }
        if (file == null) {
            sb.appendLine("[-] Block 0 could not be read, so nothing was saved.")
        } else {
            sb.appendLine("[+] Saved ${if (result.complete) "dump" else "partial dump"} to `${file.name}`")
        }
        return PhoneNfcOpResult(
            ok = result.complete,
            headline = when {
                file == null -> "Could not read the ISO 15693 tag"
                result.complete -> "Dumped ${result.leading} blocks to ${file.name}"
                else -> "Partial dump (${result.leading} blocks) saved as ${file.name}"
            },
            logText = sb.toString(),
            scan = scan,
            savedDumpFile = file,
            tagLost = result.cardGone
        )
    }

    private fun runRawApdus(tag: Tag, apduLines: List<String>, onProgress: (String) -> Unit): PhoneNfcOpResult {
        val scan = PhoneNfcScanner.parseTag(tag)
        val iso = IsoDep.get(tag)
            ?: return PhoneNfcOpResult(
                ok = false,
                headline = "Not an ISO-DEP Smartcard",
                logText = "[-] Raw APDU requires an IsoDep (ISO 14443-4) tag.\n",
                scan = scan
            )
        return iso.use { card ->
            card.connect()
            card.timeout = 2000
            runApdus(apduLines, scan, onProgress, card::transceive)
        }
    }

    /** Sends each line of hex in turn. Nothing is sent unless every line that is not blank is hex. */
    internal fun runApdus(
        apduLines: List<String>,
        scan: PhoneNfcScanResult,
        onProgress: (String) -> Unit,
        transceive: (ByteArray) -> ByteArray
    ): PhoneNfcOpResult {
        val bad = PhoneNfcProtocol.badHexLines(apduLines)
        if (bad.isNotEmpty()) {
            return PhoneNfcOpResult(
                ok = false,
                headline = "Nothing sent: line ${bad.joinToString()} is not hex",
                logText = "[-] Nothing was sent. Correct line ${bad.joinToString()} and tap again.\n",
                scan = scan
            )
        }
        val sb = StringBuilder()
        sb.appendLine("[=] ISO-DEP APDU Session · UID ${scan.uidHex}")
        var executed = 0
        var failure: Exception? = null
        for (cmd in apduLines.mapNotNull(PhoneNfcProtocol::hexToBytes)) {
            onProgress("Sending APDU #${executed + 1}…")
            sb.appendLine("==> ${PhoneNfcProtocol.bytesToSpacedHex(cmd)}")
            val resp = try {
                transceive(cmd)
            } catch (e: Exception) {
                failure = e
                break
            }
            executed++
            if (resp.size >= 2) {
                val sw1 = resp[resp.size - 2].toInt() and 0xFF
                val sw2 = resp[resp.size - 1].toInt() and 0xFF
                val dataHex = if (resp.size > 2) PhoneNfcProtocol.bytesToSpacedHex(resp, 0, resp.size - 2) else "(no data)"
                sb.appendLine("<== $dataHex  [${PhoneNfcProtocol.describeStatusWord(sw1, sw2)}]")
            } else {
                sb.appendLine("<== ${PhoneNfcProtocol.bytesToSpacedHex(resp)}")
            }
        }
        failure?.let { sb.appendLine("[-] No answer: ${it.message ?: it::class.java.simpleName}") }
        return PhoneNfcOpResult(
            ok = failure == null && executed > 0,
            headline = if (failure == null) "Executed $executed APDU(s) on ${scan.uidHex}"
            else "The card stopped answering after $executed APDU(s)",
            logText = sb.toString(),
            scan = scan,
            tagLost = failure != null
        )
    }
}
