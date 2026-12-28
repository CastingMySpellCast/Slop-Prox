package dev.proxmark.pocket

import android.content.Context
import android.hardware.usb.UsbDevice
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.proxmark.pocket.firmware.FirmwareBundle
import dev.proxmark.pocket.firmware.FirmwareDiagnosis
import dev.proxmark.pocket.firmware.FirmwarePlanner
import dev.proxmark.pocket.firmware.FirmwarePreferences
import dev.proxmark.pocket.firmware.FirmwareStatus
import dev.proxmark.pocket.firmware.FirmwareTarget
import dev.proxmark.pocket.firmware.FlashBackups
import dev.proxmark.pocket.firmware.FlashJob
import dev.proxmark.pocket.firmware.FlashSource
import dev.proxmark.pocket.firmware.NextStep
import dev.proxmark.pocket.firmware.PlatformAdvisor
import dev.proxmark.pocket.firmware.ReaderTraits
import dev.proxmark.pocket.nativebridge.ClientVariant
import dev.proxmark.pocket.nativebridge.Pm3Capabilities
import dev.proxmark.pocket.nativebridge.Pm3Event
import dev.proxmark.pocket.nativebridge.Pm3FlashRequest
import dev.proxmark.pocket.nativebridge.Pm3Graph
import dev.proxmark.pocket.nativebridge.Pm3Observer
import dev.proxmark.pocket.nativebridge.Pm3OneShot
import dev.proxmark.pocket.nativebridge.Pm3Result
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
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** A picture the client opened, such as an e-passport face or an NDEF image. */
data class Pm3Picture(val file: String, val title: String)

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
    internal val guidedLineBuffer = TerminalLineBuffer(maxLines = GUIDED_MAX_LINES)

    private var task: Job? = null
    private var probeJob: Job? = null
    private var disconnectJob: Job? = null
    private var execGeneration: Long = 0L
    internal var legacyRadioConnected = false

    // Coalesced stream chunk staging so high-throughput commands (`hf mf autopwn`, `trace list`,
    // `lf tune`) batch UI updates cleanly instead of launching hundreds of Main coroutines/sec.
    private val pendingLock = Any()
    private val pendingAll = StringBuilder()
    private val pendingGuided = StringBuilder()
    private val pendingTune = StringBuilder()
    private val pendingHud = StringBuilder()
    private var pendingGuidedGen: Long = -1L
    private val flushScheduled = AtomicBoolean(false)
    private val antennaHaptics = AntennaHaptics(appContext)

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

    // Live terminal, waveform, tune, trace, smartphone-brain & guided workflow state
    var output by mutableStateOf("")
    var terminalLines by mutableStateOf<List<TerminalLine>>(emptyList())
    var vocabulary by mutableStateOf<List<String>>(emptyList())
    var activeCommandLabel by mutableStateOf<String?>(null)
    var cancelRequested by mutableStateOf(false)
    var liveTune by mutableStateOf<LiveTuneState?>(null)
    var hapticRadarEnabled by mutableStateOf(true)
    var autopwnStage by mutableStateOf<dev.proxmark.pocket.tools.AutopwnStageState?>(null)
    var lastDumpIntel by mutableStateOf<dev.proxmark.pocket.tools.DumpIntelReport?>(null)
    var lastAutoHarvestCount by mutableStateOf(0)
    var knownVaultCard by mutableStateOf<dev.proxmark.pocket.tools.KnownVaultCard?>(null)
    var waveformSamples by mutableStateOf(IntArray(0))
    var waveformDemodBits by mutableStateOf(ByteArray(0))
    var showWaveformPlot by mutableStateOf(false)
    var traceFrames by mutableStateOf<List<TraceFrame>>(emptyList())
    var showTraceTimeline by mutableStateOf(false)
    var workflow by mutableStateOf(WorkflowContext())
    var guidedLiveOutput by mutableStateOf("")
    var guidedLines by mutableStateOf<List<TerminalLine>>(emptyList())
    var telemetry by mutableStateOf(ProxmarkHardwareTelemetry())
    /** The client's plot window, as far as it has been exported. */
    var plotGraph by mutableStateOf<Pm3Graph?>(null)
    var pictures by mutableStateOf<List<Pm3Picture>>(emptyList())
    var showPictures by mutableStateOf(false)
    var flashPercent by mutableStateOf<Int?>(null)

    /** The running or last flash, reboot or memory dump, for the firmware screen. */
    val firmware = FirmwareStatus()
    /** What the reader last reported, to choose firmware for it. */
    var readerCapabilities by mutableStateOf<Pm3Capabilities?>(null)
    var hwVersionText by mutableStateOf<String?>(null)

    /** The wireless reader last tried, also when that failed, so it can still be flashed. */
    var attemptedConnection by mutableStateOf<LastConnection?>(null)
        private set

    // how to open the current Bluetooth or BLE link again, for flashing over it
    private var reopenLink: (() -> HardwareLink)? = null
    private var plotRefreshPending = false

    // incomplete last lines of the streams the meters parse
    private val tuneCarry = StringBuilder()
    private val hudCarry = StringBuilder()

    private val clientObserver = object : Pm3Observer {
        override fun onEvent(event: Pm3Event) {
            scope.launch { handleClientEvent(event) }
        }

        override fun onIdleOutput(text: String) {
            scope.launch {
                appendOutput(text)
                if (LINK_LOST in text) syncClientConnection()
            }
        }

        override fun onClientExit(code: Int) {
            scope.launch { handleClientExit() }
        }
    }

    init {
        session.observe(clientObserver)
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
                ensureVocabularyLoaded()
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

    private suspend fun ensureVocabularyLoaded() {
        if (vocabulary.isEmpty()) {
            vocabulary = session.vocabulary(onlyAvailable = false)
        }
    }

    private fun enqueueStreamChunk(
        chunk: String,
        guidedGen: Long? = null,
        isTuneCmd: Boolean = false,
        trackHud: Boolean = false
    ) {
        if (chunk.isEmpty()) return
        synchronized(pendingLock) {
            pendingAll.append(chunk)
            if (guidedGen != null) {
                if (pendingGuidedGen != guidedGen) {
                    pendingGuided.setLength(0)
                    pendingGuidedGen = guidedGen
                }
                pendingGuided.append(chunk)
            }
            if (isTuneCmd) {
                pendingTune.append(chunk)
            }
            if (trackHud) {
                pendingHud.append(chunk)
            }
        }
        if (flushScheduled.compareAndSet(false, true)) {
            scope.launch {
                delay(STREAM_FLUSH_INTERVAL_MS)
                flushScheduled.set(false)
                flushPendingOutput()
            }
        }
    }

    private fun flushPendingOutput() {
        val chunkAll: String
        val chunkGuided: String
        val chunkGuidedGen: Long
        val chunkTune: String
        val chunkHud: String
        synchronized(pendingLock) {
            chunkAll = pendingAll.toString()
            pendingAll.setLength(0)
            chunkGuided = pendingGuided.toString()
            chunkGuidedGen = pendingGuidedGen
            pendingGuided.setLength(0)
            chunkTune = pendingTune.toString()
            pendingTune.setLength(0)
            chunkHud = pendingHud.toString()
            pendingHud.setLength(0)
        }
        if (chunkAll.isNotEmpty()) {
            appendOutput(chunkAll)
        }
        if (chunkGuided.isNotEmpty() && chunkGuidedGen == execGeneration) {
            appendGuidedOutput(chunkGuided)
        }
        // the client writes through a terminal, so a read can end inside a number
        wholeLines(tuneCarry, chunkTune)?.let(::ingestTuneChunk)
        wholeLines(hudCarry, chunkHud)?.let { lines ->
            autopwnStage?.let { cur ->
                autopwnStage = dev.proxmark.pocket.tools.AutopwnHudParser.ingest(cur, lines)
            }
        }
    }

    private fun wholeLines(carry: StringBuilder, chunk: String): String? {
        if (chunk.isEmpty()) return null
        carry.append(chunk)
        val end = carry.indexOfLast { it == '\n' || it == '\r' }
        if (end < 0) return null
        val lines = carry.substring(0, end + 1)
        carry.delete(0, end + 1)
        return lines
    }

    private fun handleClientEvent(event: Pm3Event) {
        if (demo) return
        when (event) {
            is Pm3Event.Plot -> when (event.action) {
                "show" -> {
                    showWaveformPlot = true
                    refreshPlot()
                }
                "hide" -> showWaveformPlot = false
                else -> refreshPlot()
            }
            is Pm3Event.Picture -> when (event.action) {
                "add" -> {
                    pictures = pictures.filterNot { it.file == event.file } + Pm3Picture(event.file, event.title)
                    showPictures = true
                }
                "clear" -> pictures = emptyList()
                "hide" -> showPictures = false
            }
            is Pm3Event.Flash -> {
                flashPercent = event.percent
                if (flashing) progress = "Flashing firmware… ${event.percent}%"
            }
            is Pm3Event.Device -> readerCapabilities = event.capabilities
            else -> {}
        }
    }

    // updates arrive far faster than the screen needs them
    private fun refreshPlot() {
        if (plotRefreshPending) return
        plotRefreshPending = true
        scope.launch {
            delay(PLOT_REFRESH_MS)
            plotRefreshPending = false
            runCatching { session.lastGraph() }.getOrNull()?.let(::showGraph)
        }
    }

    private fun showGraph(graph: Pm3Graph) {
        plotGraph = graph
        val samples = graph.samples
        waveformSamples = if (samples.size <= WAVEFORM_MAX_SAMPLES) samples else samples.copyOf(WAVEFORM_MAX_SAMPLES)
        waveformDemodBits = graph.demod
    }

    /** `hw connect`, `hw disconnect` or a lost link can change the connection behind the UI's back. */
    private fun syncClientConnection(command: String = "") {
        if (demo || connecting || flashing || !session.hasNativeEngine) return
        val online = session.isConnected()
        if (hardwareConnected && !online) {
            appendOutput("\u001B[33m[!] The client closed the connection to the reader.\u001B[0m\n")
            disconnect()
        } else if (!hardwareConnected && online) {
            val port = command.substringAfter(" -p ", "").trim().substringBefore(' ')
            activeDeviceLabel = port.ifEmpty { "Proxmark" }
            transport = TransportKind.WIFI_TCP
            isPm5 = session.isPm5()
            syncConnectedCapabilities(fromNative = true)
            syncForegroundService()
        }
    }

    private fun handleClientExit() {
        if (demo || connecting || flashing) return
        if (hardwareConnected) {
            appendOutput("\u001B[33m[!] The client stopped, so the reader was disconnected.\u001B[0m\n")
            disconnect()
        }
    }

    private fun clearPendingOutput() {
        tuneCarry.setLength(0)
        hudCarry.setLength(0)
        synchronized(pendingLock) {
            pendingAll.setLength(0)
            pendingGuided.setLength(0)
            pendingTune.setLength(0)
            pendingHud.setLength(0)
            pendingGuidedGen = -1L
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

    fun setGuidedOutput(text: String) {
        guidedLineBuffer.clear()
        if (text.isNotEmpty()) {
            guidedLineBuffer.append(text)
        }
        guidedLines = guidedLineBuffer.snapshot()
        guidedLiveOutput = if (text.length > GUIDED_MAX_CHARS) text.takeLast(GUIDED_MAX_CHARS) else text
    }

    fun appendGuidedOutput(chunk: String) {
        if (chunk.isEmpty()) return
        guidedLineBuffer.append(chunk)
        guidedLines = guidedLineBuffer.snapshot()
        val combined = guidedLiveOutput + chunk
        guidedLiveOutput = if (combined.length > GUIDED_MAX_CHARS) {
            combined.takeLast(GUIDED_MAX_CHARS)
        } else {
            combined
        }
    }

    fun clearOutput() {
        if (!busy) {
            clearPendingOutput()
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
            hasRawLfSamples = false,
            lastWriteSucceeded = false
        )
        lastDumpIntel = null
        lastAutoHarvestCount = 0
        knownVaultCard = null
        setGuidedOutput("")
    }

    /** Loads a previously saved Vault dump for the currently scanned UID straight into Guided Flow. */
    fun loadKnownVaultDump(known: dev.proxmark.pocket.tools.KnownVaultCard) {
        val tag = workflow.detectedTag
        workflow = workflow.copy(
            lastDumpFile = known.dumpFile.name,
            lastKeyFile = known.keyFile?.name ?: workflow.lastKeyFile,
            lastHfDump = if (tag != null) {
                dev.proxmark.pocket.tools.HfDumpArtifact(
                    family = tag.family,
                    title = tag.title,
                    uidOrId = tag.uidOrId,
                    dumpFile = known.dumpFile.name,
                    keyFile = known.keyFile?.name,
                    mifareSizeFlag = tag.mifareSizeFlag
                )
            } else workflow.lastHfDump
        )
        knownVaultCard = null
        analyzeDumpFileAsync(known.dumpFile)
    }

    /** Runs offline `< 5 ms` post-dump intelligence analysis on Dispatchers.IO. */
    fun analyzeDumpFileAsync(file: File?) {
        if (file == null || !file.isFile) {
            lastDumpIntel = null
            return
        }
        scope.launch {
            val report = withContext(Dispatchers.IO) {
                dev.proxmark.pocket.tools.DumpInspector.readDumpBytes(file)
                    ?.let(dev.proxmark.pocket.tools.DumpIntelligence::analyze)
            }
            lastDumpIntel = report
        }
    }

    /** Looks up whether a scanned UID already exists in `~/.proxmark3/` without blocking the UI thread. */
    fun checkKnownVaultUidAsync(uidCompact: String?, hasCurrentDump: Boolean) {
        if (uidCompact.isNullOrBlank() || hasCurrentDump) {
            knownVaultCard = null
            return
        }
        scope.launch {
            val pm3Dir = dev.proxmark.pocket.nativebridge.Pm3Resources.pm3Dir(appContext)
            val found = withContext(Dispatchers.IO) {
                dev.proxmark.pocket.tools.SmartKeyring.findExistingVaultCard(pm3Dir, uidCompact)
            }
            if (workflow.detectedTag?.uidOrId.equals(uidCompact, ignoreCase = true) && workflow.lastDumpFile == null) {
                knownVaultCard = found
            }
        }
    }

    fun plainOutputText(): String = lineBuffer.plainText()

    /** Feeds any hardware command output (`hw version`, `hw status`, `hw tune`, Diagnostics checks) into live telemetry & capabilities. */
    fun ingestHardwareOutput(command: String, rawOutput: String) {
        if (rawOutput.isBlank()) return
        if (command.trim().startsWith("hw ver")) hwVersionText = rawOutput
        telemetry = HardwareTelemetryParser.ingest(telemetry, rawOutput, command)
        workflow = TagWorkflowEngine.ingest(workflow, command, rawOutput)
    }

    private fun syncConnectedCapabilities(fromNative: Boolean = session.hasNativeEngine, handshakeOutput: String = "") {
        val nativeFlash = fromNative && session.hasFlash()
        val nativeSmart = fromNative && session.hasSmartcard()
        val nativeRdv4Fw = fromNative && session.isRdv4Fw()
        workflow = workflow.copy(
            capabilities = workflow.capabilities.copy(
                isPm5 = isPm5,
                hasRdv4Flash = nativeFlash || workflow.capabilities.hasRdv4Flash,
                hasRdv4Smartcard = nativeSmart || workflow.capabilities.hasRdv4Smartcard,
                checkedRdv4Addons = fromNative || workflow.capabilities.checkedRdv4Addons,
                detected = true
            )
        )
        var nextTel = telemetry.copy(
            boardLabel = when {
                isPm5 -> "Proxmark5"
                nativeRdv4Fw || nativeFlash || nativeSmart -> "Proxmark3 RDV4"
                fromNative -> "Proxmark3 Easy / Generic"
                else -> telemetry.boardLabel
            },
            hasFlash = nativeFlash,
            hasSmartcard = nativeSmart,
            hasBtAddon = transport == TransportKind.BLUETOOTH_CLASSIC || telemetry.hasBtAddon,
            isPm5 = isPm5
        )
        if (handshakeOutput.isNotBlank()) {
            nextTel = HardwareTelemetryParser.ingest(nextTel, handshakeOutput, "connect")
        }
        telemetry = nextTel
    }

    /**
     * Lightweight, cancel-safe background `hw version` probe run right after connect finishes
     * so `ProxmarkLiveDeck` displays real MCU, OS version, and board details automatically
     * without adding latency to the connect handshake itself.
     */
    private fun schedulePostConnectTelemetryProbe() {
        probeJob?.cancel()
        if (!session.hasNativeEngine || !hardwareConnected || demo) return
        val probeGen = execGeneration
        probeJob = scope.launch {
            delay(80)
            if (!hardwareConnected || busy || execGeneration != probeGen) return@launch
            runCatching {
                val res = session.execute("hw version") {}
                if (res.ok && hardwareConnected && execGeneration == probeGen) {
                    ingestHardwareOutput("hw version", res.output)
                }
            }
        }
    }

    fun syncForegroundService() {
        if (hardwareConnected || flashing || (activeCommandLabel != null && !demo)) {
            val title = if (flashing) firmware.title ?: "Flashing Proxmark firmware"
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

    // a link that opens after the user gave up must not stay open
    private suspend fun openLink(open: () -> HardwareLink): HardwareLink {
        val link = withContext(Dispatchers.IO + NonCancellable) { open() }
        if (!scope.isActive || task?.isActive == false) {
            link.close()
            throw CancellationException("Connection cancelled.")
        }
        return link
    }

    fun connectClassic(device: Peer, onLog: (String) -> Unit = {}) {
        if (busy || connected) return
        probeJob?.cancel()
        clearOutput()
        peer = device
        activeDeviceLabel = device.name
        transport = TransportKind.BLUETOOTH_CLASSIC
        attemptedConnection = LastConnection(TransportKind.BLUETOOTH_CLASSIC, device.name, device.address)
        connecting = true
        launchAction(onLog) {
            awaitPendingDisconnect()
            if (session.hasNativeEngine) {
                reopenLink = { runBlocking { radio.openClassicLink(device) } }
                val link = radio.openClassicLink(device)
                val start = System.nanoTime()
                val openRes = session.openHardwareLink(
                    link = link,
                    onDisconnected = { scope.launch { lostConnection(onLog) } },
                    onChunk = { chunk -> enqueueStreamChunk(chunk) }
                )
                flushPendingOutput()
                latency = ((System.nanoTime() - start + 999_999) / 1_000_000).toInt().coerceAtLeast(1)
                isPm5 = session.isPm5()
                clientVersion = session.clientVersion()
                ensureVocabularyLoaded()
                legacyRadioConnected = false
                syncConnectedCapabilities(fromNative = true, handshakeOutput = openRes.output)
            } else {
                latency = radio.connect(device)
                legacyRadioConnected = true
                syncConnectedCapabilities(fromNative = false)
            }
            onLastConnectionSaved?.invoke(TransportKind.BLUETOOTH_CLASSIC, device.name, device.address, 18888)
            connecting = false
            syncForegroundService()
            schedulePostConnectTelemetryProbe()
        }
    }

    fun connectUsb(reader: UsbReaderDevice, onLog: (String) -> Unit = {}) {
        if (busy || connected) return
        probeJob?.cancel()
        clearOutput()
        activeUsbDevice = reader.device
        activeDeviceLabel = reader.name
        transport = TransportKind.USB_OTG
        connecting = true
        launchAction(onLog) {
            awaitPendingDisconnect()
            val link = openLink { UsbSerialFinder.open(appContext, reader.device) }
            val start = System.nanoTime()
            if (session.hasNativeEngine) {
                val openRes = session.openHardwareLink(
                    link = link,
                    onDisconnected = { scope.launch { lostConnection(onLog) } },
                    onChunk = { chunk -> enqueueStreamChunk(chunk) }
                )
                flushPendingOutput()
                latency = ((System.nanoTime() - start + 999_999) / 1_000_000).toInt().coerceAtLeast(1)
                isPm5 = session.isPm5()
                clientVersion = session.clientVersion()
                ensureVocabularyLoaded()
                syncConnectedCapabilities(fromNative = true, handshakeOutput = openRes.output)
            } else {
                link.close()
                throw IOException("USB OTG requires the native Proxmark3 engine.")
            }
            onLastConnectionSaved?.invoke(TransportKind.USB_OTG, reader.name, reader.vidPid, 0)
            connecting = false
            syncForegroundService()
            schedulePostConnectTelemetryProbe()
        }
    }

    fun connectBle(device: BleDeviceInfo, onLog: (String) -> Unit = {}) {
        if (busy || connected) return
        probeJob?.cancel()
        clearOutput()
        activeDeviceLabel = device.name
        transport = TransportKind.BLE
        attemptedConnection = LastConnection(TransportKind.BLE, device.name, device.address)
        connecting = true
        launchAction(onLog) {
            awaitPendingDisconnect()
            reopenLink = { BleScanner.connect(appContext, device.address, device.name) }
            val link = openLink { BleScanner.connect(appContext, device.address, device.name) }
            val start = System.nanoTime()
            if (session.hasNativeEngine) {
                val openRes = session.openHardwareLink(
                    link = link,
                    onDisconnected = { scope.launch { lostConnection(onLog) } },
                    onChunk = { chunk -> enqueueStreamChunk(chunk) }
                )
                flushPendingOutput()
                latency = ((System.nanoTime() - start + 999_999) / 1_000_000).toInt().coerceAtLeast(1)
                isPm5 = session.isPm5()
                clientVersion = session.clientVersion()
                ensureVocabularyLoaded()
                syncConnectedCapabilities(fromNative = true, handshakeOutput = openRes.output)
            } else {
                link.close()
                throw IOException("BLE requires the native Proxmark3 engine.")
            }
            onLastConnectionSaved?.invoke(TransportKind.BLE, device.name, device.address, 18888)
            connecting = false
            syncForegroundService()
            schedulePostConnectTelemetryProbe()
        }
    }

    fun connectTcp(host: String, portNum: Int, onLog: (String) -> Unit = {}) {
        if (busy || connected) return
        probeJob?.cancel()
        clearOutput()
        activeDeviceLabel = "$host:$portNum"
        transport = TransportKind.WIFI_TCP
        attemptedConnection = LastConnection(TransportKind.WIFI_TCP, "$host:$portNum", host, portNum)
        connecting = true
        launchAction(onLog) {
            awaitPendingDisconnect()
            val start = System.nanoTime()
            if (session.hasNativeEngine) {
                val openRes = session.openTcp(host, portNum) { chunk ->
                    enqueueStreamChunk(chunk)
                }
                flushPendingOutput()
                latency = ((System.nanoTime() - start + 999_999) / 1_000_000).toInt().coerceAtLeast(1)
                isPm5 = session.isPm5()
                clientVersion = session.clientVersion()
                ensureVocabularyLoaded()
                syncConnectedCapabilities(fromNative = true, handshakeOutput = openRes.output)
            } else {
                throw IOException("Wi-Fi TCP requires the native Proxmark3 engine.")
            }
            onLastConnectionSaved?.invoke(TransportKind.WIFI_TCP, "$host:$portNum", host, portNum)
            connecting = false
            syncForegroundService()
            schedulePostConnectTelemetryProbe()
        }
    }

    fun startDemo() {
        if (busy || connected) return
        probeJob?.cancel()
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
        setGuidedOutput("")
        scope.launch {
            awaitPendingDisconnect()
            session.openDemo { chunk -> enqueueStreamChunk(chunk) }
            flushPendingOutput()
            clientVersion = session.clientVersion()
            ensureVocabularyLoaded()
        }
    }

    fun disconnect() {
        if (flashing || session.isFlashing) {
            val reason = if (firmware.oneShot) "The reader is busy. Stop the running job first."
            else "Firmware is being written. Wait for it to finish."
            appendOutput("\u001B[33m[!] $reason\u001B[0m\n")
            return
        }
        reopenLink = null
        pictures = emptyList()
        showPictures = false
        flashPercent = null
        readerCapabilities = null
        hwVersionText = null
        probeJob?.cancel()
        probeJob = null
        task?.cancel()
        execGeneration++
        clearPendingOutput()
        session.abortBridgeNonBlocking()
        radio.close()
        legacyRadioConnected = false
        connecting = false
        flashing = false
        progress = null
        activeCommandLabel = null
        cancelRequested = false
        autopwnStage = null
        lastDumpIntel = null
        lastAutoHarvestCount = 0
        knownVaultCard = null
        peer = null
        activeUsbDevice = null
        activeDeviceLabel = null
        isPm5 = false
        latency = null
        transport = TransportKind.OFFLINE
        workflow = WorkflowContext()
        telemetry = ProxmarkHardwareTelemetry()
        setGuidedOutput("")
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
                    ensureVocabularyLoaded()
                }
            }
        }
    }

    /** Hard-resets a wedged transport or hung native command immediately without restarting the app. */
    fun forceReset(onLog: (String) -> Unit = {}) {
        if (flashing) {
            if (firmware.oneShot) cancel(onLog)
            else appendOutput("\n\u001B[33m[!] Force reset is disabled while firmware is being written.\u001B[0m\n")
            return
        }
        appendOutput("\n\u001B[31m[!] Force reset requested — tearing down transport and resetting command state.\u001B[0m\n")
        onLog("Transport force-reset.")
        session.killClient()
        disconnect()
    }

    fun cancel(onLog: (String) -> Unit = {}) {
        probeJob?.cancel()
        if (flashing) {
            // only stops the flasher while it asks before writing; reboot and dump runs stop any time
            val stops = firmware.oneShot || firmware.waitingForEnter
            if (stops) firmwareStopped = true
            session.cancel()
            appendFirmware(
                if (stops) "\n\u001B[33m[^C] Stopping…\u001B[0m\n"
                else "\n\u001B[33m[!] Stopping is ignored while firmware is being written.\u001B[0m\n"
            )
            return
        }
        if (activeCommandLabel != null && !connecting && !cancelRequested) {
            cancelRequested = true
            session.cancel()
            appendOutput("\n\u001B[33m[^C] Stop requested… (tap Force Reset if the reader is stuck)\u001B[0m\n")
            if (demo) {
                task?.cancel()
                progress = null
                activeCommandLabel = null
                cancelRequested = false
                autopwnStage = null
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
            autopwnStage = null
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
            val graph = runCatching { session.graph() }.getOrNull()
            if (graph != null) {
                showGraph(graph)
            } else {
                waveformSamples = IntArray(0)
                waveformDemodBits = ByteArray(0)
            }
            if (autoShow && waveformSamples.isNotEmpty()) {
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
        if (current.active) {
            antennaHaptics.onReading(latest, peak, hapticRadarEnabled)
        }
    }

    fun executeCommand(cmd: String) {
        probeJob?.cancel()
        probeJob = null
        val subCommands = splitChainedCommands(cmd)
        if (subCommands.isEmpty()) return
        val lowerFull = cmd.lowercase()
        val gen = ++execGeneration
        val header = "\u001B[1;36m[$promptTag] pm3 -->\u001B[0m $cmd\n"
        appendOutput(header)
        setGuidedOutput(header)

        val isTuneCmd = subCommands.any { sub ->
            val l = sub.lowercase()
            l.startsWith("lf tune") || l.startsWith("hf tune") || l.startsWith("hw tune")
        }
        if (isTuneCmd) {
            val band = when {
                lowerFull.contains("hf tune") -> "HF"
                lowerFull.contains("hw tune") -> "LF / HF"
                else -> "LF"
            }
            liveTune = LiveTuneState(active = true, band = band)
        }

        val trackHud = subCommands.any { dev.proxmark.pocket.tools.AutopwnHudParser.shouldTrack(it) }
        autopwnStage = if (trackHud) dev.proxmark.pocket.tools.AutopwnHudParser.initial(subCommands.first()) else null

        progress = "Running $cmd…"
        activeCommandLabel = cmd
        cancelRequested = false
        syncForegroundService()
        task = scope.launch {
            try {
                awaitPendingDisconnect()
                val pm3Dir = dev.proxmark.pocket.nativebridge.Pm3Resources.pm3Dir(appContext)
                val combinedOutput = StringBuilder()
                var lastSubCmd = subCommands.first()
                var lastRes = Pm3Result(0, "")

                for ((idx, rawSub) in subCommands.withIndex()) {
                    if (execGeneration != gen || cancelRequested) break
                    // Automatically build the merged personal + Vault + default dictionary right before Smart Autopwn!
                    val sub = if (rawSub.contains(dev.proxmark.pocket.tools.SmartKeyring.SMART_DICT_NAME)) {
                        val built = withContext(Dispatchers.IO) {
                            runCatching { dev.proxmark.pocket.tools.SmartKeyring.buildSmartDictionary(pm3Dir) }.getOrNull()
                        }
                        if (built != null && built.totalKeys > 0) {
                            val note = "\u001B[36m[brain] Smart keyring ready: ${built.totalKeys} keys (${built.personalKeys} from your Vault/history tested first)\u001B[0m\n"
                            appendOutput(note)
                            appendGuidedOutput(note)
                            rawSub
                        } else {
                            rawSub.replace(dev.proxmark.pocket.tools.SmartKeyring.SMART_DICT_NAME, "mfc_default_keys")
                        }
                    } else rawSub

                    lastSubCmd = sub
                    if (subCommands.size > 1) {
                        progress = "Step ${idx + 1}/${subCommands.size}: $sub"
                        if (idx > 0) {
                            val sep = "\u001B[36m[→] $sub\u001B[0m\n"
                            appendOutput(sep)
                            appendGuidedOutput(sep)
                        }
                    }
                    val subLower = sub.lowercase()
                    val subIsTune = subLower.startsWith("lf tune") ||
                        subLower.startsWith("hf tune") ||
                        subLower.startsWith("hw tune")
                    val subTrackHud = dev.proxmark.pocket.tools.AutopwnHudParser.shouldTrack(sub)

                    val res = session.execute(sub) { chunk ->
                        enqueueStreamChunk(chunk, guidedGen = gen, isTuneCmd = subIsTune, trackHud = subTrackHud)
                    }
                    flushPendingOutput()
                    lastRes = res
                    if (res.output.isNotEmpty()) {
                        combinedOutput.append(res.output)
                        if (!res.output.endsWith("\n")) combinedOutput.append('\n')
                    }
                    if (execGeneration == gen) {
                        telemetry = HardwareTelemetryParser.ingest(telemetry, res.output, sub)
                        workflow = TagWorkflowEngine.ingest(workflow, sub, res.output)
                            .let { updated ->
                                updated.copy(
                                    capabilities = updated.capabilities.copy(
                                        isPm5 = isPm5 || updated.capabilities.isPm5,
                                        hasRdv4Flash = session.hasFlash() || updated.capabilities.hasRdv4Flash,
                                        hasRdv4Smartcard = session.hasSmartcard() || updated.capabilities.hasRdv4Smartcard
                                    )
                                )
                            }
                    }
                    if (!res.ok) break
                }

                if (execGeneration == gen) {
                    if (!lastRes.ok && lastRes.error != null) {
                        val errLine = "\u001B[31m[!] ${lastRes.error}\u001B[0m\n"
                        appendOutput(errLine)
                        appendGuidedOutput(errLine)
                    }
                    if (output.isNotEmpty() && !output.endsWith("\n")) {
                        appendOutput("\n")
                    }
                    if (isTuneCmd) {
                        liveTune = liveTune?.copy(active = false)
                    }
                    val fullOut = combinedOutput.toString()
                    val lowerLast = lastSubCmd.lowercase()
                    if (lowerLast.startsWith("trace list") || lowerLast.contains(" list -t")) {
                        val parsedTrace = TraceTimelineParser.parse(fullOut)
                        if (parsedTrace.isNotEmpty()) {
                            traceFrames = parsedTrace
                            showTraceTimeline = true
                        }
                    }

                    // Smartphone Brain post-command automation on Dispatchers.IO:
                    // 1) Auto-harvest newly recovered MIFARE keys into `custom_keys.dic`
                    val shouldHarvest = lowerLast.startsWith("hf mf autopwn") ||
                        lowerLast.startsWith("hf mf chk") ||
                        lowerLast.startsWith("hf mf fchk") ||
                        lowerLast.startsWith("hf mf dump") ||
                        lowerLast.startsWith("hf mf nested") ||
                        lowerLast.startsWith("hf mf hardnested") ||
                        lowerLast.startsWith("hf mf staticnested")
                    if (shouldHarvest) {
                        val added = withContext(Dispatchers.IO) {
                            runCatching {
                                dev.proxmark.pocket.tools.SmartKeyring.autoHarvestKeys(
                                    pm3Dir = pm3Dir,
                                    dumpFile = workflow.lastDumpFile,
                                    keyFile = workflow.lastKeyFile,
                                    rawOutput = fullOut
                                )
                            }.getOrDefault(0)
                        }
                        lastAutoHarvestCount = added
                        if (added > 0) {
                            val harvestMsg = "\u001B[32m[brain] Auto-harvested +$added new key(s) → custom_keys.dic\u001B[0m\n"
                            appendOutput(harvestMsg)
                            appendGuidedOutput(harvestMsg)
                        }
                    }

                    // 2) Instant <5ms dump intelligence analysis whenever a dump is active
                    val activeDump = workflow.lastDumpFile
                    if (!activeDump.isNullOrBlank()) {
                        val f = if (File(activeDump).isAbsolute) File(activeDump) else File(pm3Dir, activeDump)
                        analyzeDumpFileAsync(f)
                        knownVaultCard = null
                    } else {
                        lastDumpIntel = null
                        checkKnownVaultUidAsync(workflow.detectedTag?.uidOrId, hasCurrentDump = false)
                    }

                    val needsGraphFetch = showWaveformPlot ||
                        lowerLast.startsWith("lf read") ||
                        lowerLast.startsWith("data ") ||
                        lowerLast.startsWith("lf sniff")
                    if (needsGraphFetch) {
                        runCatching { session.graph() }.getOrNull()?.let { graph ->
                            showGraph(graph)
                            if (graph.samples.isNotEmpty() &&
                                (lowerLast.startsWith("lf read") || lowerLast.startsWith("data load") ||
                                    lowerLast.startsWith("data plot"))
                            ) {
                                showWaveformPlot = true
                            }
                        }
                    }
                    onResourcesChanged?.invoke()
                    syncClientConnection(lastSubCmd)
                }
            } catch (e: IOException) {
                flushPendingOutput()
                if (execGeneration == gen) {
                    val errLine = "\u001B[31m[!] ${e.message ?: "Command failed"}\u001B[0m\n"
                    appendOutput(errLine)
                    appendGuidedOutput(errLine)
                }
            } finally {
                flushPendingOutput()
                if (isTuneCmd) {
                    liveTune = liveTune?.copy(active = false)
                }
                autopwnStage = null
                progress = null
                activeCommandLabel = null
                cancelRequested = false
                syncForegroundService()
            }
        }
    }

    /**
     * Opens the reader for one flasher session: the device in use first, then, after
     * CMD_START_FLASH, the bootloader the reader comes back as. Android asks for
     * permission again for a device it has not seen.
     */
    internal fun openBootloaderUsbLink(
        initialDevice: UsbDevice,
        attempt: Int,
        requestedDeviceIds: MutableSet<Int>
    ): HardwareLink? {
        if (attempt == 0 && UsbSerialFinder.hasPermission(appContext, initialDevice)) {
            return runCatching { UsbSerialFinder.open(appContext, initialDevice) }.getOrNull()
        }
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < BOOTLOADER_WAIT_MS && flashing) {
            val devices = UsbSerialFinder.connectedDevices(appContext)
            // the old device can linger for a moment while the reader restarts
            val candidates = devices.filter {
                attempt != 1 || it.device.deviceId != initialDevice.deviceId ||
                    System.currentTimeMillis() - start > REBOOT_SETTLE_MS
            }
            val reader = candidates.firstOrNull { it.isKnownProxmark }
                ?: candidates.singleOrNull()?.takeIf { devices.size == 1 }
            if (reader != null) {
                if (UsbSerialFinder.hasPermission(appContext, reader.device)) {
                    runCatching { UsbSerialFinder.open(appContext, reader.device) }.getOrNull()?.let { return it }
                } else if (onRequestUsbPermission != null && requestedDeviceIds.add(reader.device.deviceId)) {
                    scope.launch {
                        appendFirmware("\u001B[33m[flash] Bootloader USB detected (${reader.vidPid}) — approve USB permission prompt to continue…\u001B[0m\n")
                        onRequestUsbPermission?.invoke(reader.device)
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
        tcpPort: Int,
        skipFpga: Boolean = false,
        skipBwm: Boolean = false
    ) {
        if (imagePaths.isEmpty()) return
        val request = Pm3FlashRequest("", imagePaths, unlockBootloader, force, skipFpga, skipBwm)
        val names = imagePaths.joinToString(", ") { File(it).name }
        flash(FirmwareTarget.Current, tcpHost, tcpPort, names) { request }
    }

    /**
     * Flashes what the user confirmed. Bundled images are unpacked off the main thread;
     * their platform is remembered and written by the client built for it.
     */
    fun flashFirmware(job: FlashJob) {
        if (busy) return
        val names = when (val source = job.source) {
            is FlashSource.Bundled -> source.parts.images.joinToString(", ") { it.file }
            is FlashSource.Standalone -> "${source.mode}.elf"
            is FlashSource.Files -> source.images.joinToString(", ") { it.file.name }
        }
        val icopyx = FirmwarePlanner.clientFor(job.platform, ClientVariant.isIcopyx(appContext))
        job.platform?.let { FirmwarePreferences.setLastPlatform(appContext, it) }
        val options = job.options
        flash(job.target, job.tcpHost, job.tcpPort, names, job) {
            val bundle = if (job.source is FlashSource.Files) null else FirmwareBundle.load(appContext)
            val files = FirmwarePlanner.unpack(job.source, bundle, FirmwareBundle.unpackDirectory(appContext))
            Pm3FlashRequest(
                "", files.map { it.absolutePath }, options.unlockBootloader, options.force,
                options.skipFpga, options.skipBwm, icopyx = icopyx
            )
        }
    }

    /**
     * Flashes through [target]. [request] runs first, off the main thread, so bundled
     * images can be unpacked there.
     */
    fun flash(
        target: FirmwareTarget,
        tcpHost: String,
        tcpPort: Int,
        names: String,
        job: FlashJob? = null,
        request: suspend () -> Pm3FlashRequest
    ) {
        val title = "Flashing Proxmark firmware"
        readerJob(title, "pm3_flash", "Flashing $names…", false, target, tcpHost, tcpPort, job) { route, output ->
            val prepared = withContext(Dispatchers.IO) { request() }
            val result = when (route) {
                ReaderRoute.Demo -> session.flashOverTcp("demo", 18888, prepared, output)
                is ReaderRoute.Usb -> {
                    val requestedIds = mutableSetOf<Int>()
                    session.closeAsync()
                    session.flashOverUsb(
                        { attempt -> openBootloaderUsbLink(route.device, attempt, requestedIds) },
                        prepared,
                        output
                    )
                }
                is ReaderRoute.Wireless -> {
                    requireWirelessFlashing(target)
                    session.closeAsync()
                    session.flashWireless({ _ -> runCatching { route.open() }.getOrNull() }, prepared, output)
                }
                is ReaderRoute.Tcp -> {
                    requireWirelessFlashing(target)
                    session.flashOverTcp(route.host, route.port, prepared, output)
                }
            }
            if (result.ok) {
                val next = listOfNotNull(
                    NextStep.CONNECT,
                    NextStep.START_STANDALONE.takeIf { job?.source is FlashSource.Standalone }
                )
                FirmwareStatus.Outcome(true, "Firmware flash finished. Reconnect to resume.", next = next)
            } else {
                failedJob(result, "Flash failed")
            }
        }
    }

    /** `--reboot-to-bootloader` or `--dumpmem` through [target]. */
    fun runOneShot(operation: Pm3OneShot, target: FirmwareTarget, tcpHost: String, tcpPort: Int) {
        val (title, label, intro) = when (operation) {
            Pm3OneShot.RebootToBootloader ->
                Triple("Rebooting Proxmark to bootloader", "pm3_reboot", "Rebooting into the bootloader…")
            is Pm3OneShot.DumpMemory ->
                Triple("Backing up Proxmark flash", "pm3_dumpmem", "Reading ${operation.length} bytes of memory…")
        }
        readerJob(title, label, intro, true, target, tcpHost, tcpPort, operation = operation) { route, output ->
            if (operation is Pm3OneShot.DumpMemory) {
                withContext(Dispatchers.IO) { File(operation.file).parentFile?.mkdirs() }
            }
            val result = when (route) {
                ReaderRoute.Demo -> session.oneShotOverTcp("demo", 18888, operation, output)
                is ReaderRoute.Usb -> {
                    val requestedIds = mutableSetOf<Int>()
                    session.closeAsync()
                    session.oneShotOverBridge(
                        { attempt -> openBootloaderUsbLink(route.device, attempt, requestedIds) },
                        operation,
                        false,
                        output
                    )
                }
                is ReaderRoute.Wireless -> {
                    session.closeAsync()
                    session.oneShotOverBridge({ _ -> runCatching { route.open() }.getOrNull() }, operation, true, output)
                }
                is ReaderRoute.Tcp -> session.oneShotOverTcp(route.host, route.port, operation, output)
            }
            when {
                !result.ok -> failedJob(result, "$title failed")
                operation is Pm3OneShot.DumpMemory -> {
                    onResourcesChanged?.invoke()
                    val saved = FlashBackups.saved(result.output)
                    if (saved == null) {
                        FirmwareStatus.Outcome(false, "The reader's memory was not saved.", next = listOf(NextStep.RETRY))
                    } else {
                        FirmwareStatus.Outcome(
                            true, "Saved ${saved.second} bytes to ${saved.first.name}.", saved.first,
                            listOf(NextStep.SHARE_BACKUP)
                        )
                    }
                }
                else -> FirmwareStatus.Outcome(
                    true, "The reader is in its bootloader. Flash it, or replug it to start the firmware.",
                    next = listOf(NextStep.FLASH)
                )
            }
        }
    }

    // the client's own messages say why, and what to do about it
    private fun failedJob(result: Pm3Result, fallback: String): FirmwareStatus.Outcome {
        val advice = FirmwareDiagnosis.explain(result.output)
        return FirmwareStatus.Outcome(
            false, advice?.message ?: result.error ?: fallback, next = advice?.next ?: listOf(NextStep.RETRY)
        )
    }

    /** What is known about the connected reader, for choosing and checking firmware. */
    val readerTraits: ReaderTraits
        get() = PlatformAdvisor.traits(
            connected = hardwareConnected,
            isPm5 = isPm5,
            capabilities = readerCapabilities,
            hwVersion = hwVersionText,
            bluetoothClassic = transport == TransportKind.BLUETOOTH_CLASSIC
        )

    /** Stops the client so the next one is started afresh, after another one was selected. */
    fun restartClient() {
        if (busy) return
        if (connected) disconnect()
        val previous = disconnectJob
        disconnectJob = scope.launch {
            previous?.join()
            runCatching {
                session.killClient()
                if (!connected && !connecting) {
                    session.openOffline()
                    clientVersion = session.clientVersion()
                }
            }
        }
    }

    /** How a firmware job reaches the reader. */
    private sealed interface ReaderRoute {
        data object Demo : ReaderRoute
        class Usb(val device: UsbDevice) : ReaderRoute
        class Wireless(val open: () -> HardwareLink) : ReaderRoute
        class Tcp(val host: String, val port: Int) : ReaderRoute
    }

    @Throws(IOException::class)
    private fun readerRoute(target: FirmwareTarget, tcpHost: String, tcpPort: Int): ReaderRoute {
        if (demo) return ReaderRoute.Demo
        val route = when (target) {
            FirmwareTarget.Current -> {
                val wireless = reopenLink?.takeIf {
                    transport == TransportKind.BLUETOOTH_CLASSIC || transport == TransportKind.BLE
                }
                // a reader that failed to connect, or waits in the bootloader, can still be flashed
                val usb = activeUsbDevice
                    ?: if (hardwareConnected) null else {
                        UsbSerialFinder.connectedDevices(appContext).firstOrNull { it.isKnownProxmark }?.device
                    }
                when {
                    usb != null -> ReaderRoute.Usb(usb)
                    wireless != null -> ReaderRoute.Wireless(wireless)
                    transport == TransportKind.WIFI_TCP -> ReaderRoute.Tcp(tcpHost, tcpPort)
                    else -> throw IOException("Plug the reader in by USB, or connect it first.")
                }
            }
            is FirmwareTarget.Usb -> ReaderRoute.Usb(target.device)
            is FirmwareTarget.Bluetooth -> ReaderRoute.Wireless { runBlocking { radio.openClassicLink(target.peer) } }
            is FirmwareTarget.Ble -> ReaderRoute.Wireless { BleScanner.connect(appContext, target.address, target.name) }
            is FirmwareTarget.Tcp -> {
                if (target.host.isBlank() || target.port !in 1..65535) {
                    throw IOException("Enter a valid host and TCP port (1–65535).")
                }
                ReaderRoute.Tcp(target.host, target.port)
            }
        }
        if (route is ReaderRoute.Usb && !UsbSerialFinder.hasPermission(appContext, route.device)) {
            onRequestUsbPermission?.invoke(route.device)
            throw IOException("Allow USB access, then try again.")
        }
        return route
    }

    // the flasher refuses other readers only after they rebooted into their bootloader
    private fun requireWirelessFlashing(target: FirmwareTarget) {
        if (target == FirmwareTarget.Current && hardwareConnected && !isPm5) {
            throw IOException(
                "Only a Proxmark5 with its wireless module can be flashed over Bluetooth or the network. " +
                    "Plug the reader in by USB."
            )
        }
    }

    private var firmwareStopped = false

    private fun appendFirmware(text: String) {
        appendOutput(text)
        firmware.append(text)
    }

    // one flash, reboot or dump run: the link belongs to it until it is done
    private fun readerJob(
        title: String,
        label: String,
        intro: String,
        oneShot: Boolean,
        target: FirmwareTarget,
        tcpHost: String,
        tcpPort: Int,
        job: FlashJob? = null,
        operation: Pm3OneShot? = null,
        run: suspend (ReaderRoute, (String) -> Unit) -> FirmwareStatus.Outcome
    ) {
        if (busy) return
        probeJob?.cancel()
        firmware.start(title, oneShot, job, operation)
        firmwareStopped = false
        appendFirmware("\u001B[1;33m[flash]\u001B[0m $intro\n")
        progress = if (oneShot) "$title…" else "Flashing firmware…"
        flashPercent = null
        activeCommandLabel = label
        cancelRequested = false
        flashing = true
        syncForegroundService()
        val output: (String) -> Unit = { chunk ->
            enqueueStreamChunk(chunk)
            scope.launch { firmware.append(chunk) }
        }
        task = scope.launch {
            var finished = false
            var outcome = FirmwareStatus.Outcome(false, "$title was interrupted.", next = listOf(NextStep.RETRY))
            try {
                awaitPendingDisconnect()
                outcome = run(readerRoute(target, tcpHost, tcpPort), output)
                finished = true
                // stopped on request: not a fault of the reader or the cable
                if (firmwareStopped && !outcome.ok) {
                    outcome = if (oneShot) {
                        FirmwareStatus.Outcome(false, "Stopped before it finished.", next = listOf(NextStep.RETRY))
                    } else {
                        FirmwareStatus.Outcome(
                            false, "Stopped before anything was written. The reader waits in its bootloader: flash it, or replug it.",
                            next = listOf(NextStep.FLASH)
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                outcome = FirmwareStatus.Outcome(false, e.message ?: "$title failed", next = listOf(NextStep.RETRY))
                error = outcome.message
            } finally {
                flushPendingOutput()
                appendFirmware(
                    if (outcome.ok) "\u001B[32m[+] ${outcome.message}\u001B[0m\n"
                    else "\u001B[31m[-] ${outcome.message}\u001B[0m\n"
                )
                firmware.finish(outcome)
                flashing = false
                progress = null
                flashPercent = null
                activeCommandLabel = null
                cancelRequested = false
                if (finished && !demo) disconnect()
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
        probeJob?.cancel()
        task?.cancel()
        disconnectJob?.cancel()
        clearPendingOutput()
        session.abortBridgeNonBlocking()
        radio.close()
        scope.cancel()
        Thread({ session.close() }, "pm3-cleanup").apply { isDaemon = true; start() }
    }

    companion object {
        private const val TERMINAL_MAX_CHARS = 65_536
        private const val GUIDED_MAX_CHARS = 16_384
        private const val GUIDED_MAX_LINES = 64
        private const val STREAM_FLUSH_INTERVAL_MS = 24L
        private const val PLOT_REFRESH_MS = 60L
        private const val WAVEFORM_MAX_SAMPLES = 65_536
        private const val BOOTLOADER_WAIT_MS = 25_000L
        private const val REBOOT_SETTLE_MS = 2_500L
        private const val LINK_LOST = "Communicating with Proxmark3 device failed"

        /**
         * Splits semicolon-chained Proxmark CLI commands (e.g. `hf mf eload -f dump.bin; hf mf sim --1k`)
         * while preserving semicolons inside single or double quotes.
         */
        internal fun splitChainedCommands(raw: String): List<String> {
            val out = mutableListOf<String>()
            val cur = StringBuilder()
            var inSingle = false
            var inDouble = false
            for (ch in raw) {
                when {
                    ch == '\'' && !inDouble -> {
                        inSingle = !inSingle
                        cur.append(ch)
                    }
                    ch == '"' && !inSingle -> {
                        inDouble = !inDouble
                        cur.append(ch)
                    }
                    ch == ';' && !inSingle && !inDouble -> {
                        val part = cur.toString().trim()
                        if (part.isNotEmpty()) out.add(part)
                        cur.setLength(0)
                    }
                    else -> cur.append(ch)
                }
            }
            val tail = cur.toString().trim()
            if (tail.isNotEmpty()) out.add(tail)
            return out
        }
    }
}
