package dev.proxmark.pocket

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.core.view.allViews
import androidx.core.view.drawToBitmap
import androidx.lifecycle.ViewModelProvider
import java.io.DataInputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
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
class PocketTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Before fun resetTestState() {
        ui.runOnIdle {
            val model = ViewModelProvider(ui.activity)[PocketModel::class.java]
            model.disconnect()
            model.clearOutput()
            model.clearWorkflowTag()
            model.error = null
            model.setFieldMode(false)
            model.setThemeStyle(ThemeStyle.TERRACOTTA)
            model.navigate(Page.DEVICE)
            model.appearance(Theme.Light)
            model.clearHistory()
        }
    }

    private fun tap(label: String) { ui.onNodeWithText(label).performClick() }
    private fun back() { ui.onNodeWithContentDescription("Back").performClick() }

    private fun screen(name: String) {
        val path = System.getProperty("pocket.screens") ?: return
        ui.waitForIdle()
        val image = ui.runOnIdle { ui.activity.window.decorView.drawToBitmap() }
        File(path, "$name.png").outputStream().use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    @Test fun viewerOpensOfflineAndBothBackActionsPreserveTheSession() {
        tap("Try demo")
        repeat(2) { attempt ->
            ui.onNodeWithContentDescription("Explore in 3D").assertIsDisplayed().performClick()
            ui.onNodeWithText("Proxmark3 RDV4").assertIsDisplayed()
            ui.onNodeWithText("Device").assertDoesNotExist()
            if (attempt == 0) back()
            else ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
            ui.onNodeWithText("Demo mode").assertIsDisplayed()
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

    @Test fun demoRunsChecksAndKeepsSampleDataSeparate() {
        ui.onNodeWithText("Disconnected").assertIsDisplayed()
        screen("device")
        tap("Try demo")
        ui.onNodeWithText("Demo mode").assertIsDisplayed()
        for (kind in TestKind.entries) {
            ui.onNodeWithText(kind.title).performScrollTo().performClick()
            tap(kind.action)
            shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.SECONDS)
            ui.onNodeWithContentDescription("Share report").assertIsDisplayed()
            screen(kind.name.lowercase())
            back()
        }
        tap("History")
        ui.onNodeWithText("32 ms average").assertIsDisplayed()
        screen("history")
        tap("Firmware info")
        ui.onNodeWithText("Chip ID").assertIsDisplayed()
        back()
        tap("Device")
        tap("Exit demo")
        tap("History")
        ui.onNodeWithText("No reports yet").assertIsDisplayed()
    }

    @Test fun canUseHelpAndChangeAppearanceWithoutBluetooth() {
        tap("Guide")
        ui.onNodeWithText("Pair a Blue Shark").assertIsDisplayed()
        screen("guide")
        tap("Device")
        ui.onNodeWithContentDescription("Settings").performClick()
        tap("Dark")
        ui.runOnIdle {
            @Suppress("DEPRECATION")
            org.robolectric.shadows.ShadowDialog.getLatestDialog().onBackPressed()
        }
        ui.waitForIdle()
        assertEquals(Theme.Dark, ViewModelProvider(ui.activity)[PocketModel::class.java].theme)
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

    @Test fun interactiveTerminalRunsCommandsWithHistoryAndAutocomplete() {
        tap("Terminal")
        ui.onNodeWithText("pm3 terminal").assertIsDisplayed()
        // Without libpm3_jni.so on JVM and outside Demo mode, running a command fails loudly
        // instead of silently fabricating demo output (P1-4).
        ui.onNodeWithText("Type any pm3 command (e.g. hf search, help)").performTextInput("wiegand list")
        ui.onNodeWithContentDescription("Run command").performClick()
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("Native Proxmark3 library", substring = true).fetchSemanticsNodes().isNotEmpty()
        }

        // Explicitly entering Demo mode runs commands against DemoPm3Engine.
        tap("Device")
        tap("Try demo")
        tap("Terminal")
        ui.onNodeWithText("Type any pm3 command (e.g. hf search, help)").performTextInput("wiegand list")
        ui.onNodeWithContentDescription("Run command").performClick()
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("H10301", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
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
        tap("Try demo")
        // Tapping Home's Auto Scan launches straight into Tools -> Guided and scans immediately
        tap("Auto Scan")
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("MIFARE Classic 1K").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("Crack Keys & Dump Card").performScrollTo().assertIsDisplayed()

        // Step 1: Crack keys & dump card right inside Guided view
        ui.onNodeWithText("Run Next Step").performScrollTo().performClick()
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("Clone to Gen1A Magic Card").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("Dump: hf-mf-04A1B2C3-dump.bin").performScrollTo().assertIsDisplayed()

        // Step 2: Destructive clone shows card-swap placement guidance before running
        ui.onNodeWithText("Swap Card & Write").performScrollTo().performClick()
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

    @Test fun toolsSuiteNavigatesCategoriesAndLaunchesCommandsIntoTerminal() {
        tap("Try demo")
        tap("Tools")
        // Guided is the default first tab
        ui.onNodeWithText("Scan & Identify Tag").assertIsDisplayed()

        // Search category holds flat scan commands
        tap("Search")
        ui.onNodeWithText("Auto Detect").assertIsDisplayed()

        // Switch to HF / NFC and open parameterized tool sheet (with placement hint)
        tap("HF / NFC")
        ui.onNodeWithText("MIFARE Classic Autopwn").assertIsDisplayed().performClick()
        ui.onNodeWithText("Edit in Terminal").assertIsDisplayed()
        tap("Run")
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("hf mf autopwn", substring = true).fetchSemanticsNodes().isNotEmpty()
        }

        // Now hf-mf-04A1B2C3-dump.bin is captured; opening Magic Gen1A Load auto-prefills it and shows tap-to-pick chip
        tap("Tools")
        tap("HF / NFC")
        ui.onNodeWithText("Magic Gen1A Load (cload)").performScrollTo().performClick()
        ui.onNodeWithText("Tap to pick saved dump:").assertIsDisplayed()
        ui.onNodeWithText("hf mf cload -f hf-mf-04A1B2C3-dump.bin").assertIsDisplayed()
        ui.runOnIdle {
            @Suppress("DEPRECATION")
            org.robolectric.shadows.ShadowDialog.getLatestDialog().onBackPressed()
        }
        ui.waitForIdle()

        // Switch to LF / T55xx and verify destructive write confirmation with placement guidance
        tap("LF / T55xx")
        ui.onNodeWithText("T55xx Wipe / Reset").performScrollTo().performClick()
        ui.onNodeWithText("Confirm T55xx Wipe / Reset?").assertIsDisplayed()
        ui.onNodeWithText("Card & Antenna Placement").assertIsDisplayed()
        tap("Cancel")

        // Verify Hardware flasher card & RDV4 hardware-aware filtering (hides Proxmark5 BWM until toggled)
        ui.onNodeWithText("Hardware").performScrollTo().performClick()
        ui.onNodeWithText("Firmware Flasher").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Filtered for RDV4").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Proxmark5 BWM Status").assertDoesNotExist()
        ui.onNodeWithText("Show all (+1)").performScrollTo().performClick()
        ui.onNodeWithText("Proxmark5 BWM Status").performScrollTo().assertIsDisplayed()

        // Verify Vault tab
        ui.onNodeWithText("Vault").performScrollTo().performClick()
        ui.onNodeWithText("~/.proxmark3/", substring = true).performScrollTo().assertIsDisplayed()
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
        tap("Connect device")
        ui.onNodeWithText("BLE only").assertDoesNotExist()
        tap("PM3_RDV4.0")
        ui.onNodeWithText("Connected").assertDoesNotExist()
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
        tap("Terminal")
        tap("Show")
        tap("Version")
        assertEquals(0, socket.outputStreamSink.available())
        tap("Run hw version")
        ui.waitUntil(5000) { socket.outputStreamSink.available() == 10 }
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
        tap("Device")
        ui.onNodeWithText("Disconnected").assertIsDisplayed()
        tap("Try demo")
        tap("History")
        ui.onNodeWithText("No reports yet").assertIsDisplayed()
        tap("Device")
        tap("Exit demo")
        tap("History")
        ui.onNodeWithText("Firmware details").assertIsDisplayed()
    }

    @Test fun connectPickerOpensWithoutBluetoothPermissionSoUsbAndTcpStayAccessible() {
        // Without BLUETOOTH_CONNECT granted on API 35, tapping Connect device MUST still open
        // the multi-transport picker so USB OTG and Wi-Fi TCP users are never blocked.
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

    @Test fun tagWalletLiveTuneAndWaveformPlotWorkEndToEndInDemoMode() {
        tap("Try demo")
        // 1. Scan tag in Guided, save it to Wallet, clear active tag, then reload from Wallet
        tap("Auto Scan")
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("MIFARE Classic 1K").fetchSemanticsNodes().isNotEmpty()
        }
        tap("Save to Wallet")
        ui.onNodeWithText("Save to Tag Wallet").assertIsDisplayed()
        tap("Save")
        ui.onNodeWithText("Saved Tag Wallet (1)").performScrollTo().assertIsDisplayed()

        // Clear active card and reload directly from Saved Tag Wallet
        ui.onNodeWithText("Clear").performScrollTo().performClick()
        ui.onNodeWithText("MIFARE Classic 1K (04A1B2C3)").performScrollTo().performClick()
        ui.onNodeWithText("Crack Keys & Dump Card").performScrollTo().assertIsDisplayed()

        // 2. Terminal: test Wrap/Wide toggle, Live RF Tune Meter (`lf tune`), and Waveform Plot (`lf read`)
        tap("Terminal")
        ui.onNodeWithText("Wrap").assertIsDisplayed().performClick()
        ui.onNodeWithText("Wide").assertIsDisplayed().performClick()
        ui.onNodeWithText("Wrap").assertIsDisplayed()

        ui.onNodeWithText("lf tune").performScrollTo().performClick()
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("LF Live Antenna Meter").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("24.58 V").assertIsDisplayed()

        ui.onNodeWithText("lf read").performScrollTo().performClick()
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("LF Waveform Plot (GraphBuffer)").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("4096 samples", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Cursor A").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Demod").performScrollTo().assertIsDisplayed()
    }

    @Test fun flagshipUiCoversTraceTimelineWalletInHistoryAndKeyDictionaries() {
        tap("Try demo")
        // 1. Terminal: `trace list -t 14a` opens Visual RF Trace Timeline; Macros & Save log work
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

        // 2. History tab exposes Saved Wallet switcher directly
        tap("History")
        ui.onNodeWithText("Saved Wallet (0)").assertIsDisplayed().performClick()
        ui.onNodeWithText("No saved cards yet").assertIsDisplayed()

        // 3. Vault exposes Key Dictionaries manager tab
        tap("Tools")
        ui.onNodeWithText("Vault").performScrollTo().performClick()
        ui.onNodeWithText("Key Dictionaries").assertIsDisplayed().performClick()
        ui.onNodeWithText("New .dic").assertIsDisplayed()
    }

    @Test fun fieldModeCockpitAndSimpleThemesWorkEndToEnd() {
        // 1. Open Settings and switch through simple themes (OLED Black, Daylight)
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("OLED Black").performScrollTo().performClick()
        val model = ViewModelProvider(ui.activity)[PocketModel::class.java]
        assertEquals(ThemeStyle.OLED, model.themeStyle)
        assertTrue(resolveEffectiveDark(Theme.Light, ThemeStyle.OLED, systemDark = false))

        ui.onNodeWithText("Daylight").performScrollTo().performClick()
        assertEquals(ThemeStyle.DAYLIGHT, model.themeStyle)
        assertFalse(resolveEffectiveDark(Theme.Dark, ThemeStyle.DAYLIGHT, systemDark = true))

        ui.onNodeWithText("Phosphor").performScrollTo().performClick()
        assertEquals(ThemeStyle.PHOSPHOR, model.themeStyle)
        ui.runOnIdle {
            @Suppress("DEPRECATION")
            org.robolectric.shadows.ShadowDialog.getLatestDialog().onBackPressed()
        }
        ui.waitForIdle()

        // 2. Enter Field Mode from top bar pill
        tap("Field")
        assertTrue(model.fieldMode)
        ui.onNodeWithText("Field Cockpit").assertIsDisplayed()
        ui.onNodeWithText("SCAN AUTO").assertIsDisplayed()
        ui.onNodeWithText("Full UI").assertIsDisplayed()

        // 3. Start demo right from Field Mode, tap SCAN AUTO, verify focus card & Next Actions
        tap("Try demo mode")
        ui.onNodeWithText("Ready for Field Scan").assertIsDisplayed()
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

        tap("Full UI")
        assertFalse(model.fieldMode)
        ui.onNodeWithText("Demo mode").assertIsDisplayed()
    }
}
