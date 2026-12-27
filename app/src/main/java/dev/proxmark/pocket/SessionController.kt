package dev.proxmark.pocket

import android.content.Context
import android.hardware.usb.UsbDevice
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.nativebridge.Pm3SessionManager
import dev.proxmark.pocket.terminal.TerminalLine
import dev.proxmark.pocket.terminal.TerminalLineBuffer
import dev.proxmark.pocket.tools.DeviceCapabilities
import dev.proxmark.pocket.tools.TagWorkflowEngine
import dev.proxmark.pocket.tools.WorkflowContext
import dev.proxmark.pocket.transport.BleDeviceInfo
import dev.proxmark.pocket.transport.BleScanner
import dev.proxmark.pocket.transport.HardwareLink
import dev.proxmark.pocket.transport.TransportKind
import dev.proxmark.pocket.transport.UsbReaderDevice
import dev.proxmark.pocket.transport.UsbSerialFinder
import java.io.File
import java.io.IOException
import kotlin.math.max
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Process-scoped session & command execution controller owned by [PocketApplication].
 *
 * Keeps active Proxmark hardware links (USB OTG, Bluetooth Classic, BLE, Wi-Fi TCP),
 * long-running RF/flash coroutines (`hf mf hardnested`, `hf 14a sniff`, `pm3_flash`),
 * and the live ANSI [TerminalLineBuffer] alive across `MainActivity` recreation and
 * `ViewModel.onCleared()`, so returning to the app reattaches to live streaming output
 * without interrupting the reader.
 */
