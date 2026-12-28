package dev.proxmark.pocket

import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.nfc.NtagVersionInfo
import dev.proxmark.pocket.nfc.PhoneNfcProtocol
import dev.proxmark.pocket.tools.KeyDictionaryStore
import dev.proxmark.pocket.tools.TagParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Actions that sound harmless must not destroy a card or the user's data. */
class DataSafetyTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun creatingADictionaryThatExistsKeepsItsKeys() {
        val dir = tmp.newFolder("dictionaries")
        KeyDictionaryStore.createDictionary(dir, "custom_keys", listOf("112233445566", "AABBCCDDEEFF"))
        val again = KeyDictionaryStore.createDictionary(dir, "custom_keys", listOf("FFFFFFFFFFFF"))
        assertEquals(
            listOf("112233445566", "AABBCCDDEEFF", "FFFFFFFFFFFF"),
            KeyDictionaryStore.read(again).keys
        )
    }

    @Test fun helpNeverRunsAScriptThatIgnoresIt() {
        assertFalse(Pm3Resources.scriptHasHelp("update_bwm.cmd", "pm5 bwm upgrade -f x.bin -h"))
        assertFalse(Pm3Resources.scriptHasHelp("own.lua", "core.console('hf mf wipe')"))
        assertFalse(Pm3Resources.scriptHasHelp("own.py", "import pm3"))
        val scripts = File("../third_party/proxmark3/client")
        val lua = File(scripts, "luascripts").listFiles().orEmpty().filter { it.extension == "lua" }
        assertTrue("bundled scripts not found", lua.size > 50)
        val without = lua.filterNot { Pm3Resources.scriptHasHelp(it.name, it.readText()) }.map { it.name }
        assertTrue("$without", "ntag_clean.lua" in without && without.size < 6)
    }

    @Test fun aRestoreNeverWritesPagesThatMayLockTheCard() {
        val ntag215 = NtagVersionInfo("NTAG215", 135, 4, 129, "")
        // Ultralight C does not answer GET_VERSION: page 40 up holds its lock bits, settings and keys
        assertEquals(39, PhoneNfcProtocol.ntagLastWritePage(48, null, true, true))
        assertEquals(15, PhoneNfcProtocol.ntagLastWritePage(48, null, true, false))
        assertEquals(129, PhoneNfcProtocol.ntagLastWritePage(135, ntag215, false, false))
        assertEquals(134, PhoneNfcProtocol.ntagLastWritePage(135, ntag215, true, false))
    }

    @Test fun aWrongBlockZeroIsRefused() {
        val block = ByteArray(16).also { byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x44).copyInto(it) }
        assertTrue(PhoneNfcProtocol.isSafeBlock0(block, 4))
        assertFalse(PhoneNfcProtocol.isSafeBlock0(block.copyOf().also { it[4] = 0 }, 4))
        assertFalse(PhoneNfcProtocol.isSafeBlock0(ByteArray(8), 4))
    }

    @Test fun aWriteTheFirstKeyMayNotDoUsesTheOther() {
        var key = -1
        val authenticate = { type: Int -> key = type; true }
        assertEquals(0, PhoneNfcProtocol.writeWithEitherKey(0, authenticate) { key == 0 })
        assertEquals(1, PhoneNfcProtocol.writeWithEitherKey(0, authenticate) { key == 1 })
        assertNull(PhoneNfcProtocol.writeWithEitherKey(0, authenticate) { false })
    }

    @Test fun aRefusedReadDoesNotLoseTheBlocksAfterIt() {
        val blocks = arrayOfNulls<ByteArray>(4)
        var alive = false
        PhoneNfcProtocol.readBlocks(blocks, { alive = true; true }) { i ->
            if (!alive || i == 1) null.also { alive = false } else ByteArray(16)
        }
        assertEquals(listOf(true, false, true, true), blocks.map { it != null })
    }

    @Test fun aNewDumpNeverReplacesAnEarlierOne() {
        val dir = tmp.newFolder("vault")
        fun save(dump: Byte) = PhoneNfcProtocol.saveWithoutReplacing(
            dir, listOf("card-dump" to byteArrayOf(dump), "card-key" to byteArrayOf(9))
        )
        val complete = save(1)
        assertEquals(complete, save(1))
        assertEquals(listOf("card-dump-001.bin", "card-key-001.bin"), save(0).map { it.name })
        assertEquals(1.toByte(), complete[0].readBytes().single())
    }

    @Test fun aDictionaryIsNeverTakenForTheCardsKeyFile() {
        val output = """[+] Loaded 1906 keys from `/data/pm3/dictionaries/mfc_default_keys.dic`
[+] Saved 192 bytes to binary file `hf-mf-01020304-key.bin`
[+] loaded 34 hardcoded keys from custom_keys.dic"""
        assertEquals("hf-mf-01020304-key.bin", TagParser.extractSavedArtifacts(output).second)
        assertNull(TagParser.extractSavedArtifacts("[+] Loaded 30 keys from custom_keys.dic").second)
    }

    @Test fun aRestoreThatLeftBlocksOutIsNotAFullCopy() {
        fun table(vararg rows: String) = rows.joinToString("\n") { "[=] $it" }
        val cmd = "hf mf restore --1k"
        val blank = table("  1 | 00 11 | ( fail ) key B", "  1 | 00 11 | ( ok )")
        assertFalse(TagParser.hasWriteError(blank, cmd))
        assertTrue(TagParser.hasWriteError(table("  1 | 00 11 | ( fail ) key B", "  1 | 00 11 | ( fail ) key A"), cmd))
        val skipped = blank + "\n[!] Strict ReadOnly Access Conditions on block 3 detected\n" +
            "[=] Skipping,  use `--force` to override and write this data"
        assertTrue(TagParser.hasWriteError(skipped, cmd))
        assertTrue(TagParser.hasWriteError("[!] could not find file", cmd))
    }

    @Test fun savingUnderATakenNameKeepsBothFiles() {
        val dir = tmp.newFolder("vault")
        val original = File(dir, "card-dump.bin").apply { writeBytes(byteArrayOf(1)) }
        assertEquals(original, FileStaging.unusedFile(dir, "card-dump.bin", byteArrayOf(1)))
        val other = FileStaging.unusedFile(dir, "card-dump.bin", byteArrayOf(2))
        assertEquals("card-dump-001.bin", other.name)
        other.writeBytes(byteArrayOf(2))
        assertEquals("card-dump-002.bin", FileStaging.unusedFile(dir, "card-dump.bin", byteArrayOf(3)).name)
        assertEquals("notes-001", FileStaging.unusedFile(File(dir, ".").also { File(dir, "notes").writeText("a") }, "notes", byteArrayOf()).name)
    }
}
