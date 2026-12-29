package dev.proxmark.pocket

import android.app.Application
import dev.proxmark.pocket.tools.CardVault
import dev.proxmark.pocket.tools.DumpDocument
import dev.proxmark.pocket.tools.DumpExportFormat
import dev.proxmark.pocket.tools.DumpGaps
import dev.proxmark.pocket.tools.DumpIntelligence
import dev.proxmark.pocket.tools.DumpKind
import dev.proxmark.pocket.tools.KeyDictionaryStore
import dev.proxmark.pocket.tools.VaultActions
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SecondReviewTest {
    @get:Rule val folder = TemporaryFolder()

    private fun keys(existing: String, input: String): List<String> {
        val file = folder.newFile()
        file.writeText(existing)
        KeyDictionaryStore.addKeys(file, input)
        return KeyDictionaryStore.read(file).keys.toList()
    }

    @Test fun groupsOfALongKeyStayOneKey() {
        assertEquals(listOf("AABBCCDDEEFF0011"), keys("", "AABBCCDD EEFF0011"))
        assertEquals(listOf("00112233445566778899AABBCCDDEEFF"), keys("", "00112233 44556677 8899AABB CCDDEEFF"))
    }

    @Test fun wholeKeysOnOneLineStaySeveral() {
        assertEquals(listOf("FFFFFFFFFFFF", "A0A1A2A3A4A5"), keys("", "FFFFFFFFFFFF A0A1A2A3A4A5"))
        assertEquals(listOf("51243648", "11223344", "55667788"), keys("51243648\n", "11223344 55667788"))
    }

    @Test fun aPartialPhoneReadOfATagIsNeverCalledClean() {
        val pages = ByteArray(64).also {
            byteArrayOf(0x04, 0x11, 0x22, 0xBF.toByte(), 0x33, 0x44, 0x55, 0x66, 0x44).copyInto(it)
        }
        val header = ByteArray(56).also { it[11] = 15 }
        val file = File(folder.root, "hf-mfu-04112233445566-phone-partial.bin").apply { writeBytes(header + pages) }
        assertTrue(DumpIntelligence.analyzeFile(file)!!.cloneRecommendation.startsWith("Not all of this tag"))
        val vault = CardVault(folder.root).open(file).vaultFile
        val restore = VaultActions.forFile(vault).single { it.id == "restore" }
        assertTrue(VaultActions.warnings(vault, restore).any { "not read to the end" in it })
    }

    @Test fun anEv1DumpSaysThatFlipperLeavesSectorsOut() {
        val ev1 = DumpDocument("a.bin", DumpKind.MIFARE_CLASSIC, ByteArray(1152))
        assertTrue(ev1.cutsSectors(DumpExportFormat.FLIPPER_NFC))
        assertFalse(ev1.cutsSectors(DumpExportFormat.BIN))
    }

    private fun partialClassic(): File {
        val bytes = ByteArray(1024) { 0x11 }
        for (sector in 0 until 16) {
            val at = (sector * 4 + 3) * 16
            byteArrayOf(-1, 7, -128, 0x69).copyInto(bytes, at + 6)
        }
        bytes.fill(0, 64, 128)
        return File(folder.root, "hf-mf-01020304-dump.bin").apply { writeBytes(bytes) }
    }

    @Test fun copiesOfAPartialDumpKeepWhatWasNotReadAndNeverHoldALockingTrailer() {
        val source = CardVault(folder.root).open(partialClassic()).document!!
        for (format in listOf(DumpExportFormat.BIN, DumpExportFormat.EML, DumpExportFormat.ICEMAN_JSON)) {
            val data = source.export(format)!!
            val copy = File(folder.root, "copy.${format.extension}").apply { writeBytes(data) }
            DumpGaps.mark(copy, source.unknown)
            val vault = CardVault(folder.root).open(copy).vaultFile
            assertEquals(format.name, source.unknown, vault.unknown)
            assertFalse(format.name, "??" in String(data, Charsets.ISO_8859_1))
            if (format == DumpExportFormat.BIN) {
                assertEquals(listOf<Byte>(-1, 7, -128, 0x69), data.copyOfRange(118, 122).toList())
            }
        }
    }

    @Test fun theRecordOfAPartialReadFollowsTheFileAndCoversUltralight() {
        val pages = ByteArray(56 + 64) { 0x11 }.also { it[11] = 15 }
        val file = File(folder.root, "hf-mfu-04-dump.bin").apply { writeBytes(pages) }
        DumpGaps.record("[+] Saved 120 bytes to binary file `${file.path}`\n[!] Partial dump created. (16 of 45 blocks)")
        assertTrue(DumpGaps.cutShort(file))
        val renamed = CardVault(folder.root).rename(file, "door.bin")
        assertTrue(DumpGaps.cutShort(renamed))
        CardVault(folder.root).delete(renamed)
        assertTrue(folder.root.listFiles()!!.none { it.name.endsWith(".unread") })
    }
}
