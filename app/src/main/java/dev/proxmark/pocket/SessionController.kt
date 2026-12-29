package dev.proxmark.pocket

import dev.proxmark.pocket.terminal.AnsiParser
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
import dev.proxmark.pocket.firmware.FlashParts
import dev.proxmark.pocket.firmware.FlashBackups
import dev.proxmark.pocket.firmware.FlashJob
import dev.proxmark.pocket.firmware.FlashSource
import dev.proxmark.pocket.firmware.NextStep
import dev.proxmark.pocket.firmware.PlatformAdvisor
import dev.proxmark.pocket.firmware.ReaderTraits
import dev.proxmark.pocket.nativebridge.ClientVariant
import dev.proxmark.pocket.nativebridge.Pm3Capabilities
import dev.proxmark.pocket.nativebridge.Pm3Client
import dev.proxmark.pocket.nativebridge.InputPrompt
import dev.proxmark.pocket.nativebridge.InputPrompts
import dev.proxmark.pocket.nativebridge.Pm3Event
import dev.proxmark.pocket.nativebridge.Pm3Runtime
import dev.proxmark.pocket.nativebridge.Pm3FlashRequest
import dev.proxmark.pocket.nativebridge.Pm3Graph
import dev.proxmark.pocket.nativebridge.FirmwareMismatch
import dev.proxmark.pocket.flow.CommandSafety
import dev.proxmark.pocket.flow.CommandVerdict
import dev.proxmark.pocket.flow.Verdict
import dev.proxmark.pocket.nativebridge.Pm3ConnectException
import dev.proxmark.pocket.nativebridge.Pm3Key
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.nativebridge.Pm3Observer
import dev.proxmark.pocket.nativebridge.Pm3OneShot
import dev.proxmark.pocket.nativebridge.Pm3Result
import dev.proxmark.pocket.nativebridge.Pm3SessionManager
import dev.proxmark.pocket.plot.PictureGallery
import dev.proxmark.pocket.plot.PlotSession
import dev.proxmark.pocket.plot.SessionPlotClient
import dev.proxmark.pocket.settings.ClientMessages
import dev.proxmark.pocket.settings.ClientPreferences
import dev.proxmark.pocket.settings.ClientStartOptions
import dev.proxmark.pocket.settings.ClientStartOptionsStore
import dev.proxmark.pocket.settings.PreferenceChange
import dev.proxmark.pocket.terminal.CommandCompleter
import dev.proxmark.pocket.terminal.Completion
import dev.proxmark.pocket.terminal.CompletionCommand
import dev.proxmark.pocket.terminal.CompletionFiles
import dev.proxmark.pocket.terminal.CompletionIndex
import dev.proxmark.pocket.terminal.TerminalLine
import dev.proxmark.pocket.terminal.TerminalLineBuffer
import dev.proxmark.pocket.tools.DeviceCapabilities
import dev.proxmark.pocket.tools.TagWorkflowEngine
import dev.proxmark.pocket.tools.WorkflowContext
import dev.proxmark.pocket.transport.BleDeviceInfo
import dev.proxmark.pocket.transport.BleScanner
import dev.proxmark.pocket.transport.HardwareLink
import dev.proxmark.pocket.transport.LocalAddresses
import dev.proxmark.pocket.transport.NetworkEndpoint
import dev.proxmark.pocket.transport.NetworkLossWatcher
import dev.proxmark.pocket.transport.NetworkProtocol
import dev.proxmark.pocket.transport.TransportKind
import dev.proxmark.pocket.transport.UsbAdapterChip
import dev.proxmark.pocket.transport.UsbAdapters
import dev.proxmark.pocket.transport.UsbReaderDevice
import dev.proxmark.pocket.transport.UsbSerialFinder
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** Said instead of writing when the reader is no longer the one a yes was asked about. */
internal const val READER_CHANGED = "The reader changed since you were asked, so nothing was done. Check it and try again."

/** A picture the client opened, such as an e-passport face or an NDEF image. */
data class Pm3Picture(val file: String, val title: String, val revision: Int = 0)

