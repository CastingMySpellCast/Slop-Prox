package dev.proxmark.pocket

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import dev.proxmark.pocket.commands.CommandFiles
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.tools.SavedTag
import dev.proxmark.pocket.tools.TagFamily
import dev.proxmark.pocket.tools.TagFrequency
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * On a phone `Context.filesDir` is `/data/user/0/<app>/files`, a link to `/data/data/<app>/files`.
 * The vault hands out the resolved form, the rest of the app the linked one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SymlinkedStorageTest {
    @get:Rule(order = -2) val freshViewModels = FreshViewModels()
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val model get() = ViewModelProvider(ui.activity)[PocketModel::class.java]
    private val userDir get() = Pm3Resources.pm3Dir(ui.activity)

    @Before fun linkTheHomeFolder() {
        val home = Pm3Resources.homeDir(ui.activity)
        val real = File(home.parentFile, "real-home")
        home.deleteRecursively()
        real.deleteRecursively()
        File(real, userDir.name).mkdirs()
        Files.createSymbolicLink(home.toPath(), real.toPath())
    }

    private fun dump(name: String) = File(userDir, name).apply { writeBytes(ByteArray(1024)) }

    @Test fun anImportedFileIsNamedAsTheClientCanOpenIt() = ui.runOnIdle {
        val imported = model.importWorkspaceFile("mine.pm3", "1\n2\n".toByteArray())!!
        assertEquals("mine.pm3", CommandFiles.argumentFor(userDir, imported))
    }

    @Test fun aSavedCopyShowsItsPlaceInTheVault() {
        ui.runOnIdle { model.previewSavedCopy(dump("a.bin")) }
        ui.runOnIdle { assertEquals("a.bin", model.previewFile?.relativePath) }
    }

    @Test fun aDumpIsNotOfferedForComparisonWithItself() = ui.runOnIdle {
        val mine = dump("a.bin")
        dump("b.bin")
        assertEquals(listOf("b.bin"), model.otherDumpFiles(mine).map { it.name })
    }

    @Test fun aRenamedDumpStaysWithItsSavedCard() {
        ui.runOnIdle {
            dump("old.bin")
            model.loadSavedTagIntoWorkflow(
                SavedTag(
                    label = "Door", family = TagFamily.MIFARE_CLASSIC, frequency = TagFrequency.HF_13_56,
                    title = "MIFARE Classic 1K", summaryBadge = "UID 04A1B2C3", uidOrId = "04A1B2C3",
                    dumpFile = "old.bin"
                )
            )
            model.saveCurrentTagToWallet("Door")
            val entry = Pm3Resources.listWorkspace(ui.activity).single { it.name == "old.bin" }
            model.renameWorkspaceEntry(entry, "new.bin")
        }
        ui.waitUntil(10_000) { model.vaultNotice?.startsWith("Renamed") == true }
        ui.runOnIdle { assertEquals("new.bin", model.savedTags.single { it.label == "Door" }.dumpFile) }
    }
}
