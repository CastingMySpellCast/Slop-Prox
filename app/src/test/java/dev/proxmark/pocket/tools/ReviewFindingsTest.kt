package dev.proxmark.pocket.tools

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Faults found by review in parsing, the vault and the dump formats; each case failed before its fix. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReviewFindingsTest {
    private val root: File = Files.createTempDirectory("pm3-review-").toFile()
    private val vault = CardVault(root)

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun file(name: String, bytes: ByteArray) = File(root, name).apply { writeBytes(bytes) }
    private fun file(name: String, text: String) = file(name, text.toByteArray())

    /** A MIFARE Classic 1K image with transport access bits and [key] as both keys of every sector. */
    private fun classic(key: Byte = -1): ByteArray {
        val bytes = ByteArray(1024)
        byteArrayOf(0x04, 0x11, 0x22, 0x33, 0x04, 0x08, 0x04, 0x00).copyInto(bytes)
        val trailer = byteArrayOf(key, key, key, key, key, key, -1, 7, -128, 105, key, key, key, key, key, key)
        for (sector in 0 until 16) trailer.copyInto(bytes, (sector * 4 + 3) * 16)
        return bytes
    }

    private fun action(file: File, id: String): Pair<VaultFile, VaultAction> {
        val vaultFile = vault.open(file).vaultFile
        return vaultFile to VaultActions.forFile(vaultFile).single { it.id == id }
    }

    private fun command(file: File, id: String, values: Map<String, String> = emptyMap()): String? {
        val (vaultFile, action) = action(file, id)
        return VaultActions.prepare(vaultFile, action, action.defaults + values)
    }

    // parsers-1
    @Test fun aSavedJablotronTagIsRepairedFromItsFrame() {
        val store = TagWalletStore(RuntimeEnvironment.getApplication().getSharedPreferences("wallet", 0))
        val tag = TagParser.parseTag("[+] Jablotron - Card: 1b669, Raw: FFFF00001122335C")!!
        val saved = SavedTag.fromWorkflow(WorkflowContext(detectedTag = tag), "door")!!
        store.save(listOf(saved.copy(cloneCommand = "lf jablotron clone --cn 01B669", simCommand = "lf jablotron sim --cn 01B669")))
        assertEquals("lf jablotron clone --cn 0000112233", store.load().single().cloneCommand)
        assertEquals("lf jablotron sim --cn 0000112233", store.load().single().simCommand)
    }

    // dump-formats-1 = vault-3
    @Test fun theClientIsNotGivenAFlipperFileWithUnreadBytes() {
        val text = DumpInterop.toFlipperNfc(classic(), unknown = (48 until 54).toSet())!!
        val nfc = file("card.nfc", text)
        val vaultFile = vault.open(nfc).vaultFile
        assertTrue(VaultActions.blockedReason(vaultFile)!!.contains("save it as JSON"))
        assertEquals(emptyList<VaultAction>(), VaultActions.forFile(vaultFile))
        // a complete file still goes to the client as it is
        assertNull(VaultActions.blockedReason(vault.open(file("full.nfc", DumpInterop.toFlipperNfc(classic())!!)).vaultFile))
    }

    // vault-2
    @Test fun restorePreselectsAKeyFileOnlyWhenItsKeysAreTheDumps() {
        val old = file("hf-mf-04112233-key.bin", VaultActions.keyFileFromDump(classic())!!)
        val edited = file("hf-mf-04112233-dump.bin", classic(0x11))
        assertEquals(VaultActions.KEYS_FROM_DUMP, action(edited, "restore").second.defaults["keys"])
        // the card's own dump still picks it
        val same = file("hf-mf-04112233-dump-2.bin", classic())
        assertEquals(old.absolutePath, action(same, "restore").second.defaults["keys"])
    }

    // vault-1
    @Test fun theKeyTableOfARestoreIsNotTakenForADump() {
        val dump = file("hf-mf-04112233-dump.bin", classic(0x11))
        val command = command(dump, "restore", mapOf("keys" to VaultActions.KEYS_FROM_DUMP))!!
        val keys = File(Regex("""-k (\S+)""").find(command)!!.groupValues[1])
        assertEquals(DumpKind.MIFARE_KEY_FILE, DumpType.identify(keys).kind)
        // as written by earlier versions
        val earlier = file("hf-mf-04112233-dump-key.bin", keys.readBytes())
        assertEquals(DumpKind.MIFARE_KEY_FILE, DumpType.identify(earlier).kind)
    }

    private fun unread(range: IntRange) = range.toSet()

    // dump-formats-5 and -8
    @Test fun applyingAnUnreadBlockUnchangedKeepsItUnreadAndTypedZerosAreSaved() {
        val document = DumpDocument("card.json", DumpKind.MIFARE_CLASSIC, classic().also { it.fill(0, 64, 80) }, unknown = unread(64 until 80))
        assertEquals(unread(64 until 80), document.edited(document.bytes.copyOf(), 64 until 80).unknown)
        val json = String(document.export(DumpExportFormat.ICEMAN_JSON)!!)
        val loaded = DumpDocument.load(file("card.json", json))!!
        assertEquals(unread(64 until 80), loaded.unknown)
        val typed = loaded.typed(loaded.bytes.copyOf(), unread(64 until 80))
        val saved = DumpDocument.load(file("typed.json", String(typed.export(DumpExportFormat.ICEMAN_JSON)!!)))!!
        assertEquals(emptySet<Int>(), saved.unknown)
    }

    // dump-formats-4
    @Test fun aWrongCheckByteIsShownAndNotTakenForASevenByteUid() {
        val bytes = classic()
        byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x00, 0x08, 0x04, 0x00, 0x62, 0x63).copyInto(bytes)
        assertNull(DumpInspector.mifareIdentity(bytes))
        val summary = DumpInspector.inspectBytes(bytes)!!
        assertEquals("11 22 33 44", summary.uidHex)
        assertEquals(false, summary.bccValid)
    }

    // vault-4 = workflow-engine-9
    @Test fun unreadBytesAreNotCountedAsData() {
        val text = DumpInterop.toFlipperNfc(classic(), unknown = unread(64 until 1024))!!
        val report = DumpIntelligence.analyzeFile(file("hf-mf-04112233-dump.nfc", text))!!
        assertEquals(1, report.defaultKeySectors)
        assertEquals(0, report.customKeySectors)
        assertTrue(report.cloneRecommendation, report.cloneRecommendation.startsWith("Not all of this card was read"))
        val shown = DumpInspector.masked(StructuredDump.Mifare(DumpInspector.inspectBytes(classic())!!), unread(64 until 1024))
        val sector = (shown as StructuredDump.Mifare).summary.sectors[1]
        assertEquals("????????????", sector.keyA)
        assertEquals("Access bits were not read", sector.accessSummary)
    }

    // vault-5
    @Test fun aJsonWithOnlyUnreadKeysIsNotCalledCutShort() {
        val keys = unread(48 until 54)
        fun warnings(unknown: Set<Int>): String {
            val (vaultFile, action) = action(
                file("hf-mf-04112233-dump-${unknown.size}.json", DumpInterop.toIcemanJson(classic(), unknown = unknown)!!), "restore"
            )
            return VaultActions.warnings(vaultFile, action).joinToString()
        }
        assertTrue(warnings(keys).contains("the whole card is loaded"))
        assertTrue(warnings(unread(64 until 80)).contains("from block 4 on"))
    }

    // dump-formats-3 and -6
    @Test fun flipperExportsCarryWhatItsLoaderRequires() {
        val text = DumpInterop.toFlipperNfc(ByteArray(540), kind = DumpKind.MIFARE_ULTRALIGHT)!!
        for (key in listOf("Data format version: 2", "NTAG/Ultralight type: NTAG215", "Signature:", "Mifare version:",
            "Counter 2:", "Tearing 2:", "Pages total: 135", "Pages read: 135")) assertTrue(key, key in text)
        val twoK = DumpDocument("card.bin", DumpKind.MIFARE_CLASSIC, ByteArray(2048))
        assertFalse(DumpExportFormat.FLIPPER_NFC in twoK.formats)
    }

    // dump-formats-11
    @Test fun anMctDumpOfTheLowSectorsIsNotTakenForAMini() {
        val mct = DumpInterop.toMctText(classic())!!.substringBefore("+Sector: 4")
        assertEquals(1024, DumpInterop.parseMctText(mct)!!.size)
    }

    // dump-formats-2 and -7, vault-7, parsers-6 and -7
    @Test fun smallLayoutKeyAndCommandCorrections() {
        assertEquals(4..55, MfuLayout.forPageCount(76)!!.userPages)
        val trailer = DumpInspector.parseHexBytes("FFFFFFFFFFFF" + "FF078069" + "FFFFFFFFFFFF", 16)!!
        // data block 0 in condition 001: C1=0, C2=0, C3=1
        trailer[6] = 0xFF.toByte(); trailer[7] = 0x06; trailer[8] = 0x90.toByte()
        assertTrue(MifareAccess.hasValidComplement(trailer))
        assertEquals(1, MifareAccess.condition(trailer, 0))
        assertTrue(MifareAccess.writeWarnings(trailer).any { "read-only" in it })

        val dic = file("k.dic", "")
        assertEquals(2, KeyDictionaryStore.addKeys(dic, "FFFFFFFFFFFF A0A1A2A3A4A5").first)
        assertEquals(1, KeyDictionaryStore.addKeys(dic, "D3 F7 D3 F7 D3 F7").first)

        val awid = TagParser.parseTag("[+] AWID - len: 36 FC: 1 Card: 2 - Wiegand: 1, Raw: 0124")!!
        assertNull(awid.cloneCommand)
        assertNull(awid.simCommand)
        val motorola = TagParser.parseTag("[+] Motorola - fmt: 26 FC: 258 Card: 1, Raw: A0000000E308C0C1")!!
        assertNull(motorola.simCommand)
        assertNotNull(motorola.cloneCommand)
    }
}
