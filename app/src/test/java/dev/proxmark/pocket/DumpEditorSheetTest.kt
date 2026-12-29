package dev.proxmark.pocket

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.nativebridge.WorkspaceEntry
import dev.proxmark.pocket.tools.DumpInspector
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DumpEditorSheetTest {
    private val ui = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(ComposeHost()).around(ui)

    private var dismissed = 0
    private var written: ByteArray? = null

    private fun dump(): ByteArray = ByteArray(1024).also { bytes ->
        byteArrayOf(0x04, 0x11, 0x22, 0x33, 0x04, 0x08, 0x04, 0x00).copyInto(bytes)
        val trailer = DumpInspector.parseHexBytes("FFFFFFFFFFFFFF078069FFFFFFFFFFFF", 16)!!
        for (sector in 0 until 16) trailer.copyInto(bytes, (sector * 4 + 3) * 16)
    }

    private val edits = InspectorEdits()
    private var shown by mutableStateOf(true)

    private fun open() {
        val folder = Pm3Resources.pm3Dir(ApplicationProvider.getApplicationContext()).apply { mkdirs() }
        val file = File(folder, "hf-mf-04112233-dump.bin").apply { writeBytes(dump()) }
        val entry = WorkspaceEntry(file.name, file.name, file, false, file.length(), file.lastModified())
        ui.setContent {
            MaterialTheme {
                if (shown) WorkspaceInspectorSheet(
                    entry = entry,
                    rawContent = "",
                    initialBytes = dump(),
                    initialStructured = DumpInspector.inspectAnyFile(file),
                    otherDumps = emptyList(),
                    onDismiss = { dismissed++ },
                    onShare = {},
                    onDelete = {},
                    onSaveModifiedDump = { _, _, _ -> null },
                    onSyncKeysToDictionary = { 0 },
                    onWriteViaPhoneNfc = { _, bytes, _, _, _ -> written = bytes },
                    edits = edits,
                    onRunCommand = {}
                )
            }
        }
        // the file is read off the main thread
        ui.waitUntil(10_000) { ui.onAllNodesWithText("Restore to card").fetchSemanticsNodes().isNotEmpty() }
    }

    /** Turning the phone builds the screen again around the same model. */
    @Test fun unsavedEditsOutliveTheScreen() {
        open()
        ui.onNode(hasText("Edit") and isSelectable()).performClick()
        ui.onNode(hasSetTextAction() and hasText("4-byte UID")).performScrollTo().performTextReplacement("0A0B0C0D")
        press("Apply UID")

        ui.runOnIdle { shown = false }
        ui.runOnIdle { shown = true }
        ui.waitForIdle()

        ui.onNodeWithText("Restore to card").assertDoesNotExist()
        press("Close")
        ui.onNodeWithText("Discard your edits?").assertExists()
        assertEquals(0x0A.toByte(), edits.document!!.bytes[0])
    }

    private fun press(text: String) = ui.onNodeWithText(text).performScrollTo().performClick()

    @Test fun editsHideTheCommandsForTheOldFileAndAreNotDroppedUnasked() {
        open()
        ui.onNode(hasText("Edit") and isSelectable()).performClick()
        ui.onNode(hasSetTextAction() and hasText("4-byte UID")).performScrollTo().performTextReplacement("0A0B0C0D")
        press("Apply UID")

        ui.onNodeWithText("Restore to card").assertDoesNotExist()
        ui.onNodeWithText("hf mf view").assertDoesNotExist()

        press("Close")
        ui.onNodeWithText("Discard your edits?").assertExists()
        ui.onNodeWithText("Keep editing").performClick()
        assertEquals(0, ui.runOnIdle { dismissed })

        press("Close")
        ui.onNodeWithText("Discard").performClick()
        assertEquals(1, ui.runOnIdle { dismissed })
    }

    @Test fun writingUnsavedEditsByPhoneAsksFirst() {
        open()
        ui.onNode(hasText("Edit") and isSelectable()).performClick()
        ui.onNode(hasSetTextAction() and hasText("4-byte UID")).performScrollTo().performTextReplacement("0A0B0C0D")
        press("Apply UID")

        press("Write via Phone NFC")
        ui.onNodeWithText("Write without saving?").assertExists()
        assertNull(ui.runOnIdle { written })

        ui.onNodeWithText("Write").performClick()
        assertArrayEquals(byteArrayOf(0x0A, 0x0B, 0x0C, 0x0D), ui.runOnIdle { written }!!.copyOf(4))
    }
}
