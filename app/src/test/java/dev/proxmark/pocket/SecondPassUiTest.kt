package dev.proxmark.pocket

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import dev.proxmark.pocket.tools.DetectedTag
import dev.proxmark.pocket.tools.TagFamily
import dev.proxmark.pocket.tools.TagFrequency
import dev.proxmark.pocket.tools.VerifyOutcome
import dev.proxmark.pocket.tools.VerifyResult
import dev.proxmark.pocket.tools.WorkflowContext
import dev.proxmark.pocket.transport.TransportKind
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class SecondPassUiTest {
    @get:Rule(order = -2) val freshViewModels = FreshViewModels()
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val model get() = ViewModelProvider(ui.activity)[PocketModel::class.java]

    @Before fun reset() = ui.runOnIdle {
        model.disconnect()
        model.clearWorkflowTag()
        model.savedTags.toList().forEach { model.deleteSavedTag(it.id) }
        model.setFieldMode(false)
        model.navigate(Page.HOME)
    }

    private val em = DetectedTag(
        TagFamily.EM410X, TagFrequency.LF_125, "EM410x", "ID 0F0368568B", "0F0368568B",
        cloneCommand = "lf em 410x clone --id 0F0368568B", readCommand = "lf em 410x reader"
    )

    private fun show(workflow: WorkflowContext) = ui.runOnIdle {
        model.controller.activeDeviceLabel = "PM3_RDV4.0"
        model.controller.transport = TransportKind.USB_OTG
        model.controller.workflow = workflow
    }

    private fun shown(text: String) = ui.onNodeWithText(text, substring = true).performScrollTo().assertIsDisplayed()

    @Test fun aWriteIsNotCalledDoneUntilItIsReadBack() {
        show(WorkflowContext(detectedTag = em, expected = em, lastWriteSucceeded = true))
        shown("not checked yet")
        show(WorkflowContext(detectedTag = em, verify = VerifyResult(VerifyOutcome.MATCH, "EM410x (ID 0F0368568B)")))
        shown("not the original")
    }

    @Test fun theConfirmationSaysWhatIsLost() {
        show(WorkflowContext(detectedTag = em))
        ui.onNodeWithText("Swap Card & Write").performScrollTo().performClick()
        ui.onNodeWithText("cannot be undone", substring = true).assertExists()
        ui.onNodeWithText("Take the original", substring = true).assertExists()
    }

    @Test fun savingACardAgainKeepsOneEntryAndItsDump() {
        show(WorkflowContext(detectedTag = em, lastDumpFile = "lf-em-dump.bin"))
        ui.runOnIdle { model.saveCurrentTagToWallet("Office") }
        show(WorkflowContext(detectedTag = em))
        ui.runOnIdle {
            model.saveCurrentTagToWallet("Office badge")
            assertEquals(listOf("Office badge"), model.visibleSavedTags.map { it.label })
            assertEquals("lf-em-dump.bin", model.visibleSavedTags.single().dumpFile)
            assertEquals("Saved Office badge to the wallet.", model.notice?.text)
        }
    }

    @Test fun theSaveSheetPromisesOnlyWhatItKeeps() {
        show(WorkflowContext(detectedTag = em))
        ui.onNodeWithText("Save to Wallet").performScrollTo().performClick()
        // a fob's ID is all there is: no read step is asked for
        ui.onNodeWithText("there is nothing more to read", substring = true).assertExists()
        ui.onNodeWithText("No dump or key file yet", substring = true).assertDoesNotExist()
    }

    @Test fun theSaveSheetOfACardAsksForItsContents() {
        show(WorkflowContext(detectedTag = DetectedTag(
            TagFamily.MIFARE_CLASSIC, TagFrequency.HF_13_56, "MIFARE Classic 1K", "UID 04A1B2C3", "04A1B2C3"
        )))
        ui.onNodeWithText("Save to Wallet").performScrollTo().performClick()
        ui.onNodeWithText("No dump or key file yet", substring = true).assertExists()
    }

    @Test fun savingAKnownCardAgainStartsFromItsName() {
        show(WorkflowContext(detectedTag = em))
        ui.runOnIdle { model.saveCurrentTagToWallet("Office badge", "front door") }
        show(WorkflowContext(detectedTag = em))
        ui.onNodeWithText("Save to Wallet").performScrollTo().performClick()
        // in the fields, not only in the wallet list behind the sheet
        ui.onNode(hasSetTextAction() and hasText("Office badge")).assertExists()
        ui.onNode(hasSetTextAction() and hasText("front door")).assertExists()
    }

    @Test fun notesClearedInTheSheetStayCleared() = ui.runOnIdle {
        model.controller.workflow = WorkflowContext(detectedTag = em)
        model.saveCurrentTagToWallet("Office", "front door")
        model.saveCurrentTagToWallet("Office")
        assertEquals("front door", model.visibleSavedTags.single().notes)
        model.saveCurrentTagToWallet("Office", "")
        assertEquals("", model.visibleSavedTags.single().notes)
    }

    @Test fun nothingReadFromAFobCopySaysHowToWriteItAgain() {
        show(WorkflowContext(expected = em, verify = VerifyResult(VerifyOutcome.NOTHING_READ, "EM410x")))
        shown("tap T5577 to write it again")
    }

    @Test fun homeOffersPhoneWritingAndEmulation() {
        ui.onNodeWithText("Write or emulate a tag").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(Page.PHONE_NFC, model.page) }
    }
}