/** The serial adapter a USB connection goes through, and how its port is set. */
data class ActiveAdapter(val chip: UsbAdapterChip, val port: Int, val baudRate: Int)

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
    internal val session: Pm3SessionManager = Pm3SessionManager(appContext),
    // where the session's client writes pictures
    guiDir: File = Pm3Runtime(appContext).guiDir,
    // where command output is parsed: unusual output can keep a parser busy for seconds
    private val parsers: CoroutineDispatcher = Dispatchers.Default
) {
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal val radio = Radio(appContext)
    // tests put their own link here, they have no BLE reader to offer
    internal var openBleLink: (BleDeviceInfo) -> HardwareLink = { BleScanner.connect(appContext, it.address, it.name) }
    internal val lineBuffer = TerminalLineBuffer()
    internal val guidedLineBuffer = TerminalLineBuffer(maxLines = GUIDED_MAX_LINES)

    private var task: Job? = null
    private var probeJob: Job? = null
    private var disconnectJob: Job? = null
    private var startupJob: Job? = null
    private var execGeneration: Long = 0L
    /** Set while a screen has the reader through [holdReader], and tells it to stop. */
    private var holderStop: ((readerGone: Boolean) -> Unit)? = null
    // of the host tool [runHostTool] is running, for as long as that is what the app is busy with
    private var toolRun: Long? = null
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
    /** Connects a USB reader, asking Android's permission first where it is missing. */
    @Volatile var onConnectUsb: ((UsbReaderDevice) -> Unit)? = null
    @Volatile var onDemoExited: (() -> Unit)? = null

    // Connection & hardware state
    var peer by mutableStateOf<Peer?>(null)
    var activeUsbDevice by mutableStateOf<UsbDevice?>(null)
    /** Set while the USB device in use is a serial adapter rather than the Proxmark itself. */
    var activeAdapter by mutableStateOf<ActiveAdapter?>(null)
        private set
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
    /** The [error] of a connection that never opened, which therefore did not end either. */
    var connectError by mutableStateOf<String?>(null)
        private set
    /** The network reader in use while [transport] is [TransportKind.WIFI_TCP]. */
    var networkEndpoint by mutableStateOf<NetworkEndpoint?>(null)
        private set
    private val networkWatcher = NetworkLossWatcher(appContext)
    private var linkDroppedWhileConnecting = false
    private var verifyingLink = false
    private var verifyAfterCommand = false
    private var idleTail = ""

    /** "USB", "TCP", "UDP"… for the current link. */
    val linkLabel: String
        get() = networkEndpoint?.takeIf { transport == TransportKind.WIFI_TCP }?.protocol?.shortLabel
            ?: transport.shortLabel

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
                TransportKind.WIFI_TCP -> linkLabel.lowercase()
                else -> "pm3"
            }
            else -> "offline"
        }

    // Live terminal, waveform, tune, trace, smartphone-brain & guided workflow state
    var output by mutableStateOf("")
    var terminalLines by mutableStateOf<List<TerminalLine>>(emptyList())
    var terminalScreenStart by mutableStateOf(-1)
    var vocabulary by mutableStateOf<List<String>>(emptyList())
    var activeCommandLabel by mutableStateOf<String?>(null)
    /** The command line the client is running now, one part of a chain at a time. */
    var runningCommand by mutableStateOf<String?>(null)
        private set
    /** Set by the screen's model: something to say where the user is looking, not only in the output. */
    var onOutcome: ((String) -> Unit)? = null
    /** The client has ended and nothing has been sent to a new one yet. */
    var clientStopped = false
        private set
    /** What that command is asking, once its output has settled. */
    var inputPrompt by mutableStateOf<InputPrompt?>(null)
        private set
    /** Whether it would read a typed line. */
    var takesText by mutableStateOf(false)
        private set
    private var promptCheck: Job? = null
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
    /** The last trace table any command printed. */
    var traceTable by mutableStateOf(TraceTable())
    val traceFrames: List<TraceFrame> get() = traceTable.frames
    var showTraceTimeline by mutableStateOf(false)
    var workflow by mutableStateOf(WorkflowContext())
    var guidedLiveOutput by mutableStateOf("")
    var guidedLines by mutableStateOf<List<TerminalLine>>(emptyList())
    var telemetry by mutableStateOf(ProxmarkHardwareTelemetry())
    /** The client's plot window, as far as it has been exported. */
    var plotGraph by mutableStateOf<Pm3Graph?>(null)
    /** The picture window. */
    internal val gallery = PictureGallery(guiDir) { startOptions.incognito }
    /** The full plot window. */
    internal val plot = PlotSession(scope, SessionPlotClient(this))
    var flashPercent by mutableStateOf<Int?>(null)

    /** The client's preferences as it last reported them, or null before [loadClientPreferences]. */
    var clientPreferences by mutableStateOf<ClientPreferences?>(null)
        private set
    /** What the client refused about the last change, or why preferences cannot be read. */
    var preferencesError by mutableStateOf<String?>(null)
        private set
    /** A warning the client printed while taking the last change. */
    var preferencesNotice by mutableStateOf<String?>(null)
        private set
    var preferencesBusy by mutableStateOf(false)
        private set
    private var preferencesJob: Job? = null

    /** Set when the reader's firmware and this app's client do not match. */
    var firmwareWarning by mutableStateOf<FirmwareWarning?>(null)
        private set

    fun dismissFirmwareWarning() {
        firmwareReminder = firmwareWarning?.takeIf { hardwareConnected }
        firmwareWarning = null
    }

    private fun warningFor(mismatch: FirmwareMismatch) = FirmwareWarning(
        mismatch = mismatch,
        transport = transport,
        label = deviceName,
        endpoint = networkEndpoint.takeIf { transport == TransportKind.WIFI_TCP }
    )

    /** [port] is the reader a typed `hw connect` went to. */
    private fun noteFirmware(output: String, port: NetworkEndpoint? = null) {
        if (demo) return
        val mismatch = FirmwareMismatch.inspect(output) ?: return
        firmwareWarning = if (port == null) warningFor(mismatch) else {
            FirmwareWarning(mismatch, TransportKind.WIFI_TCP, port.label, endpoint = port)
        }
    }

    // the port named by a typed `hw connect`, empty when it names none
    // any protocol but TCP keeps its scheme, so that no firmware job takes it for a TCP reader
    private fun remembered(endpoint: NetworkEndpoint) = LastConnection(
        TransportKind.WIFI_TCP, endpoint.label,
        if (endpoint.protocol == NetworkProtocol.TCP) endpoint.host else endpoint.portSpec, endpoint.port
    )

    private fun typedPort(command: String) =
        command.substringAfter(" -p ", command.substringAfter(" --port ", "")).trim().substringBefore(' ')

    /** Set while the client waits for a reader to connect to this phone. */
    var listening by mutableStateOf<ListenState?>(null)
        private set
    // the reader connected to the phone, so there is no address to reach it at
    private var listenLink = false

    private val startOptionsStore = ClientStartOptionsStore(appContext)
    /** How the client is started, see [applyStartOptions]. */
    var startOptions by mutableStateOf(startOptionsStore.load())

    /** The running or last flash, reboot or memory dump, for the firmware screen. */
    val firmware = FirmwareStatus()
    /** What the reader last reported, to choose firmware for it. */
    var readerCapabilities by mutableStateOf<Pm3Capabilities?>(null)
    var hwVersionText by mutableStateOf<String?>(null)

    /** The wireless reader last tried, also when that failed, so it can still be flashed. */
    var attemptedConnection by mutableStateOf<LastConnection?>(null)
        private set

    // the Bluetooth or BLE reader the client was last linked to
    private var linkedAddress: String? = null

    // the network reader that refused to connect over its firmware, so it can still be flashed
    private var refusedReader: LastConnection? = null
    // the last wireless job that failed and where it went, so that trying that one again gets there
    private var failedRoute: Pair<Any, ReaderRoute>? = null
    // the readers that were plugged in next to the one a job was aimed at
    private val besideAimed = mutableMapOf<String, Set<String>>()
    /** The [error] of work that had no connection to end, such as a firmware job. */
    var unlinkedError by mutableStateOf<String?>(null)
        private set
    private var stopEndedClient = false
    private var endingClient = false
    private var quitAsked = false
    private var commandStartChars = 0L
    /** The post-connect `hw version` has reached the client, so a command has to wait for it. */
    private var probeSent = false

    // what an earlier attempt left to report or to retry no longer applies
    /** A way into a reader, kept so that a failed one can be offered again. */
    class ConnectAttempt(
        val kind: TransportKind,
        val firmwareHelp: Boolean,
        /** The phone called out to an address, which may be on a Wi-Fi without internet. */
        val byAddress: Boolean = false,
        val retry: () -> Unit
    )

    private var attempt: ConnectAttempt? = null
    /** What [connectError] is about, when it came from a connect. */
    var failedAttempt: ConnectAttempt? by mutableStateOf(null)
        private set
    /** A firmware warning that was put off, to be brought up again from the top bar. */
    var firmwareReminder: FirmwareWarning? by mutableStateOf(null)
        private set

    fun showFirmwareReminder() {
        firmwareWarning = firmwareReminder ?: return
        firmwareReminder = null
    }

    private fun newAttempt() {
        quitAsked = false
        // the address belongs to the attempt that named it, not to a later reader
        attemptedConnection = null
        attempt = null
        failedAttempt = null
        firmwareReminder = null
        error = null
        connectError = null
        unlinkedError = null
        refusedReader = null
        failedRoute = null
    }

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
                // raw, the client colours words of the message and a chunk may end inside a colour code
                val recent = idleTail + text
                idleTail = recent.takeLast(IDLE_TAIL_CHARS)
                if (LINK_LOST in ClientMessages.plain(recent)) {
                    idleTail = ""
                    // no new prompt follows while idle, so the client still looks connected.
                    // While connecting, this is the link that was just replaced.
                    if (!connecting && !flashing) lostConnection()
                }
            }
        }

        override fun onClientExit(code: Int) {
            scope.launch {
                // the client's windows went with it
                if (!demo) {
                    gallery.reset()
                    if (plot.onClientExit()) {
                        appendNotice("\u001B[33m[!] The client stopped, so pending plot changes were dropped.\u001B[0m\n")
                    }
                }
                handleClientExit()
            }
        }
    }

    init {
        session.observe(clientObserver)
        Pm3ForegroundService.onStopRequested = {
            // a bare cancel() here would be the coroutine's own, not the command's
            scope.launch { this@SessionController.cancel() }
        }
        Pm3ForegroundService.onBackgroundTimeLimit = {
            scope.launch {
                appendNotice(
                    "\u001B[33m[!] Android ended background protection after its daily limit. " +
                        "Keep the app open while long commands run.\u001B[0m\n"
                )
            }
        }
        startupJob = scope.launch {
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
                appendNotice("\u001B[31m[!] Engine initialization failed: ${t.message ?: t::class.java.simpleName}\u001B[0m\n")
                if (t is IOException) {
                    error = "The app could not unpack its files. Free some storage space, then close the app and open it again."
                    unlinkedError = error
                }
            }
        }
    }

    private var completionIndex: Map<String, CompletionCommand>? = null

    /** What could follow [line] at the console, with the commands the client offers now. */
    suspend fun complete(line: String): Completion {
        val available = session.vocabulary(onlyAvailable = true)
        return withContext(Dispatchers.IO) {
            val index = completionIndex ?: runCatching {
                session.commandsFile()?.let { CompletionIndex.parse(it.readText()) }
            }.getOrNull()?.also { completionIndex = it }
            val files = CompletionFiles(Pm3Resources.pm3Dir(appContext), Pm3Resources.shareDir(appContext))
            CommandCompleter(available, index.orEmpty(), files::list).complete(line)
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
            checkInput()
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
                    // a scan that finds nothing and the antenna test plot on the way; nobody asked
                    val scanning = activeCommandLabel?.let { (runningCommand ?: it).trim().startsWith("auto") }
                    // the antenna test's sweep is not fetched at all: it would take the card's trace's place
                    if (scanning == null && progress != null) return
                    if (scanning == true) refreshPlot() else {
                        showWaveformPlot = true
                        plot.onClientShow()
                        refreshPlot()
                    }
                }
                "hide" -> {
                    showWaveformPlot = false
                    plot.onClientHide()
                }
                else -> refreshPlot()
            }
            is Pm3Event.Picture -> gallery.onEvent(event)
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
        plot.onGraph(graph)
        val samples = graph.samples
        waveformSamples = if (samples.size <= WAVEFORM_MAX_SAMPLES) samples else samples.copyOf(WAVEFORM_MAX_SAMPLES)
        waveformDemodBits = graph.demod
    }

    /** `hw connect`, `hw disconnect` or a lost link can change the connection behind the UI's back. */
    private fun syncClientConnection(command: String = "") {
        if (demo || connecting || flashing || !session.hasNativeEngine) return
        val online = session.isConnected()
        val connects = command.startsWith("hw connect", ignoreCase = true)
        val port = typedPort(command)
        val endpoint = NetworkEndpoint.fromPortSpec(port)
        if (hardwareConnected && !online) {
            appendNotice("\u001B[33m[!] The client closed the connection to the reader.\u001B[0m\n")
            disconnect()
        } else if (online && (!hardwareConnected || endpoint != null && connects)) {
            // `hw connect` typed while connected moves the client; the old link is not needed
            if (hardwareConnected) {
                session.abortBridgeNonBlocking()
                // and what happens to the old reader must not end or flash this session
                activeUsbDevice = null
                peer = null
                reopenLink = null
                activeAdapter = null
                hwVersionText = null
                latency = null
            }
            // `--wait` turns the address around: the reader connected to the phone
            listenLink = connects && command.split(' ').any { it == "--wait" || it == "-w" }
            networkEndpoint = endpoint?.takeUnless { listenLink }
            attemptedConnection = networkEndpoint?.let(::remembered)
            activeDeviceLabel = when {
                listenLink && endpoint != null -> listenLabel(endpoint.port)
                else -> endpoint?.label ?: port.ifEmpty { "Proxmark" }
            }
            transport = TransportKind.WIFI_TCP
            isPm5 = session.isPm5()
            syncConnectedCapabilities(fromNative = true)
            syncForegroundService()
            if (endpoint != null) watchNetwork()
            schedulePostConnectTelemetryProbe()
        }
    }

    // No ping on a timer: a reader left running a simulation or sniff ends it on whatever arrives.
    // One that goes away while idle is found by the client's TCP keepalive.
    private fun watchNetwork() {
        networkWatcher.start { scope.launch { verifyNetworkLink() } }
    }

    // a network link can die with nothing to tell the client, so ask the reader
    private fun verifyNetworkLink() {
        if (!hardwareConnected || transport != TransportKind.WIFI_TCP || flashing || verifyingLink) return
        if (progress != null) {
            verifyAfterCommand = true
            return
        }
        verifyingLink = true
        val checked = networkEndpoint
        val link = disconnectJob
        scope.launch {
            try {
                var ping = session.execute(PING) {}
                // twice, a slow network can miss the one second the client waits
                if (!ping.ok && ping.status != Pm3Client.ABORTED) ping = session.execute(PING) {}
                // a ping a Stop dropped before it was sent says nothing about the reader
                val lost = !ping.ok && ping.status != Pm3Client.ABORTED
                // nor does one for a link that has since been replaced or is being flashed
                if (lost && hardwareConnected && !flashing && disconnectJob === link && networkEndpoint == checked) {
                    appendNotice("\u001B[33m[!] The reader stopped answering over the network.\u001B[0m\n")
                    lostConnection()
                }
            } catch (_: IOException) {
                // the client could not run, which the next command reports
            } finally {
                verifyingLink = false
            }
        }
    }

    private fun handleClientExit() {
        clientStopped = true
        if (demo || connecting || flashing) return
        if (hardwareConnected) {
            val line = (runningCommand ?: activeCommandLabel).orEmpty().trim().lowercase()
            val asked = endingClient || cancelRequested || quitAsked
            val writing = isWrite(line)
            appendNotice("\u001B[33m[!] The client stopped, so the reader was disconnected.\u001B[0m\n")
            disconnect()
            if (stopEndedClient) {
                error = "Stopping that command also closed the connection to the reader. Connect again to go on."
            } else if (!asked) {
                error = "The Proxmark client stopped unexpectedly, so the reader was disconnected. " +
                    "Connect again to go on." + if (writing) " $PARTLY_WRITTEN" else ""
            }
        }
        stopEndedClient = false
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
        terminalScreenStart = lineBuffer.clearedScreenStart
        val combined = output + chunk
        outputTotalChars += chunk.length
        output = if (combined.length > TERMINAL_MAX_CHARS) {
            combined.takeLast(TERMINAL_MAX_CHARS)
        } else {
            combined
        }
    }

    /**
     * Total characters ever appended to [output], only ever increasing — unlike [output] itself,
     * whose front [TERMINAL_MAX_CHARS] can truncate away. A caller that wants everything appended
     * since some earlier moment (e.g. a host tool run's own output) should snapshot this when
     * that moment starts, then pass it to [outputSliceFrom] rather than slicing [output] by a
     * plain string index, which would silently go stale once truncation shifts what index 0 means.
     */
    var outputTotalChars: Long by mutableStateOf(0L)
        private set

    /** Tells this process's [output] from that of one before it, which saved screen state can outlive. */
    val instanceId: String = java.util.UUID.randomUUID().toString()

    /** Slices [output] to show everything appended since [totalCharsAtStart] (an earlier
     *  [outputTotalChars] snapshot), correct even if truncation has since dropped some or all
     *  of it from the front — in that case this simply returns the whole current [output], which
     *  at that point *is* exactly "everything still kept since then". */
    fun outputSliceFrom(totalCharsAtStart: Long): String {
        // everything no longer there, whether truncated, cleared or left with the demo
        val dropped = outputTotalChars - output.length
        val start = (totalCharsAtStart - dropped).coerceIn(0L, output.length.toLong()).toInt()
        return output.substring(start)
    }

    /**
     * A line of the app's own. It goes below everything the client has printed, so it
     * cannot overwrite output wherever a script left the cursor.
     */
    /** A note about Stop or Force Reset, said in the guided console as well as the terminal. */
    private fun announce(text: String) {
        appendNotice(text)
        appendGuidedOutput(text)
    }

    fun appendNotice(text: String) {
        flushPendingOutput()
        lineBuffer.moveToEnd()
        if (output.isNotEmpty() && !output.endsWith("\n")) {
            output += "\n"
            outputTotalChars++
        }
        appendOutput(text.removePrefix("\n"))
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
            terminalScreenStart = -1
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
            lastWriteSucceeded = false,
            expected = null,
            verify = null,
            scanMissed = false,
            otherCardUid = null
        )
        lastDumpIntel = null
        lastAutoHarvestCount = 0
        knownVaultCard = null
        setGuidedOutput("")
    }

    // IDs a write has run from or over, kept on the phone: a card with one may be a copy, or half of one
    private fun cardNotes() = appContext.getSharedPreferences("pocket", Context.MODE_PRIVATE)
    private fun plainId(uid: String) = uid.filter(Char::isLetterOrDigit).uppercase()

    /** Whether a write ever ran from or over a card with [uid]. The demo keeps none. */
    fun wasWritten(uid: String): Boolean =
        !demo && plainId(uid) in cardNotes().getStringSet(WRITTEN_IDS, null).orEmpty()

    /** [what] is about to change a card, a command line or the name of the file a phone writes. */
    fun noteCardWritten(what: String) {
        workflow = workflow.copy(writtenSinceDump = true)
        if (demo) return
        val ids = listOfNotNull(workflow.lastHfDump?.uidOrId) +
            what.split(' ').mapNotNull { dev.proxmark.pocket.tools.TagParser.namedUid(it.trim('"', '\'')) }
        if (ids.isEmpty()) return
        val before = cardNotes().getStringSet(WRITTEN_IDS, null).orEmpty()
        cardNotes().edit().putStringSet(WRITTEN_IDS, before + ids.map(::plainId)).apply()
    }

    /** Loads a previously saved Vault dump for the currently scanned UID straight into Guided Flow. */
    fun loadKnownVaultDump(known: dev.proxmark.pocket.tools.KnownVaultCard) {
        val tag = workflow.detectedTag
        // the banner can outlive its card: its dump belongs to that UID only
        if (tag == null || !known.isOf(tag)) {
            knownVaultCard = null
            return
        }
        // as after a scan: `hf mf restore` needs a key file, which `csave` and imports do not leave
        val derived = if (known.keyFile == null && tag.family == dev.proxmark.pocket.tools.TagFamily.MIFARE_CLASSIC) {
            dev.proxmark.pocket.tools.VaultActions.keyFileBeside(known.dumpFile.absolutePath, tag.uidOrId)
        } else null
        // by name only where the name finds it: the person may have chosen a dump folder of their own
        val home = dev.proxmark.pocket.nativebridge.Pm3Resources.pm3Dir(appContext)
        fun kept(file: File) = if (file.parentFile == home) file.name else file.absolutePath
        val dump = kept(known.dumpFile)
        val keyFile = known.keyFile?.let(::kept) ?: derived
        // the dump already waiting to be copied stays as it was; another one starts afresh
        val same = workflow.lastHfDump?.let { File(it.dumpFile).name } == known.dumpFile.name
        workflow = workflow.copy(
            writtenSinceDump = wasWritten(tag.uidOrId) || workflow.writtenSinceDump && same,
            lastDumpFile = dump,
            ev1Dump = known.dumpFile.name.takeIf { known.dumpFile.length() == 1152L },
            lastKeyFile = keyFile ?: workflow.lastKeyFile,
            lastHfDump = dev.proxmark.pocket.tools.HfDumpArtifact(
                family = tag.family,
                title = tag.title,
                uidOrId = tag.uidOrId,
                dumpFile = dump,
                keyFile = keyFile,
                mifareSizeFlag = tag.mifareSizeFlag
            )
        )
        knownVaultCard = null
        analyzeDumpFileAsync(known.dumpFile)
        // said now, not only when the card has been written and found to be half a copy
        scope.launch {
            val advice = withContext(Dispatchers.IO) {
                dev.proxmark.pocket.tools.DumpIntelligence.analyzeFile(known.dumpFile)?.cloneRecommendation
            }
            if (advice != null && advice.startsWith("Not all of this card was read")) {
                appendGuidedOutput("\u001B[33m[!] $advice\u001B[0m\n")
                onOutcome?.invoke(advice)
            }
        }
    }

    /** Runs offline `< 5 ms` post-dump intelligence analysis on Dispatchers.IO. */
    fun analyzeDumpFileAsync(file: File?) {
        if (file == null || !file.isFile) {
            lastDumpIntel = null
            return
        }
        scope.launch {
            val report = withContext(Dispatchers.IO) { dev.proxmark.pocket.tools.DumpIntelligence.analyzeFile(file) }
            // another card or dump may have taken its place meanwhile
            if (workflow.lastDumpFile?.let { java.io.File(it).name } == file.name) lastDumpIntel = report
        }
    }

    /** Looks up whether a scanned UID already exists in `~/.proxmark3/` without blocking the UI thread. */
    fun checkKnownVaultUidAsync(uidCompact: String?, hasCurrentDump: Boolean) {
        if (uidCompact.isNullOrBlank() || hasCurrentDump) {
            knownVaultCard = null
            return
        }
        // the saved dump of this very ID is the one to offer: a newer one may be a read of its copy
        val saved = workflow.lastHfDump?.takeIf {
            it.uidOrId.replace(" ", "").equals(uidCompact.replace(" ", ""), ignoreCase = true)
        }
        scope.launch {
            val pm3Dir = dev.proxmark.pocket.nativebridge.Pm3Resources.pm3Dir(appContext)
            val found = withContext(Dispatchers.IO) {
                fun file(name: String) = File(name).takeIf { it.isAbsolute } ?: File(pm3Dir, name)
                val own = saved?.let { file(it.dumpFile) }?.takeIf { it.isFile }
                if (own != null) dev.proxmark.pocket.tools.KnownVaultCard(
                    uidCompact, own, saved.keyFile?.let { file(it) }?.takeIf { it.isFile }
                ) else dev.proxmark.pocket.tools.SmartKeyring.findExistingVaultCard(pm3Dir, uidCompact)
            }
            if (workflow.detectedTag?.uidOrId.equals(uidCompact, ignoreCase = true) && workflow.lastDumpFile == null) {
                knownVaultCard = found
            }
        }
    }

    fun plainOutputText(): String = lineBuffer.plainText()

    /** Feeds any hardware command output (`hw version`, `hw status`, `hw tune`, Diagnostics checks) into live telemetry & capabilities. */
    suspend fun ingestHardwareOutput(command: String, rawOutput: String) {
        if (rawOutput.isBlank()) return
        if (command.trim().startsWith("hw ver")) hwVersionText = rawOutput
        if (command.startsWith("hw ")) noteFirmware(rawOutput)
        val gen = execGeneration
        parseOffMain(gen, { telemetry }, { telemetry = it }) { HardwareTelemetryParser.ingest(it, rawOutput, command) }
        parseOffMain(gen, { workflow }, { workflow = it }) { TagWorkflowEngine.ingest(it, command, rawOutput) }
    }

    // [write]s what [parse], run off the main thread, makes of the state [read] gives: only while
    // [gen] is current, and parsed again if the state changed meanwhile, so no change is lost
    private suspend fun <T> parseOffMain(gen: Long, read: () -> T, write: (T) -> Unit, parse: (T) -> T) {
        while (execGeneration == gen) {
            val before = read()
            val after = withContext(parsers) { parse(before) }
            if (execGeneration == gen && read() == before) {
                write(after)
                return
            }
        }
    }

    // the handshake text says more than the capabilities do
    private suspend fun ingestHandshake(output: String) {
        if (output.isBlank()) return
        parseOffMain(execGeneration, { telemetry }, { telemetry = it }) {
            HardwareTelemetryParser.ingest(it, output, "connect")
        }
    }

    private fun syncConnectedCapabilities(fromNative: Boolean = session.hasNativeEngine) {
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
        telemetry = telemetry.copy(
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
        probeSent = false
        probeJob = scope.launch {
            delay(80)
            if (!hardwareConnected || busy || execGeneration != probeGen) return@launch
            probeSent = true
            runCatching {
                val res = session.execute("hw version") {}
                if (res.ok && hardwareConnected) ingestHardwareOutput("hw version", res.output)
            }
        }
    }

    fun syncForegroundService() {
        val waiting = listening
        if (hardwareConnected || waiting != null || flashing || (activeCommandLabel != null && !demo)) {
            val title = if (flashing) firmware.title ?: "Flashing Proxmark firmware"
            else "$deviceName ($linkLabel)"
            // the lock screen shows this, so no keys, passwords or passport data
            val running = activeCommandLabel?.takeUnless { flashing }?.let { commandName(runningCommand ?: it) }
            val detail = running?.let { if (cancelRequested) "Stopping: $it" else "Running: $it" }
                ?: "The flasher has a question. Open the app to answer.".takeIf { flashing && firmware.waitingForEnter }
                ?: waiting?.let { "Waiting for a reader on port ${it.port}" }
                ?: progress
                ?: "Connected — tap to open"
            val preferConnectedDevice = transport in setOf(
                TransportKind.USB_OTG,
                TransportKind.BLUETOOTH_CLASSIC,
                TransportKind.BLE,
                TransportKind.WIFI_TCP
            )
            Pm3ForegroundService.update(
                context = appContext,
                title = title,
                detail = detail,
                // the phone must stay awake to answer the reader, and Stop ends the wait
                busy = activeCommandLabel != null || waiting != null || flashing,
                preferConnectedDevice = preferConnectedDevice,
                // Stop does nothing while firmware is being written, so it is not offered then
                stoppable = waiting != null || !cancelRequested &&
                    if (flashing) firmware.oneShot || firmware.waitingForEnter else activeCommandLabel != null
            )
        } else {
            Pm3ForegroundService.stop(appContext)
        }
    }

    /** The command in [line] without its arguments. */
    private fun commandName(line: String): String {
        val one = line.trim().substringBefore(';').trim()
        if (one.startsWith("!")) return "a shell program"
        val words = one.split(Regex("\\s+"))
        val known = vocabulary.toHashSet()
        return (words.size downTo 2).map { words.take(it).joinToString(" ") }.firstOrNull { it in known }
            ?: words.first()
    }

    internal suspend fun awaitPendingDisconnect() {
        // the offline start closes the client first, which would stop a command already running
        startupJob?.join()
        while (true) {
            val pending = disconnectJob ?: return
            pending.join()
            // another disconnect during the wait left a newer job, waited for as well
            if (disconnectJob === pending) disconnectJob = null
        }
    }

    // a link that opens after the user gave up must not stay open
    internal suspend fun openLink(open: () -> HardwareLink): HardwareLink {
        var opened: HardwareLink? = null
        try {
            // a cancelled caller gets no result back from withContext, so keep hold of it
            withContext(Dispatchers.IO + NonCancellable) { opened = open() }
            currentCoroutineContext().ensureActive()
        } catch (e: CancellationException) {
            opened?.close()
            throw e
        }
        return checkNotNull(opened)
    }

    fun connectClassic(device: Peer, onLog: (String) -> Unit = {}) {
        cancelListen()
        if (busy || connected) return
        probeJob?.cancel()
        newAttempt()
        attempt = ConnectAttempt(TransportKind.BLUETOOTH_CLASSIC, false) { connectClassic(device, onLog) }
        clearOutput()
        peer = device
        activeDeviceLabel = device.name
        transport = TransportKind.BLUETOOTH_CLASSIC
        firmwareWarning = null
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
                linkedAddress = device.address
                syncConnectedCapabilities(fromNative = true)
                ingestHandshake(openRes.output)
                noteFirmware(openRes.output)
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

    /** [baudRate] is the UART speed for a serial adapter; a Proxmark's own port ignores it. */
    fun connectUsb(reader: UsbReaderDevice, onLog: (String) -> Unit = {}, baudRate: Int = UsbAdapters.DEFAULT_BAUD) {
        cancelListen()
        if (busy || connected) return
        // connecting pings the bootloader, which an old one answers by restarting into the half-written bootrom
        if (bootromAtRisk && reader.adapter == null) {
            notDone(bootromBlocker())
            return
        }
        probeJob?.cancel()
        newAttempt()
        attempt = ConnectAttempt(TransportKind.USB_OTG, reader.adapter == null) { connectUsbAgain(reader, onLog, baudRate) }
        clearOutput()
        val adapter = reader.adapter?.let { ActiveAdapter(it, reader.port, baudRate) }
        linkedAddress = null
        activeUsbDevice = reader.device
        activeAdapter = adapter
        activeDeviceLabel = reader.name
        transport = TransportKind.USB_OTG
        firmwareWarning = null
        connecting = true
        launchAction(onLog) {
            awaitPendingDisconnect()
            val link = openLink {
                UsbSerialFinder.open(appContext, reader.device, adapter?.baudRate ?: UsbAdapters.DEFAULT_BAUD, reader.port)
            }
            val start = System.nanoTime()
            if (session.hasNativeEngine) {
                val openRes = try {
                    session.openHardwareLink(
                        link = link,
                        onDisconnected = { scope.launch { lostConnection(onLog) } },
                        onChunk = { chunk -> enqueueStreamChunk(chunk) }
                    )
                } catch (e: IOException) {
                    // the wiring is fine when the reader answered with other firmware
                    if (e is Pm3ConnectException && FirmwareMismatch.inspect(e.output) != null) throw e
                    // over a UART the usual causes are the wiring, the speed and the firmware
                    throw adapter?.let { IOException(UsbAdapters.noAnswer(it.chip, it.baudRate, e.message), e) } ?: e
                }
                flushPendingOutput()
                latency = ((System.nanoTime() - start + 999_999) / 1_000_000).toInt().coerceAtLeast(1)
                isPm5 = session.isPm5()
                clientVersion = session.clientVersion()
                ensureVocabularyLoaded()
                syncConnectedCapabilities(fromNative = true)
                ingestHandshake(openRes.output)
                noteFirmware(openRes.output)
            } else {
                link.close()
                throw IOException("USB OTG requires the native Proxmark3 engine.")
            }
            // for USB the port is the adapter's serial port
            onLastConnectionSaved?.invoke(TransportKind.USB_OTG, reader.name, reader.vidPid, reader.port)
            connecting = false
            syncForegroundService()
            schedulePostConnectTelemetryProbe()
        }
    }

    // a reader that was plugged in again is a new device to Android, without the old one's permission
    private fun connectUsbAgain(reader: UsbReaderDevice, onLog: (String) -> Unit, baudRate: Int) {
        val same = UsbSerialFinder.connectedDevices(appContext)
            .filter { it.vidPid == reader.vidPid && it.port == reader.port }
        val now = same.firstOrNull { it.device.deviceName == reader.device.deviceName } ?: same.firstOrNull()
        if (now == null) {
            connectFailed("${reader.name} is not plugged in. Plug it in, then try again.")
            failedAttempt = ConnectAttempt(TransportKind.USB_OTG, firmwareHelp = false) {
                connectUsbAgain(reader, onLog, baudRate)
            }
            return
        }
        onConnectUsb?.invoke(now) ?: connectUsb(now, onLog, baudRate)
    }

    fun connectBle(device: BleDeviceInfo, onLog: (String) -> Unit = {}) {
        cancelListen()
        if (busy || connected) return
        probeJob?.cancel()
        newAttempt()
        attempt = ConnectAttempt(TransportKind.BLE, false) { connectBle(device, onLog) }
        clearOutput()
        activeDeviceLabel = device.name
        transport = TransportKind.BLE
        firmwareWarning = null
        attemptedConnection = LastConnection(TransportKind.BLE, device.name, device.address)
        connecting = true
        launchAction(onLog) {
            awaitPendingDisconnect()
            reopenLink = { openBleLink(device) }
            val link = openLink { openBleLink(device) }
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
                linkedAddress = device.address
                syncConnectedCapabilities(fromNative = true)
                ingestHandshake(openRes.output)
                noteFirmware(openRes.output)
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

    fun connectTcp(host: String, portNum: Int, onLog: (String) -> Unit = {}) =
        connectNetwork(NetworkEndpoint(NetworkProtocol.TCP, host, portNum), onLog)

    fun connectNetwork(endpoint: NetworkEndpoint, onLog: (String) -> Unit = {}) {
        cancelListen()
        if (busy || connected) return
        probeJob?.cancel()
        newAttempt()
        attempt = ConnectAttempt(TransportKind.WIFI_TCP, false, byAddress = true) { connectNetwork(endpoint, onLog) }
        clearOutput()
        networkEndpoint = endpoint
        linkedAddress = null
        activeDeviceLabel = endpoint.label
        transport = TransportKind.WIFI_TCP
        firmwareWarning = null
        attemptedConnection = remembered(endpoint)
        connecting = true
        launchAction(onLog) {
            awaitPendingDisconnect()
            val start = System.nanoTime()
            if (session.hasNativeEngine) {
                val openRes = session.openNetwork(endpoint) { chunk ->
                    enqueueStreamChunk(chunk)
                }
                flushPendingOutput()
                latency = ((System.nanoTime() - start + 999_999) / 1_000_000).toInt().coerceAtLeast(1)
                isPm5 = session.isPm5()
                clientVersion = session.clientVersion()
                ensureVocabularyLoaded()
                syncConnectedCapabilities(fromNative = true)
                ingestHandshake(openRes.output)
                noteFirmware(openRes.output)
            } else {
                throw IOException("Network connections require the native Proxmark3 engine.")
            }
            onLastConnectionSaved?.invoke(TransportKind.WIFI_TCP, endpoint.label, endpoint.portSpec, endpoint.port)
            connecting = false
            watchNetwork()
            syncForegroundService()
            schedulePostConnectTelemetryProbe()
        }
    }

    /** Waits for a reader to connect to this phone over TCP, like `proxmark3 -w`. */
    fun listenForReader(port: Int = NetworkProtocol.TCP.defaultPort, onLog: (String) -> Unit = {}) {
        if (busy || connected) return
        if (port !in 1..65535) {
            connectFailed("The port must be a number from 1 to 65535.")
            return
        }
        probeJob?.cancel()
        newAttempt()
        attempt = ConnectAttempt(TransportKind.WIFI_TCP, false) { listenForReader(port, onLog) }
        clearOutput()
        activeDeviceLabel = listenLabel(port)
        transport = TransportKind.WIFI_TCP
        firmwareWarning = null
        connecting = true
        listening = ListenState(port, LocalAddresses.current())
        syncForegroundService()
        networkWatcher.watch(onNetworkLost = {}, onChanged = { scope.launch { refreshListenAddresses() } })
        launchAction(onLog) {
            awaitPendingDisconnect()
            if (!session.hasNativeEngine) throw IOException("Network connections require the native Proxmark3 engine.")
            val openRes = session.listen(port) { chunk -> enqueueStreamChunk(chunk) }
            flushPendingOutput()
            listening = null
            listenLink = true
            // the time spent waiting says nothing about the link
            latency = null
            isPm5 = session.isPm5()
            clientVersion = session.clientVersion()
            ensureVocabularyLoaded()
            syncConnectedCapabilities(fromNative = true)
            ingestHandshake(openRes.output)
            noteFirmware(openRes.output)
            onLastConnectionSaved?.invoke(TransportKind.WIFI_TCP, "Listening on port $port", "$LISTEN_PREFIX$port", port)
            connecting = false
            watchNetwork()
            syncForegroundService()
            schedulePostConnectTelemetryProbe()
        }
    }

    fun cancelListen() {
        if (listening != null) disconnect()
    }

    /** The phone's addresses change with its networks. */
    fun refreshListenAddresses() {
        listening = listening?.copy(addresses = LocalAddresses.current())
    }

    private fun listenLabel(port: Int) = "Reader on port $port"

    fun startDemo() {
        if (busy || connected) return
        probeJob?.cancel()
        newAttempt()
        clearOutput()
        // it is about a real reader
        firmwareWarning = null
        demo = true
        // the real reader's pictures do not belong in the demo
        gallery.reset()
        plot.reset()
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
        // in line with the disconnects, so that leaving the demo closes it and a command waits for it
        val previous = disconnectJob
        disconnectJob = scope.launch {
            startupJob?.join()
            previous?.join()
            // left again meanwhile
            if (!demo) return@launch
            try {
                session.openDemo { chunk -> enqueueStreamChunk(chunk) }
                flushPendingOutput()
                clientVersion = session.clientVersion()
                ensureVocabularyLoaded()
            } catch (e: IOException) {
                appendNotice("\u001B[31m[!] ${e.message ?: "The demo could not start."}\u001B[0m\n")
            }
        }
    }

    /** [forget] when the person asked: a link that is only lost keeps the job, its dump and its source. */
    fun disconnect(forget: Boolean = false) {
        if (flashing || session.isFlashing) {
            val reason = if (firmware.oneShot) "The reader is busy. Stop the running job first."
            else "Firmware is being written. Wait for it to finish."
            appendNotice("\u001B[33m[!] $reason\u001B[0m\n")
            return
        }
        // a client waiting in accept(), or looking for a reader that left, only stops when killed
        val stopClient = listenLink || listening != null
        listenLink = false
        listening = null
        reopenLink = null
        networkWatcher.stop()
        networkEndpoint = null
        // a refused connect stays true until the next attempt
        if (firmwareWarning?.mismatch == FirmwareMismatch.SOURCE) firmwareWarning = null
        verifyAfterCommand = false
        idleTail = ""
        gallery.reset()
        flashPercent = null
        readerCapabilities = null
        hwVersionText = null
        probeJob?.cancel()
        probeJob = null
        // A host tool needs no reader. It stays what is running, so that Stop and typed input, which
        // the engine hands to it, are not taken for those of something started meanwhile.
        val tool = toolRun != null
        if (!tool) task?.cancel()
        // what a crashed client or a lost link printed last is still waiting
        flushPendingOutput()
        execGeneration++
        clearPendingOutput()
        session.abortBridgeNonBlocking()
        radio.close()
        legacyRadioConnected = false
        connecting = false
        flashing = false
        // the Enter above ends a command as if it had finished: its owner has to know it was cut short
        holderStop?.invoke(true)
        holderStop = null
        if (!tool) {
            progress = null
            activeCommandLabel = null
            cancelRequested = false
            endInput()
        }
        autopwnStage = null
        lastDumpIntel = null
        lastAutoHarvestCount = 0
        knownVaultCard = null
        peer = null
        activeUsbDevice = null
        activeAdapter = null
        activeDeviceLabel = null
        isPm5 = false
        latency = null
        transport = TransportKind.OFFLINE
        workflow = if (forget || demo) WorkflowContext()
        else workflow.copy(capabilities = WorkflowContext().capabilities, lastTraceProtocol = null)
        telemetry = ProxmarkHardwareTelemetry()
        setGuidedOutput("")
        liveTune = liveTune?.copy(active = false)
        val wasDemo = demo
        if (wasDemo) {
            demo = false
            lineBuffer.clear()
            terminalLines = emptyList()
            terminalScreenStart = -1
            output = ""
            liveTune = null
            waveformSamples = IntArray(0)
            waveformDemodBits = ByteArray(0)
            showWaveformPlot = false
            plotGraph = null
            plot.reset()
            traceTable = TraceTable()
            showTraceTimeline = false
            onDemoExited?.invoke()
        }
        syncForegroundService()
        // not under a tool, which it would stop as well; closing the client below ends its waiting too
        if (stopClient && !tool) session.killClient()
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
            else appendNotice("\n\u001B[33m[!] Force reset is disabled while firmware is being written.\u001B[0m\n")
            return
        }
        onLog("Transport force-reset.")
        // for whoever holds the reader this is a Stop
        holderStop?.invoke(false)
        // a host tool is stopped as well, and let go of whether or not it ends
        toolRun = null
        endClient()
        disconnect()
        // after disconnect(), which clears the guided console
        announce("\n\u001B[31m[!] Force reset requested — tearing down transport and resetting command state.\u001B[0m\n")
    }

    fun cancel(onLog: (String) -> Unit = {}) {
        // a Stop that arrives as the command ends, say from the notification, has nothing to stop
        if (!flashing && holderStop == null && progress == null && !connecting) return
        probeJob?.cancel()
        if (flashing) {
            // only stops the flasher while it asks before writing; reboot and dump runs stop any time
            val stops = firmware.oneShot || firmware.waitingForEnter
            if (stops) firmwareStopped = true
            session.cancel()
            if (!stops) onOutcome?.invoke(
                "Stop does nothing while firmware is being written. Keep the reader connected until it finishes."
            )
            appendFirmware(
                if (stops) "\n\u001B[33m[^C] Stopping…\u001B[0m\n"
                else "\n\u001B[33m[!] Stopping is ignored while firmware is being written.\u001B[0m\n"
            )
            return
        }
        if (holderStop != null) {
            stopHolder()
            return
        }
        if (activeCommandLabel != null && !connecting) {
            // a second Stop must not go on to drop the link, that is what Force Reset is for
            if (cancelRequested) return
            cancelRequested = true
            val running = (runningCommand ?: activeCommandLabel.orEmpty()).trim().lowercase()
            val script = scriptName(running)
            if (!demo && script != null) {
                // Enter ends only the line a command file is at, and the next ones go on writing
                if (isCommandFile(script)) {
                    endScript()
                    return
                }
                stopScriptAfterGrace()
            }
            if (!demo && onlyTheButtonStops(running)) onOutcome?.invoke(
                "This command only ends with the button on the reader. Press it there."
            )
            // a shell program reads no Enter either, so both are ended with the client
            val shell = running.startsWith("!")
            val ends = !demo && (shell || session.enterAnswers())
            announce(
                if (ends) {
                    stopEndedClient = hardwareConnected
                    "\n\u001B[33m[^C] " +
                        (if (shell) "A shell program cannot be asked to stop, so the client was ended. "
                        else "This command asks questions, so it was ended without pressing Enter, " +
                            "which would answer one. ") +
                        (if (hardwareConnected) "That closes the connection: connect again to go on."
                        else "The client starts again with the next command.") + "\u001B[0m\n"
                } else {
                    "\n\u001B[33m[^C] Stop requested… (tap Force Reset if the reader is stuck)\u001B[0m\n"
                }
            )
            // last: a client that has to be ended reports it, and disconnects, before this returns
            session.cancel()
            if (demo) {
                task?.cancel()
                toolRun = null
                progress = null
                activeCommandLabel = null
                cancelRequested = false
                autopwnStage = null
                liveTune = liveTune?.copy(active = false)
            }
            // the notification says it is stopping and no longer offers Stop
            syncForegroundService()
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

    private fun endScript() {
        val wasConnected = hardwareConnected
        endClient()
        disconnect()
        // after disconnect(), which clears the guided console
        announce(
            "\n\u001B[33m[^C] A script can carry on after Stop, so the client was ended. " +
                (if (wasConnected) "That closes the connection: connect again to go on."
                else "It starts again with the next command.") + "\u001B[0m\n"
        )
    }

    // many scripts listen for Enter and finish tidily; one that does not is ended
    // but not one that is asking: the grace starts over until the question has been answered
    private fun stopScriptAfterGrace() {
        val generation = execGeneration
        stopGrace?.cancel()
        stopGrace = scope.launch {
            do {
                delay(SCRIPT_STOP_GRACE_MS)
                if (!cancelRequested || activeCommandLabel == null || execGeneration != generation) return@launch
            } while (session.inputPrompt() != null)
            endScript()
        }
    }

    private var stopGrace: Job? = null

    private fun onlyTheButtonStops(command: String): Boolean =
        BUTTON_ONLY.any(command::startsWith) ||
            BUTTON_ONLY_HINT.containsMatchIn(dev.proxmark.pocket.terminal.AnsiParser.stripAnsi(outputSliceFrom(commandStartChars)))

    /** The script a `script run` names, also as the client takes it shortened, such as `sc r`. */
    private fun scriptName(command: String): String? {
        val words = command.split(Regex("\\s+"))
        val runs = words.size > 2 && words[0].length > 1 && "script".startsWith(words[0]) && "run".startsWith(words[1])
        return words.getOrNull(2)?.takeIf { runs }
    }

    // without an extension the client looks for a Lua script, then Python, and takes a .cmd last
    private fun isCommandFile(name: String): Boolean {
        if (name.endsWith(".cmd")) return true
        if (name.endsWith(".lua") || name.endsWith(".py")) return false
        fun listed(files: List<String>, extension: String) = files.any { it.equals("$name.$extension", ignoreCase = true) }
        return !listed(Pm3Resources.listLuaScripts(appContext), "lua") &&
            !listed(Pm3Resources.listPyScripts(appContext), "py") &&
            (listed(Pm3Resources.listCmdScripts(appContext), "cmd") || File("$name.cmd").isFile)
    }

    /**
     * Runs a screen's own client work as the running command: the reader counts as busy, the
     * screen stays on, the notification offers Stop and nothing else can be started. [onStop]
     * is told when a Stop arrives, then the client is asked to stop. It is also told, with
     * true, when the reader is disconnected under the work.
     */
    suspend fun <T> holdReader(label: String, onStop: (readerGone: Boolean) -> Unit, work: suspend () -> T): T {
        if (busy) throw IOException("Another command is running on the reader.")
        probeJob?.cancel()
        probeJob = null
        val generation = ++execGeneration
        holderStop = onStop
        progress = "Running $label…"
        activeCommandLabel = label
        cancelRequested = false
        endInput()
        syncForegroundService()
        try {
            return work()
        } finally {
            // a disconnect meanwhile has cleared all of it already
            if (execGeneration == generation) {
                holderStop = null
                progress = null
                activeCommandLabel = null
                cancelRequested = false
                syncForegroundService()
                // a network lost meanwhile could not be checked while the client was in use
                if (verifyAfterCommand) {
                    verifyAfterCommand = false
                    verifyNetworkLink()
                }
            }
        }
    }

    /**
     * Stop for the work of [holdReader]: one stop signal. It never goes further, so a second
     * tap cannot kill a client that is slow to answer.
     */
    fun stopHolder() {
        val stop = holderStop ?: return
        if (cancelRequested) return
        cancelRequested = true
        stop(false)
        session.cancel()
        announce("\n\u001B[33m[^C] Stop requested… (tap Force Reset if the reader is stuck)\u001B[0m\n")
        // the notification says it is stopping and no longer offers Stop
        syncForegroundService()
    }

    /** Reads the preferences with `prefs show --json` into [clientPreferences]. */
    fun loadClientPreferences(): Job? = runPreferences(null)

    /** Runs one `prefs set`, then reads the preferences back. */
    fun applyPreference(change: PreferenceChange): Job? {
        val command = try {
            change.command()
        } catch (e: IllegalArgumentException) {
            preferencesError = e.message
            preferencesNotice = null
            return null
        }
        return runPreferences(command)
    }

    private fun runPreferences(command: String?): Job? {
        val blocked = when {
            demo -> "Client settings are not part of the demo. Leave the demo first."
            !session.hasNativeEngine -> "This build does not include the Proxmark3 client."
            flashing -> "Wait for the firmware flash to finish."
            activeCommandLabel != null || connecting -> "Wait for the running command to finish, or stop it first."
            else -> null
        }
        if (blocked != null) {
            preferencesError = blocked
            preferencesNotice = null
            return null
        }
        val previous = preferencesJob
        preferencesBusy = true
        val job = scope.launch {
            var problem: String? = null
            var notice: String? = null
            try {
                previous?.join()
                awaitPendingDisconnect()
                if (command != null) {
                    // `prefs` always reports success, only the output tells
                    val result = session.execute(command) {}
                    val messages = ClientMessages.of(result.output)
                    problem = messages.errors.joinToString("\n").ifEmpty { null }
                        ?: result.error.takeUnless { result.ok }
                    notice = messages.warnings.joinToString("\n").ifEmpty { null }
                }
                val shown = session.execute("prefs show --json") {}
                val parsed = ClientPreferences.parse(shown.output)
                if (parsed != null) {
                    clientPreferences = parsed
                } else {
                    problem = problem ?: shown.error ?: "The client did not report its preferences. Try again."
                }
            } catch (e: IOException) {
                problem = e.message ?: "The client could not run."
            } finally {
                preferencesError = problem
                preferencesNotice = notice
                // a newer request keeps the flag up until it is done
                if (preferencesJob === coroutineContext[Job]) preferencesBusy = false
            }
        }
        preferencesJob = job
        return job
    }

    /**
     * Saves [options] and restarts the client so they apply, which disconnects the
     * reader. Returns why they cannot be applied now, or null.
     */
    fun applyStartOptions(options: ClientStartOptions): String? {
        if (options == startOptions) return null
        if (flashing) return "Wait for the firmware flash to finish."
        if (activeCommandLabel != null || connecting) return "Wait for the running command to finish, or stop it first."
        startOptionsStore.save(options)
        startOptions = options
        // incognito changes what the client loads
        clientPreferences = null
        if (demo) session.restartNativeClient() else restartOffline()
        return null
    }

    private fun restartOffline() {
        disconnect()
        val closing = disconnectJob
        disconnectJob = scope.launch {
            closing?.join()
            session.killClient()
            if (!connected && !connecting) runCatching { session.openOffline() }
        }
    }

    fun lostConnection(onLog: (String) -> Unit = {}) {
        // while flashing the link belongs to the flasher, and the reader drops it to restart
        if (flashing || !hardwareConnected && !connecting) return
        if (connecting) {
            // the connect attempt fails by itself, and says why
            linkDroppedWhileConnecting = true
            return
        }
        onLog("Connection closed.")
        val listened = listenLink
        // asked first: disconnect() forgets what was running
        val writing = isWrite((runningCommand ?: activeCommandLabel).orEmpty())
        disconnect()
        val closed = if (listened) "The reader disconnected. Listen again to let it connect."
        else "The reader connection closed. Check power, cable or wireless range and reconnect."
        error = if (writing) "$closed $PARTLY_WRITTEN" else closed
    }

    private fun isWrite(line: String): Boolean {
        val command = line.trim().lowercase()
        return (command.startsWith("hf ") || command.startsWith("lf ")) && CommandSafety.isDestructive(command)
    }

    // ends the client on purpose, so that its exit is not reported as a fault
    private fun endClient() {
        endingClient = true
        try {
            session.killClient()
        } finally {
            endingClient = false
        }
    }

    fun refreshWaveform(autoShow: Boolean = true) {
        // asking a client that has ended would start an empty one, and wipe the trace on the card
        if (clientStopped) return
        scope.launch {
            val graph = runCatching { session.graph() }.getOrNull()
            if (graph != null && graph.samples.isNotEmpty()) {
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
            peak = max(peak, r.mv)
            history.add(r.mv)
        }
        val trimmed = if (history.size > 120) history.takeLast(120) else history
        liveTune = current.copy(latestMv = latest, peakMv = peak, historyMv = trimmed)
        if (current.active) {
            antennaHaptics.onReading(latest, peak, hapticRadarEnabled)
        }
    }

    fun executeCommand(cmd: String, asked: Boolean = false) {
        val subCommands = splitChainedCommands(cmd)
        if (subCommands.isEmpty()) return
        // the client's own connect pings like the app's does, and takes shortened words
        if (bootromAtRisk && !demo && subCommands.any { HW_CONNECT.containsMatchIn(it.trim()) }) {
            notDone(bootromBlocker())
            return
        }
        // a command typed right after connecting must not lose the probe, and running it
        // afterwards could end a simulation: one still pending goes ahead of the command
        val probe = probeJob?.takeIf { it.isActive }
        var probeFirst = probe != null && !probeSent
        if (probeFirst) probe?.cancel()
        clientStopped = false
        val gen = ++execGeneration
        commandStartChars = outputTotalChars
        val header = "\u001B[1;36m[$promptTag] pm3 -->\u001B[0m $cmd\n"
        appendNotice(header)
        setGuidedOutput(header)

        val tuneCommand = subCommands.firstOrNull(TuneStreamParser::isLiveTune)
        val isTuneCmd = tuneCommand != null
        if (tuneCommand != null) {
            val band = if (tuneCommand.trim().startsWith("hf", ignoreCase = true)) "HF" else "LF"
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
                if (!probeFirst) probe?.join()
                val pm3Dir = dev.proxmark.pocket.nativebridge.Pm3Resources.pm3Dir(appContext)
                val combinedOutput = StringBuilder()
                // of the last command that printed a trace table, so no other output joins it
                var traceOutput = ""
                var lastSubCmd = subCommands.first()
                var lastRes = Pm3Result(0, "")
                // the reader a chain moved to, whatever ran after that
                var connectCmd: String? = null
                var verdict: Verdict? = null

                for ((idx, rawSub) in subCommands.withIndex()) {
                    if (execGeneration != gen || cancelRequested) break
                    // Automatically build the merged personal + Vault + default dictionary right before Smart Autopwn!
                    val sub = if (rawSub.contains(dev.proxmark.pocket.tools.SmartKeyring.SMART_DICT_NAME)) {
                        val built = withContext(Dispatchers.IO) {
                            runCatching { dev.proxmark.pocket.tools.SmartKeyring.buildSmartDictionary(pm3Dir) }.getOrNull()
                        }
                        if (built != null && built.totalKeys > 0) {
                            val note = "\u001B[36m[brain] Smart keyring ready: ${built.totalKeys} keys (${built.personalKeys} from your dumps and history tested first)\u001B[0m\n"
                            appendNotice(note)
                            appendGuidedOutput(note)
                            rawSub
                        } else {
                            rawSub.replace(dev.proxmark.pocket.tools.SmartKeyring.SMART_DICT_NAME, "mfc_default_keys")
                        }
                    } else rawSub
                    // Stop may have been tapped while the keyring was built
                    if (execGeneration != gen || cancelRequested) break

                    lastSubCmd = sub
                    if (subCommands.size > 1) {
                        progress = "Step ${idx + 1}/${subCommands.size}: $sub"
                        if (idx > 0) {
                            val sep = "\u001B[36m[→] $sub\u001B[0m\n"
                            appendNotice(sep)
                            appendGuidedOutput(sep)
                        }
                    }
                    val subIsTune = TuneStreamParser.isLiveTune(sub)
                    val subTrackHud = dev.proxmark.pocket.tools.AutopwnHudParser.shouldTrack(sub)
                    // a typed command may be any case; the client itself treats "hw"/"HW" alike
                    val subLower = sub.trim().lowercase()
                    // each tune has its own peak: an LF one says nothing about the HF antenna
                    if (subIsTune) {
                        liveTune = LiveTuneState(active = true, band = if (subLower.startsWith("hf")) "HF" else "LF")
                        tuneCarry.setLength(0)
                    }

                    runningCommand = sub
                    // recorded before it runs: a lost link or Force reset ends this before its output is read
                    if (TagWorkflowEngine.mayChangeCard(sub)) noteCardWritten(sub)
                    // kept after the command: the client's exit can be heard only once it is over
                    quitAsked = subLower.substringBefore(' ') in setOf("quit", "exit")
                    if (subLower.startsWith("hw connect")) connectCmd = sub
                    var probed: Pm3Result? = null
                    val first = "hw version".takeIf { probeFirst && !subLower.startsWith("hw ") }
                    probeFirst = false
                    val res = session.execute(TuneStreamParser.withNumbers(sub), first, { probed = it }) { chunk ->
                        enqueueStreamChunk(chunk, guidedGen = gen, isTuneCmd = subIsTune, trackHud = subTrackHud)
                    }
                    probed?.takeIf { it.ok && hardwareConnected && execGeneration == gen }
                        ?.let { ingestHardwareOutput("hw version", it.output) }
                    flushPendingOutput()
                    lastRes = res
                    if (!cancelRequested) CommandVerdict.of(sub, res.output, res.ok)?.let {
                        // a later step must not paper over one that failed
                        if (verdict?.ok != false) verdict = it
                    }
                    if (res.status == PM3_ETIMEOUT) verifyAfterCommand = true
                    if ("Annotation" in res.output) traceOutput = res.output
                    // a partial read still saves a dump, and only this output says what it is missing
                    // (also the dumps that `auto` and scripts make on the way)
                    if ("Saved" in res.output) {
                        withContext(Dispatchers.IO) { dev.proxmark.pocket.tools.DumpGaps.record(res.output) }
                    }
                    if (res.output.isNotEmpty()) {
                        combinedOutput.append(res.output)
                        if (!res.output.endsWith("\n")) combinedOutput.append('\n')
                    }
                    if (execGeneration == gen) {
                        if (subLower.startsWith("hw ver") && res.ok) hwVersionText = res.output
                        if (subLower.startsWith("hw ")) {
                            val connects = subLower.startsWith("hw connect")
                            // a new attempt starts with a clean slate
                            if (connects) firmwareWarning = null
                            noteFirmware(res.output, if (connects) NetworkEndpoint.fromPortSpec(typedPort(sub)) else null)
                        }
                        parseOffMain(gen, { telemetry }, { telemetry = it }) {
                            HardwareTelemetryParser.ingest(it, res.output, sub)
                        }
                        val before = workflow
                        parseOffMain(gen, { workflow }, { updated ->
                            workflow = updated.copy(
                                capabilities = updated.capabilities.copy(
                                    isPm5 = isPm5 || updated.capabilities.isPm5,
                                    hasRdv4Flash = session.hasFlash() || updated.capabilities.hasRdv4Flash,
                                    hasRdv4Smartcard = session.hasSmartcard() || updated.capabilities.hasRdv4Smartcard
                                )
                            )
                        }) { TagWorkflowEngine.ingest(it, sub, res.output, res.status, asked = asked) }
                        val note = TagWorkflowEngine.keptNote(before, workflow, sub, res.output, asked)
                        if (note != null && execGeneration == gen) {
                            val line = "\u001B[33m[!] $note\u001B[0m\n"
                            appendNotice(line)
                            appendGuidedOutput(line)
                        }
                    }
                    if (!res.ok) break
                }

                if (execGeneration == gen) {
                    if (!lastRes.ok && lastRes.error != null) {
                        val errLine = "\u001B[31m[!] ${lastRes.error}\u001B[0m\n"
                        appendNotice(errLine)
                        appendGuidedOutput(errLine)
                    }
                    if (output.isNotEmpty() && !output.endsWith("\n")) {
                        appendOutput("\n")
                    }
                    if (isTuneCmd) {
                        liveTune = liveTune?.copy(active = false)
                    }
                    verdict?.let { said ->
                        // only the check step compares what is read with what was written
                        val message = if (said.unchecked && workflow.expected != null) {
                            "Sent to the card. Check it with Verify Written Tag."
                        } else said.message
                        val line = "\u001B[${if (said.ok) 32 else 31}m[${if (said.ok) "+" else "!"}] $message\u001B[0m\n"
                        appendNotice(line)
                        appendGuidedOutput(line)
                        onOutcome?.invoke(message)
                    }
                    val fullOut = combinedOutput.toString()
                    val lowerLast = lastSubCmd.lowercase()
                    // whatever printed a trace table: `trace list`, `hf 14a list`, a script
                    val table = withContext(Dispatchers.Default) { TraceTimelineParser.parseTable(traceOutput) }
                    if (table.frames.isNotEmpty()) {
                        traceTable = table
                        showTraceTimeline = true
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
                            appendNotice(harvestMsg)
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
                        if (workflow.lastHfDump == null) lastDumpIntel = null
                        checkKnownVaultUidAsync(workflow.detectedTag?.uidOrId, hasCurrentDump = false)
                    }

                    // a closed card keeps its trace, which must not stay the one of an earlier capture
                    val needsGraphFetch = showWaveformPlot || waveformSamples.isNotEmpty() ||
                        lowerLast.startsWith("lf read") ||
                        lowerLast.startsWith("data ") ||
                        lowerLast.startsWith("lf sniff")
                    if (needsGraphFetch) {
                        val fetched = try {
                            session.graph()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                        // a client that was restarted has an empty buffer, which says nothing about the card's trace
                        fetched?.takeIf { it.samples.isNotEmpty() || showWaveformPlot }?.let { graph ->
                            showGraph(graph)
                            if (graph.samples.isNotEmpty() &&
                                (lowerLast.startsWith("lf read") || lowerLast.startsWith("data load") ||
                                    lowerLast.startsWith("data plot"))
                            ) {
                                showWaveformPlot = true
                            }
                        }
                    }
                    // ended by a disconnect meanwhile: the client may still be closing the old link
                    if (execGeneration != gen) return@launch
                    onResourcesChanged?.invoke()
                    syncClientConnection(connectCmd ?: lastSubCmd)
                }
            } catch (e: IOException) {
                flushPendingOutput()
                if (execGeneration == gen) {
                    val errLine = "\u001B[31m[!] ${e.message ?: "Command failed"}\u001B[0m\n"
                    appendNotice(errLine)
                    appendGuidedOutput(errLine)
                }
            } finally {
                flushPendingOutput()
                // after a disconnect these belong to whatever was started next
                if (execGeneration == gen) {
                    if (isTuneCmd) {
                        liveTune = liveTune?.copy(active = false)
                    }
                    autopwnStage = null
                    progress = null
                    activeCommandLabel = null
                    cancelRequested = false
                    endInput()
                }
                syncForegroundService()
                if (verifyAfterCommand) {
                    verifyAfterCommand = false
                    verifyNetworkLink()
                }
            }
        }
    }

    /**
     * Opens the reader for one flasher session: the device in use first, then, after
     * CMD_START_FLASH, the bootloader the reader comes back as. Android asks for
     * permission again for a device it has not seen. [otherReaders] were plugged in next
     * to it when the flash started.
     */
    internal fun openBootloaderUsbLink(
        initialDevice: UsbDevice,
        attempt: Int,
        requestedDeviceIds: MutableSet<Int>,
        otherReaders: Set<Int>,
        run: Int = readerJobs
    ): HardwareLink? {
        // the bootloader only speaks USB, so a serial adapter is never the reader here
        if (attempt == 0 && UsbSerialFinder.hasPermission(appContext, initialDevice) &&
            UsbSerialFinder.adapterOf(initialDevice) == null
        ) {
            return runCatching { UsbSerialFinder.open(appContext, initialDevice) }.getOrNull()
        }
        val start = System.currentTimeMillis()
        var toldToUnplug = false
        // the thread waiting here can outlive its job, and must leave the next one's reader alone
        while (System.currentTimeMillis() - start < BOOTLOADER_WAIT_MS && flashing && run == readerJobs) {
            val devices = UsbSerialFinder.connectedDevices(appContext).filter { it.adapter == null }
                .associateBy { it.device.deviceId }
            // the old device can linger for a moment while the reader restarts
            val lingering = initialDevice.deviceId.takeIf {
                attempt == 1 && System.currentTimeMillis() - start <= REBOOT_SETTLE_MS
            }
            val candidates = flashCandidates(devices.mapValues { it.value.isKnownProxmark }, otherReaders, lingering)
            // two to choose from: wait until only the right one is left
            if (candidates.size > 1 && !toldToUnplug) {
                toldToUnplug = true
                scope.launch { appendFirmware("\u001B[33m[flash] $UNPLUG_OTHERS\u001B[0m\n") }
            }
            val reader = candidates.singleOrNull()?.let(devices::getValue)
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

    /**
     * Changes when another reader would be reached than before: a yes to writing firmware
     * only holds while this stays the same.
     */
    val readerKey: Any
        get() = listOf(
            demo, hardwareConnected, activeDeviceLabel, transport, activeUsbDevice?.deviceId,
            UsbSerialFinder.connectedDevices(appContext).filter { it.adapter == null }.map { it.device.deviceId }.sorted()
        )

    /** Why the reader in use cannot be flashed or put into its bootloader, or null. */
    fun flashRefusal(): String? = when {
        demo -> null
        activeAdapter != null -> UsbAdapters.FLASH_REFUSED
        // such as a UART bridge that presents itself as CDC-ACM
        hardwareConnected && transport == TransportKind.USB_OTG && session.viaFpc() -> UsbAdapters.FLASH_REFUSED_UART
        else -> null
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
        job.platform?.let { FirmwarePreferences.setLastPlatform(appContext, it) }
        val options = job.options
        flash(job.target, job.tcpHost, job.tcpPort, names, job) {
            val bundle = if (job.source is FlashSource.Files) null else FirmwareBundle.load(appContext)
            val files = FirmwarePlanner.unpack(job.source, bundle, FirmwareBundle.unpackDirectory(appContext))
            // bundled images go by their own platform, not the general setting; see ProcessPm3Engine.flash
            Pm3FlashRequest(
                "", files.map { it.absolutePath }, options.unlockBootloader, options.force,
                options.skipFpga, options.skipBwm, platform = job.platform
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
            var prepared = withContext(Dispatchers.IO) { request() }
            // only the client that was writing may repair: an iCopy-X bootloader acks and drops what others send
            if (bootromAtRisk && FirmwarePreferences.bootromClientICopyX(appContext)) {
                prepared = prepared.copy(platform = "icopyx")
            }
            writingWithICopyX = prepared.platform?.let { it == "icopyx" } ?: iCopyX
            val result = when (route) {
                ReaderRoute.Demo -> session.flashOverTcp("demo", 18888, prepared, output)
                is ReaderRoute.Usb -> {
                    val requestedIds = mutableSetOf<Int>()
                    val others = readersBeside(route.device)
                    val run = readerJobs
                    session.closeAsync()
                    session.flashOverUsb(
                        { attempt -> openBootloaderUsbLink(route.device, attempt, requestedIds, others, run) },
                        prepared,
                        output
                    )
                }
                is ReaderRoute.Wireless -> {
                    requireWirelessFlashing(target)
                    requireNoFlashRefusal(prepared.copy(wireless = true))
                    // that answer was about the last reader the client was linked to, not one picked by itself
                    if (route.address != null && !route.address.equals(linkedAddress, ignoreCase = true)) {
                        throw IOException("Connect to that reader first, then flash it, or plug it in by USB.")
                    }
                    session.closeAsync()
                    session.flashWireless({ _ -> runCatching { route.open() }.getOrNull() }, prepared, output)
                }
                is ReaderRoute.Tcp -> {
                    requireWirelessFlashing(target)
                    val port = NetworkEndpoint(NetworkProtocol.TCP, route.host.trim(), route.port).portSpec
                    requireNoFlashRefusal(prepared.copy(port = port))
                    session.flashOverTcp(route.host, route.port, prepared, output)
                }
            }
            if (result.ok) {
                // this flash may be exactly what the warning (if any) was about
                firmwareWarning = null
                firmwareReminder = null
                // only the start-up code went on: the firmware is still the old one, or none
                val source = job?.source
                val bootromOnly = (source as? FlashSource.Bundled)?.parts == FlashParts.BOOTROM ||
                    (source as? FlashSource.Files)?.images?.all { it.elf.writesBootloader } == true
                if (bootromOnly) return@readerJob bootromWritten(source is FlashSource.Bundled)
                val next = listOfNotNull(
                    NextStep.CONNECT,
                    NextStep.START_STANDALONE.takeIf { job?.source is FlashSource.Standalone }
                )
                val howTo = if (NextStep.START_STANDALONE !in next) "" else
                    " To run the standalone mode, disconnect and hold the reader's button for about a second, " +
                        "or connect and tap Start the standalone mode."
                FirmwareStatus.Outcome(true, "Firmware flash finished. Reconnect to resume.$howTo", next = next)
            } else {
                failedJob(result, "Flash failed")
            }
        }
    }

    private fun bootromWritten(bundled: Boolean) = FirmwareStatus.Outcome(
        true,
        "The start-up code (bootrom) is written. The firmware itself has not been: " +
            if (bundled) "flash it now to finish the update." else "now flash your fullimage.elf to finish the update.",
        next = listOf(if (bundled) NextStep.FLASH_FULLIMAGE else NextStep.CHOOSE_IMAGE, NextStep.CONNECT)
    )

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
            // a Stop tapped before the client runs has nothing to hit
            if (firmwareStopped) return@readerJob stoppedEarly()
            val result = when (route) {
                ReaderRoute.Demo -> session.oneShotOverTcp("demo", 18888, operation, output)
                is ReaderRoute.Usb -> {
                    val requestedIds = mutableSetOf<Int>()
                    val others = readersBeside(route.device)
                    val run = readerJobs
                    session.closeAsync()
                    if (firmwareStopped) return@readerJob stoppedEarly()
                    session.oneShotOverBridge(
                        { attempt -> openBootloaderUsbLink(route.device, attempt, requestedIds, others, run) },
                        operation,
                        false,
                        output
                    )
                }
                is ReaderRoute.Wireless -> {
                    session.closeAsync()
                    if (firmwareStopped) return@readerJob stoppedEarly()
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

    private fun stoppedEarly() =
        FirmwareStatus.Outcome(false, "Stopped before it finished.", next = listOf(NextStep.RETRY))

    // the client's own messages say why, and what to do about it
    private fun failedJob(result: Pm3Result, fallback: String): FirmwareStatus.Outcome {
        val advice = FirmwareDiagnosis.explain(result.output)
        // every remedy that moves the cable or the button is wrong while the bootrom is half written
        // unless the bootrom was read back before the failure: then the remedy is safe to follow
        val output = AnsiParser.stripAnsi(result.output)
        val checked = "Not verified: " !in output &&
            ("Main firmware verified" in output || "Reset not sent" in output)
        // the interrupted-bootrom advice is the warning itself, which the page already shows in full
        val said = if (bootromAtRisk && !checked && advice != FirmwareDiagnosis.BOOTROM_INTERRUPTED) advice?.problem
        else advice?.message
        return FirmwareStatus.Outcome(
            false, said ?: result.error ?: fallback, next = advice?.next ?: listOf(NextStep.RETRY)
        )
    }

    /** Whether the client flashes and talks to an iCopy-X by default; see [setICopyX]. */
    val iCopyX: Boolean get() = session.iCopyX

    /** Switches the general client build. Takes effect on the next launch, killing the current one if it differs. */
    fun setICopyX(enabled: Boolean) {
        // a change closes the link, which a flash or a connect in flight needs
        if (busy) return
        scope.launch { session.setICopyX(enabled) }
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

    // taken before anything restarts: a flasher session never moves to one of these
    private fun readersBeside(device: UsbDevice): Set<Int> =
        UsbSerialFinder.connectedDevices(appContext).map { it.device.deviceId }.toSet() - device.deviceId

    /** How a firmware job reaches the reader. */
    private sealed interface ReaderRoute {
        data object Demo : ReaderRoute
        class Usb(val device: UsbDevice) : ReaderRoute
        /** [address] is set for a reader picked by itself rather than the one in use. */
        class Wireless(val address: String? = null, val open: () -> HardwareLink) : ReaderRoute
        class Tcp(val host: String, val port: Int) : ReaderRoute
    }

    private fun connectedNetworkRoute(): ReaderRoute.Tcp {
        val endpoint = networkEndpoint ?: throw IOException(
            "This reader connected to the phone, so there is no address to reach it at. Plug it in by USB."
        )
        if (endpoint.protocol != NetworkProtocol.TCP) {
            throw IOException(
                "Firmware jobs cannot run over ${endpoint.protocol.shortLabel}. Connect over TCP, or plug the reader in by USB."
            )
        }
        return ReaderRoute.Tcp(endpoint.host, endpoint.port)
    }

    /**
     * The wireless reader a job for the reader in use would go to although none is connected, or null
     * when it would go to USB. [attempt] is the job's source or one-shot operation.
     */
    fun wirelessCurrentReader(attempt: Any?): String? {
        if (demo || hardwareConnected) return null
        if (UsbSerialFinder.connectedDevices(appContext).any { it.isKnownProxmark }) return null
        refusedReader?.let { return it.label.takeUnless { attempt is FlashSource } }
        return when (val route = failedRoute?.takeIf { it.first == attempt }?.second) {
            is ReaderRoute.Tcp -> "${route.host}:${route.port}"
            is ReaderRoute.Wireless -> route.address ?: "the last wireless reader"
            else -> null
        }
    }

    @Throws(IOException::class)
    private fun readerRoute(target: FirmwareTarget, tcpHost: String, tcpPort: Int, attempt: Any?): ReaderRoute {
        if (demo) return ReaderRoute.Demo
        val route = when (target) {
            FirmwareTarget.Current -> {
                val wireless = reopenLink?.takeIf {
                    transport == TransportKind.BLUETOOTH_CLASSIC || transport == TransportKind.BLE
                }
                // a reader that failed to connect, or waits in the bootloader, can still be flashed
                val usb = activeUsbDevice
                    ?: if (hardwareConnected) null else {
                        val plugged = UsbSerialFinder.connectedDevices(appContext).filter { it.isKnownProxmark }
                        if (plugged.size > 1) throw IOException(if (bootromAtRisk) SET_OTHERS_ASIDE else UNPLUG_OTHERS)
                        plugged.firstOrNull()?.device
                    }
                // a refused TCP reader: the failed attempt's own disconnect() already reset
                // transport to OFFLINE, so only refusedReader still names it. A reboot or backup
                // may go there; the client never flashes a reader it did not accept
                val refusedTcp = refusedReader?.takeIf { !hardwareConnected && attempt !is FlashSource }
                val again = failedRoute?.takeIf { !hardwareConnected && it.first == attempt }?.second
                when {
                    usb != null -> ReaderRoute.Usb(usb)
                    wireless != null -> ReaderRoute.Wireless(open = wireless)
                    // the address the client is really on: the one typed last may name another reader
                    transport == TransportKind.WIFI_TCP -> connectedNetworkRoute()
                    refusedTcp != null -> ReaderRoute.Tcp(refusedTcp.address, refusedTcp.port)
                    again != null -> again
                    else -> throw IOException(
                        if (attempt is FlashSource && refusedReader != null) {
                            "The reader that was refused can't be flashed over Wi-Fi. Plug it in by USB."
                        } else if (UsbSerialFinder.connectedDevices(appContext).any { it.adapter != null }) {
                            UsbAdapters.FLASH_REFUSED
                        } else {
                            "Plug the reader in by USB, or connect it first." + unseenReaderAdvice()
                        }
                    )
                }
            }
            is FirmwareTarget.Usb -> ReaderRoute.Usb(pluggedIn(target.device))
            is FirmwareTarget.Bluetooth ->
                ReaderRoute.Wireless(target.peer.address) { runBlocking { radio.openClassicLink(target.peer) } }
            is FirmwareTarget.Ble ->
                ReaderRoute.Wireless(target.address) { openBleLink(BleDeviceInfo(target.name, target.address, 0)) }
            is FirmwareTarget.Tcp -> {
                // the field takes what the connect screen takes, "[v6]" and "host:port" included
                val typed = try {
                    NetworkEndpoint.parse(NetworkProtocol.TCP, target.host, target.port.toString())
                } catch (e: IllegalArgumentException) {
                    throw IOException(e.message ?: "Enter a valid host and TCP port (1–65535).")
                }
                if (typed.protocol != NetworkProtocol.TCP) {
                    throw IOException("Firmware jobs cannot run over ${typed.protocol.shortLabel}. Use TCP, or USB.")
                }
                ReaderRoute.Tcp(typed.host, typed.port)
            }
        }
        // the reader in use may be reached over its UART, where its bootloader never answers
        if (target == FirmwareTarget.Current ||
            route is ReaderRoute.Usb && route.device.deviceId == activeUsbDevice?.deviceId
        ) {
            flashRefusal()?.let { throw IOException(it) }
        }
        if (route is ReaderRoute.Usb && UsbSerialFinder.adapterOf(route.device) != null) {
            throw IOException(UsbAdapters.FLASH_REFUSED)
        }
        if (route is ReaderRoute.Usb && !UsbSerialFinder.hasPermission(appContext, route.device)) {
            onRequestUsbPermission?.invoke(route.device)
            throw IOException("Allow USB access, then try again.")
        }
        return route
    }

    // the reader a job was aimed at, which is a new device to Android after a restart or replug
    private fun pluggedIn(device: UsbDevice): UsbDevice {
        val present = UsbSerialFinder.connectedDevices(appContext)
        // by path, which like the id is new each time a device enumerates
        present.firstOrNull { it.device.deviceName == device.deviceName }?.let { return it.device }
        val beside = besideAimed[device.deviceName].orEmpty()
        return present.filter { it.isKnownProxmark && it.device.deviceName !in beside }.singleOrNull()?.device
            ?: throw IOException("That reader is no longer plugged in. Plug it in by itself and try again.")
    }

    // What the engine would refuse, asked while the link is still up: a refusal that comes back as
    // the flash's result counts as a finished flash, which disconnects.
    private suspend fun requireNoFlashRefusal(request: Pm3FlashRequest) {
        // reads the images
        withContext(Dispatchers.IO) { session.flashRefusal(request) }?.let { throw IOException(it) }
    }

    // a reader whose update was cut off may not show up at all until its button is held while plugging in
    private fun unseenReaderAdvice(): String = if (bootromAtRisk) "" else
        " If it is plugged in and does not show up: unplug it, hold its button while you plug it back in, " +
            "keep holding, and try again."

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
    // the bootrom was left half written, and nothing has shown since that it is whole
    var bootromAtRisk by mutableStateOf(FirmwarePreferences.bootromAtRisk(appContext))
        private set
    /** Set at start when the last run left a bootrom write unfinished, until it has been said. */
    var unfinishedBootrom by mutableStateOf(bootromAtRisk)
        private set

    fun dismissUnfinishedBootrom() {
        unfinishedBootrom = false
    }

    /**
     * Set after a bootrom was written while one was already at risk: whether that was the same
     * reader is for the user to say. Holds what else to tell them, or "".
     */
    var bootromQuestion by mutableStateOf(FirmwarePreferences.bootromQuestion(appContext).takeIf { bootromAtRisk })
        private set

    /** Why nothing connects while the bootrom is at risk: a written one may only await the user's answer. */
    fun bootromBlocker(): String =
        if (bootromQuestion == null) FirmwarePlanner.BOOTROM_UNFINISHED_BLOCKER
        else "Open the Firmware page and answer the question about your reader first."

    // kept on disk: after a repair that worked, a restart must not read as "did not finish"
    private fun askBootromQuestion(question: String?) {
        bootromQuestion = question
        FirmwarePreferences.setBootromQuestion(appContext, question)
    }

    fun answerBootromQuestion(sameReader: Boolean) {
        askBootromQuestion(null)
        if (sameReader) setBootromRisk(false)
    }

    // the client of the flash under way, kept with the warning if it writes the bootrom
    @Volatile private var writingWithICopyX = false

    /** The user says the reader here is not the one whose bootrom was left half written. */
    fun forgetBootromRisk() = setBootromRisk(false)

    private fun setBootromRisk(atRisk: Boolean) {
        bootromAtRisk = atRisk
        if (!atRisk) askBootromQuestion(null)
        if (!atRisk) unfinishedBootrom = false
        FirmwarePreferences.setBootromAtRisk(appContext, atRisk)
    }
    // counts flash, reboot and dump runs
    @Volatile private var readerJobs = 0

    private fun appendFirmware(text: String) {
        appendNotice(text)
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
        firmware.start(title, oneShot, job, operation, target)
        firmwareStopped = false
        readerJobs++
        appendFirmware("\u001B[1;33m[flash]\u001B[0m $intro\n")
        progress = if (oneShot) "$title…" else "Flashing firmware…"
        flashPercent = null
        activeCommandLabel = label
        cancelRequested = false
        flashing = true
        syncForegroundService()
        // a backup needs the client to itself, which ends the session with this reader
        val letsGo = operation is Pm3OneShot.DumpMemory && hardwareConnected
        // kept on disk from the first byte, in case the app is closed while it writes
        var wroteBootrom = false
        var unchecked = false
        var restVerified = false
        val flaggedBefore = bootromAtRisk
        var tail = ""
        val output: (String) -> Unit = { chunk ->
            if (operation == null && !demo) {
                tail = tail.takeLast(160) + chunk
                val seen = AnsiParser.stripAnsi(tail)
                if (!wroteBootrom && FirmwareDiagnosis.writesBootrom(seen)) {
                    wroteBootrom = true
                    // a new write makes the last one's question moot
                    FirmwarePreferences.setBootromQuestion(appContext, null)
                    // written here, not posted: a posted clear can land after the question this run asks
                    bootromQuestion = null
                    if (!FirmwarePreferences.bootromAtRisk(appContext)) {
                        FirmwarePreferences.setBootromClient(appContext, writingWithICopyX)
                    }
                    FirmwarePreferences.setBootromAtRisk(appContext, true)
                }
                if ("Not verified: " in seen) unchecked = true
                if ("Main firmware verified" in seen || "Reset not sent" in seen) restVerified = true
            }
            enqueueStreamChunk(chunk)
            scope.launch {
                val asked = firmware.waitingForEnter
                firmware.append(chunk)
                if (firmware.waitingForEnter != asked) syncForegroundService()
            }
        }
        task = scope.launch {
            var finished = false
            var outcome = FirmwareStatus.Outcome(false, "$title was interrupted.", next = listOf(NextStep.RETRY))
            val attempt: Any? = job?.source ?: operation
            try {
                awaitPendingDisconnect()
                val route = readerRoute(target, tcpHost, tcpPort, attempt)
                if (route is ReaderRoute.Usb) {
                    val name = route.device.deviceName
                    besideAimed[name] = UsbSerialFinder.connectedDevices(appContext).map { it.device.deviceName }.toSet() - name
                }
                outcome = run(route, output)
                finished = true
                failedRoute = attempt?.takeIf { !outcome.ok && (route is ReaderRoute.Tcp || route is ReaderRoute.Wireless) }
                    ?.let { it to route }
                // stopped on request: not a fault of the reader or the cable
                if (firmwareStopped && !outcome.ok) {
                    outcome = if (oneShot) {
                        stoppedEarly()
                    } else {
                        // offered again as it was asked for, never swapped for the bundled full image
                        FirmwareStatus.Outcome(
                            false,
                            "Stopped before anything was written. The reader waits in its old bootloader: " +
                                "flash the bootrom first, or replug it to leave it as it was.",
                            next = if (job == null) listOf(NextStep.FLASH) else listOfNotNull(
                                NextStep.FLASH_BOOTROM.takeIf { job.after(it) != null }, NextStep.RETRY
                            )
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                outcome = FirmwareStatus.Outcome(false, e.message ?: "$title failed", next = listOf(NextStep.RETRY))
                error = outcome.message
                if (!hardwareConnected) unlinkedError = error
            } finally {
                if (letsGo && finished) {
                    outcome = outcome.copy(
                        message = outcome.message + " The reader was disconnected for this, connect it again to go on.",
                        next = outcome.next + NextStep.CONNECT
                    )
                }
                // the bootrom went on and was read back, though something after it may have failed
                val bootromChecked = finished && wroteBootrom && !unchecked && (outcome.ok || restVerified)
                if (finished && wroteBootrom && unchecked && outcome.ok) {
                    val alone = NextStep.FLASH_FULLIMAGE in outcome.next || NextStep.CHOOSE_IMAGE in outcome.next
                    outcome = outcome.copy(
                        message = "Flashing finished, but this reader's old bootloader cannot read back what was " +
                            "written, so the start-up code (bootrom) is not checked." +
                            if (alone) " The firmware itself has not been written yet." else ""
                    )
                }
                // it may be another reader than the one whose write failed, so only the user can say
                if (flaggedBefore && (bootromChecked || (finished && wroteBootrom && outcome.ok))) {
                    askBootromQuestion(
                        if (unchecked) {
                            "This reader could not check the write, so only say yes if it is that reader and " +
                                "you have seen it start since."
                        } else ""
                    )
                } else if (bootromChecked) {
                    setBootromRisk(false)
                }
                val warning = FirmwareDiagnosis.BOOTROM_INTERRUPTED.message
                if (outcome.message == warning) setBootromRisk(true)
                // whatever the next try ran into, pulling the cable is still not the answer
                if (bootromAtRisk && !bootromChecked && !outcome.ok && outcome.message != warning) {
                    // without the sentences that send people to the cable
                    val again = outcome.message.split(". ").filterNot(CABLE_ADVICE::containsMatchIn)
                        .joinToString(". ").removeSuffix(".") + "."
                    val raised = outcome.message
                    val next = listOfNotNull(NextStep.RETRY, NextStep.FORCE.takeIf { it in outcome.next })
                    outcome = FirmwareStatus.Outcome(false, "$warning The last try: $again", next = next)
                    // the dialog must not keep the sentences the page dropped
                    if (error == raised) error = outcome.message
                    if (unlinkedError == raised) unlinkedError = outcome.message
                }
                // a fault elsewhere, such as in the full image, leaves only what was known before
                FirmwarePreferences.setBootromAtRisk(appContext, bootromAtRisk)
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
                endInput()
                // a run that failed half way may have closed the link without saying so
                val closed = hardwareConnected && session.hasNativeEngine && !session.isConnected()
                if (!demo && (finished || closed)) disconnect()
                syncForegroundService()
            }
        }
    }

    /**
     * Runs one bundled host tool (mfkey32, hitag2crack helpers, …) to completion as a standalone
     * process. Independent of the client/device link, so it can run whether or not a reader is
     * connected; its working directory is the user's workspace, same as every client command.
     */
    fun runHostTool(name: String, args: List<String>, onLog: (String) -> Unit = {}) {
        if (busy || flashing) return
        probeJob?.cancel()
        val label = (listOf(name) + args).joinToString(" ")
        appendNotice("\u001B[1;36m[tool]\u001B[0m $label\n")
        val gen = ++execGeneration
        toolRun = gen
        progress = "Running $name…"
        activeCommandLabel = name
        cancelRequested = false
        syncForegroundService()
        task = scope.launch {
            try {
                // the demo may still be starting, when the session does not know of it yet
                val res = if (demo) Pm3Result(-1, "", DEMO_HAS_NO_TOOLS)
                else session.runTool(name, args) { chunk -> enqueueStreamChunk(chunk) }
                flushPendingOutput()
                if (!res.ok) {
                    appendNotice(
                        if (cancelRequested) "\u001B[33m[^C] $name stopped.\u001B[0m\n"
                        else "\u001B[31m[-] ${res.error ?: "$name failed"}\u001B[0m\n"
                    )
                }
                onResourcesChanged?.invoke()
            } catch (e: IOException) {
                flushPendingOutput()
                appendNotice("\u001B[31m[-] ${e.message ?: "$name failed"}\u001B[0m\n")
                onLog("Failed • ${e.message ?: "$name failed"}")
            } finally {
                flushPendingOutput()
                // after a force reset these belong to whatever was started next
                if (toolRun == gen) {
                    toolRun = null
                    progress = null
                    activeCommandLabel = null
                    cancelRequested = false
                    endInput()
                }
                syncForegroundService()
            }
        }
    }

    /** Something that failed without a connection having ended, so the dialog must not say one did. */
    fun notDone(message: String) {
        error = message
        unlinkedError = message
    }

    /** Android's USB question was answered no; [retry] leads back to where it is asked. */
    fun usbRefused(message: String, retry: () -> Unit) {
        connectFailed(message)
        failedAttempt = ConnectAttempt(TransportKind.USB_OTG, firmwareHelp = false, retry = retry)
    }

    /** What was typed cannot be connected to; [retry] goes back to where it was typed. */
    fun addressRefused(message: String, retry: () -> Unit) {
        connectFailed(message)
        failedAttempt = ConnectAttempt(TransportKind.WIFI_TCP, firmwareHelp = false, retry = retry)
    }

    fun connectFailed(message: String) {
        failedAttempt = null
        connectError = message
        error = message
    }

    private fun attemptFailed(message: String) {
        connectFailed(message)
        failedAttempt = attempt
    }

    internal fun launchAction(onLog: (String) -> Unit = {}, action: suspend () -> Unit) {
        linkDroppedWhileConnecting = false
        task = scope.launch {
            try {
                action()
            } catch (e: IOException) {
                // an attempt the user gave up on has nothing left to report
                if (!isActive) return@launch
                val dropped = linkDroppedWhileConnecting
                val attempt = connecting
                // taken before disconnect() forgets the link
                val refused = (e as? Pm3ConnectException)?.let { FirmwareMismatch.inspect(it.output) }
                    ?.let(::warningFor)
                val wasLinked = hardwareConnected
                onLog("Failed • ${e.message ?: "No reply"}")
                disconnect()
                if (refused != null) {
                    firmwareWarning = refused
                    refusedReader = attemptedConnection?.takeIf { attempt && it.kind == TransportKind.WIFI_TCP }
                }
                val reason = e.message?.takeIf { it.isNotBlank() }
                    ?: "The reader stopped responding. Reconnect and try again."
                val message = if (dropped) "The reader link closed while connecting.\n$reason" else reason
                if (attempt) attemptFailed(message) else error = message
                if (!attempt && !wasLinked) unlinkedError = message
            } catch (_: SecurityException) {
                if (!isActive) return@launch
                onLog("Nearby devices permission required.")
                val attempt = connecting
                disconnect()
                val message = "Allow Nearby devices in Android settings to use Bluetooth."
                if (attempt) attemptFailed(message) else error = message
            } catch (e: CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                // Android's USB and Bluetooth calls can throw these when a device goes away
                // under them. One left uncaught here would end the app.
                if (!isActive) return@launch
                onLog("Failed • ${e.message ?: e::class.java.simpleName}")
                val attempt = connecting
                disconnect()
                val message = "The reader could not be reached. Reconnect it and try again."
                if (attempt) attemptFailed(message) else error = message
            }
        }
    }

    /**
     * Answers the running command: [text] as one line, Enter alone when empty. False
     * when nothing was sent, such as text for a command that is not asking.
     */
    fun sendInput(text: String): Boolean {
        if (activeCommandLabel == null) return false
        val line = text.trimEnd('\r', '\n').replace(Regex("[\r\n]+"), " ")
        flushPendingOutput()
        // Enter is how such a command is stopped, and whoever holds the reader has to hear of it
        if (holderStop != null && line.isEmpty()) {
            stopHolder()
            return true
        }
        if (!session.sendInput(line)) {
            if (line.isNotEmpty()) {
                val why = if (flashing && firmware.waitingForEnter) {
                    "Nothing was sent: any answer would start the flash. Press Enter to flash, or Stop to leave the reader as it is."
                } else {
                    "Nothing was sent: the running command is not asking for input."
                }
                appendNotice("\u001B[33m[!] $why\u001B[0m\n")
            }
            return false
        }
        if (flashing && firmware.waitingForEnter) {
            firmware.answered()
            // the notification still says there is a question, and still offers Stop
            syncForegroundService()
        }
        // the terminal does not echo, so show the answer where a desktop would
        val atLineStart = lineBuffer.cursorColumn == 0
        if (line.isNotEmpty()) appendOutput("\u001B[33m${if (atLineStart) "> " else ""}$line\u001B[0m\n")
        else if (!atLineStart) appendOutput("\n")
        // the script now does what the answer asked for, and gets its time for that
        if (stopGrace?.isActive == true) stopScriptAfterGrace()
        checkInput()
        return true
    }

    /** A key for the running command; arrows and Esc only for one that reads them. */
    fun sendKey(key: Pm3Key): Boolean {
        if (key == Pm3Key.ENTER) return sendInput("")
        if (activeCommandLabel == null || !session.sendKey(key)) return false
        checkInput()
        return true
    }

    fun sendEnter() {
        sendInput("")
    }

    // a question is only taken as one when the output stops after it
    private fun checkInput() {
        promptCheck?.cancel()
        inputPrompt = null
        if (activeCommandLabel == null) {
            takesText = false
            return
        }
        takesText = session.takesText()
        promptCheck = scope.launch {
            delay(InputPrompts.SETTLE_MS)
            inputPrompt = session.inputPrompt()
            takesText = session.takesText()
        }
    }

    private fun endInput() {
        promptCheck?.cancel()
        promptCheck = null
        inputPrompt = null
        takesText = false
        runningCommand = null
    }

    /** Tears down standalone test controllers (never called on the PocketApplication singleton). */
    fun shutdown() {
        Pm3ForegroundService.onStopRequested = null
        Pm3ForegroundService.onBackgroundTimeLimit = null
        Pm3ForegroundService.stop(appContext)
        networkWatcher.stop()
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
        private const val SCRIPT_STOP_GRACE_MS = 3_000L
        private const val WRITTEN_IDS = "written_card_ids"
        private val CABLE_ADVICE =
            Regex("replug|unplug|button|plug (it|the reader) back", RegexOption.IGNORE_CASE)
        private val HW_CONNECT = Regex("^hw\\s+(c|co|con\\w*)(\\s|$)", RegexOption.IGNORE_CASE)
        private const val DEMO_HAS_NO_TOOLS = "Host tools are not part of the demo. Leave the demo, then run it again."
        private const val PARTLY_WRITTEN =
            "The card may be only partly written: read it back before you use it."
        private val BUTTON_ONLY = listOf(
            "hf 15 sniff", "hf iclass sniff", "hf cryptorf sniff", "hf sniff", "lf em 4x50 brute"
        )
        // the client's ways of saying that Enter does nothing
        private val BUTTON_ONLY_HINT = Regex(
            "press(ing)? (the )?`?(pm3 )?button`? to (abort|quit|interrupt|stop|exit)|by pressing the pm3 button",
            RegexOption.IGNORE_CASE
        )
        private const val TERMINAL_MAX_CHARS = 65_536
        private const val GUIDED_MAX_CHARS = 16_384
        private const val GUIDED_MAX_LINES = 64
        private const val STREAM_FLUSH_INTERVAL_MS = 24L
        private const val PLOT_REFRESH_MS = 60L
        private const val WAVEFORM_MAX_SAMPLES = 65_536
        private const val BOOTLOADER_WAIT_MS = 25_000L
        private const val REBOOT_SETTLE_MS = 2_500L
        private const val UNPLUG_OTHERS = "More than one Proxmark is plugged in. Unplug the others to flash."
        // which to remove matters, so it is not worded as the cable advice that gets filtered out
        private const val SET_OTHERS_ASIDE = "More than one Proxmark is plugged in. " +
            "Leave the one whose write failed as it is, and disconnect the other one."
        private const val LINK_LOST = "Communicating with Proxmark3 device failed"
        private const val IDLE_TAIL_CHARS = 160
        private const val PM3_ETIMEOUT = -4
        // kept out of the client's history and logs, it runs on its own
        private const val PING = "@private hw ping"
        /** The saved address of a reader that connected to the phone, followed by the port. */
        const val LISTEN_PREFIX = "listen:"

        /**
         * The commands of a chain, at every ';' and line break outside quotes, so that each
         * gets its own result. A quoted ';' stays in its part, which [Pm3Client] refuses
         * rather than let the client run half a command: it splits there too.
         */
        internal fun splitChainedCommands(raw: String): List<String> {
            val out = mutableListOf<String>()
            val cur = StringBuilder()
            var quote: Char? = null
            for (ch in raw) {
                quote = Pm3Client.quoteAfter(quote, cur.lastOrNull(), ch)
                if ((ch == ';' || ch == '\n' || ch == '\r') && quote == null) {
                    val part = cur.toString().trim()
                    if (part.isNotEmpty()) out.add(part)
                    cur.setLength(0)
                } else {
                    cur.append(ch)
                }
            }
            val tail = cur.toString().trim()
            if (tail.isNotEmpty()) out.add(tail)
            return out
        }
    }
}

/**
 * The ids of the plugged-in devices a flasher session could be for; it opens one only when there is
 * exactly one. [present] says for each whether it is a known Proxmark. [others] were plugged in next
 * to the reader when the flash started. [lingering] is the reader's old id while it may not have
 * left yet. A device of unknown kind only counts when nothing else is plugged in.
 */
internal fun flashCandidates(present: Map<Int, Boolean>, others: Set<Int>, lingering: Int?): Set<Int> {
    val free = present.filterKeys { it !in others && it != lingering }
    return free.filterValues { it }.keys.ifEmpty { if (present.size == 1) free.keys else emptySet() }
}
