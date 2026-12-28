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
import dev.proxmark.pocket.tools.DumpInspector
import dev.proxmark.pocket.tools.KeyDictionaryStore
import java.io.ByteArrayOutputStream
import java.io.File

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
        val dictName: String?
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
        override val instruction = "Hold the NTAG21x or MIFARE Ultralight tag against the back of your phone to dump all pages into Vault."
    }

    data class WriteNtagUltralight(
        val sourceName: String,
        val dumpBytes: ByteArray,
        val passwordHex: String?,
        val includeConfigPages: Boolean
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
        onProgress: (String) -> Unit,
        onComplete: (PhoneNfcOpResult) -> Unit
    ): () -> Unit {
        val adapter = runCatching { NfcAdapter.getDefaultAdapter(activity) }.getOrNull() ?: return {}
        if (!adapter.isEnabled) return {}
        // The NDEF check is what gives a tag its Ndef or NdefFormatable technology, so writing NDEF needs it.
        val skipNdef = if (task is PhoneNfcTask.WriteNdef) 0 else NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK
        val flags = NfcAdapter.FLAG_READER_NFC_A or
            NfcAdapter.FLAG_READER_NFC_B or
            NfcAdapter.FLAG_READER_NFC_F or
            NfcAdapter.FLAG_READER_NFC_V or
            skipNdef

        val handled = java.util.concurrent.atomic.AtomicBoolean(false)
        runCatching {
            adapter.enableReaderMode(
                activity,
                { tag ->
                    if (!handled.compareAndSet(false, true)) return@enableReaderMode
                    val postProgress: (String) -> Unit = { msg -> activity.runOnUiThread { onProgress(msg) } }
                    val result = runCatching {
                        executeOnTag(tag, task, pm3Dir, postProgress)
                    }.getOrElse { err ->
                        PhoneNfcOpResult(
                            ok = false,
                            headline = "NFC Error",
                            logText = "[-] ${err.message ?: err::class.java.simpleName}\n"
                        )
                    }
                    activity.runOnUiThread { onComplete(result) }
                },
                flags,
                null
            )
        }
        return { runCatching { adapter.disableReaderMode(activity) } }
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
        val sb = StringBuilder(PhoneNfcScanner.toSyntheticScanOutput(scan))

        // Try reading live NDEF if cached NDEF was skipped due to SKIP_NDEF_CHECK
        if (scan.ndefPreview == null) {
            runCatching {
                Ndef.get(tag)?.use { ndef ->
                    ndef.connect()
                    val msg = ndef.ndefMessage ?: ndef.cachedNdefMessage
                    msg?.let { PhoneNfcScanner.extractNdefPreview(it) }?.let { preview ->
                        scan = scan.copy(ndefPreview = preview)
                        sb.appendLine("[+] NDEF: $preview")
                    }
                }
            }
        }

        // Probe NXP GET_VERSION (0x60) for exact NTAG213/215/216 / EV1 identification
        if ("NfcA" in scan.techNames && scan.sakHex == "00") {
            runCatching {
                NfcA.get(tag)?.use { nfcA ->
                    nfcA.connect()
                    nfcA.timeout = 400
                    val ver = nfcA.transceive(byteArrayOf(0x60))
                    PhoneNfcProtocol.parseGetVersion(ver)?.let { info ->
                        scan = scan.copy(cardTypeHint = info.chipName)
                        sb.appendLine("[+] Type 2 Chip: ${info.chipName} (${info.totalPages} pages · user ${info.firstUserPage}..${info.lastUserPage})")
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
                    val df = probeDesfireOnOpenIsoDep(iso)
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

    private fun tryAuthKeyA(card: MifareClassic, sec: Int, key: ByteArray): Boolean {
        if (!card.isConnected) throw TagLostException("Card moved off phone NFC antenna")
        return try {
            card.authenticateSectorWithKeyA(sec, key)
        } catch (e: TagLostException) {
            throw e
        } catch (_: Throwable) {
            false
        }
    }

    private fun tryAuthKeyB(card: MifareClassic, sec: Int, key: ByteArray): Boolean {
        if (!card.isConnected) throw TagLostException("Card moved off phone NFC antenna")
        return try {
            card.authenticateSectorWithKeyB(sec, key)
        } catch (e: TagLostException) {
            throw e
        } catch (_: Throwable) {
            false
        }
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

        val dump = resume?.dumpBytes?.copyOf() ?: ByteArray(totalBytes)
        val keyBin = resume?.keyBin?.copyOf() ?: ByteArray(sectorCount * 12)
        val foundKeyAHex = Array(sectorCount) { i -> resume?.foundKeyAHex?.getOrNull(i) }
        val foundKeyBHex = Array(sectorCount) { i -> resume?.foundKeyBHex?.getOrNull(i) }
        val completedSectors = resume?.completedSectors?.copyOf() ?: BooleanArray(sectorCount)
        val discoveredUnique = LinkedHashSet<String>().apply {
            resume?.discoveredKeys?.let(::addAll)
        }

        val sb = StringBuilder()
        if (resume != null) {
            sb.appendLine("[=] Resuming Phone NFC MIFARE Classic Dump: UID ${scan.uidHex} (${resume.completedCount}/$sectorCount already saved)")
        } else {
            sb.appendLine("[=] Phone NFC MIFARE Classic Dump: UID ${scan.uidHex}, $sectorCount sectors ($totalBytes B)")
        }
        sb.appendLine(
            "[=] Testing up to ${keys.size} prioritized keys (${if (task.exhaustiveKeyB) "exhaustive Key B" else "fast smart-key mode"})…"
        )

        var tagLostAtSector: Int? = null
        try {
            mfc.use { card ->
                card.connect()
                card.timeout = 800
                for (sec in 0 until sectorCount) {
                    if (completedSectors[sec]) {
                        sb.appendLine(
                            "  Sec %02d: KeyA=%-12s KeyB=%-12s (resumed)".format(
                                sec,
                                foundKeyAHex[sec] ?: "------------",
                                foundKeyBHex[sec] ?: "------------"
                            )
                        )
                        continue
                    }
                    onProgress("Sector ${sec + 1}/$sectorCount · Found ${discoveredUnique.size} key(s)…")
                    val seenHex = LinkedHashSet<String>(keys.size + discoveredUnique.size)
                    val trialOrder = buildList {
                        discoveredUnique.forEach { h ->
                            if (seenHex.add(h)) PhoneNfcProtocol.hexToBytes(h)?.let(::add)
                        }
                        for (k in keys) {
                            if (seenHex.add(PhoneNfcProtocol.bytesToCompactHex(k))) add(k)
                        }
                    }

                    var keyA: ByteArray? = foundKeyAHex[sec]?.let(PhoneNfcProtocol::hexToBytes)
                    var keyB: ByteArray? = foundKeyBHex[sec]?.let(PhoneNfcProtocol::hexToBytes)

                    // Phase 1: Unlock the sector as fast as possible (stop dictionary sweep once ANY key unlocks!)
                    if (keyA == null && keyB == null) {
                        for (candidate in trialOrder) {
                            if (tryAuthKeyA(card, sec, candidate)) {
                                keyA = candidate
                                val h = PhoneNfcProtocol.bytesToCompactHex(candidate)
                                foundKeyAHex[sec] = h
                                discoveredUnique.add(h)
                                break
                            }
                            if (tryAuthKeyB(card, sec, candidate)) {
                                keyB = candidate
                                val h = PhoneNfcProtocol.bytesToCompactHex(candidate)
                                foundKeyBHex[sec] = h
                                discoveredUnique.add(h)
                                break
                            }
                        }
                    }

                    // Phase 2: Immediately read blocks while authenticated, and grab trailer bytes 10..15 for Key B shortcut.
                    val firstBlock = card.sectorToBlock(sec)
                    val blkCount = card.getBlockCountInSector(sec)
                    val blocks = arrayOfNulls<ByteArray>(blkCount)
                    fun readWith(key: ByteArray, isB: Boolean) = PhoneNfcProtocol.readBlocks(
                        blocks,
                        authenticate = { if (isB) tryAuthKeyB(card, sec, key) else tryAuthKeyA(card, sec, key) },
                        read = { b ->
                            try {
                                card.readBlock(firstBlock + b)
                            } catch (e: TagLostException) {
                                throw e
                            } catch (_: Throwable) {
                                null
                            }
                        }
                    )
                    keyA?.let { readWith(it, false) } ?: keyB?.let { readWith(it, true) }
                    val trailerBlock = blocks[blkCount - 1]

                    // Phase 3: Fast Key B recovery (or exhaustive if user toggled it):
                    // If Key A unlocked the sector, test bytes 10..15 of the trailer first (~10 ms 1-shot verify!)
                    // then only Key A + discovered keys + top 6 defaults instead of burning 300+ failed auths.
                    if (keyA != null && keyB == null) {
                        val rawTrailerB = trailerBlock?.copyOfRange(10, 16)
                        val keyBCandidates = if (task.exhaustiveKeyB) {
                            (PhoneNfcProtocol.fastKeyBCandidates(keyA, rawTrailerB, discoveredUnique) + trialOrder)
                                .distinctBy(PhoneNfcProtocol::bytesToCompactHex)
                        } else {
                            PhoneNfcProtocol.fastKeyBCandidates(keyA, rawTrailerB, discoveredUnique)
                        }
                        for (cand in keyBCandidates) {
                            if (tryAuthKeyB(card, sec, cand)) {
                                keyB = cand
                                val h = PhoneNfcProtocol.bytesToCompactHex(cand)
                                foundKeyBHex[sec] = h
                                discoveredUnique.add(h)
                                break
                            }
                        }
                    } else if (keyB != null && keyA == null) {
                        // Also try fast Key A match (Key B itself + discovered + defaults)
                        val keyACandidates = if (task.exhaustiveKeyB) {
                            (PhoneNfcProtocol.fastKeyBCandidates(keyB, null, discoveredUnique) + trialOrder)
                                .distinctBy(PhoneNfcProtocol::bytesToCompactHex)
                        } else {
                            PhoneNfcProtocol.fastKeyBCandidates(keyB, null, discoveredUnique)
                        }
                        for (cand in keyACandidates) {
                            if (tryAuthKeyA(card, sec, cand)) {
                                keyA = cand
                                val h = PhoneNfcProtocol.bytesToCompactHex(cand)
                                foundKeyAHex[sec] = h
                                discoveredUnique.add(h)
                                break
                            }
                        }
                    }

                    // A block the first key may not read is often readable with the other one.
                    keyA?.let { readWith(it, false) }
                    keyB?.let { readWith(it, true) }
                    blocks.forEachIndexed { b, data -> data?.copyInto(dump, (firstBlock + b) * 16) }

                    // Inject recovered Key A and Key B back into the saved sector trailer.
                    val trailerOff = (firstBlock + blkCount - 1) * 16
                    if (blocks.all { it != null }) {
                        keyA?.copyInto(dump, trailerOff)
                        keyB?.copyInto(dump, trailerOff + 10)
                        completedSectors[sec] = true
                    } else {
                        // Without a valid trailer a restore leaves the sector alone instead of writing zeros.
                        dump.fill(0, trailerOff, trailerOff + 16)
                    }

                    keyA?.copyInto(keyBin, sec * 6)
                    keyB?.copyInto(keyBin, sectorCount * 6 + sec * 6)
                    sb.appendLine(
                        "  Sec %02d: KeyA=%-12s KeyB=%-12s".format(
                            sec,
                            foundKeyAHex[sec] ?: "------------",
                            foundKeyBHex[sec] ?: "------------"
                        )
                    )
                }
            }
        } catch (_: TagLostException) {
            tagLostAtSector = completedSectors.indexOfFirst { !it }.takeIf { it >= 0 } ?: sectorCount
            sb.appendLine("[!] Card moved off the phone NFC antenna at Sector ${tagLostAtSector + 1}/$sectorCount — stopped cleanly (hold steady and tap Resume).")
        }

        val sectorsRead = completedSectors.count { it }
        var dumpFile: File? = null
        var keyFile: File? = null
        var synced = 0

        if (sectorsRead > 0) {
            val uidTag = scan.uidCompact.ifBlank { "unknown" }
            val saved = PhoneNfcProtocol.saveWithoutReplacing(
                pm3Dir, listOf("hf-mf-$uidTag-phone-dump" to dump, "hf-mf-$uidTag-phone-key" to keyBin)
            )
            dumpFile = saved[0]
            keyFile = saved[1]
            if (discoveredUnique.isNotEmpty()) {
                val customDic = File(dictDir, "custom_keys.dic")
                if (!customDic.exists()) KeyDictionaryStore.createDictionary(dictDir, "custom_keys")
                synced = KeyDictionaryStore.addKeys(customDic, discoveredUnique.joinToString("\n")).first
            }
            sb.appendLine("[+] Dumped $sectorsRead / $sectorCount sectors via Phone NFC")
            sb.appendLine("[+] Saved dump to `${dumpFile.name}`")
            sb.appendLine("[+] Saved keys to `${keyFile.name}` (synced $synced new key(s) → custom_keys.dic)")
        }

        val partialState = if (sectorsRead < sectorCount) {
            PartialMfcDumpState(
                uidCompact = scan.uidCompact,
                sectorCount = sectorCount,
                dumpBytes = dump,
                keyBin = keyBin,
                foundKeyAHex = foundKeyAHex.toList(),
                foundKeyBHex = foundKeyBHex.toList(),
                completedSectors = completedSectors,
                discoveredKeys = discoveredUnique.toSet()
            )
        } else null

        if (sectorsRead < sectorCount && tagLostAtSector == null) {
            sb.appendLine("[!] ${sectorCount - sectorsRead} sector(s) had unknown keys — connect a Proxmark for Smart Autopwn (nested/hardnested).")
        }

        val headline = when {
            tagLostAtSector != null && sectorsRead > 0 ->
                "Card moved at Sector ${tagLostAtSector + 1}/$sectorCount ($sectorsRead dumped) — tap Resume"
            tagLostAtSector != null ->
                "Card moved off antenna — hold steady and retry"
            sectorsRead > 0 && dumpFile != null ->
                "Dumped $sectorsRead/$sectorCount sectors → ${dumpFile.name}"
            else ->
                "0/$sectorCount sectors unlocked with dictionary keys"
        }

        return PhoneNfcOpResult(
            ok = sectorsRead > 0 && tagLostAtSector == null,
            headline = headline,
            logText = sb.toString(),
            scan = scan,
            savedDumpFile = dumpFile,
            savedKeyFile = keyFile,
            syncedKeyCount = synced,
            partialMfcState = partialState,
            tagLost = tagLostAtSector != null
        )
    }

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
        if (mfc.size != task.dumpBytes.size) {
            return PhoneNfcOpResult(
                ok = false,
                headline = "Card Size Mismatch",
                logText = "[-] Target card is ${mfc.size} bytes, but dump `${task.sourceName}` is ${task.dumpBytes.size} bytes.\n",
                scan = scan
            )
        }

        val dictDir = File(pm3Dir, "dictionaries").apply { mkdirs() }
        val dumpKeys = DumpInspector.inspectBytes(task.dumpBytes)?.sectors
            ?.flatMap { listOfNotNull(PhoneNfcProtocol.hexToBytes(it.keyA), PhoneNfcProtocol.hexToBytes(it.keyB)) }
            .orEmpty()
        val keys = (dumpKeys + PhoneNfcProtocol.loadPrioritizedMfcKeys(dictDir, task.dictName))
            .distinctBy { PhoneNfcProtocol.bytesToCompactHex(it) }

        val sb = StringBuilder()
        sb.appendLine("[=] Writing `${task.sourceName}` → Target UID ${scan.uidHex} (Gen2 Block0=${task.writeBlock0Cuid}, Trailers=${task.writeTrailers})")
        var writtenBlocks = 0
        var failedBlocks = 0
        var block0Status = "skipped"
        var lostTag = false

        try {
            mfc.use { card ->
                card.connect()
                card.timeout = 800
                for (sec in 0 until card.sectorCount) {
                    onProgress("Writing sector ${sec + 1}/${card.sectorCount}…")
                    val firstBlock = card.sectorToBlock(sec)
                    val blkCount = card.getBlockCountInSector(sec)
                    val trailer = task.dumpBytes.copyOfRange((firstBlock + blkCount - 1) * 16, (firstBlock + blkCount) * 16)
                    if (!PhoneNfcProtocol.isSafeMifareTrailer(trailer)) {
                        sb.appendLine("[!] Sector $sec: left untouched, the dump has no valid trailer for it (never fully read)")
                        failedBlocks += blkCount
                        continue
                    }
                    val found = arrayOfNulls<ByteArray>(2)
                    val searched = BooleanArray(2)
                    fun authenticate(type: Int): Boolean {
                        val auth = { k: ByteArray -> if (type == 1) tryAuthKeyB(card, sec, k) else tryAuthKeyA(card, sec, k) }
                        found[type]?.let { return auth(it) }
                        if (searched[type]) return false
                        searched[type] = true
                        found[type] = keys.firstOrNull(auth)
                        return found[type] != null
                    }
                    if (!authenticate(0) && !authenticate(1)) {
                        sb.appendLine("[-] Sector $sec: authentication failed with available keys")
                        failedBlocks += blkCount
                        continue
                    }
                    var keyType = 0
                    for (b in 0 until blkCount) {
                        val blkIdx = firstBlock + b
                        val isBlock0 = blkIdx == 0
                        val isTrailer = b == blkCount - 1
                        if (isBlock0 && !task.writeBlock0Cuid) continue
                        if (isTrailer && !task.writeTrailers) continue

                        val payload = task.dumpBytes.copyOfRange(blkIdx * 16, (blkIdx + 1) * 16)
                        if (isBlock0 && !PhoneNfcProtocol.isSafeBlock0(payload, tag.id.size)) {
                            sb.appendLine("[!] Block 0 not written: its UID check byte is wrong and would disable the card")
                            block0Status = "refused"
                            failedBlocks++
                            continue
                        }
                        val used = PhoneNfcProtocol.writeWithEitherKey(keyType, ::authenticate) {
                            try {
                                card.writeBlock(blkIdx, payload)
                                true
                            } catch (e: TagLostException) {
                                throw e
                            } catch (_: Throwable) {
                                false
                            }
                        }
                        if (used != null) {
                            keyType = used
                            writtenBlocks++
                            if (isBlock0) block0Status = "OK (Gen2/CUID UID written!)"
                        } else {
                            failedBlocks++
                            if (isBlock0) block0Status = "FAILED (card is not Gen2/CUID writable)"
                        }
                    }
                }
            }
        } catch (_: TagLostException) {
            lostTag = true
            sb.appendLine("[!] Card moved off antenna mid-write after $writtenBlocks block(s) — hold steady and retry.")
        }

        sb.appendLine("[+] Blocks written: $writtenBlocks · Failed/skipped: $failedBlocks · Block 0: $block0Status")
        return PhoneNfcOpResult(
            ok = writtenBlocks > 0 && failedBlocks == 0 && !lostTag,
            headline = if (lostTag) "Card moved mid-write ($writtenBlocks blocks written) — retry" else "Wrote $writtenBlocks blocks ($failedBlocks failed)",
            logText = sb.toString(),
            scan = scan,
            tagLost = lostTag
        )
    }

    private fun runDumpNtag(
        tag: Tag,
        passwordHex: String?,
        pm3Dir: File,
        onProgress: (String) -> Unit
    ): PhoneNfcOpResult {
        val scan = PhoneNfcScanner.parseTag(tag)
        val nfcA = NfcA.get(tag)
            ?: return PhoneNfcOpResult(
                ok = false,
                headline = "Not an ISO 14443-A / NTAG Tag",
                logText = "[-] NTAG / Ultralight dump requires an NfcA tag.\n",
                scan = scan
            )

        val sb = StringBuilder()
        var versionInfo: NtagVersionInfo? = null
        val out = ByteArrayOutputStream()
        var lostTag = false

        try {
            nfcA.use { a ->
                a.connect()
                a.timeout = 800
                onProgress("Probing NTAG/Ultralight version…")
                try {
                    val ver = a.transceive(byteArrayOf(0x60))
                    versionInfo = PhoneNfcProtocol.parseGetVersion(ver)
                } catch (e: TagLostException) {
                    throw e
                } catch (_: Throwable) {
                    // Older Ultralight cards don't implement GET_VERSION
                }
                if (!passwordHex.isNullOrBlank()) {
                    val authCmd = PhoneNfcProtocol.buildPwdAuth(passwordHex)
                    if (authCmd != null) {
                        onProgress("Authenticating PWD_AUTH…")
                        val pack = try {
                            a.transceive(authCmd)
                        } catch (e: TagLostException) {
                            throw e
                        } catch (_: Throwable) {
                            null
                        }
                        if (pack != null && pack.size >= 2) {
                            sb.appendLine("[+] PWD_AUTH succeeded · PACK: ${PhoneNfcProtocol.bytesToSpacedHex(pack, 0, 2)}")
                        } else {
                            sb.appendLine("[!] PWD_AUTH failed or unsupported — continuing public pages")
                        }
                    }
                }

                val targetPages = versionInfo?.totalPages ?: 45
                sb.appendLine("[=] Dumping ${versionInfo?.chipName ?: "NTAG/Ultralight"} ($targetPages pages) · UID ${scan.uidHex}")
                var page = 0
                while (page < targetPages) {
                    onProgress("Reading pages $page..${(page + 3).coerceAtMost(targetPages - 1)} / $targetPages…")
                    val resp = try {
                        a.transceive(byteArrayOf(0x30, page.toByte()))
                    } catch (e: TagLostException) {
                        throw e
                    } catch (_: Throwable) {
                        null
                    }
                    if (resp == null || resp.size < 16) break
                    val takePages = minOf(4, targetPages - page)
                    out.write(resp, 0, takePages * 4)
                    page += takePages
                }
            }
        } catch (_: TagLostException) {
            lostTag = true
            sb.appendLine("[!] Tag moved off antenna after ${out.size() / 4} page(s) — hold steady and retry.")
        }

        val raw = out.toByteArray()
        if (raw.size < 16) {
            return PhoneNfcOpResult(
                ok = false,
                headline = if (lostTag) "Tag moved off antenna — retry" else "Failed to read NTAG pages",
                logText = sb.appendLine("[-] Could not read pages from tag.").toString(),
                scan = scan,
                tagLost = lostTag
            )
        }
        val uidTag = scan.uidCompact.ifBlank { "unknown" }
        val dumpFile = PhoneNfcProtocol.saveWithoutReplacing(pm3Dir, listOf("hf-mfu-$uidTag-phone-dump" to raw)).single()
        sb.appendLine("[+] Read ${raw.size / 4} pages (${raw.size} bytes)")
        sb.appendLine("[+] Saved dump to `${dumpFile.name}`")
        return PhoneNfcOpResult(
            ok = !lostTag,
            headline = if (lostTag) "Partial dump (${raw.size / 4} pages, tag moved) → ${dumpFile.name}" else "Dumped ${raw.size / 4} pages → ${dumpFile.name}",
            logText = sb.toString(),
            scan = scan,
            savedDumpFile = dumpFile,
            tagLost = lostTag
        )
    }

    private fun runWriteNtag(
        tag: Tag,
        task: PhoneNfcTask.WriteNtagUltralight,
        onProgress: (String) -> Unit
    ): PhoneNfcOpResult {
        val scan = PhoneNfcScanner.parseTag(tag)
        val ul = MifareUltralight.get(tag)
        val nfcA = NfcA.get(tag)
        if (ul == null && nfcA == null) {
            return PhoneNfcOpResult(
                ok = false,
                headline = "Not a Type 2 NTAG/Ultralight Tag",
                logText = "[-] Target tag does not expose MifareUltralight/NfcA.\n",
                scan = scan
            )
        }
        val totalDumpPages = task.dumpBytes.size / 4
        val sb = StringBuilder()
        var written = 0
        var failed = 0
        var lostTag = false

        val detectedVersion = runCatching {
            nfcA?.use { a ->
                a.connect()
                a.timeout = 600
                PhoneNfcProtocol.parseGetVersion(a.transceive(byteArrayOf(0x60)))
            }
        }.getOrNull()

        // Ultralight C answers the first step of its 3DES authentication, the older cards do not.
        val ultralightC = detectedVersion == null && runCatching {
            nfcA?.use { a ->
                a.connect()
                a.timeout = 600
                a.transceive(byteArrayOf(0x1A, 0x00)).let { it.size == 9 && it[0] == 0xAF.toByte() }
            }
        }.getOrNull() == true
        val lastSafePage = PhoneNfcProtocol.ntagLastWritePage(
            totalDumpPages, detectedVersion, task.includeConfigPages, ultralightC
        )
        if (detectedVersion == null) {
            sb.appendLine("[!] The card does not report its type: no page above $lastSafePage is written (no lock, key or config pages)")
        }

        sb.appendLine("[=] Writing `${task.sourceName}` pages 4..$lastSafePage → UID ${scan.uidHex}")
        try {
            if (ul != null) {
                ul.use { card ->
                    card.connect()
                    card.timeout = 800
                    if (!task.passwordHex.isNullOrBlank()) {
                        PhoneNfcProtocol.buildPwdAuth(task.passwordHex)?.let { cmd ->
                            runCatching { card.transceive(cmd) }
                        }
                    }
                    for (p in 4..lastSafePage) {
                        onProgress("Writing page $p / $lastSafePage…")
                        val pageBytes = task.dumpBytes.copyOfRange(p * 4, (p + 1) * 4)
                        val ok = try {
                            card.writePage(p, pageBytes)
                            true
                        } catch (e: TagLostException) {
                            throw e
                        } catch (_: Throwable) {
                            false
                        }
                        if (ok) written++ else failed++
                    }
                }
            }
        } catch (_: TagLostException) {
            lostTag = true
            sb.appendLine("[!] Tag moved off antenna mid-write after $written page(s) — hold steady and retry.")
        }
        sb.appendLine("[+] Wrote $written page(s) · Failed: $failed")
        return PhoneNfcOpResult(
            ok = written > 0 && !lostTag,
            headline = if (lostTag) "Tag moved mid-write ($written pages written) — retry" else "Wrote $written NTAG pages ($failed failed)",
            logText = sb.toString(),
            scan = scan,
            tagLost = lostTag
        )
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

        val ndef = Ndef.get(tag)
        if (ndef != null) {
            ndef.use { n ->
                n.connect()
                if (!n.isWritable) {
                    return PhoneNfcOpResult(
                        ok = false,
                        headline = "Tag is Read-Only",
                        logText = "[-] Tag ${scan.uidHex} is permanently write-protected.\n",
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
                n.writeNdefMessage(msg)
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
            formattable.use { f ->
                f.connect()
                onProgress("Formatting & writing NDEF…")
                f.format(msg)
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

    private fun probeDesfireOnOpenIsoDep(iso: IsoDep): Pair<DesfireVersionInfo, List<String>>? {
        val r1 = runCatching { iso.transceive(PhoneNfcProtocol.DESFIRE_GET_VERSION_1) }.getOrNull() ?: return null
        if (r1.size < 9 || (r1[r1.size - 2].toInt() and 0xFF) != 0x91 || (r1[r1.size - 1].toInt() and 0xFF) != 0xAF) return null
        val r2 = runCatching { iso.transceive(PhoneNfcProtocol.DESFIRE_MORE) }.getOrNull() ?: return null
        if (r2.size < 9) return null
        val r3 = runCatching { iso.transceive(PhoneNfcProtocol.DESFIRE_MORE) }.getOrNull() ?: return null
        if (r3.size < 16) return null
        val info = PhoneNfcProtocol.parseDesfireVersion(
            r1.copyOf(r1.size - 2),
            r2.copyOf(r2.size - 2),
            r3.copyOf(r3.size - 2)
        ) ?: return null

        val aids = mutableListOf<String>()
        val aidResp = runCatching { iso.transceive(PhoneNfcProtocol.DESFIRE_GET_AIDS) }.getOrNull()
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
        val sb = StringBuilder()
        sb.appendLine("[=] ISO-DEP Deep Probe · UID ${scan.uidHex}")
        var headline = "ISO-DEP Card (${scan.uidHex})"

        iso.use { card ->
            card.connect()
            card.timeout = 2000
            onProgress("Checking MIFARE DESFire…")
            val df = probeDesfireOnOpenIsoDep(card)
            if (df != null) {
                headline = df.first.chipName
                sb.appendLine("[+] Chip: ${df.first.chipName}")
                sb.appendLine("[+] HW ${df.first.hwVersion} · SW ${df.first.swVersion} · ${df.first.productionInfo}")
                sb.appendLine("[+] 7-byte UID: ${df.first.uidHex}")
                sb.appendLine("[+] Applications (${df.second.size}): ${if (df.second.isEmpty()) "(none / PICC master only)" else df.second.joinToString(", ")}")
            }

            onProgress("Checking EMV Contactless PPSE…")
            val ppse = runCatching { card.transceive(PhoneNfcProtocol.EMV_SELECT_PPSE) }.getOrNull()
            if (ppse != null && ppse.size >= 2 && (ppse[ppse.size - 2].toInt() and 0xFF) == 0x90) {
                val payloads = mutableListOf(ppse.copyOf(ppse.size - 2))
                val initial = PhoneNfcProtocol.extractEmvSummary(payloads)
                for (app in initial.apps.take(3)) {
                    val aidBytes = PhoneNfcProtocol.hexToBytes(app.aidHex) ?: continue
                    val selectApp = byteArrayOf(0x00, 0xA4.toByte(), 0x04, 0x00, aidBytes.size.toByte()) + aidBytes + byteArrayOf(0x00)
                    val selResp = runCatching { card.transceive(selectApp) }.getOrNull()
                    if (selResp != null && selResp.size > 2) payloads += selResp.copyOf(selResp.size - 2)
                    // Try GPO with empty PDOL + standard READ RECORD SFI 1..3, Rec 1..4
                    runCatching {
                        val gpo = card.transceive(PhoneNfcProtocol.hexToBytes("80A8000002830000")!!)
                        if (gpo.size > 2) payloads += gpo.copyOf(gpo.size - 2)
                    }
                    for (sfi in 1..3) {
                        for (rec in 1..4) {
                            val p2 = ((sfi shl 3) or 0x04).toByte()
                            val rr = runCatching { card.transceive(byteArrayOf(0x00, 0xB2.toByte(), rec.toByte(), p2, 0x00)) }.getOrNull()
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
        }
        return PhoneNfcOpResult(ok = true, headline = headline, logText = sb.toString(), scan = scan)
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
        val sb = StringBuilder()
        val out = ByteArrayOutputStream()
        var sysInfo: Iso15693SystemInfo? = null

        nfcV.use { v ->
            v.connect()
            onProgress("Querying ISO 15693 system info…")
            runCatching {
                val resp = v.transceive(byteArrayOf(0x02, 0x2B))
                sysInfo = PhoneNfcProtocol.parseIso15693SystemInfo(resp)
            }
            val blocks = sysInfo?.blockCount ?: 28
            val blkSize = sysInfo?.blockSize ?: 4
            sb.appendLine("[=] ISO 15693 Dump · UID ${sysInfo?.uidHex ?: scan.uidHex} · $blocks blocks × $blkSize B")
            for (b in 0 until blocks) {
                onProgress("Reading block ${b + 1}/$blocks…")
                val resp = runCatching { v.transceive(byteArrayOf(0x02, 0x20, b.toByte())) }.getOrNull()
                if (resp != null && resp.size > 1 && resp[0] == 0x00.toByte()) {
                    val data = resp.copyOfRange(1, resp.size)
                    out.write(data)
                    sb.appendLine("  Blk %02d: %s".format(b, PhoneNfcProtocol.bytesToSpacedHex(data)))
                } else {
                    sb.appendLine("  Blk %02d: <read error>".format(b))
                }
            }
        }
        val bytes = out.toByteArray()
        pm3Dir.mkdirs()
        val uidTag = scan.uidCompact.ifBlank { "unknown" }
        val file = PhoneNfcProtocol.saveWithoutReplacing(pm3Dir, listOf("hf-15-$uidTag-phone-dump" to bytes)).single()
        sb.appendLine("[+] Saved ${bytes.size} bytes → `${file.name}`")
        return PhoneNfcOpResult(
            ok = bytes.isNotEmpty(),
            headline = "Dumped ISO 15693 (${bytes.size} B) → ${file.name}",
            logText = sb.toString(),
            scan = scan,
            savedDumpFile = file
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
        val sb = StringBuilder()
        sb.appendLine("[=] ISO-DEP APDU Session · UID ${scan.uidHex}")
        var executed = 0
        iso.use { card ->
            card.connect()
            card.timeout = 2000
            for (line in apduLines) {
                val cmd = PhoneNfcProtocol.hexToBytes(line) ?: continue
                executed++
                onProgress("Sending APDU #$executed…")
                sb.appendLine("==> ${PhoneNfcProtocol.bytesToSpacedHex(cmd)}")
                val resp = card.transceive(cmd)
                if (resp.size >= 2) {
                    val sw1 = resp[resp.size - 2].toInt() and 0xFF
                    val sw2 = resp[resp.size - 1].toInt() and 0xFF
                    val dataHex = if (resp.size > 2) PhoneNfcProtocol.bytesToSpacedHex(resp, 0, resp.size - 2) else "(no data)"
                    sb.appendLine("<== $dataHex  [${PhoneNfcProtocol.describeStatusWord(sw1, sw2)}]")
                } else {
                    sb.appendLine("<== ${PhoneNfcProtocol.bytesToSpacedHex(resp)}")
                }
            }
        }
        return PhoneNfcOpResult(
            ok = executed > 0,
            headline = "Executed $executed APDU(s) on ${scan.uidHex}",
            logText = sb.toString(),
            scan = scan
        )
    }
}
