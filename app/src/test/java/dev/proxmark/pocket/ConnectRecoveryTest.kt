package dev.proxmark.pocket

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import dev.proxmark.pocket.firmware.ElfImage
import dev.proxmark.pocket.firmware.StagedImage
import java.io.File
import android.hardware.usb.UsbManager
import androidx.compose.runtime.MutableState
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.proxmark.pocket.nativebridge.FirmwareMismatch
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.transport.TransportKind
import dev.proxmark.pocket.transport.UsbSerialFinder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h900dp")
class ConnectRecoveryTest {
    private val app = RuntimeEnvironment.getApplication()
    private val ui = createAndroidComposeRule<MainActivity>()

    @get:Rule val rules: RuleChain = RuleChain.outerRule(FreshViewModels()).around(ui)

    private val model by lazy { androidx.lifecycle.ViewModelProvider(ui.activity)[PocketModel::class.java] }

    @Test
    fun aUsbReaderThatDoesNotAnswerCanBeTriedAgainOrFlashed() {
        val reader = usbDevice(1, 0x9AC4, 0x4B8F, interfaces = 2, productName = "proxmark3")
        shadowOf(app.getSystemService(UsbManager::class.java)).addOrUpdateUsbDevice(reader, false)
        ui.waitUntil(10_000) { !model.busy }
        ui.runOnIdle { model.connectUsb(UsbSerialFinder.connectedDevices(app).single()) }
        try {
            ui.waitUntil(30_000) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                model.error != null
            }
        } catch (e: Throwable) {
            throw AssertionError("busy=${model.busy} connecting=${model.connecting} connected=${model.connected} " +
                "progress=${model.progress} output=${model.plainOutputText()}")
        }
        ui.onNodeWithText("Try again").assertIsDisplayed()
        ui.onNodeWithText("Pairing guide").assertDoesNotExist()
        ui.onNodeWithText("Open Firmware").performClick()
        ui.runOnIdle {
            assertTrue(model.firmwareScreen)
            assertNull(model.error)
        }
    }

    @Test
    fun aNetworkThatCannotBeReachedMentionsMobileData() {
        ui.waitUntil(10_000) { !model.busy }
        ui.runOnIdle { model.connectTcp("192.168.4.1", "18888") }
        ui.waitUntil(30_000) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            model.error != null
        }
        ui.onNodeWithText("turn mobile data off", substring = true).assertIsDisplayed()
    }

    @Test
    fun aRefusedUsbPermissionCanBeAskedForAgain() {
        ui.runOnIdle {
            model.usbRefused("PM3")
        }
        ui.onNodeWithText("Try again").assertIsDisplayed()
        ui.onNodeWithText("Pairing guide").assertDoesNotExist()
    }

    @Test
    fun anErrorThatIsNotALostLinkDoesNotSayTheConnectionEnded() {
        ui.runOnIdle { model.notDone("The log could not be saved.") }
        ui.onNodeWithText("Not done").assertIsDisplayed()
        ui.onNodeWithText("Connection ended").assertDoesNotExist()
    }

    @Test
    fun aQuickFlashConfirmedWhileBusyIsNotDroppedSilently() {
        ui.waitUntil(10_000) { !model.busy }
        ui.runOnIdle {
            val image = StagedImage(File(app.cacheDir, "a.elf"), ElfImage(ElfImage.Chip.AT91, false))
            model.offerFlash(listOf(image), false, false)
            assertNotNull(model.quickFlash)
            model.controller.progress = "Running x…"
            model.confirmQuickFlash()
            assertTrue(model.notice?.text.orEmpty(), "busy" in model.notice?.text.orEmpty())
        }
    }

    @Test
    fun dismissingTheFirstPermissionQuestionDoesNotOpenSettings() {
        ui.runOnIdle {
            ui.activity.settingsIfRefusedForGood(Manifest.permission.BLUETOOTH_CONNECT, wasExplaining = false)
            assertNull(shadowOf(ui.activity).nextStartedActivity)
        }
    }

    @Test
    fun savingATraceFromTheTerminalSaysWhereItWent() {
        ui.waitUntil(10_000) { !model.busy }
        ui.runOnIdle {
            model.startDemo()
            model.navigate(Page.COMMANDS)
            model.controller.waveformSamples = intArrayOf(1, 2, 3)
            model.showWaveformPlot = true
        }
        ui.onNodeWithText("Save .pm3").performClick()
        ui.runOnIdle { assertEquals("The demo saves nothing.", model.notice?.text) }
    }

    @Test
    fun theFirstConnectWithNothingPairedAsksForTheCable() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_USB_HOST, true)
        ui.runOnIdle {
            model.showDevices()
            assertEquals(PickerTab.USB, model.pickerTab)
        }
    }

    @Test
    fun reconnectingOverBleWithBluetoothOffSaysSo() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        shadowOf(app.getSystemService(BluetoothManager::class.java).adapter).setEnabled(false)
        ui.runOnIdle {
            model.controller.onLastConnectionSaved?.invoke(TransportKind.BLE, "PM5", "00:11:22:33:44:55", 18888)
            model.reconnectLast()
            assertTrue(!model.connecting && model.picker != Picker.NONE && model.bluetoothOff)
        }
    }

    @Test
    fun theDemoWritesNoTraceFile() {
        ui.runOnIdle {
            model.startDemo()
            model.controller.waveformSamples = intArrayOf(1, 2, 3)
            assertNull(model.saveWaveformToVault())
        }
    }

    @Test
    fun aPutOffFirmwareWarningStaysWithinReach() {
        ui.runOnIdle {
            model.controller.activeDeviceLabel = "PM3"
            model.controller.transport = TransportKind.WIFI_TCP
            val field = SessionController::class.java.getDeclaredField("firmwareWarning\$delegate")
                .apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            (field.get(model.controller) as MutableState<FirmwareWarning?>).value =
                FirmwareWarning(FirmwareMismatch.SOURCE, TransportKind.WIFI_TCP, "PM3")
        }
        ui.onNodeWithText("Later").performClick()
        ui.onNodeWithContentDescription("Firmware does not match the app").performClick()
        ui.onNodeWithText("Update the firmware").assertIsDisplayed()
    }

    @Test
    fun aLuaScriptThatAsksForDashHHasHelp() {
        assertTrue(Pm3Resources.scriptHasHelp("a.lua", "if args[1] == '-h' then return help() end"))
    }
}
