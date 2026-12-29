package dev.proxmark.pocket

import org.robolectric.Shadows.shadowOf
import android.content.pm.PackageManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.nfc.PhoneNfcTask
import dev.proxmark.pocket.tools.DumpGaps
import dev.proxmark.pocket.tools.HfDumpArtifact
import dev.proxmark.pocket.tools.KnownVaultCard
import dev.proxmark.pocket.tools.MagicCardType
import dev.proxmark.pocket.tools.SavedTag
import dev.proxmark.pocket.tools.TagFamily
import dev.proxmark.pocket.tools.TagFrequency
import dev.proxmark.pocket.tools.VerifyOutcome
import dev.proxmark.pocket.tools.VerifyResult
import dev.proxmark.pocket.tools.WorkflowContext
import dev.proxmark.pocket.transport.TransportKind
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Flows that could write to the wrong card, or cut a write off, on Home and in Field Mode. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class CardSafetyUiTest {
    @get:Rule(order = -2) val freshViewModels = FreshViewModels()
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val model get() = ViewModelProvider(ui.activity)[PocketModel::class.java]

    @Before fun reset() = ui.runOnIdle {
        model.disconnect()
        model.clearWorkflowTag()
        model.activePhoneNfcTask = null
        model.setFieldMode(false)
        model.navigate(Page.HOME)
    }

    @After fun idle() = ui.runOnIdle {
        model.controller.activeCommandLabel = null
        model.controller.progress = null
    }

    private fun card(uid: String, dump: String? = "hf-mf-$uid-dump.bin") = SavedTag(
        label = "Card $uid", notes = "", family = TagFamily.MIFARE_CLASSIC, frequency = TagFrequency.HF_13_56,
        title = "MIFARE Classic 1K", summaryBadge = "UID $uid", uidOrId = uid, mifareSizeFlag = "--1k",
        dumpFile = dump
    )

    private fun dumpFile(name: String) = File(Pm3Resources.pm3Dir(ui.activity).apply { mkdirs() }, name)
        .apply { writeBytes(ByteArray(1024)) }

    private fun load(saved: SavedTag) = ui.runOnIdle { model.loadSavedTagIntoWorkflow(saved) }

    private fun usbReader() = ui.runOnIdle {
        model.controller.activeDeviceLabel = "PM3_RDV4.0"
        model.controller.transport = TransportKind.USB_OTG
    }

    private fun present(text: String) = ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    // a phone without it is offered no phone step, and the simulated one has none until told
    private fun giveThePhoneNfc() {
        ui.runOnIdle { shadowOf(ui.activity.packageManager).setSystemFeature(PackageManager.FEATURE_NFC, true) }
        ui.activityRule.scenario.recreate()
    }

    // The Phone NFC sheet says what it will overwrite and waits for "Start writing"
    // (PhoneNfcSheetTest); a second dialog in front of it is not wanted.
    private fun phoneWriteGoesToItsSheet(field: Boolean) {
        giveThePhoneNfc()
        dumpFile("hf-mf-04A1B2C3-dump.bin")
        load(card("04A1B2C3"))
        ui.runOnIdle { model.setFieldMode(field) }
        ui.onNodeWithText("Tap Card to Write").performScrollTo().performClick()
        ui.waitUntil(5000) { model.activePhoneNfcTask is PhoneNfcTask.WriteMifareClassic }
        assertTrue(!present("Confirm Write Saved Dump with Phone NFC?"))
        ui.runOnIdle { model.activePhoneNfcTask = null }
    }

    @Test fun aPhoneWriteOnHomeIsAskedOnce() = phoneWriteGoesToItsSheet(field = false)

    @Test fun aPhoneWriteInFieldModeIsAskedOnce() = phoneWriteGoesToItsSheet(field = true)

    @Test fun aGuidedWriteOfAPartialReadSaysWhatWasNeverRead() {
        usbReader()
        val dump = dumpFile("hf-mf-04A1B2C3-dump.bin")
        // as cmdhfmf.c reports a partial read; the file itself holds stand-ins there
        DumpGaps.record(
            "[-] Sector  1... no working key\n[+] Saved 1024 bytes to binary file `${dump.absolutePath}`\n"
        )
        dumpFile("hf-mf-04A1B2C3-key.bin")
        load(card("04A1B2C3").copy(keyFile = "hf-mf-04A1B2C3-key.bin"))
        ui.onNodeWithText("Restore to Gen2 / CUID Blank").performScrollTo().performClick()
        ui.onNodeWithText("were never read (blocks 4, 5, 6, 7)", substring = true).assertExists()
    }

    @Test fun aGuidedWriteOfADumpWithQuestionMarksSaysWhatWasNeverRead() {
        usbReader()
        val trailer = "FF FF FF FF FF FF FF 07 80 69 FF FF FF FF FF FF"
        val blocks = (0 until 64).joinToString("") { n ->
            val data = when {
                n == 4 -> List(16) { "??" }.joinToString(" ")
                n % 4 == 3 -> trailer
                else -> List(16) { "11" }.joinToString(" ")
            }
            "Block $n: $data\n"
        }
        dumpFile("hf-mf-04A1B2C3-dump.nfc").writeText(
            "Filetype: Flipper NFC device\nVersion: 4\nDevice type: Mifare Classic\nUID: 04 A1 B2 C3\n" +
                "ATQA: 00 04\nSAK: 08\nMifare Classic type: 1K\nData format version: 2\n$blocks"
        )
        load(card("04A1B2C3", dump = "hf-mf-04A1B2C3-dump.nfc"))
        ui.onNodeWithText("Clone to Gen1A Magic Card").performScrollTo().performClick()
        ui.onNodeWithText("were never read", substring = true).assertExists()
    }

    @Test fun fieldModeNamesAWriteThatKeepsTheCardInPlace() {
        usbReader()
        ui.runOnIdle {
            // a magic blank on the antenna: the card there is the one to write, not one to swap away
            model.controller.workflow = WorkflowContext(
                detectedTag = card("11223344", dump = null).toDetectedTag().copy(magicType = MagicCardType.GEN1A),
                lastHfDump = HfDumpArtifact(TagFamily.MIFARE_CLASSIC, "MIFARE Classic 1K", "04A1B2C3",
                    "hf-mf-04A1B2C3-dump.bin", mifareSizeFlag = "--1k")
            )
            model.setFieldMode(true)
        }
        ui.onNodeWithText("Write to This Card").performScrollTo().assertIsDisplayed()
        assertTrue(!present("Swap Card & Write"))
    }

    @Test fun theFieldPillDoesNotDisconnectOnOneTap() {
        usbReader()
        ui.runOnIdle { model.setFieldMode(true) }
        ui.onNodeWithText("PM3 · ", substring = true).performClick()
        assertTrue(model.connected)
        ui.onNodeWithText("Disconnect the reader?").assertIsDisplayed()
        ui.onNodeWithText("Stay connected").performClick()
        assertTrue(model.connected)
        ui.onNodeWithText("PM3 · ", substring = true).performClick()
        ui.onNodeWithText("Disconnect").performClick()
        ui.waitUntil(5000) { !model.connected }
    }

    @Test fun aSavedCardDoesNotKeepThePreviousCardsSavedDump() {
        val dumpA = dumpFile("hf-mf-04AAAAAA-dump.bin")
        val known = KnownVaultCard("04AAAAAA", dumpA, null)
        load(card("04AAAAAA", dump = null))
        ui.runOnIdle { model.controller.knownVaultCard = known }
        assertEquals(known, model.knownVaultCard)

        load(card("04BBBBBB", dump = null))
        assertNull(model.knownVaultCard)
        // even a banner already on screen cannot put card A's dump on card B
        ui.runOnIdle { model.loadKnownVaultDump(known) }
        assertNull(model.workflow.lastDumpFile)
        assertNull(model.workflow.lastHfDump)
    }

    @Test fun aSavedCardIsNotSwitchedToWhileACommandRuns() {
        load(card("04AAAAAA", dump = null))
        ui.runOnIdle {
            model.controller.progress = "Running hf mf autopwn…"
            model.controller.activeCommandLabel = "hf mf autopwn"
        }
        load(card("04BBBBBB", dump = null))
        assertEquals("04AAAAAA", model.workflow.detectedTag?.uidOrId)
    }

    private fun notices(field: Boolean) {
        ui.runOnIdle {
            model.setFieldMode(field)
            model.controller.workflow = WorkflowContext(scanMissed = true)
        }
        ui.onNodeWithText("No card found", substring = true).performScrollTo().assertIsDisplayed()
        ui.runOnIdle {
            model.controller.workflow = WorkflowContext(
                detectedTag = card("04BBBBBB").toDetectedTag(),
                verify = VerifyResult(VerifyOutcome.MISMATCH, "04AAAAAA", "04BBBBBB")
            )
        }
        ui.onNodeWithText("The copy does not match", substring = true).performScrollTo().assertIsDisplayed()
        ui.runOnIdle { model.controller.workflow = WorkflowContext(otherCardUid = "04CCCCCC") }
        ui.onNodeWithText("another card (UID 04CCCCCC)", substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test fun homeSaysWhatTheLastScanAndCheckFound() = notices(field = false)

    @Test fun fieldModeSaysWhatTheLastScanAndCheckFound() = notices(field = true)
}
