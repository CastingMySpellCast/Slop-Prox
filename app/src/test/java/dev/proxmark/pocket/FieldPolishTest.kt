package dev.proxmark.pocket

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import dev.proxmark.pocket.tools.DetectedTag
import dev.proxmark.pocket.tools.TagFamily
import dev.proxmark.pocket.tools.TagFrequency
import dev.proxmark.pocket.tools.TagParser
import dev.proxmark.pocket.tools.WorkflowContext
import dev.proxmark.pocket.transport.TransportKind
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class FieldPolishTest {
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

    private fun show(workflow: WorkflowContext, field: Boolean = true, reader: Boolean = true) = ui.runOnIdle {
        if (reader) {
            model.controller.activeDeviceLabel = "PM3_RDV4.0"
            model.controller.transport = TransportKind.USB_OTG
        }
        model.setFieldMode(field)
        model.controller.workflow = workflow
    }

    private fun running(command: String) = ui.runOnIdle {
        model.controller.progress = "Running $command…"
        model.controller.activeCommandLabel = command
    }

    private fun absent(text: String) =
        ui.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isEmpty()

    private fun shown(text: String) = ui.onNodeWithText(text, substring = true).performScrollTo().assertIsDisplayed()

    private fun em4100(uid: String = "0F0368568B") = DetectedTag(
        TagFamily.EM410X, TagFrequency.LF_125, "EM410x", "ID $uid", uid,
        cloneCommand = "lf em 410x clone --id $uid", simCommand = "lf em 410x sim --id $uid"
    )

    private fun paxton() = DetectedTag(
        TagFamily.PAXTON, TagFrequency.LF_125, "Paxton Net2", "Card 123", "123",
        cloneCommand = "lf paxton clone --id 123", cloneTarget = "Hitag2"
    )

    @Test fun fieldStepsSayWhatTheyDoAndWhereTheCardGoes() {
        show(WorkflowContext(detectedTag = em4100()))
        val step = model.workflow.nextSteps(true).first()
        shown(step.subtitle)
        step.placementPrompt?.let { shown(it.substringBefore('\n')) }
    }

    @Test fun withoutAReaderStepsThatNeedOneSaySo() {
        show(WorkflowContext(detectedTag = em4100()), reader = false)
        ui.onAllNodesWithText("Needs a Proxmark reader", substring = true)[0].performScrollTo().assertIsDisplayed()
        ui.onNodeWithText(model.workflow.nextSteps(false).first { it.needsReader }.title).performScrollTo()
            .performClick()
        org.junit.Assert.assertTrue(model.workflow.lastCommand.isNullOrEmpty())
    }

    @Test fun sendEnterIsOnlyOfferedToACommandThatAsks() {
        show(WorkflowContext())
        running("hf mf autopwn")
        ui.onNodeWithText("STOP (^C)").assertIsDisplayed()
        ui.onNodeWithText("Send Enter").assertDoesNotExist()
    }

    @Test fun forceResetIsNotUnderTheSecondTapOfStop() {
        show(WorkflowContext())
        running("hf mf autopwn")
        ui.mainClock.autoAdvance = false
        ui.runOnIdle { model.controller.cancelRequested = true }
        ui.mainClock.advanceTimeByFrame()
        ui.mainClock.advanceTimeByFrame()
        ui.onNodeWithText("FORCE RESET").assertDoesNotExist()
        ui.onNodeWithText("Stopping…").assertIsDisplayed()
        ui.mainClock.advanceTimeBy(2500)
        ui.onNodeWithText("FORCE RESET").assertIsEnabled()
        ui.mainClock.autoAdvance = true
        ui.runOnIdle { model.controller.cancelRequested = false }
    }

    @Test fun anUnreadT5577IsNotOfferedForSaving() {
        val unread = DetectedTag(TagFamily.T55XX, TagFrequency.LF_125, "T55xx", "Not read", TagParser.T55XX_UNREAD,
            passwordLocked = true)
        show(WorkflowContext(detectedTag = unread))
        assertTrueAbsent("Save Tag")
        assertTrueAbsent("Tap to copy")
        ui.runOnIdle { model.setFieldMode(false) }
        assertTrueAbsent("Save to Wallet")
        ui.runOnIdle { assertNull(model.saveCurrentTagToWallet("x")) }
    }

    private fun assertTrueAbsent(text: String) = org.junit.Assert.assertTrue(text, absent(text))

    @Test fun aRememberedPaxtonAsksForAHitag2NotAT5577() {
        show(WorkflowContext(lastCloneableLfTag = paxton()))
        shown("Hitag 2")
        assertTrueAbsent("Check T5577")
        ui.runOnIdle { model.setFieldMode(false) }
        shown("Hitag 2")
        assertTrueAbsent("Swap to a blank T5577")
    }

    @Test fun savingATraceSaysWhereItWent() {
        show(WorkflowContext())
        ui.runOnIdle {
            model.controller.waveformSamples = IntArray(64) { it % 8 }
            model.showWaveformPlot = true
        }
        ui.onNodeWithText("Save .pm3").performScrollTo().performClick()
        shown("Saved to Dumps and keys")
    }
}
