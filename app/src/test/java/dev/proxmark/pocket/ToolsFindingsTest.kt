package dev.proxmark.pocket

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.tools.ParamFileKind
import dev.proxmark.pocket.tools.ToolCatalog
import dev.proxmark.pocket.tools.ToolCategory
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ToolsFindingsTest {
    @get:Rule(order = -2) val freshViewModels = FreshViewModels()
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val model get() = ViewModelProvider(ui.activity)[PocketModel::class.java]

    private fun openCatalog(category: ToolCategory) {
        ui.waitUntil(10_000) { !model.busy }
        ui.runOnIdle {
            model.refreshResourcesState(force = true)
            model.navigate(Page.TOOLS)
            model.openCatalog(category)
        }
    }

    private fun scrollTo(text: String) =
        ui.onNode(hasTestTag("tools_lazy_list")).performScrollToNode(hasText(text))

    private fun vault(name: String, bytes: ByteArray) =
        File(Pm3Resources.pm3Dir(RuntimeEnvironment.getApplication()), name).apply {
            parentFile!!.mkdirs()
            writeBytes(bytes)
        }

    private fun openTool(id: String, lastDump: String? = null, lastKey: String? = null, reader: Boolean = false) {
        val tool = ToolCatalog.tools.first { it.id == id }
        if (reader) ui.runOnIdle { model.startDemo() }
        openCatalog(tool.category)
        ui.waitUntil(10_000) { !model.busy }
        ui.runOnIdle { model.controller.workflow = model.workflow.copy(lastDumpFile = lastDump, lastKeyFile = lastKey) }
        ui.waitUntil(10_000) { runCatching { scrollTo(tool.title) }.isSuccess }
        ui.onNodeWithText(tool.title).performClick()
    }

    private fun preview(text: String) = ui.onAllNodes(hasText(text, substring = true)).onFirst().assertExists()

    private fun classicDumps() {
        vault("hf-mf-AAAAAAAA-dump.bin", ByteArray(4096))
        vault("hf-mf-AAAAAAAA-key.bin", ByteArray(480))
        vault("hf-mf-BBBBBBBB-dump.bin", ByteArray(1024))
        vault("hf-mf-BBBBBBBB-key.bin", ByteArray(192))
    }

    @Test fun restoreTakesTheSizeAndKeyFileOfThePickedDump() {
        classicDumps()
        openTool("hf_mf_restore", lastDump = "hf-mf-BBBBBBBB-dump.bin", lastKey = "hf-mf-BBBBBBBB-key.bin")
        ui.waitUntil(10_000) { model.savedDumps.size >= 2 }
        ui.onAllNodes(hasText("hf-mf-AAAAAAAA-dump.bin")).onLast().performScrollTo().performClick()
        preview("hf mf restore --4k -f hf-mf-AAAAAAAA-dump.bin -k hf-mf-AAAAAAAA-key.bin")
    }

    @Test fun anNtagDumpIsNotOfferedToMifareRestore() {
        classicDumps()
        vault("hf-mfu-04010203040506-dump.bin", ByteArray(188))
        openTool("hf_mf_restore")
        ui.waitUntil(10_000) { model.savedDumps.size >= 3 }
        ui.onAllNodes(hasText("hf-mf-AAAAAAAA-dump.bin")).onFirst().assertExists()
        ui.onAllNodes(hasText("hf-mfu-04010203040506-dump.bin")).assertCountEquals(0)
    }

    @Test fun anotherFamilysDumpTypedByNameIsNotRestored() {
        classicDumps()
        vault("hf-mfu-04010203040506-dump.bin", ByteArray(188))
        openTool("hf_mf_restore", reader = true)
        ui.onNode(hasSetTextAction() and hasText("Dump file *")).performScrollTo()
            .performTextReplacement("hf-mfu-04010203040506-dump.bin")
        preview("not MIFARE Classic")
        ui.onNodeWithText("Run").performScrollTo().assertIsNotEnabled()
    }

    @Test fun aRenamedDumpDoesNotKeepAnotherCardsKeys() {
        classicDumps()
        vault("work badge.bin", ByteArray(1024).also { it[0] = 0x0B; it[1] = 0x0B; it[2] = 0x0B; it[3] = 0x0B })
        openTool("hf_mf_restore", reader = true, lastKey = "hf-mf-AAAAAAAA-key.bin")
        ui.onNode(hasSetTextAction() and hasText("Dump file *")).performScrollTo()
            .performTextReplacement("work badge.bin")
        ui.waitForIdle()
        ui.onNode(hasSetTextAction() and hasText("hf-mf-AAAAAAAA-key.bin")).assertDoesNotExist()
    }

    @Test fun hidCloneNeedsACredential() {
        openTool("lf_hid_clone", reader = true)
        ui.onNodeWithText("Run").performScrollTo().assertIsNotEnabled()
        ui.onNode(hasSetTextAction() and hasText("Facility code")).performScrollTo().performTextReplacement("101")
        ui.onNodeWithText("Run").performScrollTo().assertIsNotEnabled()
        ui.onNode(hasSetTextAction() and hasText("Card number")).performScrollTo().performTextReplacement("4242")
        preview("lf hid clone -w H10301 --fc 101 --cn 4242")
    }

    @Test fun aShortPasswordIsNotRun() {
        openTool("lf_t55xx_wipe_locked", reader = true)
        ui.onNode(hasSetTextAction() and hasText("Password of the tag *")).performTextReplacement("1234")
        preview("8 hex digits")
        ui.onNodeWithText("Run").performScrollTo().assertIsNotEnabled()
    }

    @Test fun aReaderToolWithoutAReaderOffersToConnect() {
        openTool("lf_em_clone")
        ui.onNodeWithText("Connect reader").assertExists()
        ui.onAllNodes(hasText("Run")).assertCountEquals(0)
    }

    @Test fun theAntennaTuneSaysToClearTheAntennasFirst() {
        openTool("hw_tune")
        ui.onNodeWithText("Placement: Move all cards, tags, and metal away from both antennas.").assertExists()
    }

    @Test fun aNewDumpDoesNotEmptyTheOpenSheet() {
        openTool("wiegand_decode")
        ui.onNode(hasSetTextAction() and hasText("Raw hex *")).performTextReplacement("2004CA2125")
        ui.runOnIdle { model.controller.workflow = model.workflow.copy(lastDumpFile = "hf-mf-AAAAAAAA-dump.bin") }
        preview("wiegand decode --raw 2004CA2125")
    }

    @Test fun ndefDecodeTakesPastedHexWithADumpAround() {
        classicDumps()
        openTool("nfc_decode", lastDump = "hf-mf-AAAAAAAA-dump.bin")
        ui.onNode(hasSetTextAction() and hasText("Hex payload (optional)")).performTextReplacement("D101")
        ui.onAllNodes(hasText("nfc decode -d D101")).onFirst().assertExists()
    }

    @Test fun aScriptDoesNotRunWithoutAYes() {
        val script = File(Pm3Resources.pm3Dir(RuntimeEnvironment.getApplication()), "luascripts/wipe_all.lua")
        script.parentFile!!.mkdirs()
        script.writeText("print('gone')")
        openCatalog(ToolCategory.SCRIPTS)
        ui.waitUntil(10_000) { runCatching { scrollTo("wipe_all.lua") }.isSuccess }
        ui.onNodeWithText("wipe_all.lua").performClick()
        ui.onNodeWithText("Run").performScrollTo().performClick()
        ui.onNodeWithText("Confirm wipe_all.lua?").assertIsDisplayed()
        ui.runOnIdle { assertFalse(model.busy); assertEquals("", model.plainOutputText().trim()) }
        ui.onNodeWithText("Cancel").performClick()
        // the sheet is still there to change the arguments or read the source
        ui.onNodeWithText("View Source").assertExists()
    }

    @Test fun cancellingAWriteKeepsWhatWasTyped() {
        val tool = ToolCategory.entries.flatMap { ToolCatalog.byCategory(it) }
            .first { it.destructive && it.params.any { p -> !p.isFlagOnly && p.choices.isEmpty() && p.fileKind == ParamFileKind.NONE } }
        ui.runOnIdle { model.startDemo() }
        openCatalog(tool.category)
        scrollTo(tool.title)
        ui.onNodeWithText(tool.title).performClick()
        val fields = tool.params.filter { !it.isFlagOnly && it.choices.isEmpty() }
        fields.forEachIndexed { index, param ->
            val label = if (param.required) "${param.label} *" else param.label
            val value = if (index == 0) "1234" else param.defaultValue.ifBlank { "1234" }
            ui.onNode(hasSetTextAction() and hasText(label)).performScrollTo().performTextReplacement(value)
        }
        ui.onNodeWithText("Run").performScrollTo().performClick()
        ui.onNodeWithText("Confirm ${tool.title}?").assertIsDisplayed()
        ui.onNodeWithText("Cancel").performClick()
        ui.onAllNodes(hasSetTextAction() and hasText("1234", substring = true)).onFirst().assertExists()
    }
}
