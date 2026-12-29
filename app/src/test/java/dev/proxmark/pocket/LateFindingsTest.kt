package dev.proxmark.pocket

import android.app.Application
import dev.proxmark.pocket.tools.CardVault
import dev.proxmark.pocket.tools.DumpDocument
import dev.proxmark.pocket.tools.DumpInspector
import dev.proxmark.pocket.tools.VaultActions
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LateFindingsTest {
    @get:Rule val folder = TemporaryFolder()

    /** A 1K dump whose sector 1 the client could not open, so it holds zeros. */
    private fun partial(): ByteArray = ByteArray(1024).also { bytes ->
        byteArrayOf(0x04, 0x11, 0x22, 0x33, 0x04, 0x08, 0x04, 0x00).copyInto(bytes)
        val trailer = DumpInspector.parseHexBytes("A0A1A2A3A4A5FF078069B0B1B2B3B4B5", 16)!!
        for (sector in 0 until 16) if (sector != 1) trailer.copyInto(bytes, (sector * 4 + 3) * 16)
    }

    private fun save(name: String) = File(folder.root, name).apply { writeBytes(partial()) }

    @Test fun aSectorTheClientCouldNotReadIsNotTakenForZeros() {
        val file = save("hf-mf-04112233-dump.bin")
        val unread = (64 until 128).toSet()
        assertEquals(unread, DumpDocument.load(file)!!.unknown)
        assertEquals(unread, DumpInspector.readDump(file)!!.unknown)
        val vault = CardVault(folder.root).open(file).vaultFile
        val cload = VaultActions.forFile(vault).single { it.id == "cload" }
        assertTrue(VaultActions.warnings(vault, cload).any { "never read" in it })
    }

    @Test fun aKeyFileMadeFromAPartialDumpHoldsNoZeroKeys() {
        val dump = save("hf-mf-04112233-dump.bin")
        val keys = VaultActions.keyFileBeside(dump.absolutePath, "04112233")
        assertNotNull(keys)
        // sector 1's key was never read
        assertEquals(0xFF.toByte(), File(keys!!).readBytes()[6])
    }

    @Test fun whatAPartialAutopwnDidNotReadIsRememberedWithTheDump() {
        // every trailer reads as the emulator's default, so only the output tells
        val bytes = ByteArray(1024)
        byteArrayOf(0x04, 0x11, 0x22, 0x33, 0x04, 0x08, 0x04, 0x00).copyInto(bytes)
        val trailer = DumpInspector.parseHexBytes("FFFFFFFFFFFFFF078069FFFFFFFFFFFF", 16)!!
        for (sector in 0 until 16) trailer.copyInto(bytes, (sector * 4 + 3) * 16)
        val file = File(folder.root, "hf-mf-04112233-dump.bin").apply { writeBytes(bytes) }
        // the lines of cmdhfmf.c mf_print_ecfill_result and fileutils.c
        dev.proxmark.pocket.tools.DumpGaps.record(
            "[!] Dumped 58 / 64 blocks\n[-] Sector  1... no working key\n" +
                "[-] Sector  2... blocks 8 9 read failed\n" +
                "[+] Saved 1024 bytes to binary file `${file.absolutePath}`\n[-] Dump file is PARTIAL complete\n"
        )
        val unread = (64 until 160).toSet()
        assertEquals(unread, DumpDocument.load(file)!!.unknown)
        assertEquals(unread, DumpInspector.readDump(file)!!.unknown)
        val vault = CardVault(folder.root).open(file).vaultFile
        val restore = VaultActions.forFile(vault).single { it.id == "restore" }
        assertTrue(VaultActions.warnings(vault, restore).any { "stand-in values" in it })

        // another file under the same name is not marked
        file.writeBytes(bytes.copyOf().also { it[100] = 1 })
        assertEquals(emptySet<Int>(), DumpDocument.load(file)!!.unknown)
    }

    @Test fun writingLockPagesIsNamedAsARisk() {
        val file = File(folder.root, "hf-mfu-04112233-dump.bin").apply { writeBytes(ByteArray(56 + 180)) }
        val restore = VaultActions.forFile(CardVault(folder.root).open(file).vaultFile).single { it.id == "restore" }
        assertNull(restore.risk(restore.defaults))
        assertTrue(restore.risk(mapOf("special" to "on"))!!.contains("cannot be undone"))
    }

    @Test fun restoringAHitagWarnsThatItCanLock() {
        val file = File(folder.root, "lf-hitag-04112233-dump.bin").apply { writeBytes(ByteArray(32)) }
        val vault = CardVault(folder.root).open(file).vaultFile
        val restore = VaultActions.forFile(vault).single { it.id == "restore" }
        assertTrue(VaultActions.warnings(vault, restore).any { "lock a Hitag" in it })
    }
}
