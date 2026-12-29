package dev.proxmark.pocket

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.core.view.allViews
import androidx.core.view.drawToBitmap
import androidx.lifecycle.ViewModelProvider
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.nfc.PocketHceEngine
import dev.proxmark.pocket.transport.TransportKind
import java.io.DataInputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadow.api.Shadow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PocketTest {
    @get:Rule(order = -2) val freshViewModels = FreshViewModels()
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Before fun resetTestState() {
        PocketHceEngine.stop()
        ui.runOnIdle {
            val model = ViewModelProvider(ui.activity)[PocketModel::class.java]
            model.disconnect()
            model.clearOutput()
            model.clearWorkflowTag()
            model.activePhoneNfcTask = null
            model.error = null
            model.setFieldMode(false)
            model.setThemeStyle(ThemeStyle.POCKET)
            model.navigate(Page.HOME)
            model.appearance(Theme.Light)
            model.clearHistory()
            // As on a new install: shown, with no choice saved.
            model.showModelOnHome(true)
            model.getApplication<Application>().getSharedPreferences("pocket", Context.MODE_PRIVATE)
                .edit().remove("model").commit()
        }
    }

    private fun tap(label: String) { ui.onNodeWithText(label).performClick() }
    private fun back() { ui.onNodeWithContentDescription("Back").performClick() }
    /** Taps a row or button further down a page. */
    private fun open(label: String) { ui.onNodeWithText(label).performScrollTo().performClick() }
    private fun menu(page: Page) = ui.onNode(hasText(page.title) and hasClickAction())
    private val model get() = ViewModelProvider(ui.activity)[PocketModel::class.java]
    /** Output is parsed off the main thread, so it shows a moment before its command has ended. */
    private fun awaitCommandEnd() = ui.waitUntil(5000) { !model.busy }

    /** Connects an internal simulated reader session (test-only; no Demo buttons exist in user UI). */
    private fun connectSimulatedReader() {
        ui.runOnIdle {
            ViewModelProvider(ui.activity)[PocketModel::class.java].startDemo()
        }
        ui.waitForIdle()
    }

    /** A reader on the line over USB, as the session reports it. */
    private fun connectUsbReader() = ui.runOnIdle {
        model.controller.activeDeviceLabel = "PM3_RDV4.0"
        model.controller.transport = TransportKind.USB_OTG
    }

    /** A command that is still running, as the session reports it. */
    private fun keepBusy(command: String = "hf mf autopwn") = ui.runOnIdle {
        model.controller.progress = "Running $command…"
        model.controller.activeCommandLabel = command
    }

    private fun systemBack() = ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }

    private fun screen(name: String) {
        val path = System.getProperty("pocket.screens") ?: return
        ui.waitForIdle()
        val image = ui.runOnIdle { ui.activity.window.decorView.drawToBitmap() }
        File(path, "$name.png").outputStream().use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    @Test fun viewerOpensOfflineAndBothBackActionsPreserveTheSession() {
        connectSimulatedReader()
        // From the card on Home and from the button on the reader bench.
        repeat(2) { attempt ->
            if (attempt == 1) {
                tap("Tools")
                open("Reader bench")
            }
            ui.onNodeWithContentDescription("Explore in 3D").assertIsDisplayed().performClick()
            ui.onNodeWithText("Proxmark3 RDV4").assertIsDisplayed()
            menu(Page.HOME).assertDoesNotExist()
            if (attempt == 0) {
                back()
                ui.onNodeWithText("Demo mode").assertIsDisplayed()
            } else {
                ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
                ui.onNodeWithText("Dual-Band Antenna Meters").assertIsDisplayed()
            }
        }
    }

    @Test fun viewerInterceptsOnlyPackagedResources() {
        ui.onNodeWithContentDescription("Explore in 3D").performClick()
        ui.runOnIdle {
            val web = ui.activity.window.decorView.allViews.filterIsInstance<WebView>().single()
            val base = "https://appassets.androidplatform.net/viewer/"
            val page = base + "index.html?theme=light"
            assertEquals(page, shadowOf(web).lastLoadedUrl)
            assertTrue(web.settings.blockNetworkLoads)
            assertFalse(web.settings.allowContentAccess)
            assertFalse(web.settings.allowFileAccess)

            fun load(requestUrl: String, requestMethod: String = "GET") = requireNotNull(
                web.webViewClient.shouldInterceptRequest(web, object : WebResourceRequest {
                    override fun getUrl() = Uri.parse(requestUrl)
                    override fun getMethod() = requestMethod
                    override fun isForMainFrame() = requestUrl == page
                    override fun isRedirect() = false
                    override fun hasGesture() = false
                    override fun getRequestHeaders() = emptyMap<String, String>()
                }))
            for ((url, mime) in mapOf(page to "text/html", base + "viewer.js" to "text/javascript",
                base + "viewer.css" to "text/css", base + "reader.glb" to "model/gltf-binary")) {
                val response = load(url)
                assertEquals(200, response.statusCode)
                assertEquals(mime, response.mimeType)
                DataInputStream(response.data).use { input ->
                    val prefix = ByteArray(4)
                    input.readFully(prefix)
                    if (mime == "model/gltf-binary") assertEquals("glTF", String(prefix))
                }
            }
            assertEquals(404, load(base + "missing.html").statusCode)
            assertEquals(404, load("https://example.org/viewer/reader.glb").statusCode)
            assertEquals(404, load(page, "POST").statusCode)
        }
    }

    @Test fun connectedLiveDeckReplacesConnectCardAndRunsDiagnostics() {
        // Disconnected: zero Demo UI, shows Connect + Phone NFC Standalone
        ui.onNodeWithText("Disconnected").assertIsDisplayed()
        ui.onNodeWithText("Try demo").assertDoesNotExist()
        ui.onNodeWithText("Phone NFC Standalone").assertIsDisplayed()
        screen("home")
        // Home's shortcuts lead to the pages Tools lists
        open("All NFC tools")
        assertEquals(Page.PHONE_NFC, model.page)
        back()
        tap("Tools")
        open("Firmware")
        ui.onNodeWithText("Firmware Flasher").assertIsDisplayed()
        back()
        tap("Home")

        // Connected (to the simulated reader, so Home says demo): no connect actions, and the live deck
        // is on the reader bench
        connectSimulatedReader()
        ui.onNodeWithText("Demo mode").assertIsDisplayed()
        ui.onNodeWithText("Connect device").assertDoesNotExist()
        ui.onNodeWithText("Phone NFC Standalone").assertDoesNotExist()
        screen("home-demo")
        tap("Tools")
        open("Reader bench")
        ui.onNodeWithText("Dual-Band Antenna Meters").assertIsDisplayed()
        ui.onNodeWithText("Proxmark RF Bench").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Open Field Cockpit").performScrollTo().assertIsDisplayed()
        screen("reader")
        back()

        for (kind in TestKind.entries) {
            ui.onNodeWithText(kind.title).performScrollTo().performClick()
            tap(kind.action)
            shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.SECONDS)
            ui.onNodeWithContentDescription("Share report").assertIsDisplayed()
            screen(kind.name.lowercase())
            back()
        }
        tap("Cards")
        open("History")
        ui.onNodeWithText("32 ms average").assertIsDisplayed()
        screen("history")
        tap("Firmware info")
        ui.onNodeWithText("Chip ID").assertIsDisplayed()
        back()
        back()
        tap("Home")
        open("Exit demo")
        tap("Cards")
        open("History")
        ui.onNodeWithText("No reports yet").assertIsDisplayed()
    }

    @Test fun canUseHelpAndChangeAppearanceWithoutBluetooth() {
        tap("Guide")
        ui.onNodeWithText("Pair a Blue Shark").assertIsDisplayed()
        screen("guide")
        open("Connection problems")
        ui.onNodeWithText("If the connection check still fails", substring = true).assertExists()
        back()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("Disconnected").assertIsDisplayed()
        ui.onNodeWithContentDescription("Settings").performClick()
        tap("Dark")
        back()
        assertEquals(Theme.Dark, model.theme)
        screen("dark")
    }

    @Test fun historySurvivesReloadAndFiltersOutSamples() {
        val history = History(ui.activity.getSharedPreferences("test", Context.MODE_PRIVATE))
        val report = Report.link("Reader", listOf(11, 13, 10, 13, 12), false)
        val sample = report.copy(demo = true)
        history.save(listOf(sample, report))
        assertEquals(listOf(report), history.load())
        assertTrue(sample.shareText().contains("Sample data"))
        assertFalse(report.shareText().contains("Sample data"))
        history.save(List(50) { report })
        assertEquals(40, history.load().size)
        history.save(emptyList())
        assertTrue(history.load().isEmpty())
    }

    @Test fun antennaRatingsFollowTheDesktopClient() {
        assertEquals(listOf(Rating.UNUSABLE, Rating.MARGINAL, Rating.MARGINAL, Rating.OK),
            listOf(1_999, 2_000, 9_999, 10_000).map(Rating::lf))
        assertEquals(listOf(Rating.UNUSABLE, Rating.MARGINAL, Rating.MARGINAL, Rating.OK),
            listOf(2_999, 3_000, 4_999, 5_000).map(Rating::hf))
        fun report(peak: Int, hf: Int) = Report.antenna("Reader", 0, 0, hf, peak, 0, List(256) { 0 }, false)
        assertFalse(report(24_580, 18_420).lowVoltage)
        val low = report(0, 18_420)
        assertTrue(low.lowVoltage)
        assertTrue(low.shareText().contains("LF rating  Unusable"))
        ui.runOnIdle { model.view(low) }
        ui.onNodeWithText("Voltage is low.", substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Unusable").assertExists()
        screen("antenna-low")
    }

    @Test fun interactiveTerminalRunsCommandsWithHistoryAndAutocomplete() {
        tap("Terminal")
        ui.onNodeWithText("pm3 terminal").assertIsDisplayed()
        // Without the bundled client on the JVM and outside a connected reader, running fails loudly (P1-4).
        ui.onNodeWithText("Type any pm3 command (e.g. hf search, help)").performTextInput("wiegand list")
        ui.onNodeWithContentDescription("Run command").performClick()
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("Proxmark3 client unavailable", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        awaitCommandEnd()

        connectSimulatedReader()
        ui.onNodeWithText("Type any pm3 command (e.g. hf search, help)").performTextInput("wiegand list")
        ui.onNodeWithContentDescription("Run command").performClick()
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("H10301", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        awaitCommandEnd()
        // Recall command from history
        tap("↑ Prev")
        ui.onNodeWithText("wiegand list").assertExists()

        // Copy output strips ANSI cleanly
        tap("Copy")
        val clipboard = ui.activity.getSystemService(android.content.ClipboardManager::class.java)!!
        val copied = clipboard.primaryClip!!.getItemAt(0).text.toString()
        assertTrue(copied.contains("wiegand list"))
        assertTrue(copied.contains("H10301"))

        // Clear output
        tap("Clear")
        ui.onNodeWithText("Ready. Run any RRG/Iceman command", substring = true).assertIsDisplayed()
    }

    @Test fun guidedWorkflowChainsScanCrackAndCloneWithPlacementPrompt() {
        connectSimulatedReader()
        // Auto Scan on the reader bench lands on Home's guided card and scans at once
        tap("Tools")
        open("Reader bench")
        ui.onNodeWithText("Auto Scan").performScrollTo().performClick()
        assertEquals(Page.HOME, model.page)
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("MIFARE Classic 1K").fetchSemanticsNodes().isNotEmpty()
        }
        awaitCommandEnd()
        ui.onNodeWithText("Crack Keys & Dump Card").performScrollTo().assertIsDisplayed()

        // Step 1: Crack keys & dump card right inside Guided view
        ui.onNodeWithText("Run Next Step").performScrollTo().performClick()
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("Clone to Gen1A Magic Card").fetchSemanticsNodes().isNotEmpty()
        }
        awaitCommandEnd()
        ui.onNodeWithText("Dump: hf-mf-04A1B2C3-dump.bin").performScrollTo().assertIsDisplayed()

        // Step 2: Destructive clone shows card-swap placement guidance before running
        ui.onNodeWithText("Check Your Blank Card").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Clone to Gen1A Magic Card").performScrollTo().performClick()
        ui.onNodeWithText("Confirm Clone to Gen1A Magic Card?").assertIsDisplayed()
        ui.onNodeWithText("Card & Antenna Placement").assertIsDisplayed()
        assertTrue(
            ui.onAllNodesWithText("hf mf cload -f hf-mf-04A1B2C3-dump.bin")
                .fetchSemanticsNodes().size >= 2
        )
        tap("Cancel")

        // Terminal also surfaces the contextual 1-line next-step suggestion bar
        tap("Terminal")
        ui.onNodeWithText("MIFARE Classic 1K").assertIsDisplayed()
        ui.onNodeWithText("Clone to Gen1A Magic Card").assertIsDisplayed()
    }

    @Test fun toolsSuiteNavigatesCategoriesIncludingPhoneNfcAndHce() {
        connectSimulatedReader()
        // The guided scan card is the start page
        ui.onNodeWithText("Scan & Identify Tag").performScrollTo().assertIsDisplayed()
        tap("Tools")
        ui.onNodeWithText("Try demo").assertDoesNotExist()

        // Emulation is offered only by a phone that can do it, with NFC on
        ui.runOnIdle {
            val packages = shadowOf(ui.activity.packageManager)
            packages.setSystemFeature(android.content.pm.PackageManager.FEATURE_NFC, true)
            packages.setSystemFeature(android.content.pm.PackageManager.FEATURE_NFC_HOST_CARD_EMULATION, true)
            shadowOf(android.nfc.NfcAdapter.getDefaultAdapter(ui.activity)).setEnabled(true)
        }
        // The Phone NFC page exposes the full native Android NFC suite + HCE live toggle
        open("Phone NFC")
        ui.onNodeWithText("Back up a key card").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Copy a backup onto a card").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Put a link, text or Wi-Fi on a tag").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Use this phone as a tag").performScrollTo().performClick()
        ui.onNodeWithText("Start HCE Emulation").performClick()
        assertTrue(PocketHceEngine.active)
        ui.onNodeWithText("This phone is acting as a tag").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Stop").performClick()
        assertFalse(PocketHceEngine.active)

        // Consolidated HF / NFC catalog starts with Auto Detect and holds MIFARE Classic Autopwn
        back()
        open("HF / NFC")
        ui.onNodeWithText("Auto Detect").assertIsDisplayed()
        ui.onNodeWithTag("tools_lazy_list").performScrollToNode(hasText("MIFARE Classic Autopwn"))
        ui.onNodeWithText("MIFARE Classic Autopwn").performClick()
        ui.onNodeWithText("Edit in Terminal").assertIsDisplayed()
        tap("Run")
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("hf mf autopwn", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        awaitCommandEnd()

        // Now hf-mf-04A1B2C3-dump.bin is captured; opening Magic Gen1A Load auto-prefills it and shows tap-to-pick chip
        tap("Tools")
        open("HF / NFC")
        ui.onNodeWithTag("tools_lazy_list").performScrollToNode(hasText("Magic Gen1A Load (cload)"))
        ui.onNodeWithText("Magic Gen1A Load (cload)").performClick()
        ui.onNodeWithText("Tap to pick saved dump:").assertIsDisplayed()
        ui.onNodeWithText("hf mf cload -f hf-mf-04A1B2C3-dump.bin").assertIsDisplayed()
        ui.runOnIdle {
            @Suppress("DEPRECATION")
            org.robolectric.shadows.ShadowDialog.getLatestDialog().onBackPressed()
        }
        ui.waitForIdle()

        // Switch to LF / T55xx and verify destructive write confirmation with placement guidance
        ui.onNodeWithText("LF / T55xx").performScrollTo().performClick()
        ui.onNodeWithTag("tools_lazy_list").performScrollToNode(hasText("T55xx Wipe / Reset"))
        ui.onNodeWithText("T55xx Wipe / Reset").performClick()
        ui.onNodeWithText("Confirm T55xx Wipe / Reset?").assertIsDisplayed()
        ui.onNodeWithText("Card & Antenna Placement").assertIsDisplayed()
        tap("Cancel")

        // Verify Hardware flasher card & RDV4 hardware-aware filtering (hides Proxmark5 BWM until toggled)
        ui.onNodeWithText("Hardware").performScrollTo().performClick()
        ui.onNodeWithText("Firmware Flasher").assertIsDisplayed()
        ui.onNodeWithText("Filtered for RDV4").assertIsDisplayed()
        ui.onNodeWithText("Proxmark5 BWM Status").assertDoesNotExist()
        ui.onNodeWithText("Show all (+1)").performClick()
        ui.onNodeWithTag("tools_lazy_list").performScrollToNode(hasText("Proxmark5 BWM Status"))
        ui.onNodeWithText("Proxmark5 BWM Status").assertIsDisplayed()

        // The vault is under Cards, apart from the command catalog
        ui.onNodeWithText("Vault").assertDoesNotExist()
        back()
        tap("Cards")
        open("Dumps and keys")
        ui.onNodeWithText("~/.proxmark3/", substring = true).assertIsDisplayed()
        screen("vault")
    }

    @SuppressLint("MissingPermission")
    @Test fun pairedDeviceRequiresAValidReplyBeforeConnecting() {
        shadowOf(ui.activity.application).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = ui.activity.getSystemService(BluetoothManager::class.java)!!.adapter
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        val reader = adapter.getRemoteDevice("00:11:22:33:44:55")
        shadowOf(reader).setName("PM3_RDV4.0")
        shadowOf(reader).setType(BluetoothDevice.DEVICE_TYPE_CLASSIC)
        val ble = adapter.getRemoteDevice("00:11:22:33:44:66")
        shadowOf(ble).setName("BLE only")
        shadowOf(ble).setType(BluetoothDevice.DEVICE_TYPE_LE)
        shadowOf(adapter).setBondedDevices(setOf(ble, reader))
        val socket = shadowOf(reader.createRfcommSocketToServiceRecord(
            UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")))
        ui.onNodeWithContentDescription("Explore in 3D").assertIsDisplayed()
        tap("Connect device")
        ui.onNodeWithText("BLE only").assertDoesNotExist()
        tap("PM3_RDV4.0")
        ui.onNodeWithText("Dual-Band Antenna Meters").assertDoesNotExist()
        ui.waitUntil(5000) { socket.outputStreamSink.available() == 42 }
        val ping = ByteArray(42)
        DataInputStream(socket.outputStreamSink).readFully(ping)
        assertEquals("PM3a", String(ping, 0, 4))
        assertEquals(9, ping[6].toInt())
        val reply = "PM3b".toByteArray() + byteArrayOf(32, -128, 0, 0, 9, 1) +
            ping.copyOfRange(8, 40) + "b3".toByteArray()
        socket.inputStreamFeeder.write(reply)
        socket.inputStreamFeeder.flush()
        ui.waitUntil(5000) { ui.onAllNodesWithText("Connected").fetchSemanticsNodes().isNotEmpty() }
        // The first real connection puts the 3D model away.
        ui.onNodeWithContentDescription("Explore in 3D").assertDoesNotExist()
        screen("home-connected")
        tap("Terminal")
        tap("Show")
        tap("Version")
        assertEquals(0, socket.outputStreamSink.available())
        tap("Run hw version")
        ui.waitUntil(5000) { socket.outputStreamSink.available() == 10 }
        // While it runs, only the terminal and Settings can be opened, and leaving Settings doesn't ask to stop.
        menu(Page.HOME).assertIsNotEnabled()
        menu(Page.TOOLS).assertIsNotEnabled()
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Interface mode").assertIsDisplayed()
        back()
        ui.onNodeWithText("Stop the command?").assertDoesNotExist()
        assertEquals(Page.COMMANDS, model.page)
        val version = ByteArray(10)
        DataInputStream(socket.outputStreamSink).readFully(version)
        assertEquals("504d336100800701b3cd", version.joinToString("") { "%02x".format(it) })
        val oldFirmware = "504d336210800000070101efcdab0000050004000000504d33006233"
        socket.inputStreamFeeder.write(oldFirmware.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        socket.inputStreamFeeder.flush()
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("0xABCDEF01", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        tap("Disconnect")
        tap("Home")
        ui.onNodeWithText("Disconnected").assertIsDisplayed()
        tap("Cards")
        open("History")
        ui.onNodeWithText("Firmware details").assertIsDisplayed()
    }

    /** What Android broadcasts when a reader goes away ends that reader's session, and nothing else. */
    @Test fun aReaderThatGoesAwayEndsItsSessionButNotAFlash() {
        val app = ui.activity.application
        fun broadcast(intent: Intent) {
            app.sendBroadcast(intent)
            shadowOf(Looper.getMainLooper()).idle()
        }
        // Robolectric gives every USB device the same id, so only one is used
        val device = Shadow.newInstanceOf(UsbDevice::class.java)
        val unplugged = Intent(UsbManager.ACTION_USB_DEVICE_DETACHED).putExtra(UsbManager.EXTRA_DEVICE, device)

        connectUsbReader()
        broadcast(unplugged)
        assertTrue("a reader the session does not use", model.connected)
        ui.runOnIdle {
            model.controller.activeUsbDevice = device
            // the flasher restarts the reader on purpose
            model.controller.flashing = true
        }
        broadcast(unplugged)
        assertTrue(model.connected)
        ui.runOnIdle { model.controller.flashing = false }
        broadcast(unplugged)
        assertFalse(model.connected)
        assertNotNull(model.error)

        val adapter = app.getSystemService(BluetoothManager::class.java)!!.adapter
        fun lost(address: String) = broadcast(
            Intent(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                .putExtra(BluetoothDevice.EXTRA_DEVICE, adapter.getRemoteDevice(address))
        )
        ui.runOnIdle {
            model.error = null
            model.controller.peer = Peer("PM3_RDV4.0", "00:11:22:33:44:55")
            model.controller.activeDeviceLabel = "PM3_RDV4.0"
            model.controller.transport = TransportKind.BLUETOOTH_CLASSIC
        }
        lost("00:11:22:33:44:66")
        assertTrue(model.connected)
        lost("00:11:22:33:44:55")
        assertFalse(model.connected)
        assertNotNull(model.error)
    }

    // a refused flash is one: the reader is still there, and the pairing guide is no help with it
    @Test fun anErrorWithTheReaderConnectedDoesNotSayTheConnectionEnded() {
        connectUsbReader()
        val refusal = "The bootloader can only be flashed over USB."
        ui.runOnIdle { model.error = refusal }
        ui.onNodeWithText(refusal).assertIsDisplayed()
        ui.onNodeWithText("Connection ended").assertDoesNotExist()
        ui.onNodeWithText("Pairing guide").assertDoesNotExist()
        tap("Close")
        ui.onNodeWithText(refusal).assertDoesNotExist()
        assertTrue(model.connected)

        ui.runOnIdle {
            model.disconnect()
            model.error = "The reader connection closed."
        }
        ui.onNodeWithText("Connection ended").assertIsDisplayed()
        ui.onNodeWithText("Pairing guide").assertIsDisplayed()

        // the guide cannot be opened over a host tool that runs on without the reader
        keepBusy("hitag2crack")
        ui.onNodeWithText("Connection ended").assertIsDisplayed()
        ui.onNodeWithText("Pairing guide").assertDoesNotExist()
        tap("Close")
        ui.onNodeWithText("Connection ended").assertDoesNotExist()
    }

    @Test fun aConnectionThatNeverOpenedIsNotSaidToHaveEnded() {
        ui.runOnIdle { model.connectFailed("No reply from the reader.") }
        ui.onNodeWithText("Couldn’t connect").assertIsDisplayed()
        ui.onNodeWithText("Connection ended").assertDoesNotExist()
        ui.onNodeWithText("Pairing guide").assertIsDisplayed()
        tap("Close")
        // a later loss is titled as one
        ui.runOnIdle { model.error = "The reader connection closed." }
        ui.onNodeWithText("Connection ended").assertIsDisplayed()
    }

    @Test fun connectPickerOpensWithoutBluetoothPermissionSoUsbAndTcpStayAccessible() {
        tap("Connect device")
        ui.onNodeWithText("Connect Proxmark").assertIsDisplayed()
        ui.onNodeWithText("Grant Bluetooth permission").assertIsDisplayed()
        ui.onAllNodesWithText("USB OTG").let { nodes ->
            nodes[nodes.fetchSemanticsNodes().lastIndex].performClick()
        }
        ui.onNodeWithText("USB OTG Serial Readers").assertIsDisplayed()
        tap("Wi-Fi / TCP")
        ui.onNodeWithText("Wi-Fi / TCP Endpoint").assertIsDisplayed()
    }

    @Test fun tagWalletLiveTuneAndWaveformPlotWorkEndToEnd() {
        connectSimulatedReader()
        // 1. Scan tag on Home, save it to Wallet, clear active tag, then reload from Wallet
        ui.onNodeWithText("Scan Tag (Auto)").performScrollTo().performClick()
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("MIFARE Classic 1K").fetchSemanticsNodes().isNotEmpty()
        }
        tap("Save to Wallet")
        ui.onNodeWithText("Save to Tag Wallet").assertIsDisplayed()
        tap("Save")
        ui.onNodeWithText("Saved Tag Wallet (1)").performScrollTo().assertIsDisplayed()
        // the confirmation is a snackbar, which would sit over the buttons tapped below
        ui.onNodeWithText("Saved MIFARE Classic 1K (04A1B2C3) to the wallet.").assertIsDisplayed()
        ui.runOnIdle { model.notice = null }

        // Clear active card and reload directly from Saved Tag Wallet on the Cards tab
        ui.onNodeWithText("Clear").performScrollTo().performClick()
        tap("Cards")
        ui.onNodeWithText("Saved Wallet (1)").assertIsDisplayed()
        screen("cards")
        // Removing from the wallet asks first
        ui.onNodeWithContentDescription("Remove saved tag").performClick()
        ui.onNodeWithText("Remove saved tag?").assertIsDisplayed()
        tap("Cancel")
        ui.onNodeWithText("Saved Wallet (1)").assertIsDisplayed()
        open("MIFARE Classic 1K (04A1B2C3)")
        assertEquals(Page.HOME, model.page)
        ui.onNodeWithText("Crack Keys & Dump Card").performScrollTo().assertIsDisplayed()

        // 2. Terminal: test Wrap/Wide toggle, Live RF Tune Meter (`lf tune`), and Waveform Plot (`lf read`)
        tap("Terminal")
        ui.onNodeWithText("Wrap ✓").assertIsDisplayed().performClick()
        ui.onNodeWithText("Wrap").assertIsDisplayed().performClick()
        ui.onNodeWithText("Wrap ✓").assertIsDisplayed()

        ui.onNodeWithText("lf tune").performScrollTo().performClick()
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("LF Live Antenna Meter").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("24.58 V").assertIsDisplayed()

        // the meter is up before its command has ended, and until then the next tap does nothing
        ui.waitUntil(5000) { !model.busy }
        ui.onNodeWithText("lf read").performScrollTo().performClick()
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("Captured signal").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("4096 samples", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Cursor A").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Demod").performScrollTo().assertIsDisplayed()
    }

    @Test fun flagshipUiCoversTraceTimelineWalletInHistoryAndKeyDictionaries() {
        connectSimulatedReader()
        tap("Terminal")
        ui.onNodeWithText("trace list -t 14a").performScrollTo().performClick()
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("Visual RF Trace Timeline").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("8 frames", substring = true).assertIsDisplayed()
        ui.onNodeWithText("REQA").assertExists()
        tap("Close")
        ui.onNodeWithText("Trace").assertIsDisplayed()
        ui.onNodeWithText("Save log").assertIsDisplayed().performClick()
        ui.onNodeWithText("Saved log").assertIsDisplayed()

        // Cards shows the saved wallet and leads to the vault and history
        tap("Cards")
        ui.onNodeWithText("Saved Wallet (0)").assertIsDisplayed()
        ui.onNodeWithText("No saved cards yet").assertIsDisplayed()
        ui.onNodeWithText("History").performScrollTo().assertIsDisplayed()

        // Vault exposes Key Dictionaries manager tab
        open("Dumps and keys")
        ui.onNodeWithText("Key Dictionaries").assertIsDisplayed().performClick()
        ui.onNodeWithText("New .dic").assertIsDisplayed()
    }

    @Test fun dualModeFieldCockpitAndSimpleThemesWorkEndToEnd() {
        // 1. Open Settings and switch through simple themes (OLED Black, Daylight, Phosphor)
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("OLED Black").performScrollTo().performClick()
        assertEquals(ThemeStyle.OLED, model.themeStyle)
        assertTrue(resolveEffectiveDark(Theme.Light, ThemeStyle.OLED, systemDark = false))

        ui.onNodeWithText("Daylight").performScrollTo().performClick()
        assertEquals(ThemeStyle.DAYLIGHT, model.themeStyle)
        assertFalse(resolveEffectiveDark(Theme.Dark, ThemeStyle.DAYLIGHT, systemDark = true))

        ui.onNodeWithText("Phosphor").performScrollTo().performClick()
        assertEquals(ThemeStyle.PHOSPHOR, model.themeStyle)
        screen("settings-themes")
        // Field Mode can be picked here too, and takes the place of the page behind Settings
        open("Field Mode")
        assertTrue(model.fieldMode)
        ui.onNodeWithText("Phone NFC Field Ready").assertIsDisplayed()
        tap("Full UI")
        assertFalse(model.fieldMode)

        // 2. Enter Field Mode while disconnected -> standalone Phone NFC Field Dock (no Demo button!)
        tap("Field")
        assertTrue(model.fieldMode)
        ui.onNodeWithText("Phone NFC Field Ready").assertIsDisplayed()
        ui.onNodeWithText("SCAN NFC").assertIsDisplayed()
        ui.onNodeWithText("Dump MFC").assertIsDisplayed()
        ui.onNodeWithText("Try demo mode").assertDoesNotExist()

        // 3. Connect Proxmark -> Field Mode upgrades live to Dual-Band Proxmark Dock
        connectSimulatedReader()
        ui.onNodeWithText("Proxmark Field Ready").assertIsDisplayed()
        ui.onNodeWithText("SCAN AUTO").assertIsDisplayed()
        tap("SCAN AUTO")
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("MIFARE Classic 1K").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("Tap to copy").assertIsDisplayed()
        ui.onNodeWithText("NEXT ACTIONS").assertIsDisplayed()
        ui.onNodeWithText("Crack Keys & Dump Card").assertExists()

        // 4. Save tag to Wallet right from Field Mode and exit cleanly back to Full UI
        tap("Save Tag")
        ui.onNodeWithText("Save to Tag Wallet").assertIsDisplayed()
        tap("Save")
        ui.onNodeWithText("TAG WALLET (1)").performScrollTo().assertIsDisplayed()

        screen("field-mode")
        tap("Full UI")
        assertFalse(model.fieldMode)
        ui.onNodeWithText("Demo mode").assertIsDisplayed()
        ui.onNodeWithText("Crack Keys & Dump Card").assertExists()
    }

    @Test fun backWhileACommandRunsAsksOnlyWhereItIsFollowed() {
        connectUsbReader()
        keepBusy()
        // On Home, the phone's Back asks instead of leaving the app.
        systemBack()
        ui.onNodeWithText("Stop the command?").assertIsDisplayed()
        tap("Keep running")
        assertFalse(ui.activity.isFinishing)

        // Phone NFC and saved files don't use the reader. Back returns to the command without asking.
        open("Phone NFC")
        assertEquals(Page.PHONE_NFC, model.page)
        back()
        ui.onNodeWithText("Stop the command?").assertDoesNotExist()
        assertEquals(Page.HOME, model.page)
        ui.runOnIdle {
            val folder = Pm3Resources.pm3Dir(ui.activity).apply { mkdirs() }
            model.openVaultFile(File(folder, "card.bin").apply { writeBytes(ByteArray(64)) })
        }
        assertEquals(Page.VAULT, model.page)
        ui.runOnIdle { model.closePreview() }
        systemBack()
        ui.onNodeWithText("Stop the command?").assertDoesNotExist()
        assertEquals(Page.HOME, model.page)

        // A page that can't be opened meanwhile, such as Firmware while it flashes, is where it runs. Back asks.
        ui.runOnIdle { model.controller.progress = null }
        tap("Tools")
        open("Firmware")
        keepBusy()
        back()
        ui.onNodeWithText("Stop the command?").assertIsDisplayed()
        tap("Keep running")
        assertEquals(Page.FIRMWARE, model.page)
        ui.runOnIdle { model.controller.progress = null }
        back()
        tap("Home")
        keepBusy()

        // The terminal follows the command, so leaving it asks. Settings doesn't.
        tap("Terminal")
        systemBack()
        ui.onNodeWithText("Stop the command?").assertIsDisplayed()
        tap("Keep running")
        ui.onNodeWithContentDescription("Settings").performClick()
        back()
        ui.onNodeWithText("Stop the command?").assertDoesNotExist()
        assertEquals(Page.COMMANDS, model.page)
        assertEquals("hf mf autopwn", model.activeCommandLabel)
    }

    @Test fun fieldModeOpensSettingsAndTheGuideOverTheCockpit() {
        ui.runOnIdle { model.setFieldMode(true) }
        ui.onNodeWithContentDescription("Settings").performClick()
        open("Pairing steps and help")
        ui.onNodeWithText("Pair a Blue Shark").assertIsDisplayed()
        // Nothing here switches pages under the cockpit, so only Back is offered.
        menu(Page.TOOLS).assertDoesNotExist()
        open("Connection problems")
        ui.onNodeWithText("If the connection check still fails", substring = true).assertExists()
        back()
        // the page comes back where it was left
        ui.onNodeWithText("Pair a Blue Shark").performScrollTo().assertIsDisplayed()
        systemBack()
        ui.onNodeWithText("SCAN NFC").assertIsDisplayed()
        assertTrue(model.fieldMode)

        // Picking Field Mode brings up the cockpit, not the Guide that Settings was opened from.
        ui.runOnIdle { model.setFieldMode(false) }
        tap("Guide")
        ui.onNodeWithContentDescription("Settings").performClick()
        tap("Field Mode")
        ui.onNodeWithText("SCAN NFC").assertIsDisplayed()
        tap("Full UI")
        assertEquals(Page.HOME, model.page)
        // So does the Field button on the Guide.
        tap("Guide")
        tap("Field")
        ui.onNodeWithText("SCAN NFC").assertIsDisplayed()
    }

    @Test fun whatCannotBeUsedDuringACommandIsDisabledOrSaysWhy() {
        // Offline, an analysis command can be running: nothing can be connected until it ends.
        keepBusy("data fsktopsk")
        ui.onNodeWithText("Connect device").assertIsNotEnabled()
        ui.onNodeWithText("USB OTG").assertIsNotEnabled()
        ui.runOnIdle { model.disconnect() }

        // On the reader bench while the meters are being read
        connectUsbReader()
        tap("Tools")
        open("Reader bench")
        keepBusy("hw tune")
        ui.onNodeWithContentDescription("Explore in 3D").assertIsNotEnabled()

        ui.runOnIdle {
            model.disconnect()
            model.navigate(Page.HOME)
        }
        connectUsbReader()
        keepBusy()
        ui.onNodeWithText("Reader bench").assertIsNotEnabled()
        ui.onNodeWithContentDescription("Explore in 3D").assertIsNotEnabled()
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Pairing steps and help").assertIsNotEnabled()
        ui.onNodeWithText("Explore the reader and its parts").assertIsNotEnabled()

        // Buttons that can't tell in advance, such as those in the file inspector, say why nothing ran.
        ui.runOnIdle { model.runTerminalCommand("hf mf view -f card.bin", switchToTerminal = true) }
        ui.onNodeWithText("A command is still running.", substring = true).assertIsDisplayed()
        assertEquals("hf mf autopwn", model.activeCommandLabel)
    }

    @Test fun fieldModeOpensSavedFilesUnderTheNameOfTheirPage() {
        ui.runOnIdle { model.setFieldMode(true) }
        open(Page.VAULT.title)
        assertEquals(Page.VAULT, model.page)
        assertFalse(model.fieldMode)
        ui.onAllNodesWithText(Page.VAULT.heading)[0].assertIsDisplayed()
    }

    @Test fun disconnectedPhoneNfcScanSurfacesExecutableStepsAndToolsSearchWorks() {
        // a phone that can be tapped has NFC, which the simulated one lacks until told
        ui.runOnIdle {
            shadowOf(ui.activity.packageManager).setSystemFeature(android.content.pm.PackageManager.FEATURE_NFC, true)
        }
        ui.activityRule.scenario.recreate()
        // Simulate a phone NFC tap while disconnected
        ui.runOnIdle {
            model.ingestPhoneNfcScan(
                PhoneNfcScanResult(
                    uidHex = "04 A1 B2 C3",
                    uidCompact = "04A1B2C3",
                    atqaHex = "00 04",
                    sakHex = "08",
                    techNames = listOf("NfcA", "MifareClassic"),
                    cardTypeHint = "MIFARE Classic 1K",
                    ndefPreview = null
                )
            )
        }
        ui.waitForIdle()
        ui.onNodeWithText("MIFARE Classic 1K").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Dictionary Dump via Phone NFC").performScrollTo().assertIsDisplayed()
        // Tapping Run with Phone NFC launches native Phone NFC Dump sheet directly!
        ui.onNodeWithText("Run with Phone NFC").performScrollTo().performClick()
        ui.waitForIdle()
        assertTrue(model.activePhoneNfcTask is dev.proxmark.pocket.nfc.PhoneNfcTask.DumpMifareClassic)
        ui.runOnIdle { model.activePhoneNfcTask = null }
        ui.waitForIdle()

        // Search filter across virtualized ToolsScreen returns instant matches cleanly
        tap("Tools")
        open("Search commands")
        ui.onNodeWithText("Filter tools, commands, or Lua scripts…").performTextInput("autopwn")
        ui.onNodeWithText("MIFARE Classic Autopwn").assertIsDisplayed()
        ui.onNodeWithContentDescription("Clear filter").performClick()
    }
}
