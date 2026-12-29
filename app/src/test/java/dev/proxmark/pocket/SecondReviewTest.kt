package dev.proxmark.pocket

import android.app.Application
import dev.proxmark.pocket.tools.CardVault
import dev.proxmark.pocket.tools.DumpDocument
import dev.proxmark.pocket.tools.DumpExportFormat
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
}
