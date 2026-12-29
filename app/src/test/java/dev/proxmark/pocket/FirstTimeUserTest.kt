package dev.proxmark.pocket

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.proxmark.pocket.flow.CommandVerdict
import dev.proxmark.pocket.nativebridge.Pm3Resources
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FirstTimeUserTest {
    private fun table(vararg rows: Pair<Int, String>) =
        rows.joinToString("\n") { (block, result) -> "[=]   $block | 00 11 22 33 | ( $result )" }

    @Test fun aRestoreRefusedOnlyAtBlockZeroIsSaidToBeWritten() {
        val verdict = CommandVerdict.of("hf mf restore --1k -f a.bin", table(0 to "fail", 1 to "ok", 2 to "ok"), true)!!
        assertTrue(verdict.message, verdict.ok && "except the card number" in verdict.message)
    }

    @Test fun aRestoreOntoACardWithKeysOfItsOwnNamesTheBoxToTick() {
        val verdict = CommandVerdict.of("hf mf restore --1k -f a.bin", table(1 to "fail", 2 to "fail"), true)!!
        assertTrue(verdict.message, "This card already has these keys" in verdict.message)
    }

    @Test fun theNewestSavedFileComesFirst() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val dir = File(Pm3Resources.pm3Dir(context), "order").apply { mkdirs() }
        File(dir, "a-old.bin").apply { writeText("1"); setLastModified(1_000_000_000_000) }
        File(dir, "b-new.bin").apply { writeText("2"); setLastModified(1_700_000_000_000) }
        assertEquals(listOf("b-new.bin", "a-old.bin"), Pm3Resources.listWorkspace(context, "order").map { it.name })
    }

    @Test fun aKeyListImportedFromTheDictionariesBecomesADictionary() {
        val model = PocketModel(ApplicationProvider.getApplicationContext())
        model.importingKeys = true
        val saved = model.importWorkspaceFile("mine.txt", "FFFFFFFFFFFF\n".toByteArray())!!
        assertEquals("mine.dic", saved.name)
        assertEquals("dictionaries", saved.parentFile!!.name)
    }
}
