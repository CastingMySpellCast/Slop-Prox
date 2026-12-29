package dev.proxmark.pocket

import androidx.compose.ui.text.TextLayoutResult
import android.view.ViewGroup
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.nativebridge.WorkspaceEntry
import dev.proxmark.pocket.tools.DumpInspector
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DumpEditorFindingsTest {
    private val ui = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(ComposeHost()).around(ui)

    private val edits = InspectorEdits()
    private var saved = 0
    private var written = 0

    private fun classic(size: Int = 1024): ByteArray = ByteArray(size).also { bytes ->
        byteArrayOf(0x04, 0x11, 0x22, 0x33, 0x04, 0x08, 0x04, 0x00).copyInto(bytes)
        val trailer = DumpInspector.parseHexBytes("FFFFFFFFFFFFFF078069FFFFFFFFFFFF", 16)!!
        for (sector in 0 until minOf(size / 64, 32)) trailer.copyInto(bytes, (sector * 4 + 3) * 16)
    }

    private fun file(name: String, content: ByteArray): File =
        File(Pm3Resources.pm3Dir(ApplicationProvider.getApplicationContext()).apply { mkdirs() }, name)
            .apply { writeBytes(content) }

    /** A JSON dump whose block 1 was never read. */
    private fun partial(): File {
        val bytes = classic()
        val blocks = (0 until 64).joinToString(",") { block ->
            val hex = if (block == 1) "??".repeat(16) else DumpInspector.hexCompact(bytes, block * 16, 16)
            "\"$block\":\"$hex\""
        }
        return file("hf-mf-04112233-dump.json", """{"FileType":"mfc v2","blocks":{$blocks}}""".toByteArray())
    }

    private fun open(file: File, others: List<File> = emptyList()) {
        ui.setContent {
            MaterialTheme {
                WorkspaceInspectorSheet(
                    entry = entry(file),
                    rawContent = "",
                    initialBytes = DumpInspector.readDumpBytes(file),
                    initialStructured = DumpInspector.inspectAnyFile(file),
                    otherDumps = others,
                    onDismiss = {},
                    onShare = {},
                    onDelete = {},
                    onSaveModifiedDump = { _, _, _ -> saved++; null },
                    onSyncKeysToDictionary = { 0 },
                    onWriteViaPhoneNfc = { _, _, _, _, _ -> written++ },
                    edits = edits,
                    onRunCommand = {}
                )
            }
        }
        ui.waitUntil(10_000) { ui.onAllNodesWithText("Save as:", substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun entry(file: File) =
        WorkspaceEntry(file.name, file.name, file, false, file.length(), file.lastModified())

    private fun tab(name: String) = ui.onNode(hasText(name) and isSelectable()).performClick()
    private fun field(label: String) = ui.onNode(hasSetTextAction() and hasText(label))
    // performScrollTo only moves the nearest scrolling row, so a chip below the fold is pressed by its action
    private fun press(text: String) = ui.onNodeWithText(text).performSemanticsAction(SemanticsActions.OnClick)

    @Test fun typedButNotAppliedValuesAreNotDroppedUnasked() {
        open(file("hf-mf-04112233-dump.bin", classic()))
        tab("Edit")
        field("4-byte UID").performScrollTo().performTextReplacement("0A0B0C0D")
        tab("Inspect")
        tab("Edit")
        field("4-byte UID").assert(hasText("0A0B0C0D"))
        ui.onNodeWithText("Typed but not applied: the UID", substring = true).assertExists()

        press("Close")
        ui.onNodeWithText("Discard your edits?").assertExists()
        ui.onNodeWithText("Keep editing").performClick()
        ui.waitForIdle()
        press("Write via Phone NFC")
        ui.onNodeWithText("Leave out what you typed?").assertExists()
        assertEquals(0, ui.runOnIdle { written })
    }

    @Test fun renameAsksBeforeDroppingWhatWasTyped() {
        open(file("hf-mf-04112233-dump.bin", classic()))
        tab("Edit")
        field("4-byte UID").performScrollTo().performTextReplacement("0A0B0C0D")
        press("Rename")
        ui.onNodeWithText("Leave out what you typed?").assertExists()
    }

    @Test fun backOnAndroid13AsksBeforeDroppingWhatWasTyped() {
        open(file("hf-mf-04112233-dump.bin", classic()))
        tab("Edit")
        field("4-byte UID").performScrollTo().performTextReplacement("0A0B0C0D")
        ui.waitForIdle()

        ui.runOnIdle { systemBack() }
        ui.waitForIdle()

        ui.onNodeWithText("Discard your edits?").assertExists()
        ui.onNodeWithText("Keep editing").performClick()
        field("4-byte UID").assert(hasText("0A0B0C0D"))
    }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi")
    fun aBlockStaysOnOneLineOnASmallPhone() {
        open(file("hf-mf-04112233-dump.bin", classic()))
        val layouts = mutableListOf<TextLayoutResult>()
        ui.onNode(hasText("  1: 00", substring = true)).performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            it(layouts)
        }
        assertEquals(1, layouts.single().lineCount)
    }

    /** What Android 13+ calls: the callback the sheet's own window registered when it was created. */
    private fun systemBack() {
        fun find(view: View): View? = if (view.javaClass.simpleName == "ModalBottomSheetDialogLayout") view
        else (view as? ViewGroup)?.let { group -> (0 until group.childCount).firstNotNullOfOrNull { find(group.getChildAt(it)) } }
        val layout = find(ShadowDialog.getLatestDialog().window!!.decorView)!!
        val field = layout.javaClass.getDeclaredField("backCallback").apply { isAccessible = true }
        (field.get(layout) as android.window.OnBackInvokedCallback).onBackInvoked()
    }

    @Test fun whatWasNeverReadShowsAsUnreadEverywhere() {
        val other = file("other-dump.bin", classic())
        open(partial(), listOf(other))
        ui.onAllNodesWithText("?? ?? ??", substring = true).onFirst().assertExists()

        tab("Diff")
        ui.onNodeWithText("other-dump.bin").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("No difference in what was read").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("16 bytes marked ??", substring = true).assertExists()
    }

    @Test fun aFileThatCannotBeComparedSaysSo() {
        val other = file("notes-dump.json", "not a dump".toByteArray())
        open(file("hf-mf-04112233-dump.bin", classic()), listOf(other))
        tab("Diff")
        ui.onNodeWithText("notes-dump.json").performClick()
        ui.waitUntil(10_000) {
            ui.onAllNodesWithText("cannot be read as a card dump", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun typingOverAnUnreadBlockMakesItRead() {
        open(partial())
        tab("Edit")
        val block = field("32 hex chars (16 bytes)")
        ui.onAllNodesWithText("Next")[1].performScrollTo().performClick()
        ui.runOnIdle { edits.type("b:1", "00".repeat(16), "??".repeat(16)) }
        block.performScrollTo()
        press("Apply Block 1")
        assertTrue(ui.runOnIdle { edits.document!!.unknown }.isEmpty())
    }

    @Test fun whatApplyDidAndSaveCopyShowWithoutScrolling() {
        open(file("hf-mf-04112233-dump.bin", classic()))
        tab("Edit")
        field("4-byte UID").performScrollTo().performTextReplacement("0A0B0C0D")
        press("Apply UID")
        ui.onNodeWithText("Updated Block 0 UID", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Save Copy").assertIsDisplayed()
    }

    @Test fun aTappedBlockOpensItsOwnEditorFirst() {
        open(file("hf-mf-04112233-dump.bin", classic()))
        val row = ui.onNodeWithText("  5: ", substring = true)
        val bounds = row.performScrollTo().getUnclippedBoundsInRoot()
        assertTrue("row is ${bounds.bottom - bounds.top} tall", bounds.bottom - bounds.top >= 48.dp)
        row.performClick()
        ui.onNodeWithText("Block 5 of 63 (16 bytes)").assertIsDisplayed()
        ui.onNodeWithText("Apply Block 5").assertIsDisplayed()
    }

    @Test fun uidValuesThatCannotBeAppliedSayWhy() {
        open(file("hf-mf-04112233-dump.bin", classic()))
        tab("Edit")
        field("SAK").performScrollTo().performTextReplacement("8")
        ui.onNodeWithText("The SAK is 2 hex characters", substring = true).assertExists()
        ui.onNodeWithText("Apply UID").assertIsNotEnabled()
        field("SAK").performTextReplacement("0C")
        ui.onNodeWithText("Apply UID").assertIsNotEnabled()
        ui.onNodeWithText("may not be selectable", substring = true).assertExists()
        press("I understand")
        ui.onNodeWithText("Apply UID").assertIsEnabled()
    }

    @Test fun anEv1SizedDumpIsNotOfferedForClone() {
        open(file("hf-mf-04112233-dump.bin", classic(1152)))
        tab("Edit")
        field("4-byte UID").performScrollTo().performTextReplacement("0A0B0C0D")
        press("Apply UID")
        ui.onNodeWithText("Save Copy").assertExists()
        ui.onNodeWithText("Save & Clone").assertDoesNotExist()
    }

    /** The control for the test above: the same steps on a 1K dump do offer the clone. */
    @Test fun a1kDumpIsOfferedForClone() {
        open(file("hf-mf-04112233-dump.bin", classic()))
        tab("Edit")
        field("4-byte UID").performScrollTo().performTextReplacement("0A0B0C0D")
        press("Apply UID")
        ui.onNodeWithText("Save & Clone").assertExists()
    }

    @Test fun aFileKnownOnlyByItsSizeAsksBeforeAPhoneWrite() {
        open(file("mystery.bin", ByteArray(1024) { 0x55 }))
        ui.waitUntil(10_000) { ui.onAllNodesWithText("Restore to card").fetchSemanticsNodes().isNotEmpty() }
        press("Write via Phone NFC")
        ui.onNodeWithText("Only the file size suggests", substring = true).assertExists()
        assertEquals(0, ui.runOnIdle { written })
    }

    @Test fun syncingKeysFromAFileWithoutAnySaysSo() {
        open(file("hf-mf-04112233-dump.bin", ByteArray(1024)))
        press("Save keys to my list")
        ui.onNodeWithText("No keys were found", substring = true).assertExists()
    }
}
