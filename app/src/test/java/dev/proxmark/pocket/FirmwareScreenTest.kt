package dev.proxmark.pocket

import android.content.Intent
import android.hardware.usb.UsbManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import dev.proxmark.pocket.firmware.FirmwareStatus
import dev.proxmark.pocket.firmware.FirmwareTarget
import dev.proxmark.pocket.firmware.FlashJob
import dev.proxmark.pocket.firmware.FlashSource
import dev.proxmark.pocket.firmware.NextStep
import dev.proxmark.pocket.firmware.pinned
import dev.proxmark.pocket.transport.TransportKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FirmwareScreenTest {
    @get:Rule(order = -2) val freshViewModels = FreshViewModels()
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val model get() = ViewModelProvider(ui.activity)[PocketModel::class.java]

    private fun open() {
        ui.waitUntil(10_000) { !model.busy }
        ui.runOnIdle { model.firmwareScreen = true }
        // the bundled firmware is read in the background and then pushes the lower sections down,
        // so a tap aimed before it arrived lands next to its button
        ui.waitUntil(10_000) {
            listOf("This app bundles", "no bundled firmware").any {
                ui.onAllNodes(hasText(it, substring = true)).fetchSemanticsNodes().isNotEmpty()
            }
        }
    }

    private fun finish(outcome: FirmwareStatus.Outcome, job: FlashJob? = null) = ui.runOnIdle {
        model.controller.firmware.start("Flashing", false, job)
        model.controller.firmware.finish(outcome)
    }

    @Test fun whatAJobReportsIsScrolledIntoView() {
        open()
        ui.onNodeWithText("Back up").performScrollTo()
        finish(FirmwareStatus.Outcome(false, "Writing failed partway.", next = listOf(NextStep.RETRY)))
        ui.onNodeWithText("Writing failed partway.").assertIsDisplayed()
    }

    @Test fun anotherPlatformNotAFileIsOfferedForBundledFirmware() {
        open()
        finish(
            FirmwareStatus.Outcome(false, "The image does not fit.", next = listOf(NextStep.CHOOSE_IMAGE)),
            FlashJob(FlashSource.Bundled("rdv4"))
        )
        ui.onNodeWithText(NextStep.CHOOSE_IMAGE.label).assertDoesNotExist()
        ui.onNodeWithText("Check the platform").performClick()
        ui.runOnIdle { assertNull(shadowOf(ui.activity).nextStartedActivity) }
    }

    @Test fun thePageStaysWhileFirmwareIsBeingWritten() {
        open()
        val setFlashing = SessionController::class.java
            .getDeclaredMethod("setFlashing", Boolean::class.javaPrimitiveType)
        ui.runOnIdle { setFlashing.invoke(model.controller, true) }
        ui.onNodeWithContentDescription("Back").assertIsNotEnabled()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.runOnIdle {
            assertEquals(true, model.firmwareScreen)
            setFlashing.invoke(model.controller, false)
        }
        ui.onNodeWithContentDescription("Back").performClick()
        ui.runOnIdle { assertEquals(false, model.firmwareScreen) }
    }

    @Test fun aReaderPluggedInOnThisPageIsNotConnectedByItself() {
        open()
        val reader = usbDevice(7, 0x9AC4, 0x4B8F)
        shadowOf(ui.activity.getSystemService(UsbManager::class.java)).addOrUpdateUsbDevice(reader, false)
        val attach = Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED).putExtra(UsbManager.EXTRA_DEVICE, reader)
        val handle = MainActivity::class.java.getDeclaredMethod("handleUsbAttachIntent", Intent::class.java)
            .apply { isAccessible = true }
        ui.runOnIdle { handle.invoke(ui.activity, attach) }
        ui.runOnIdle {
            assertNull(model.pendingUsbReader)
            model.firmwareScreen = false
        }
        // anywhere else it is taken: the permission question is the first step
        ui.runOnIdle { handle.invoke(ui.activity, attach) }
        ui.runOnIdle { assertNotNull(model.pendingUsbReader) }
    }

    @Test fun theRebootQuestionNamesTheReader() {
        open()
        ui.onNodeWithText("Reboot to bootloader").performScrollTo().performClick()
        ui.onNodeWithText("Reader: the one on USB", substring = true).assertExists()
    }

    @Test fun aBackupSaysWhatIsWrongAndNeverGuessesTheFlashSize() {
        open()
        // no reader said how big its flash is
        ui.onNodeWithText("Back up").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithText("flash size is not known", substring = true).assertExists()
        ui.onNode(hasSetTextAction() and hasText("Offset")).performScrollTo().performTextReplacement("zz")
        ui.onNodeWithText("A number up to 0xFFFFFFFF.").assertExists()
        ui.onNode(hasSetTextAction() and hasText("File name")).performScrollTo().performTextReplacement(" ")
        ui.onNodeWithText("Name the backup file.").assertExists()
    }

    /** After the job the reader sits in its bootloader, not connected: the way back to it is kept. */
    @Test fun aJobToAWirelessProxmark5KeepsItsAddress() {
        val here = FirmwareTarget.Current
        fun pin(kind: TransportKind, pm5: Boolean = true, usb: Boolean = false) =
            pinned(here, pm5, usb, kind, "AA:BB", "PM5", 18888)
        assertEquals(FirmwareTarget.Bluetooth(Peer("PM5", "AA:BB")), pin(TransportKind.BLUETOOTH_CLASSIC))
        assertEquals(FirmwareTarget.Ble("AA:BB", "PM5"), pin(TransportKind.BLE))
        assertEquals(FirmwareTarget.Tcp("AA:BB", 18888), pin(TransportKind.WIFI_TCP))
        // a Proxmark3 keeps being refused before it is told to restart
        assertEquals(here, pin(TransportKind.BLE, pm5 = false))
        // a cable is found again wherever the reader reappears
        assertEquals(here, pin(TransportKind.BLE, usb = true))
        assertEquals(here, pin(TransportKind.USB_OTG))
    }
}
