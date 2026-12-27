package dev.proxmark.pocket

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class Page(val title: String, val icon: Int) {
    DEVICE("Device", R.drawable.ic_developer_board),
    COMMANDS("Commands", R.drawable.ic_commands),
    HISTORY("History", R.drawable.ic_history),
    GUIDE("Guide", R.drawable.ic_help_outline)
}

enum class Theme { System, Light, Dark }
data class Failure(val title: String, val message: String)
enum class Picker { NONE, PERMISSION, OFF, UNAVAILABLE, PAIRED }

class PocketModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("pocket", Context.MODE_PRIVATE)
    private val history = History(prefs)
    private val radio = Radio(app)
    private var task: Job? = null

    var theme by mutableStateOf(Theme.entries.find { it.name == prefs.getString("theme", null) } ?: Theme.System)
        private set
    var page by mutableStateOf(Page.DEVICE)
        private set
    var test by mutableStateOf<TestKind?>(null)
        private set
    var result by mutableStateOf<Report?>(null)
        private set
    var picker by mutableStateOf(Picker.NONE)
        private set
    var paired by mutableStateOf(emptyList<Peer>())
        private set
    var peer by mutableStateOf<Peer?>(null)
        private set
    var connecting by mutableStateOf(false)
        private set
    var progress by mutableStateOf<String?>(null)
        private set
    var latency by mutableStateOf<Int?>(null)
        private set
    var demo by mutableStateOf(false)
        private set
    var error by mutableStateOf<Failure?>(null)
        private set
    var reports by mutableStateOf(history.load())
        private set
    private var examples by mutableStateOf(emptyList<Report>())
    val visibleHistory get() = if (demo) examples else reports
    val connected get() = demo || (peer != null && !connecting)
    val deviceName get() = peer?.name ?: if (demo) "PM3_RDV4.0" else "Proxmark3"
    val busy get() = progress != null || connecting
    val detail get() = result != null || test != null
    var command by mutableStateOf(TestKind.LINK)
        private set
    var pingCount by mutableStateOf(1)
        private set
    var output by mutableStateOf("")
        private set

    fun choose(kind: TestKind) {
        if (!busy) command = kind
    }

    fun setRepetitions(count: Int) {
        if (!busy && count in listOf(1, 5, 10)) pingCount = count
    }

    fun clearOutput() { if (!busy) output = "" }

    // Plain, bounded session output. No typed command or raw transport input.
    private fun log(line: String) {
        if (page != Page.COMMANDS) return
        output = (if (output.isEmpty()) line else "$output\n$line").takeLast(8192)
    }

    fun appearance(value: Theme) {
        theme = value
        prefs.edit().putString("theme", value.name).apply()
    }

    fun navigate(destination: Page) {
        if (progress != null) return
        page = destination
        test = null
        result = null
        picker = Picker.NONE
    }

    fun select(kind: TestKind) {
        test = kind
        result = null
    }

    fun view(report: Report) { result = report }

    fun clearHistory() {
        if (demo) examples = emptyList() else {
            history.save(emptyList())
            reports = emptyList()
        }
    }

    fun permitted(): Boolean = Build.VERSION.SDK_INT < 31 ||
        getApplication<Application>().checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    fun showDevices() {
        if (connected || busy) return
        paired = emptyList()
        picker = try {
            when {
                !radio.available() -> Picker.UNAVAILABLE
                !permitted() -> Picker.PERMISSION
                !radio.enabled() -> Picker.OFF
                else -> {
                    paired = radio.paired()
                    Picker.PAIRED
                }
            }
        } catch (_: SecurityException) { Picker.PERMISSION }
    }

    fun dismissError() { error = null }

    fun dismissPicker() { picker = Picker.NONE }

    fun refresh() {
        if (picker != Picker.NONE) showDevices()
        if (peer != null) {
            val enabled = try { permitted() && radio.enabled() } catch (_: SecurityException) { false }
            if (!enabled) lostConnection()
        }
    }

    fun connect(device: Peer) {
        if (busy || connected) return
        dismissPicker()
        clearOutput()
        peer = device
        connecting = true
        perform {
            latency = radio.connect(device)
            connecting = false
        }
    }

    fun startDemo() {
        if (busy || connected) return
        dismissPicker()
        clearOutput()
        demo = true
        latency = 32
    }

    fun disconnect() {
        task?.cancel()
        radio.close()
        connecting = false
        progress = null
        peer = null
        latency = null
        if (test != null) result = null
        if (demo) {
            demo = false
            examples = emptyList()
            output = ""
            navigate(Page.DEVICE)
        }
    }

    fun cancel() {
        if (progress == null || !demo) {
            if (progress != null) log("Cancelled. Connection closed.")
            disconnect()
        } else {
            task?.cancel()
            progress = null
            log("Cancelled.")
        }
    }

    fun lostConnection() {
        if (peer == null) return
        log("Bluetooth disconnected.")
        fail("The Bluetooth connection closed. Check the adapter power and reconnect.")
    }

    private fun fail(message: String) {
        // Read this first. Disconnecting resets it.
        val title = if (connecting) "Couldn’t connect" else "Connection ended"
        disconnect()
        error = Failure(title, message)
    }

    fun runCheck() {
        val console = page == Page.COMMANDS
        val kind = if (console) command else test ?: return
        if (!connected || busy) return
        val count = if (console) pingCount else 5
        val prefix = if (demo) "DEMO" else deviceName
        log("[$prefix]  ${kind.command}")
        progress = "Reading device…"
        result = null
        perform {
            val report = when (kind) {
                TestKind.LINK -> {
                    val demoTimes = listOf(29, 34, 26, 38, 33)
                    val times = List(count) { index ->
                        progress = "Ping ${index + 1} of $count"
                        if (index != 0) delay(220)
                        val elapsed = if (demo) demoTimes[index % demoTimes.size] else radio.ping()
                        log("Reply ${index + 1}/$count   $elapsed ms")
                        elapsed
                    }
                    latency = times.average().roundToInt()
                    Report.link(deviceName, times, demo)
                }
                TestKind.FIRMWARE -> if (demo) {
                    delay(500)
                    Report.firmware(deviceName, "Proxmark3 RDV4\nOS 4.9237 (sample)", 0x270B0A40, 327680, 524288, true)
                } else {
                    val data = radio.firmware()
                    Report.firmware(deviceName, data.version, data.chipId, data.usedBytes, data.totalBytes, false)
                }
                TestKind.ANTENNA -> {
                    progress = "Measuring antennas…"
                    if (demo) {
                        delay(850)
                        val samples = List(256) { (2 + 46 * exp(-((it - 94) / 13.0).pow(2))).toInt() }
                        Report.antenna(deviceName, 24100, 21970, 18420, 24580, 94, samples, true)
                    } else Report.antenna(deviceName, radio.antenna())
                }
            }
            if (console) {
                if (kind != TestKind.LINK) report.lines.forEach { (label, value) -> log("$label  $value") }
                log("✓ ${report.summary}\n")
            } else result = report
            progress = null
            if (demo) examples = (listOf(report) + examples).take(History.LIMIT)
            else {
                reports = (listOf(report) + reports).take(History.LIMIT)
                history.save(reports)
            }
        }
    }

    private fun perform(action: suspend () -> Unit) {
        task = viewModelScope.launch {
            try {
                action()
            } catch (e: IOException) {
                log("Failed • ${e.message ?: "No reply"}")
                fail(e.message?.takeIf { it.isNotBlank() } ?: "The reader stopped responding. Reconnect and try again.")
            } catch (_: SecurityException) {
                log("Nearby devices permission required.")
                fail("Allow Nearby devices in Android settings to use Bluetooth.")
            }
        }
    }

    override fun onCleared() {
        task?.cancel()
        radio.close()
    }
}
