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
import androidx.core.view.allViews
import androidx.core.view.drawToBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import java.io.File
import java.io.DataInputStream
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
            // Robolectric supplies an inert WebView. Exercise the native navigation around it.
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

            // Exercise the installed client even though Robolectric never runs Chromium.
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

    @Test fun oneUnreadableEntryDoesNotEraseHistory() {
        val prefs = ui.activity.getSharedPreferences("damaged", Context.MODE_PRIVATE)
        val history = History(prefs)
        val report = Report.link("Reader", listOf(11, 13), false)
        history.save(listOf(report, report, report))
        val stored = org.json.JSONArray(prefs.getString("reports", null))
        stored.getJSONObject(0).put("kind", "RETIRED")
        stored.getJSONObject(1).put("samples", org.json.JSONArray())
        prefs.edit().putString("reports", stored.toString()).commit()
        assertEquals(listOf(report), history.load())
        prefs.edit().putString("reports", "not json").commit()
        assertTrue(history.load().isEmpty())
    }

    @Test fun antennaRatingsFollowTheDesktopClient() {
        assertEquals(listOf(Rating.UNUSABLE, Rating.MARGINAL, Rating.MARGINAL, Rating.OK),
            listOf(1_999, 2_000, 9_999, 10_000).map(Rating::lf))
        assertEquals(listOf(Rating.UNUSABLE, Rating.MARGINAL, Rating.MARGINAL, Rating.OK),
            listOf(2_999, 3_000, 4_999, 5_000).map(Rating::hf))
        fun report(peak: Int, hf: Int) =
            Report.antenna("Reader", 0, 0, hf, peak, 0, List(256) { 0 }, false)
        assertFalse(report(24_580, 18_420).lowVoltage)
        assertTrue(report(0, 18_420).lowVoltage)
        assertTrue(report(0, 18_420).shareText().contains("LF rating  Unusable"))
        ui.runOnIdle {
            ViewModelProvider(ui.activity)[PocketModel::class.java].view(report(0, 18_420))
        }
        ui.onNodeWithText("Voltage is low.", substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Unusable").assertExists()
        screen("antenna-low")
    }

    @SuppressLint("MissingPermission")
    @Test fun failedConnectionIsNotReportedAsEnded() {
        shadowOf(ui.activity.application).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = ui.activity.getSystemService(BluetoothManager::class.java)!!.adapter
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        shadowOf(adapter).setBondedDevices(emptySet())
        ui.runOnIdle {
            ViewModelProvider(ui.activity)[PocketModel::class.java]
                .connect(Peer("PM3_RDV4.0", "00:11:22:33:44:55"))
        }
        ui.waitUntil(5000) { ui.onAllNodesWithText("Couldn’t connect").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Connection ended").assertDoesNotExist()
        tap("Close")
        ui.onNodeWithText("Disconnected").assertIsDisplayed()
    }

    @Test fun commandOutputIsLocalAndClearingItPreservesHistory() {
        tap("Commands")
        ui.onNodeWithText("Waiting for a command…").assertIsDisplayed()
        ui.onNodeWithText("Run hw ping").assertDoesNotExist()
        tap("Try demo")
        tap("5")
        tap("Run hw ping")
        shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.SECONDS)
        ui.onNodeWithText("Reply 5/5", substring = true).assertExists()
        screen("commands")
        tap("Copy")
        val clipboard = ui.activity.getSystemService(android.content.ClipboardManager::class.java)!!
        val copied = clipboard.primaryClip!!.getItemAt(0).text.toString()
        assertTrue(copied.startsWith("[DEMO]  hw ping"))
        assertTrue(copied.contains("Reply 5/5"))
        tap("Clear")
        ui.onNodeWithText("Waiting for a command…").assertIsDisplayed()
        tap("Tune")
        ui.onNodeWithText("Move cards", substring = true).assertIsDisplayed()
        tap("Run hw tune")
        tap("Cancel")
        ui.onNodeWithText("Cancelled.", substring = true).assertExists()
        tap("Version")
        tap("Run hw version")
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        ui.onNodeWithText("Firmware 4.9237", substring = true).assertExists()
        tap("History")
        ui.onNodeWithText("Connection test").assertIsDisplayed()
        ui.onNodeWithText("Antenna test").assertDoesNotExist()
        ui.onNodeWithText("Firmware info").assertIsDisplayed()
        tap("Commands")
        tap("Exit demo")
        tap("Commands")
        ui.onNodeWithText("Waiting for a command…").assertIsDisplayed()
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
        // Robolectric reuses a single in-memory RFCOMM socket per test.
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
        tap("Commands")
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
}
