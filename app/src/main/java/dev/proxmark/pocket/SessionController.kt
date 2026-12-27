package dev.proxmark.pocket

import android.content.Context
import android.hardware.usb.UsbDevice
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.proxmark.pocket.nativebridge.Pm3Result
import dev.proxmark.pocket.nativebridge.Pm3SessionManager
import dev.proxmark.pocket.terminal.TerminalLine
import dev.proxmark.pocket.terminal.TerminalLineBuffer
import dev.proxmark.pocket.tools.DeviceCapabilities
import dev.proxmark.pocket.tools.TagWorkflowEngine
import dev.proxmark.pocket.tools.WorkflowContext
import dev.proxmark.pocket.transport.BleDeviceInfo
import dev.proxmark.pocket.transport.HardwareLink
import dev.proxmark.pocket.transport.TransportKind
import dev.proxmark.pocket.transport.UsbReaderDevice
import dev.proxmark.pocket.transport.UsbSerialFinder
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
        if (chunkTune.isNotEmpty()) {
            ingestTuneChunk(chunkTune)
        }
        if (chunkHud.isNotEmpty()) {
            autopwnStage?.let { cur ->
                autopwnStage = dev.proxmark.pocket.tools.AutopwnHudParser.ingest(cur, chunkHud)
            }
        }
    }

    private fun clearPendingOutput() {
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
        probeJob?.cancel()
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
            val link = withContext(Dispatchers.IO) {
                UsbSerialFinder.open(appContext, reader.device)
            }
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
        connecting = true
        launchAction(onLog) {
            awaitPendingDisconnect()
            val link = withContext(Dispatchers.IO) {
                dev.proxmark.pocket.transport.BleScanner.connect(appContext, device.address, device.name)
            }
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
        appendOutput("\n\u001B[31m[!] Force reset requested — tearing down transport and resetting command state.\u001B[0m\n")
        onLog("Transport force-reset.")
        disconnect()
    }

    fun cancel(onLog: (String) -> Unit = {}) {
        probeJob?.cancel()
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
                        lowerLast.startsWith("data load") ||
                        lowerLast.startsWith("data plot") ||
                        lowerLast.startsWith("data rawdemod") ||
                        lowerLast.startsWith("lf sniff")
                    if (needsGraphFetch) {
                        val samples = runCatching { session.graphBuffer() }.getOrDefault(IntArray(0))
                        val demod = runCatching { session.demodBuffer() }.getOrDefault(ByteArray(0))
                        if (samples.isNotEmpty()) {
                            waveformSamples = samples
                            waveformDemodBits = demod
                            if (lowerLast.startsWith("lf read") || lowerLast.startsWith("data load")) {
                                showWaveformPlot = true
                            }
                        } else if (demod.isNotEmpty()) {
                            waveformDemodBits = demod
                        }
                    }
                    onResourcesChanged?.invoke()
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
        probeJob?.cancel()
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
                        enqueueStreamChunk(c)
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
                            enqueueStreamChunk(c)
                        }
                    }
                    transport == TransportKind.WIFI_TCP -> {
                        session.flashOverTcp(tcpHost, tcpPort, imagePaths, unlockBootloader, force) { c ->
                            enqueueStreamChunk(c)
                        }
                    }
                    else -> {
                        throw IOException("Connect via USB OTG or Wi-Fi TCP before flashing firmware.")
                    }
                }
                flushPendingOutput()
                if (res.ok) {
                    appendOutput("\u001B[32m[+] Firmware flash finished. Reconnect to resume.\u001B[0m\n")
                } else {
                    appendOutput("\u001B[31m[-] ${res.error ?: "Flash failed"}\u001B[0m\n")
                }
                if (!demo) {
                    disconnect()
                }
            } catch (e: IOException) {
                flushPendingOutput()
                appendOutput("\u001B[31m[-] ${e.message ?: "Flash failed"}\u001B[0m\n")
                error = e.message
            } finally {
                flushPendingOutput()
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