class SessionController(
    private val appContext: Context,
    internal val session: Pm3SessionManager = Pm3SessionManager(appContext)
) {
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal val radio = Radio(appContext)
    internal val lineBuffer = TerminalLineBuffer()

    private var task: Job? = null
    private var disconnectJob: Job? = null
    private var execGeneration: Long = 0L
    internal var legacyRadioConnected = false

    // UI/ViewModel hooks (safely nullable so background runs continue even with no attached Activity)
    @Volatile var onResourcesChanged: (() -> Unit)? = null
    @Volatile var onLastConnectionSaved: ((TransportKind, String, String, Int) -> Unit)? = null
    @Volatile var onRequestUsbPermission: ((UsbDevice) -> Unit)? = null
    @Volatile var onDemoExited: (() -> Unit)? = null

    // Connection & hardware state
    var peer by mutableStateOf<Peer?>(null)
    var activeUsbDevice by mutableStateOf<UsbDevice?>(null)
    var activeDeviceLabel by mutableStateOf<String?>(null)
    var transport by mutableStateOf(TransportKind.OFFLINE)
    var isPm5 by mutableStateOf(false)
    var clientVersion by mutableStateOf("Iceman")
    var resourcesReady by mutableStateOf(false)
    var extractingResources by mutableStateOf(false)
    var extractedFileCount by mutableStateOf(0)
    var flashing by mutableStateOf(false)
    var connecting by mutableStateOf(false)
    var progress by mutableStateOf<String?>(null)
    var latency by mutableStateOf<Int?>(null)
    var demo by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)

    val hardwareConnected get() = activeDeviceLabel != null && !connecting && !demo
    val connected get() = demo || hardwareConnected
    val deviceName get() = activeDeviceLabel ?: peer?.name ?: if (demo) "PM3_RDV4.0" else "Proxmark"
    val busy get() = progress != null || connecting
    val promptTag: String
        get() = when {
            demo -> "demo"
            hardwareConnected -> when (transport) {
                TransportKind.BLUETOOTH_CLASSIC -> "bt"
                TransportKind.USB_OTG -> "usb"
                TransportKind.BLE -> "ble"
                TransportKind.WIFI_TCP -> "tcp"
                else -> "pm3"
            }
            else -> "offline"
        }

    // Live terminal, waveform, tune, trace & guided workflow state
    var output by mutableStateOf("")
    var terminalLines by mutableStateOf<List<TerminalLine>>(emptyList())
    var vocabulary by mutableStateOf<List<String>>(emptyList())
    var activeCommandLabel by mutableStateOf<String?>(null)
    var cancelRequested by mutableStateOf(false)
    var liveTune by mutableStateOf<LiveTuneState?>(null)
    var waveformSamples by mutableStateOf(IntArray(0))
    var waveformDemodBits by mutableStateOf(ByteArray(0))
    var showWaveformPlot by mutableStateOf(false)
    var traceFrames by mutableStateOf<List<TraceFrame>>(emptyList())
    var showTraceTimeline by mutableStateOf(false)
    var workflow by mutableStateOf(WorkflowContext())
    var guidedLiveOutput by mutableStateOf("")
    var telemetry by mutableStateOf(ProxmarkHardwareTelemetry())

    init {
        Pm3ForegroundService.onStopRequested = {
            scope.launch { cancel() }
        }
        scope.launch {
            try {
                session.ensureReady { count ->
                    scope.launch {
                        extractingResources = true
                        extractedFileCount = count
                    }
                }
                extractingResources = false
                if (!session.isConnected() && !session.isDemoActive) {
                    session.openOffline()
                }
                clientVersion = session.clientVersion()
                vocabulary = session.vocabulary(onlyAvailable = false)
                onResourcesChanged?.invoke()
                resourcesReady = true
            } catch (t: Throwable) {
                extractingResources = false
                clientVersion = "Unavailable"
                resourcesReady = false
                appendOutput("\u001B[31m[!] Engine initialization failed: ${t.message ?: t::class.java.simpleName}\u001B[0m\n")
            }
        }
    }

    fun appendOutput(chunk: String) {
        if (chunk.isEmpty()) return
        lineBuffer.append(chunk)
        terminalLines = lineBuffer.snapshot()
        val combined = output + chunk
        output = if (combined.length > TERMINAL_MAX_CHARS) {
            combined.takeLast(TERMINAL_MAX_CHARS)
        } else {
            combined
        }
    }

    fun clearOutput() {
        if (!busy) {
            lineBuffer.clear()
            terminalLines = emptyList()
            output = ""
        }
    }

    fun clearWorkflowTag() {
        if (!busy) execGeneration++
        workflow = workflow.copy(
            detectedTag = null,
            lastDumpFile = null,
            lastKeyFile = null,
            lastTraceProtocol = null,
            hasRawLfSamples = false
        )
        guidedLiveOutput = ""
    }

    fun plainOutputText(): String = lineBuffer.plainText()

    private fun syncConnectedCapabilities(fromNative: Boolean = session.hasNativeEngine) {
        val nativeFlash = fromNative && session.hasFlash()
        val nativeSmart = fromNative && session.hasSmartcard()
        workflow = workflow.copy(
            capabilities = workflow.capabilities.copy(
                isPm5 = isPm5,
                hasRdv4Flash = nativeFlash || workflow.capabilities.hasRdv4Flash,
                hasRdv4Smartcard = nativeSmart || workflow.capabilities.hasRdv4Smartcard,
                checkedRdv4Addons = fromNative || workflow.capabilities.checkedRdv4Addons,
                detected = true
            )
        )
        telemetry = telemetry.copy(
            boardLabel = when {
                isPm5 -> "Proxmark5"
                nativeFlash || nativeSmart -> "Proxmark3 RDV4"
                else -> telemetry.boardLabel
            },
            hasFlash = nativeFlash || telemetry.hasFlash,
            hasSmartcard = nativeSmart || telemetry.hasSmartcard,
            hasBtAddon = transport == TransportKind.BLUETOOTH_CLASSIC || telemetry.hasBtAddon,
            isPm5 = isPm5
        )
    }

    fun syncForegroundService() {
        if (hardwareConnected || flashing || (activeCommandLabel != null && !demo)) {
            val title = if (flashing) "Flashing Proxmark firmware"
            else "$deviceName (${transport.shortLabel})"
            val detail = activeCommandLabel?.let { "Running: $it" }
                ?: progress
                ?: "Connected — tap to open"
            val preferConnectedDevice = transport in setOf(
                TransportKind.USB_OTG,
                TransportKind.BLUETOOTH_CLASSIC,
                TransportKind.BLE
            )
            Pm3ForegroundService.update(
                context = appContext,
                title = title,
                detail = detail,
                busy = activeCommandLabel != null || flashing,
                preferConnectedDevice = preferConnectedDevice
            )
        } else {
            Pm3ForegroundService.stop(appContext)
        }
    }

    internal suspend fun awaitPendingDisconnect() {
        disconnectJob?.join()
        disconnectJob = null
    }

    fun connectClassic(device: Peer, onLog: (String) -> Unit = {}) {
        if (busy || connected) return
        clearOutput()
        peer = device
        activeDeviceLabel = device.name
        transport = TransportKind.BLUETOOTH_CLASSIC
        connecting = true
        launchAction(onLog) {
            awaitPendingDisconnect()
            if (session.hasNativeEngine) {
                val link = radio.openClassicLink(device)
                val start = System.nanoTime()
                session.openHardwareLink(
                    link = link,
                    onDisconnected = { scope.launch { lostConnection(onLog) } },
                    onChunk = { chunk -> scope.launch { appendOutput(chunk) } }
                )
                latency = ((System.nanoTime() - start + 999_999) / 1_000_000).toInt().coerceAtLeast(1)
                isPm5 = session.isPm5()
                clientVersion = session.clientVersion()
                vocabulary = session.vocabulary(onlyAvailable = false)
                legacyRadioConnected = false
                syncConnectedCapabilities(fromNative = true)
            } else {
                latency = radio.connect(device)
                legacyRadioConnected = true
                syncConnectedCapabilities(fromNative = false)
            }
            onLastConnectionSaved?.invoke(TransportKind.BLUETOOTH_CLASSIC, device.name, device.address, 18888)
            connecting = false
            syncForegroundService()
        }
    }

    fun connectUsb(reader: UsbReaderDevice, onLog: (String) -> Unit = {}) {
        if (busy || connected) return
        clearOutput()
        activeUsbDevice = reader.device
        activeDeviceLabel = reader.name
        transport = TransportKind.USB_OTG
        connecting = true
        launchAction(onLog) {
            awaitPendingDisconnect()
            val link = withContext(Dispatchers.IO) {
                UsbSerialFinder.open(appContext, reader.device)
            }
            val start = System.nanoTime()
            if (session.hasNativeEngine) {
                session.openHardwareLink(
                    link = link,
                    onDisconnected = { scope.launch { lostConnection(onLog) } },
                    onChunk = { chunk -> scope.launch { appendOutput(chunk) } }
                )
                latency = ((System.nanoTime() - start + 999_999) / 1_000_000).toInt().coerceAtLeast(1)
                isPm5 = session.isPm5()
                clientVersion = session.clientVersion()
                vocabulary = session.vocabulary(onlyAvailable = false)
                syncConnectedCapabilities(fromNative = true)
            } else {
                link.close()
                throw IOException("USB OTG requires the native Proxmark3 engine.")
            }
            connecting = false
            syncForegroundService()
        }
    }

    fun connectBle(device: BleDeviceInfo, onLog: (String) -> Unit = {}) {
        if (busy || connected) return
        clearOutput()
        activeDeviceLabel = device.name
        transport = TransportKind.BLE
        connecting = true
        launchAction(onLog) {
            awaitPendingDisconnect()
            val link = withContext(Dispatchers.IO) {
                BleScanner.connect(appContext, device.address, device.name)
            }
            val start = System.nanoTime()
            if (session.hasNativeEngine) {
                session.openHardwareLink(
                    link = link,
                    onDisconnected = { scope.launch { lostConnection(onLog) } },
                    onChunk = { chunk -> scope.launch { appendOutput(chunk) } }
                )
                latency = ((System.nanoTime() - start + 999_999) / 1_000_000).toInt().coerceAtLeast(1)
                isPm5 = session.isPm5()
                clientVersion = session.clientVersion()
                vocabulary = session.vocabulary(onlyAvailable = false)
                syncConnectedCapabilities(fromNative = true)
            } else {
                link.close()
                throw IOException("BLE requires the native Proxmark3 engine.")
            }
            onLastConnectionSaved?.invoke(TransportKind.BLE, device.name, device.address, 18888)
            connecting = false
            syncForegroundService()
        }
    }

    fun connectTcp(host: String, portNum: Int, onLog: (String) -> Unit = {}) {
        if (busy || connected) return
        clearOutput()
        activeDeviceLabel = "$host:$portNum"
        transport = TransportKind.WIFI_TCP
        connecting = true
        launchAction(onLog) {
            awaitPendingDisconnect()
            val start = System.nanoTime()
            if (session.hasNativeEngine) {
                session.openTcp(host, portNum) { chunk ->
                    scope.launch { appendOutput(chunk) }
                }
                latency = ((System.nanoTime() - start + 999_999) / 1_000_000).toInt().coerceAtLeast(1)
                isPm5 = session.isPm5()
                clientVersion = session.clientVersion()
                vocabulary = session.vocabulary(onlyAvailable = false)
                syncConnectedCapabilities(fromNative = true)
            } else {
                throw IOException("Wi-Fi TCP requires the native Proxmark3 engine.")
            }
            onLastConnectionSaved?.invoke(TransportKind.WIFI_TCP, "$host:$portNum", host, portNum)
            connecting = false
            syncForegroundService()
        }
    }

    fun startDemo() {
        if (busy || connected) return
        clearOutput()
        demo = true
        transport = TransportKind.DEMO
        latency = 32
        workflow = WorkflowContext(
            capabilities = DeviceCapabilities(
                isPm5 = false,
                hasRdv4Flash = true,
                hasRdv4Smartcard = true,
                checkedRdv4Addons = true,
                detected = true
            )
        )
        guidedLiveOutput = ""
        scope.launch {
            awaitPendingDisconnect()
            session.openDemo { chunk -> scope.launch { appendOutput(chunk) } }
            clientVersion = session.clientVersion()
            vocabulary = session.vocabulary(onlyAvailable = false)
        }
    }

    fun disconnect() {
        task?.cancel()
        execGeneration++
        session.abortBridgeNonBlocking()
        radio.close()
        legacyRadioConnected = false
        connecting = false
        flashing = false
        progress = null
        activeCommandLabel = null
        cancelRequested = false
        peer = null
        activeUsbDevice = null
        activeDeviceLabel = null
        isPm5 = false
        latency = null
        transport = TransportKind.OFFLINE
        workflow = WorkflowContext()
        telemetry = ProxmarkHardwareTelemetry()
        guidedLiveOutput = ""
        liveTune = liveTune?.copy(active = false)
        val wasDemo = demo
        if (wasDemo) {
            demo = false
            lineBuffer.clear()
            terminalLines = emptyList()
            output = ""
            liveTune = null
            waveformSamples = IntArray(0)
            waveformDemodBits = ByteArray(0)
            showWaveformPlot = false
            traceFrames = emptyList()
            showTraceTimeline = false
            onDemoExited?.invoke()
        }
        syncForegroundService()
        val prevDisconnect = disconnectJob
        disconnectJob = scope.launch {
            prevDisconnect?.join()
            runCatching {
                session.closeAsync()
                if (!connected && !connecting) {
                    session.openOffline()
                    clientVersion = session.clientVersion()
                    vocabulary = session.vocabulary(onlyAvailable = false)
                }
            }
        }
    }

    fun cancel(onLog: (String) -> Unit = {}) {
        if (activeCommandLabel != null && !connecting && !cancelRequested) {
            cancelRequested = true
            session.cancel()
            appendOutput("\n\u001B[33m[^C] Stop requested…\u001B[0m\n")
            if (demo) {
                task?.cancel()
                progress = null
                activeCommandLabel = null
                cancelRequested = false
                liveTune = liveTune?.copy(active = false)
                syncForegroundService()
            }
            return
        }
        if (progress == null || !demo) {
            if (progress != null) onLog("Cancelled. Connection closed.")
            disconnect()
        } else {
            task?.cancel()
            progress = null
            activeCommandLabel = null
            cancelRequested = false
            liveTune = liveTune?.copy(active = false)
            onLog("Cancelled.")
        }
    }

    fun lostConnection(onLog: (String) -> Unit = {}) {
        if (!hardwareConnected && !connecting) return
        onLog("Connection closed.")
        disconnect()
        error = "The reader connection closed. Check power, cable or wireless range and reconnect."
    }

    fun refreshWaveform(autoShow: Boolean = true) {
        scope.launch {
            val samples = runCatching { session.graphBuffer() }.getOrDefault(IntArray(0))
            val demod = runCatching { session.demodBuffer() }.getOrDefault(ByteArray(0))
            waveformSamples = samples
            waveformDemodBits = demod
            if (autoShow && samples.isNotEmpty()) {
                showWaveformPlot = true
            }
        }
    }

    private fun ingestTuneChunk(chunk: String) {
        val readings = TuneStreamParser.extractReadings(chunk)
        if (readings.isEmpty()) return
        val current = liveTune ?: LiveTuneState(active = true)
        var peak = current.peakMv
        var latest = current.latestMv
        val history = current.historyMv.toMutableList()
        for (r in readings) {
            latest = r.mv
            peak = max(peak, max(r.mv, r.maxMv))
            history.add(r.mv)
        }
        val trimmed = if (history.size > 120) history.takeLast(120) else history
        liveTune = current.copy(latestMv = latest, peakMv = peak, historyMv = trimmed)
    }

    fun executeCommand(cmd: String) {
        val lowerCmd = cmd.lowercase()
        val gen = ++execGeneration
        val header = "\u001B[1;36m[$promptTag] pm3 -->\u001B[0m $cmd\n"
        appendOutput(header)
        guidedLiveOutput = header

        val isTuneCmd = lowerCmd.startsWith("lf tune") || lowerCmd.startsWith("hf tune") || lowerCmd.startsWith("hw tune")
        if (isTuneCmd) {
            val band = when {
                lowerCmd.startsWith("hf tune") -> "HF"
                lowerCmd.startsWith("hw tune") -> "LF / HF"
                else -> "LF"
            }
            liveTune = LiveTuneState(active = true, band = band)
        }

        progress = "Running $cmd…"
        activeCommandLabel = cmd
        cancelRequested = false
        syncForegroundService()
        task = scope.launch {
            try {
                awaitPendingDisconnect()
                val res = session.execute(cmd) { chunk ->
                    scope.launch {
                        if (execGeneration != gen) return@launch
                        appendOutput(chunk)
                        if (isTuneCmd) ingestTuneChunk(chunk)
                        val nextGuided = guidedLiveOutput + chunk
                        guidedLiveOutput = if (nextGuided.length > 16_384) nextGuided.takeLast(16_384) else nextGuided
                    }
                }
                if (execGeneration == gen) {
                    if (!res.ok && res.error != null) {
                        val errLine = "\u001B[31m[!] ${res.error}\u001B[0m\n"
                        appendOutput(errLine)
                        guidedLiveOutput += errLine
                    }
                    if (output.isNotEmpty() && !output.endsWith("\n")) {
                        appendOutput("\n")
                    }
                    if (isTuneCmd) {
                        liveTune = liveTune?.copy(active = false)
                    }
                    telemetry = HardwareTelemetryParser.ingest(telemetry, res.output)
                    workflow = TagWorkflowEngine.ingest(workflow, cmd, res.output)
                        .let { updated ->
                            updated.copy(
                                capabilities = updated.capabilities.copy(
                                    isPm5 = isPm5 || updated.capabilities.isPm5,
                                    hasRdv4Flash = session.hasFlash() || updated.capabilities.hasRdv4Flash,
                                    hasRdv4Smartcard = session.hasSmartcard() || updated.capabilities.hasRdv4Smartcard
                                )
                            )
                        }
                    if (lowerCmd.startsWith("trace list") || lowerCmd.contains(" list -t")) {
                        val parsedTrace = TraceTimelineParser.parse(res.output)
                        if (parsedTrace.isNotEmpty()) {
                            traceFrames = parsedTrace
                            showTraceTimeline = true
                        }
                    }
                    if (lowerCmd.startsWith("lf read") || lowerCmd.startsWith("data load") ||
                        lowerCmd.startsWith("lf ") || lowerCmd.startsWith("data ")
                    ) {
                        val samples = runCatching { session.graphBuffer() }.getOrDefault(IntArray(0))
                        val demod = runCatching { session.demodBuffer() }.getOrDefault(ByteArray(0))
                        if (samples.isNotEmpty()) {
                            waveformSamples = samples
                            waveformDemodBits = demod
                            if (lowerCmd.startsWith("lf read") || lowerCmd.startsWith("data load")) {
                                showWaveformPlot = true
                            }
                        } else if (demod.isNotEmpty()) {
                            waveformDemodBits = demod
                        }
                    }
                    onResourcesChanged?.invoke()
                }
            } catch (e: IOException) {
                if (execGeneration == gen) {
                    val errLine = "\u001B[31m[!] ${e.message ?: "Command failed"}\u001B[0m\n"
                    appendOutput(errLine)
                    guidedLiveOutput += errLine
                }
            } finally {
                if (isTuneCmd) {
                    liveTune = liveTune?.copy(active = false)
                }
                progress = null
                activeCommandLabel = null
                cancelRequested = false
                syncForegroundService()
            }
        }
    }

    /**
     * Opens the initial OS USB device on attempt 0, and after `CMD_START_FLASH` resets the
     * Proxmark into bootloader mode, polls for the re-enumerated USB bootloader device.
     * If Android assigns a new `deviceId` without pre-granted permission, triggers
     * [onRequestUsbPermission] once per deviceId so the user can approve it mid-flash.
     */
    internal fun openBootloaderUsbLink(
        initialDevice: UsbDevice,
        attempt: Int,
        requestedDeviceIds: MutableSet<Int>
    ): HardwareLink? {
        if (attempt == 0 && UsbSerialFinder.hasPermission(appContext, initialDevice)) {
            return runCatching { UsbSerialFinder.open(appContext, initialDevice) }.getOrNull()
        }
        val deadline = System.currentTimeMillis() + 15_000L
        while (System.currentTimeMillis() < deadline && flashing) {
            val devices = UsbSerialFinder.connectedDevices(appContext)
            val permitted = devices.firstOrNull { UsbSerialFinder.hasPermission(appContext, it.device) }
            if (permitted != null) {
                val opened = runCatching { UsbSerialFinder.open(appContext, permitted.device) }.getOrNull()
                if (opened != null) return opened
            } else {
                val unpermitted = devices.firstOrNull { it.isKnownProxmark } ?: devices.firstOrNull()
                if (unpermitted != null && requestedDeviceIds.add(unpermitted.device.deviceId)) {
                    scope.launch {
                        appendOutput("\u001B[33m[flash] Bootloader USB detected (${unpermitted.vidPid}) — approve USB permission prompt to continue…\u001B[0m\n")
                        onRequestUsbPermission?.invoke(unpermitted.device)
                    }
                }
            }
            runCatching { Thread.sleep(200L) }
        }
        return null
    }

    fun flashFirmware(
        imagePaths: List<String>,
        unlockBootloader: Boolean,
        force: Boolean,
        tcpHost: String,
        tcpPort: Int
    ) {
        if (busy || imagePaths.isEmpty()) return
        val names = imagePaths.joinToString(", ") { File(it).name }
        appendOutput("\u001B[1;33m[flash]\u001B[0m Flashing $names…\n")
        progress = "Flashing firmware…"
        activeCommandLabel = "pm3_flash"
        cancelRequested = false
        flashing = true
        syncForegroundService()
        val requestedIds = mutableSetOf<Int>()
        task = scope.launch {
            try {
                awaitPendingDisconnect()
                val res = when {
                    demo -> session.flashOverTcp("demo", 18888, imagePaths, unlockBootloader, force) { c ->
                        scope.launch { appendOutput(c) }
                    }
                    activeUsbDevice != null -> {
                        val dev = activeUsbDevice!!
                        session.closeAsync()
                        session.flashOverUsb(
                            linkProvider = { attempt -> openBootloaderUsbLink(dev, attempt, requestedIds) },
                            imagePaths = imagePaths,
                            unlockBootloader = unlockBootloader,
                            force = force
                        ) { c ->
                            scope.launch { appendOutput(c) }
                        }
                    }
                    transport == TransportKind.WIFI_TCP -> {
                        session.flashOverTcp(tcpHost, tcpPort, imagePaths, unlockBootloader, force) { c ->
                            scope.launch { appendOutput(c) }
                        }
                    }
                    else -> {
                        throw IOException("Connect via USB OTG or Wi-Fi TCP before flashing firmware.")
                    }
                }
                if (res.ok) {
                    appendOutput("\u001B[32m[+] Firmware flash finished. Reconnect to resume.\u001B[0m\n")
                } else {
                    appendOutput("\u001B[31m[-] ${res.error ?: "Flash failed"}\u001B[0m\n")
                }
                if (!demo) {
                    disconnect()
                }
            } catch (e: IOException) {
                appendOutput("\u001B[31m[-] ${e.message ?: "Flash failed"}\u001B[0m\n")
                error = e.message
            } finally {
                flashing = false
                progress = null
                activeCommandLabel = null
                cancelRequested = false
                syncForegroundService()
            }
        }
    }

    internal fun launchAction(onLog: (String) -> Unit = {}, action: suspend () -> Unit) {
        task = scope.launch {
            try {
                action()
            } catch (e: IOException) {
                onLog("Failed • ${e.message ?: "No reply"}")
                disconnect()
                error = e.message?.takeIf { it.isNotBlank() } ?: "The reader stopped responding. Reconnect and try again."
            } catch (_: SecurityException) {
                onLog("Nearby devices permission required.")
                disconnect()
                error = "Allow Nearby devices in Android settings to use Bluetooth."
            }
        }
    }

    fun sendInput(text: String) {
        if (activeCommandLabel == null) return
        val payload = text.trimEnd('\r', '\n')
        session.sendInput("$payload\n")
        if (payload.isNotEmpty()) {
            appendOutput("\u001B[33m> $payload\u001B[0m\n")
        }
    }

    fun sendEnter() {
        if (activeCommandLabel != null) {
            session.sendInput("\n")
        }
    }

    /** Tears down standalone test controllers (never called on the PocketApplication singleton). */
    fun shutdown() {
        Pm3ForegroundService.onStopRequested = null
        Pm3ForegroundService.stop(appContext)
        task?.cancel()
        disconnectJob?.cancel()
        session.abortBridgeNonBlocking()
        radio.close()
        scope.cancel()
        Thread({ session.close() }, "pm3-cleanup").apply { isDaemon = true; start() }
    }

    companion object {
        private const val TERMINAL_MAX_CHARS = 65_536
    }
}
