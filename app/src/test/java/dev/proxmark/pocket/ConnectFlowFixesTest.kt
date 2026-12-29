package dev.proxmark.pocket

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.hardware.usb.UsbConstants
import dev.proxmark.pocket.firmware.ElfImage
import dev.proxmark.pocket.firmware.FirmwareTarget
import dev.proxmark.pocket.firmware.StagedImage
import dev.proxmark.pocket.nativebridge.FirmwareMismatch
import dev.proxmark.pocket.nativebridge.Pm3OneShot
import dev.proxmark.pocket.transport.TransportKind
import android.hardware.usb.UsbManager
import androidx.compose.runtime.MutableState
import dev.proxmark.pocket.transport.LocalAddress
import dev.proxmark.pocket.transport.LocalAddressKind
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.transport.BleDeviceInfo
import dev.proxmark.pocket.transport.BleHandshakePolicy
import dev.proxmark.pocket.transport.BleScanner
import dev.proxmark.pocket.transport.NetworkEndpoint
import dev.proxmark.pocket.transport.NetworkProtocol
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h900dp")
class ConnectFlowFixesTest {
    private val app = RuntimeEnvironment.getApplication()
    private val ui = createAndroidComposeRule<MainActivity>()

    @get:Rule val rules: RuleChain = RuleChain.outerRule(FreshViewModels()).around(ui)

    private val model by lazy { androidx.lifecycle.ViewModelProvider(ui.activity)[PocketModel::class.java] }

    private fun bluetooth(on: Boolean) {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        shadowOf(app.getSystemService(BluetoothManager::class.java).adapter).setEnabled(on)
    }

    @Test
    fun theBleTabSaysThatBluetoothIsOffAndScansOnceItIsOn() {
        bluetooth(false)
        ui.runOnIdle { model.showDevices(PickerTab.BLE) }
        ui.onNodeWithText("Bluetooth is off", substring = true).assertIsDisplayed()
        ui.runOnIdle {
            bluetooth(true)
            model.refresh()
            assertTrue(model.bleScanning)
            bluetooth(false)
            model.refresh()
            assertTrue(!model.bleScanning && model.bleError != null)
        }
    }

    // the client here has no engine to wait with, so the wait is put in place as it would be shown
    @Suppress("UNCHECKED_CAST")
    private fun waiting() {
        val field = SessionController::class.java.getDeclaredField("listening\$delegate").apply { isAccessible = true }
        (field.get(model.controller) as MutableState<ListenState?>).value =
            ListenState(18888, listOf(LocalAddress("wlan0", "192.168.1.7", LocalAddressKind.WIFI)))
    }

    @Test
    fun aReaderCanBeWaitedForFromTheWifiTab() {
        ui.runOnIdle { model.showDevices(PickerTab.TCP) }
        ui.onNodeWithText("Wait for the reader").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { waiting() }
        ui.onNodeWithText("Waiting for the reader on port 18888", substring = true).assertExists()
        ui.onNodeWithText("tcp:192.168.1.7:18888").assertExists()
        // closed over, the sheet can be had back
        ui.runOnIdle {
            model.dismissPicker()
            model.showDevices()
        }
        // Home says it is waiting too; the sheet's own button is the one in the later window
        ui.onAllNodesWithText("Stop waiting").onLast().performSemanticsAction(SemanticsActions.OnClick)
        ui.runOnIdle { assertTrue(model.listening == null) }
    }

    @Test
    fun anAttachWhileTheAppIsCoveredDoesNotStackASecondCopy() {
        ui.runOnIdle { }
        val attach = Intent(app, MainActivity::class.java).setAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        val second = Robolectric.buildActivity(MainActivity::class.java, attach).create()
        assertTrue(second.get().isFinishing)
        second.destroy()
    }

    private fun connected() = ui.runOnIdle {
        model.controller.activeDeviceLabel = "PM3"
        model.controller.transport = TransportKind.WIFI_TCP
    }

    @Test
    fun theConnectionChipOffersToDisconnect() {
        connected()
        // Home has a connection card of its own, the chip is on the other pages
        ui.runOnIdle { model.navigate(Page.TOOLS) }
        ui.onNodeWithText("TCP").performClick()
        ui.onNodeWithText("Disconnect the reader?").assertIsDisplayed()
        ui.onNodeWithText("Disconnect").performClick()
        ui.runOnIdle { assertTrue(!model.connected) }
    }

    @Test
    fun backDuringAFirmwareWriteDoesNotOfferToStopIt() {
        ui.runOnIdle {
            model.controller.flashing = true
            model.controller.progress = "Flashing firmware…"
            model.controller.activeCommandLabel = "pm3_flash"
        }
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("Stop the command?").assertDoesNotExist()
        ui.onNodeWithText("Firmware is being written. Wait for it to finish.").assertIsDisplayed()
    }

