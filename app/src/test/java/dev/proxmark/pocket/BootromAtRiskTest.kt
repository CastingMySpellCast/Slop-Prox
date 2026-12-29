package dev.proxmark.pocket

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import dev.proxmark.pocket.firmware.ElfImage
import dev.proxmark.pocket.firmware.FirmwarePlanner
import dev.proxmark.pocket.firmware.StagedImage
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BootromAtRiskTest {
    @get:Rule(order = -2) val freshViewModels = FreshViewModels()
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val model get() = ViewModelProvider(ui.activity)[PocketModel::class.java]

    private fun open() {
        ui.waitUntil(10_000) { !model.busy }
        ui.runOnIdle {
            SessionController::class.java.getDeclaredMethod("setBootromRisk", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(model.controller, true)
            model.controller.dismissUnfinishedBootrom()
            model.firmwareScreen = true
        }
        ui.waitUntil(10_000) {
            listOf("This app bundles", "no bundled firmware").any {
                ui.onAllNodes(hasText(it, substring = true)).fetchSemanticsNodes().isNotEmpty()
            }
        }
    }

    private fun picked(writesBootloader: Boolean) = listOf(
        StagedImage(File(ui.activity.cacheDir, "picked.elf"), ElfImage(ElfImage.Chip.AT91, writesBootloader))
    )

    @Test fun onlyAJobThatWritesTheBootromIsLetThrough() {
        open()
        ui.runOnIdle {
            assertEquals(FirmwarePlanner.BOOTROM_UNFINISHED_BLOCKER, model.offerFlash(picked(false), true, false))
            assertNull(model.offerFlash(picked(true), true, false))
        }
    }

    // the repair is written and only the question is left: every refusal says to answer it
    @Test fun aPendingQuestionIsWhatEveryRefusalAsksFor() {
        open()
        ui.runOnIdle {
            SessionController::class.java.getDeclaredMethod("askBootromQuestion", String::class.java)
                .apply { isAccessible = true }.invoke(model.controller, "")
            val refused = model.offerFlash(picked(false), true, false).orEmpty()
            assertTrue(refused, "answer the question" in refused)
        }
    }

    @Test fun aReaderOnUsbIsNotConnected() {
        open()
        ui.runOnIdle {
            val reader = dev.proxmark.pocket.transport.UsbReaderDevice(usbDevice(7, 0x9AC4, 0x4B8F), "PM3", "9AC4:4B8F", true)
            model.connectUsb(reader)
            assertEquals(FirmwarePlanner.BOOTROM_UNFINISHED_BLOCKER, model.error)
            assertFalse(model.busy)
        }
    }

    @Test fun aRebootIsRefused() {
        open()
        ui.onNodeWithText("Reboot to bootloader").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(FirmwarePlanner.BOOTROM_UNFINISHED_BLOCKER, model.error) }
    }

    @Test fun theRepairIsOfferedAndAnotherReaderCanBeSaid() {
        open()
        ui.onNodeWithText("Repair start-up code").assertExists()
        ui.onNodeWithText("This is another reader").performScrollTo().performClick()
        ui.onNodeWithText("It is another reader").performClick()
        ui.runOnIdle { assertFalse(model.controller.bootromAtRisk) }
        ui.onNodeWithText("Repair start-up code").assertDoesNotExist()
    }
}
