package dev.proxmark.pocket

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.proxmark.pocket.nativebridge.Pm3Resources
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class SettingsAndSheetsTest {
    private val app = RuntimeEnvironment.getApplication()
    private val ui = createAndroidComposeRule<MainActivity>()

    @get:Rule val rules: RuleChain = RuleChain.outerRule(FreshViewModels()).around(ui)

    private val model by lazy { androidx.lifecycle.ViewModelProvider(ui.activity)[PocketModel::class.java] }

    @Test
    fun incognitoCanBeSwitchedOnInSettings() {
        ui.runOnIdle { model.navigate(Page.SETTINGS) }
        ui.onNodeWithText("Incognito mode").performScrollTo().performClick()
        ui.runOnIdle { assertTrue(model.startOptions.incognito) }
    }

    @Test
    fun theClientSettingsAreReachableFromSettings() {
        ui.runOnIdle { model.navigate(Page.SETTINGS) }
        ui.onNodeWithText("Client settings").performScrollTo().performClick()
        ui.onNodeWithText("Assume a Proxmark5 when offline").performScrollTo().performClick()
        ui.runOnIdle { assertTrue(model.startOptions.assumePm5) }
        ui.onNodeWithText("Client preferences").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun theCommandHistoryCanBeCleared() {
        val saved = File(Pm3Resources.pm3Dir(app).apply { mkdirs() }, "history.txt").apply { writeText("hf mf rdbl --blk 0 -k FFFFFFFFFFFF\n") }
        ui.runOnIdle {
            model.runTerminalCommand("hw version")
        }
        ui.runOnIdle { assertTrue(model.commandHistory.isNotEmpty()) }
        ui.runOnIdle { model.navigate(Page.SETTINGS) }
        awaitOnMain("the command", 20_000) { !model.busy }
        ui.onNodeWithText("Clear command history").performScrollTo().performClick()
        ui.onNodeWithText("Clear history").performClick()
        awaitOnMain("the file", 20_000) { !saved.exists() }
        ui.runOnIdle { assertTrue(model.commandHistory.isEmpty()) }
    }

    @Test
    fun theBleTabMovesOnOnceScanningIsAllowed() {
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(app.getSystemService(BluetoothManager::class.java).adapter).setEnabled(true)
        ui.runOnIdle { model.showDevices(PickerTab.BLE) }
        ui.onNodeWithText("Allow Bluetooth scan").assertIsDisplayed()
        ui.runOnIdle {
            shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            // as the permission result does
            model.startBleScanning()
        }
        ui.onNodeWithText("Allow Bluetooth scan").assertDoesNotExist()
        ui.onNodeWithText("Scanning for BLE readers", substring = true).assertExists()
    }

    @Test
    fun theBleTabScansWhenPermissionWasGivenInAppSettings() {
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(app.getSystemService(BluetoothManager::class.java).adapter).setEnabled(true)
        ui.runOnIdle { model.showDevices(PickerTab.BLE) }
        ui.runOnIdle {
            shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            // coming back to the app
            model.refresh()
        }
        ui.runOnIdle { assertTrue(model.bleScanning) }
        ui.onNodeWithText("Allow Bluetooth scan").assertDoesNotExist()
    }

    @Test
    fun theBleTabOffersToTurnBluetoothOnInsteadOfRescanning() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        shadowOf(app.getSystemService(BluetoothManager::class.java).adapter).setEnabled(false)
        ui.runOnIdle { model.showDevices(PickerTab.BLE) }
        ui.onNodeWithText("Bluetooth is off").assertExists()
        ui.onNodeWithText("Rescan", substring = true).assertDoesNotExist()
    }

    @Test
    fun theBlueSharkPinIsShown() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(app.getSystemService(BluetoothManager::class.java).adapter).setEnabled(true)
        ui.runOnIdle { model.showDevices(PickerTab.CLASSIC) }
        ui.onNodeWithText("1234", substring = true).assertExists()
    }

    @Test
    fun anEmptyUsbTabSaysHowToFindOutWhy() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_USB_HOST, true)
        ui.runOnIdle { model.showDevices(PickerTab.USB) }
        ui.onNodeWithText("charge-only", substring = true).assertExists()
        ui.onNodeWithText("switched on in Android settings", substring = true).assertExists()
    }
}
