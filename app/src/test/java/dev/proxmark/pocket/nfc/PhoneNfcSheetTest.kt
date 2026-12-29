package dev.proxmark.pocket.nfc

import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import dev.proxmark.pocket.FreshViewModels
import dev.proxmark.pocket.MainActivity
import dev.proxmark.pocket.PhoneNfcScanResult
import dev.proxmark.pocket.PhoneNfcScanner
import dev.proxmark.pocket.PocketModel
import dev.proxmark.pocket.tools.HfDumpArtifact
import dev.proxmark.pocket.tools.TagFamily
import dev.proxmark.pocket.tools.WorkflowContext
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowNfcAdapter

/** The Phone NFC sheets, with a tag "tapped" through the reader mode of Robolectric's adapter. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneNfcSheetTest {
    @get:Rule(order = -2) val freshViewModels = FreshViewModels()
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val model get() = ViewModelProvider(ui.activity)[PocketModel::class.java]
    private val adapter get() = shadowOf(NfcAdapter.getDefaultAdapter(ui.activity))

    @Before fun turnNfcOn() {
        ui.runOnIdle {
            shadowOf(ui.activity.packageManager).setSystemFeature(PackageManager.FEATURE_NFC, true)
            adapter.setEnabled(true)
            model.activePhoneNfcTask = null
        }
    }

    @After fun closeSheet() {
        ui.runOnIdle { model.activePhoneNfcTask = null }
        PocketHceEngine.stop()
    }

    private fun open(task: PhoneNfcTask) {
        ui.runOnIdle { model.activePhoneNfcTask = task }
        ui.waitForIdle()
    }

    /** A tag with no technologies: every task answers that it cannot use it. */
    private fun tap() {
        ui.runOnIdle { adapter.dispatchTagDiscovered(ShadowNfcAdapter.createMockTag()) }
        ui.waitForIdle()
    }

    private fun start() {
        ui.onNodeWithText("Start writing").performScrollTo().performClick()
        ui.waitForIdle()
    }

    private fun recreate() {
        ui.activityRule.scenario.recreate()
        ui.waitForIdle()
    }

    @Test fun aRecreatedActivityKeepsTheSheetAsItWasAndDoesNotWriteAgain() {
        open(PhoneNfcTask.WriteMifareClassic("card.bin", ByteArray(1024), true, false, null))
        // "Write Block 0" is the first switch.
        ui.onAllNodes(isToggleable())[0].performClick()
        recreate()
        ui.onAllNodes(isToggleable())[0].assertIsOff()
        // a write does nothing until Start
        assertFalse(ui.runOnIdle { adapter.isInReaderMode })
        start()
        assertTrue(ui.runOnIdle { adapter.isInReaderMode })

        tap()
        ui.onNodeWithText("Target is not MIFARE Classic").assertExists()
        recreate()
        ui.onNodeWithText("Target is not MIFARE Classic").assertExists()
        assertFalse(ui.runOnIdle { adapter.isInReaderMode })

        ui.onNodeWithText("Write again…").performScrollTo().performClick()
        ui.waitForIdle()
        assertFalse(ui.runOnIdle { adapter.isInReaderMode })
        start()
        assertTrue(ui.runOnIdle { adapter.isInReaderMode })
    }

    @Test fun oneAttemptRunsOneOperationHoweverOftenTheReaderIsArmed() {
        val claim = AtomicBoolean(false)
        var runs = 0
        repeat(2) {
            ui.runOnIdle {
                PhoneNfcOperations.startReaderTask(ui.activity, PhoneNfcTask.Identify, ui.activity.filesDir, claim, {}) { runs++ }
                adapter.dispatchTagDiscovered(ShadowNfcAdapter.createMockTag())
            }
        }
        ui.runOnIdle { assertEquals(1, runs) }
    }

    @Test fun textStoredOnATagIsShownOnOneLineAndDoesNotNameTheCard() {
        val scan = PhoneNfcScanResult(
            "04 11 22 33 44 55 66", "04112233445566", "00 44", "00", listOf("NfcA", "Ndef"),
            "NTAG / MIFARE Ultralight", "hf-mf-0F036856-dump.bin\r\nsecond"
        )
        val shown = PhoneNfcScanner.toSyntheticScanOutput(scan).lines()
        assertTrue(shown.toString(), "[+] NDEF: hf-mf-0F036856-dump.bin second" in shown)
        ui.runOnIdle {
            model.ingestPhoneNfcOpResult(PhoneNfcOpResult(ok = true, headline = "", logText = "", scan = scan))
            assertEquals("04112233445566", model.workflow.detectedTag?.uidOrId)
            // a file name stored on the tag must not become the dump the next steps work on
            assertNull(model.workflow.lastDumpFile)
        }
    }

    @Test fun resumeIsStillOfferedAfterATapThatReadNothing() {
        val state = PartialMfcDumpState(
            uidCompact = "01020304",
            sectorCount = 16,
            dumpBytes = ByteArray(1024),
            keyBin = ByteArray(192),
            foundKeyAHex = List(16) { null },
            foundKeyBHex = List(16) { null },
            completedSectors = BooleanArray(16).also { it[0] = true },
            discoveredKeys = emptySet(),
            unknown = (64 until 1024).toSet()
        )
        open(PhoneNfcTask.DumpMifareClassic(null, resumeState = state))
        tap()
        ui.onNodeWithText("MIFARE Classic Unsupported on Tag/Phone").assertExists()
        ui.onNodeWithText("Resume from Sector 2 (1/16 saved)").assertExists()
    }

    @Test fun theSheetSaysWhyAReadWasNotTakenAsTheCardToCopy() {
        open(PhoneNfcTask.DumpMifareClassic(null))
        ui.runOnIdle {
            val sheet = model.phoneNfcSheet!!
            sheet.note = "This may be your copy, so the card to copy is still the dump read before."
            sheet.result = PhoneNfcOpResult(ok = true, headline = "Read", logText = "")
        }
        ui.onNodeWithText("This may be your copy", substring = true).assertExists()
    }

    @Test fun resumingTheSavedCardsOwnReadDoesNotSpeakOfAnotherCard() {
        ui.runOnIdle {
            model.controller.workflow = WorkflowContext(
                lastHfDump = HfDumpArtifact(TagFamily.MIFARE_CLASSIC, "MIFARE Classic 1K", "01020304", "x.bin")
            )
        }
        val state = PartialMfcDumpState(
            uidCompact = "01020304", sectorCount = 16, dumpBytes = ByteArray(1024), keyBin = ByteArray(192),
            foundKeyAHex = List(16) { null }, foundKeyBHex = List(16) { null },
            completedSectors = BooleanArray(16).also { it[0] = true }, discoveredKeys = emptySet(),
            unknown = (64 until 1024).toSet()
        )
        open(PhoneNfcTask.DumpMifareClassic(null, resumeState = state))
        ui.onNodeWithText("makes it the card to copy", substring = true).assertDoesNotExist()
        ui.runOnIdle { model.activePhoneNfcTask = null }
        ui.waitForIdle()
        open(PhoneNfcTask.DumpMifareClassic(null))
        ui.onNodeWithText("makes it the card to copy", substring = true).assertExists()
        ui.runOnIdle { model.controller.workflow = WorkflowContext() }
    }

    @Test fun theHceSheetOpensOnWhatIsBeingServed() {
        PocketHceEngine.configureAndStart(NdefDraftKind.WIFI, "net", "password1")
        ui.runOnUiThread { ui.activity.setContent { MaterialTheme { HceConfigSheet(onDismiss = {}) } } }
        ui.onNodeWithText(NdefDraftKind.WIFI.label).assertIsSelected()
        ui.onNodeWithText("net").assertExists()
        ui.onNodeWithText("password1").assertExists()
        // Another kind starts blank, and coming back shows what is served again.
        ui.onNodeWithText(NdefDraftKind.TEXT.label).performClick()
        ui.onNodeWithText("net").assertDoesNotExist()
        ui.onNodeWithText(NdefDraftKind.WIFI.label).performClick()
        ui.onNodeWithText("net").assertExists()
    }

    @Test fun apdusAreNotSentWhileALineIsNotHex() {
        ui.runOnUiThread { ui.activity.setContent { MaterialTheme { ApduConsoleSheet(onDismiss = {}, onStart = {}) } } }
        ui.onNodeWithText("Hex APDUs (one per line)").performTextReplacement("00 A4 04 00\n00 B0 0")
        ui.onNodeWithText("Not hex: line 2").assertExists()
        ui.onNodeWithText("Tap Smartcard to Send APDUs").assertIsNotEnabled()
    }
}