    @Test
    fun aFailureWithoutAConnectionIsNotSaidToHaveEndedOne() {
        ui.runOnIdle { model.controller.runOneShot(Pm3OneShot.RebootToBootloader, FirmwareTarget.Current, "", 0) }
        ui.waitUntil(5000) { model.error != null }
        ui.onNodeWithText("Not done").assertIsDisplayed()
        ui.onNodeWithText("Connection ended").assertDoesNotExist()
        ui.onNodeWithText("Pairing guide").assertDoesNotExist()
    }

    @Test
    fun openFirmwareGoesToTheBundledFirmware() {
        ui.runOnIdle {
            val warn = SessionController::class.java.getDeclaredField("firmwareWarning\$delegate")
                .apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            (warn.get(model.controller) as MutableState<FirmwareWarning?>).value =
                FirmwareWarning(FirmwareMismatch.PROTOCOL, TransportKind.USB_OTG, "PM3")
        }
        ui.onNodeWithText("Open Firmware").performClick()
        ui.runOnIdle { assertTrue(model.firmwareScreen) }
    }

    @Test
    fun firmwareFilesPickedWhileBusyAreNotDroppedSilently() {
        ui.runOnIdle {
            model.controller.progress = "Running x…"
            val image = StagedImage(File(app.cacheDir, "a.elf"), ElfImage(ElfImage.Chip.AT91, false))
            assertNotNull(model.offerFlash(listOf(image), false, false))
        }
    }

    @Test
    fun aReaderPluggedInDuringTheDemoIsMentioned() {
        val manager = app.getSystemService(UsbManager::class.java)
        val reader = usbDevice(1, 0x9AC4, 0x4B8F, interfaces = 2, productName = "proxmark3")
        shadowOf(manager).addOrUpdateUsbDevice(reader, true)
        ui.runOnIdle { model.startDemo() }
        val attach = Intent(app, MainActivity::class.java).setAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            .putExtra(UsbManager.EXTRA_DEVICE, reader)
        Robolectric.buildActivity(MainActivity::class.java, attach).create()
        ui.runOnIdle { assertTrue(model.notice?.text.orEmpty(), "Leave the demo" in model.notice?.text.orEmpty()) }
    }

    @Test
    fun aSerialDeviceThatIsNotAProxmarkIsNotConnectedByItself() {
        val manager = app.getSystemService(UsbManager::class.java)
        val dock = usbDevice(3, 0x0BDA, 0x8153, deviceClass = UsbConstants.USB_CLASS_COMM, productName = "USB LAN")
        shadowOf(manager).addOrUpdateUsbDevice(dock, true)
        ui.runOnIdle { }
        val attach = Intent(app, MainActivity::class.java).setAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            .putExtra(UsbManager.EXTRA_DEVICE, dock)
        Robolectric.buildActivity(MainActivity::class.java, attach).create()
        ui.runOnIdle { assertTrue(!model.connecting && model.error == null && model.pendingUsbReader == null) }
    }

    @Test
    fun theDemoSaysItSavedNoDumpToOpen() {
        ui.runOnIdle {
            model.startDemo()
            model.openVaultFile(File(Pm3Resources.pm3Dir(app), "hf-mf-04A1B2C3-dump.bin"))
            assertEquals("The demo saves no files, so there is nothing to open.", model.notice?.text)
        }
    }

    @Test
    fun aDumpWithKeyInItsNameIsStillADump() {
        val dir = Pm3Resources.pm3Dir(app).apply { mkdirs() }
        File(dir, "hotel-key.bin").writeBytes(ByteArray(1024))
        File(dir, "hf-mf-04112233-key.bin").writeBytes(ByteArray(192))
        assertEquals(listOf("hotel-key.bin"), Pm3Resources.listDumps(app))
        assertEquals(listOf("hf-mf-04112233-key.bin"), Pm3Resources.listKeyFiles(app))
    }

    @Test
    fun theFieldsFillWhatATypedPortLeavesOut() {
        assertEquals(
            "tcp:10.0.0.1:4000",
            NetworkEndpoint.parse(NetworkProtocol.TCP, "tcp:10.0.0.1", "4000").portSpec
        )
        assertEquals(
            "ws://10.0.0.1:80/pm3",
            NetworkEndpoint.parse(NetworkProtocol.TCP, "ws://10.0.0.1", "18888", "/pm3").portSpec
        )
        assertEquals(
            "udp:10.0.0.1:5,bind=:7",
            NetworkEndpoint.parse(NetworkProtocol.TCP, "udp:10.0.0.1:5", "18888", "", ":7").portSpec
        )
    }

    @Test
    fun bleRowsDoNotMoveWithTheSignal() {
        val first = BleDeviceInfo("PM5 a", "1", -90)
        val second = BleDeviceInfo("PM5 b", "2", -40)
        assertEquals(listOf(first, second), BleScanner.rows(listOf(first, second)))
        assertTrue(BleHandshakePolicy.explain("BLE connection timed out.", "PM5").contains("try again"))
    }
}
