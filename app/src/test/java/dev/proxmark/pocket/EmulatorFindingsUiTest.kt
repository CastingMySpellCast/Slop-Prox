package dev.proxmark.pocket

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import dev.proxmark.pocket.transport.TransportKind
import dev.proxmark.pocket.tools.DetectedTag
import dev.proxmark.pocket.tools.TagFamily
import dev.proxmark.pocket.tools.TagFrequency
import dev.proxmark.pocket.tools.WorkflowContext
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Home on a narrow phone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h740dp-xhdpi")
class EmulatorFindingsUiTest {
    @get:Rule(order = -2) val freshViewModels = FreshViewModels()
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val model get() = ViewModelProvider(ui.activity)[PocketModel::class.java]

    @Before fun reset() = ui.runOnIdle {
        model.disconnect()
        model.clearWorkflowTag()
        model.navigate(Page.HOME)
    }

    @Test fun theRecommendedStepComesBeforeTheOutputOnceItIsDone() {
        ui.runOnIdle {
            model.controller.activeDeviceLabel = "PM3"
            model.controller.transport = TransportKind.USB_OTG
            model.controller.workflow = WorkflowContext(
                detectedTag = DetectedTag(
                    TagFamily.EM410X, TagFrequency.LF_125, "EM410x", "ID 0F00112233", "0F00112233",
                    cloneCommand = "lf em 410x clone --id 0F00112233"
                )
            )
            model.controller.setGuidedOutput("[+] EM 410x ID 0F00112233\n".repeat(20))
        }
        val step = ui.onNodeWithText("Swap Card & Write").fetchSemanticsNode().positionInRoot.y
        val output = ui.onNodeWithText("Live Output").fetchSemanticsNode().positionInRoot.y
        assertTrue("$step before $output", step < output)
    }

    // Robolectric's phone has no NFC radio unless a test gives it one
    @Test fun aPhoneWithoutNfcIsNotOfferedAPhoneScan() {
        ui.onNodeWithText("Scan with Phone NFC").performScrollTo().assertIsNotEnabled()
        assertTrue(ui.onAllNodesWithText("This phone has no NFC", substring = true).fetchSemanticsNodes().isNotEmpty())
        ui.onNodeWithText("Identify a card").performScrollTo().assertIsNotEnabled()
    }
}
