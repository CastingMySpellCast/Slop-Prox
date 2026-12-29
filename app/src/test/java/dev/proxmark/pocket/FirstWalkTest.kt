package dev.proxmark.pocket

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.proxmark.pocket.tools.WorkflowContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Dead ends a first-time user walked into. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h900dp")
class FirstWalkTest {
    private val ui = createAndroidComposeRule<MainActivity>()

    @get:Rule val rules: RuleChain = RuleChain.outerRule(FreshViewModels()).around(ui)

    private val model by lazy { androidx.lifecycle.ViewModelProvider(ui.activity)[PocketModel::class.java] }

    @Test fun aWronglyTypedAddressLeadsBackToTheWifiTab() {
        ui.runOnIdle { model.connectNetwork(host = "", portText = "") }
        ui.onNodeWithText("Couldn’t connect").assertIsDisplayed()
        ui.onNodeWithText("Pairing guide").assertDoesNotExist()
        ui.onNodeWithText("Try again").performClick()
        ui.onNodeWithText("Wi-Fi / TCP Endpoint").assertExists()
        ui.runOnIdle { model.dismissPicker() }
        ui.runOnIdle { model.listenForReader("0") }
        ui.onNodeWithText("Try again").performClick()
        ui.onNodeWithText("Wi-Fi / TCP Endpoint").assertExists()
    }

    @Test fun cancellingAConnectKeepsTheCardOnScreen() {
        val card = dev.proxmark.pocket.tools.SavedTag(
            label = "Card", notes = "", family = dev.proxmark.pocket.tools.TagFamily.MIFARE_CLASSIC,
            frequency = dev.proxmark.pocket.tools.TagFrequency.HF_13_56, title = "MIFARE Classic 1K",
            summaryBadge = "UID 04A1B2C3", uidOrId = "04A1B2C3", mifareSizeFlag = "--1k", dumpFile = null
        ).toDetectedTag()
        ui.runOnIdle {
            model.controller.workflow = WorkflowContext(detectedTag = card)
            model.controller.connecting = true
        }
        ui.onNodeWithText("Cancel").performScrollTo().performClick()
        ui.runOnIdle { assertNotNull(model.workflow.detectedTag) }
    }

    @Test fun disconnectingDuringAFirmwareWriteIsExplained() {
        ui.runOnIdle {
            model.controller.activeDeviceLabel = "PM3"
            model.controller.transport = dev.proxmark.pocket.transport.TransportKind.WIFI_TCP
        }
        // Home has its own Disconnect, the chip in the top bar is on the other pages
        ui.runOnIdle { model.navigate(Page.CARDS) }
        ui.runOnIdle {
            model.controller.flashing = true
            model.controller.progress = "Flashing firmware…"
        }
        ui.onNodeWithText("TCP").performClick()
        ui.onNodeWithText("Firmware is being written").assertIsDisplayed()
        ui.onNodeWithText("Disconnect the reader?").assertDoesNotExist()
        ui.onNodeWithText("OK").performClick()
        ui.onNodeWithText("Firmware is being written").assertDoesNotExist()
        ui.runOnIdle { model.navigate(Page.HOME) }
    }

    @Test fun aBackupOrRebootIsNotCalledAFirmwareWrite() {
        ui.runOnIdle {
            model.controller.activeDeviceLabel = "PM3"
            model.controller.transport = dev.proxmark.pocket.transport.TransportKind.WIFI_TCP
        }
        ui.runOnIdle { model.navigate(Page.CARDS) }
        ui.runOnIdle {
            model.controller.flashing = true
            model.controller.firmware.start("Memory backup", true)
            model.controller.progress = "Saving the reader's memory…"
        }
        ui.onNodeWithText("TCP").performClick()
        ui.onNodeWithText("The reader is busy").assertIsDisplayed()
        ui.onNodeWithText("unable to start", substring = true).assertDoesNotExist()
        ui.onNodeWithText("Disconnect the reader?").assertDoesNotExist()
        ui.onNodeWithText("OK").performClick()
        ui.runOnIdle {
            assertEquals(true, model.connected)
            model.navigate(Page.HOME)
        }
    }

    @Test fun theGuideNamesTheButtonThatOpensBluetooth() {
        ui.runOnIdle { model.navigate(Page.GUIDE) }
        ui.onNodeWithText("tap Blue Shark", substring = true).assertExists()
    }

    @Test fun theWifiNoteNamesTheTerminalAndQuotesNamesWithSpaces() {
        ui.runOnIdle { model.showDevices(PickerTab.TCP) }
        ui.onNodeWithText("in Terminal", substring = true).assertExists()
        ui.onNodeWithText("--ssid \"My Home\"", substring = true).assertExists()
    }
}
