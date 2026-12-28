package dev.proxmark.pocket

import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.tools.KeyDictionaryStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
