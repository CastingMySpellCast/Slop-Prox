package dev.proxmark.pocket

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import dev.proxmark.pocket.tools.DetectedTag
import dev.proxmark.pocket.tools.TagFamily
import dev.proxmark.pocket.tools.TagFrequency
import dev.proxmark.pocket.tools.WorkflowContext
import dev.proxmark.pocket.transport.TransportKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class HomeFindingsTest {
    @get:Rule(order = -2) val freshViewModels = FreshViewModels()
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val model get() = ViewModelProvider(ui.activity)[PocketModel::class.java]

    @Before fun reset() = ui.runOnIdle {
        model.disconnect()
        model.clearWorkflowTag()
        model.setFieldMode(false)
        model.navigate(Page.HOME)
    }

    @After fun idle() = ui.runOnIdle {
        model.controller.activeCommandLabel = null
        model.controller.progress = null
    }

    private fun usbReader() = ui.runOnIdle {
        model.controller.activeDeviceLabel = "PM3_RDV4.0"
        model.controller.transport = TransportKind.USB_OTG
    }

    private fun running() = ui.runOnIdle {
        model.controller.progress = "Running hf mf autopwn…"
        model.controller.activeCommandLabel = "hf mf autopwn"
    }

    @Test fun aStartedCommandShowsItsProgressAndStopWithoutScrolling() {
        usbReader()
        ui.runOnIdle {
            model.controller.workflow = WorkflowContext(detectedTag = DetectedTag(
                TagFamily.MIFARE_CLASSIC, TagFrequency.HF_13_56, "MIFARE Classic 1K", "UID 04A1B2C3", "04A1B2C3"
            ))
            repeat(4) { model.saveCurrentTagToWallet("Card $it") }
        }
        running()
        ui.waitForIdle()
        ui.onNodeWithText("Stop (^C)").assertIsDisplayed()
    }

    @Test fun disconnectAsksWhileACommandRuns() {
        usbReader()
        running()
        ui.onNodeWithText("Disconnect").performScrollTo().performClick()
        assertTrue(model.connected)
        ui.onNodeWithText("Disconnect the reader?").assertIsDisplayed()
        ui.onNodeWithText("Stay connected").performClick()
        assertTrue(model.connected)
    }

    @Test fun waitingForAReaderIsSaidAndCanBeStopped() {
        // only the client can put the app in this state, and the JVM has none
        ui.runOnIdle {
            SessionController::class.java.getDeclaredMethod("setListening", ListenState::class.java)
                .apply { isAccessible = true }
                .invoke(model.controller, ListenState(18888, emptyList()))
        }
        ui.onNodeWithText("Waiting for a reader…").assertIsDisplayed()
        ui.onNodeWithText("Connecting…").assertDoesNotExist()
        ui.onNodeWithText("Cancel waiting").performClick()
        ui.waitUntil(5000) { model.listening == null }
    }

    @Test fun blueSharkIsAmongTheShortcuts() {
        ui.onNodeWithText("Blue Shark").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(PickerTab.CLASSIC, model.pickerTab) }
    }

    @Test fun thePhoneActionsSayWhatTheyDo() {
        ui.onNodeWithText("no Proxmark needed", substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Identify a card").assertExists()
        ui.onNodeWithText("Read MIFARE Classic").assertExists()
        ui.onNodeWithText("Read NTAG").assertExists()
    }
}
