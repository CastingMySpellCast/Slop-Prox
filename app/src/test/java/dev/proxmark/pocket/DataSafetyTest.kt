package dev.proxmark.pocket

import dev.proxmark.pocket.nativebridge.Pm3Resources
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

    @Test fun aNameWithNothingUsableIsNotTurnedIntoTheCustomDictionary() {
        for (name in listOf("\u041a\u043b\u044e\u0447\u0438", "!!!", " .. ", "")) {
            assertEquals(name, "", KeyDictionaryStore.sanitizeDictionaryName(name))
        }
        assertEquals("My_Office_Keys", KeyDictionaryStore.sanitizeDictionaryName("My Office Keys!!"))
        val dir = tmp.newFolder("names")
        assertTrue(runCatching { KeyDictionaryStore.createDictionary(dir, "\u041a\u043b\u044e\u0447\u0438") }.isFailure)
        assertEquals(0, dir.list()!!.size)
    }

    @Test fun keysAddedAtTheSameTimeAreAllKept() {
        // the harvest after a command and the editor, on their own threads
        val dir = tmp.newFolder("shared")
        val file = KeyDictionaryStore.createDictionary(dir, "custom_keys", (1..5000).map { "%012X".format(it) })
        val expected = KeyDictionaryStore.read(file).keys.toMutableSet()
        repeat(10) { round ->
            val keys = listOf("%012X".format(0xA00000 + round), "%012X".format(0xB00000 + round))
            val start = java.util.concurrent.CountDownLatch(1)
            val threads = keys.map { key ->
                kotlin.concurrent.thread {
                    start.await()
                    KeyDictionaryStore.addKeys(file, key)
                }
            }
            start.countDown()
            threads.forEach { it.join() }
            expected += keys
        }
        assertEquals(expected, KeyDictionaryStore.read(file).keys.toSet())
    }

    @Test fun helpNeverRunsAScriptThatIgnoresIt() {
        assertFalse(Pm3Resources.scriptHasHelp("update_bwm.cmd", "pm5 bwm upgrade -f x.bin -h"))
        assertFalse(Pm3Resources.scriptHasHelp("own.lua", "core.console('hf mf wipe')"))
        assertFalse(Pm3Resources.scriptHasHelp("own.py", "import pm3"))
        val scripts = File("../third_party/proxmark3/client")
        val lua = File(scripts, "luascripts").listFiles().orEmpty().filter { it.extension == "lua" }
        assertTrue("bundled scripts not found", lua.size > 50)
        val without = lua.filterNot { Pm3Resources.scriptHasHelp(it.name, it.readText()) }.map { it.name }
        // ntag_clean compares with "-h" and returns its help before it touches a card
        assertTrue("$without", "ntag_clean.lua" !in without && without.size < 6)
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
