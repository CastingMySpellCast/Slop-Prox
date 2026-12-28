package dev.proxmark.pocket.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.proxmark.pocket.nativebridge.Pm3Resources
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScriptLibraryTest {
    private lateinit var context: Context
    private lateinit var userLua: File
    private lateinit var shareLua: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        userLua = File(Pm3Resources.pm3Dir(context), "luascripts").apply { mkdirs() }
        shareLua = File(Pm3Resources.shareDir(context), "luascripts").apply { mkdirs() }
    }

    @Test fun cmdScriptsNeverOfferHelpArgumentButLuaAndPyDo() {
        assertFalse(ScriptKind.CMD.supportsHelpArgument)
        assertTrue(ScriptKind.LUA.supportsHelpArgument)
        assertTrue(ScriptKind.PY.supportsHelpArgument)
    }

    @Test fun kindForFileNameMapsKnownExtensionsCaseInsensitively() {
        assertEquals(ScriptKind.LUA, ScriptLibrary.kindForFileName("hf_mfu_ultra.LUA"))
        assertEquals(ScriptKind.PY, ScriptLibrary.kindForFileName("fm11rf08s_full.py"))
        assertEquals(ScriptKind.CMD, ScriptLibrary.kindForFileName("update_bwm.cmd"))
        assertNull(ScriptLibrary.kindForFileName("notes.txt"))
        assertNull(ScriptLibrary.kindForFileName("no_extension"))
    }

    @Test fun sanitizedScriptNameCollapsesWhitespaceAndUnsafeCharacters() {
        assertEquals("my_scan.lua", ScriptLibrary.sanitizedScriptName("my scan.lua", ScriptKind.LUA))
        // Everything up to the last path separator is dropped first (so a content-picker display
        // name that happens to look like a path can't plant a script outside its own folder);
        // only the semicolon within the final segment is left to collapse to an underscore.
        assertEquals("b_c.py", ScriptLibrary.sanitizedScriptName("a/b;c.py", ScriptKind.PY))
        assertEquals("script.cmd", ScriptLibrary.sanitizedScriptName("....cmd", ScriptKind.CMD))
        assertEquals("already_safe.lua", ScriptLibrary.sanitizedScriptName("already_safe.lua", ScriptKind.LUA))
        // No whitespace or shell-special characters survive, whatever the input.
        val sanitized = ScriptLibrary.sanitizedScriptName("tab\ttab\nnewline;semi.lua", ScriptKind.LUA)
        assertTrue(sanitized.none { it.isWhitespace() || it == ';' })
    }

    @Test fun listFindsBundledScriptsRecursivelyIncludingSubfolders() {
        File(shareLua, "examples").mkdirs()
        File(shareLua, "hf_14a_test.lua").writeText("print('top')")
        File(shareLua, "examples/demo.lua").writeText("print('nested')")

        val entries = ScriptLibrary.list(context, ScriptKind.LUA)
        val paths = entries.map { it.relativePath }
        assertTrue(paths.contains("hf_14a_test.lua"))
        assertTrue(paths.contains("examples/demo.lua"))
        assertTrue(entries.all { !it.isUserScript })
    }

    @Test fun userScriptShadowsBundledScriptOfTheSameNameCaseInsensitively() {
        File(shareLua, "Foo.lua").writeText("-- bundled")
        File(userLua, "foo.lua").writeText("-- user copy")

        val entries = ScriptLibrary.list(context, ScriptKind.LUA)
        assertEquals(1, entries.size)
        assertTrue(entries.single().isUserScript)
        assertEquals("-- user copy", entries.single().file.readText())
    }

    @Test fun resolveFindsAScriptTheSameWayScriptRunWould() {
        File(shareLua, "nested").mkdirs()
        File(shareLua, "nested/tool.lua").writeText("-- bundled nested")

        val found = ScriptLibrary.resolve(context, ScriptKind.LUA, "nested/tool.lua")
        assertNotNull(found)
        assertEquals("nested/tool.lua", found!!.relativePath)
        assertFalse(found.isUserScript)

        assertNull(ScriptLibrary.resolve(context, ScriptKind.LUA, "does_not_exist.lua"))
    }

    @Test fun importIntoUserDirRejectsUnknownExtensionsAndSanitizesTheName() {
        assertNull(ScriptLibrary.importIntoUserDir(context, "payload.exe", byteArrayOf(1, 2, 3)))

        val entry = ScriptLibrary.importIntoUserDir(context, "my scan.lua", "-- hi".toByteArray())
        assertNotNull(entry)
        assertEquals("my_scan.lua", entry!!.relativePath)
        assertTrue(entry.isUserScript)
        assertTrue(File(userLua, "my_scan.lua").exists())
    }

    @Test fun importIntoUserDirNeverOverwritesAnExistingFileWithTheSameSanitizedName() {
        val first = ScriptLibrary.importIntoUserDir(context, "dup.lua", "one".toByteArray())
        val second = ScriptLibrary.importIntoUserDir(context, "dup.lua", "two".toByteArray())
        assertNotNull(first)
        assertNotNull(second)
        assertEquals("dup.lua", first!!.relativePath)
        assertEquals("dup_2.lua", second!!.relativePath)
        assertEquals("one", first.file.readText())
        assertEquals("two", second.file.readText())
    }

    @Test fun deleteUserScriptNeverRemovesABundledScript() {
        val bundled = File(shareLua, "bundled.lua").apply { writeText("-- bundled") }
        val entry = ScriptEntry(ScriptKind.LUA, "bundled.lua", bundled, isUserScript = false)
        assertFalse(ScriptLibrary.deleteUserScript(context, entry))
        assertTrue(bundled.exists())
    }

    @Test fun deleteUserScriptRefusesAPathOutsideTheUserScriptFolderEvenIfFlaggedAsUserScript() {
        // A forged entry claiming to be a user script but pointing outside luascripts/.
        val outside = File(Pm3Resources.pm3Dir(context), "dumps/not_a_script.lua").apply {
            parentFile?.mkdirs(); writeText("-- should not be deletable from here")
        }
        val forged = ScriptEntry(ScriptKind.LUA, "../dumps/not_a_script.lua", outside, isUserScript = true)
        assertFalse(ScriptLibrary.deleteUserScript(context, forged))
        assertTrue(outside.exists())
    }

    @Test fun deleteUserScriptRemovesARealUserScript() {
        val file = File(userLua, "mine.lua").apply { writeText("-- mine") }
        val entry = ScriptEntry(ScriptKind.LUA, "mine.lua", file, isUserScript = true)
        assertTrue(ScriptLibrary.deleteUserScript(context, entry))
        assertFalse(file.exists())
    }

    @Test fun readSourceReturnsWholeFileWhenUnderTheLimit() {
        val file = File(userLua, "short.lua").apply { writeText("print('hi')") }
        val entry = ScriptEntry(ScriptKind.LUA, "short.lua", file, isUserScript = true)
        assertEquals("print('hi')", ScriptLibrary.readSource(entry))
    }

    @Test fun readSourceTruncatesAnOversizedFileAndSaysSo() {
        val file = File(userLua, "huge.lua").apply { writeText("x".repeat(1000)) }
        val entry = ScriptEntry(ScriptKind.LUA, "huge.lua", file, isUserScript = true)
        val result = ScriptLibrary.readSource(entry, maxBytes = 100)
        assertTrue(result.startsWith("x".repeat(100)))
        assertTrue(result.contains("truncated"))
        assertTrue(result.contains("1000"))
    }

    @Test fun readSourceOfAMissingFileIsBlank() {
        val missing = File(userLua, "gone.lua")
        val entry = ScriptEntry(ScriptKind.LUA, "gone.lua", missing, isUserScript = true)
        assertEquals("", ScriptLibrary.readSource(entry))
    }

    @Test fun buildRunCommandUsesTheAbsolutePathNotTheBareRelativeName() {
        val file = File(shareLua, "shadow_target.lua").apply { writeText("-- bundled") }
        val entry = ScriptEntry(ScriptKind.LUA, "shadow_target.lua", file, isUserScript = false)
        val command = ScriptLibrary.buildRunCommand(entry, "")
        assertEquals("script run ${file.absolutePath}", command)
        assertFalse(command.contains("script run shadow_target.lua"))
    }

    @Test fun buildRunCommandDropsSemicolonsAndNewlinesFromArguments() {
        val file = File(shareLua, "safe.lua").apply { writeText("-- bundled") }
        val entry = ScriptEntry(ScriptKind.LUA, "safe.lua", file, isUserScript = false)
        val command = ScriptLibrary.buildRunCommand(entry, "ok; rm -rf /\nnext line\r")
        assertFalse(command.contains(";"))
        assertFalse(command.contains("\n"))
        assertFalse(command.contains("\r"))
        assertEquals("script run ${file.absolutePath} ok rm -rf /next line", command)
    }

    @Test fun buildRunCommandWithBlankArgumentsOmitsTheTrailingSpace() {
        val file = File(shareLua, "noargs.lua").apply { writeText("-- bundled") }
        val entry = ScriptEntry(ScriptKind.LUA, "noargs.lua", file, isUserScript = false)
        assertEquals("script run ${file.absolutePath}", ScriptLibrary.buildRunCommand(entry, "   "))
    }
}
