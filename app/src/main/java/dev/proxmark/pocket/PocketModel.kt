package dev.proxmark.pocket

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.nativebridge.Pm3SessionManager
import dev.proxmark.pocket.nativebridge.WorkspaceEntry
import dev.proxmark.pocket.terminal.AnsiParser
import dev.proxmark.pocket.terminal.TerminalLine
import dev.proxmark.pocket.terminal.TerminalLineBuffer
import dev.proxmark.pocket.terminal.TerminalMacro
import dev.proxmark.pocket.terminal.TerminalMacroStore
import dev.proxmark.pocket.tools.DeviceCapabilities
import dev.proxmark.pocket.tools.DumpInspector
import dev.proxmark.pocket.tools.KeyDictionaryStore
import dev.proxmark.pocket.tools.KeyDictionarySummary
import dev.proxmark.pocket.tools.MifareDumpSummary
import dev.proxmark.pocket.tools.ParamFileKind
import dev.proxmark.pocket.tools.SavedTag
import dev.proxmark.pocket.tools.StructuredDump
import dev.proxmark.pocket.tools.TagWalletStore
import dev.proxmark.pocket.tools.TagWorkflowEngine
import dev.proxmark.pocket.tools.ToolCatalog
import dev.proxmark.pocket.tools.ToolCategory
import dev.proxmark.pocket.tools.WorkflowContext
import dev.proxmark.pocket.transport.BleDeviceInfo
import dev.proxmark.pocket.transport.BleScanner
import dev.proxmark.pocket.transport.TransportKind
import dev.proxmark.pocket.transport.UsbReaderDevice
import dev.proxmark.pocket.transport.UsbSerialFinder
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray

enum class Page(val title: String, val icon: Int) {
    DEVICE("Device", R.drawable.ic_developer_board),
    TOOLS("Tools", R.drawable.ic_tools),
    COMMANDS("Terminal", R.drawable.ic_commands),
    HISTORY("History", R.drawable.ic_history),
    GUIDE("Guide", R.drawable.ic_help_outline)
}

enum class Theme { System, Light, Dark }
enum class Picker { NONE, PERMISSION, OFF, UNAVAILABLE, PAIRED }
enum class PickerTab(val label: String) {
    CLASSIC("Blue Shark"),
    USB("USB OTG"),
    BLE("BLE (PM5)"),
    TCP("Wi-Fi / TCP")
}

data class LastConnection(
    val kind: TransportKind,
    val label: String,
    val address: String,
    val port: Int = 18888
) {
    fun toPickerTab(): PickerTab = when (kind) {
        TransportKind.BLUETOOTH_CLASSIC -> PickerTab.CLASSIC
        TransportKind.USB_OTG -> PickerTab.USB
        TransportKind.BLE -> PickerTab.BLE
        TransportKind.WIFI_TCP -> PickerTab.TCP
        else -> PickerTab.CLASSIC
    }
}

class PocketModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("pocket", Context.MODE_PRIVATE)
    private val history = History(prefs)
    private val walletStore = TagWalletStore(prefs)
    private val macroStore = TerminalMacroStore(prefs)
    private val radio = Radio(app)
    private val ownsSession = app !is PocketApplication
    internal val session = (app as? PocketApplication)?.sessionManager ?: Pm3SessionManager(app)
    private val lineBuffer = TerminalLineBuffer()
    private var task: Job? = null
    private var disconnectJob: Job? = null
    private var execGeneration: Long = 0L
    private var stopBleScan: (() -> Unit)? = null
    private var legacyRadioConnected = false

    var theme by mutableStateOf(Theme.valueOf(prefs.getString("theme", "System")!!))
        private set
    var page by mutableStateOf(Page.DEVICE)
        private set
    var test by mutableStateOf<TestKind?>(null)
        private set
    var result by mutableStateOf<Report?>(null)
        private set
    var picker by mutableStateOf(Picker.NONE)
        private set
    var pickerTab by mutableStateOf(PickerTab.CLASSIC)
        private set
    var paired by mutableStateOf(emptyList<Peer>())
        private set
    var usbDevices by mutableStateOf(emptyList<UsbReaderDevice>())
        private set
    var bleDevices by mutableStateOf(emptyList<BleDeviceInfo>())
        private set
    var bleScanning by mutableStateOf(false)
        private set
    var tcpHost by mutableStateOf(prefs.getString("tcp_host", "192.168.4.1") ?: "192.168.4.1")
    var tcpPort by mutableStateOf(prefs.getString("tcp_port", "18888") ?: "18888")
    var lastConnection by mutableStateOf(loadLastConnection())
        private set

    var peer by mutableStateOf<Peer?>(null)
        private set
    var activeUsbDevice by mutableStateOf<UsbDevice?>(null)
        private set
    var activeDeviceLabel by mutableStateOf<String?>(null)
        private set
    var transport by mutableStateOf(TransportKind.OFFLINE)
        private set
    var isPm5 by mutableStateOf(false)
        private set
    var clientVersion by mutableStateOf("Iceman")
        private set
    var resourcesReady by mutableStateOf(false)
        private set
    var extractingResources by mutableStateOf(false)
        private set
    var extractedFileCount by mutableStateOf(0)
        private set
    var flashing by mutableStateOf(false)
        private set

    var connecting by mutableStateOf(false)
        private set
    var progress by mutableStateOf<String?>(null)
        private set
    var latency by mutableStateOf<Int?>(null)
        private set
    var demo by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
    var reports by mutableStateOf(history.load())
        private set
    private var examples by mutableStateOf(emptyList<Report>())
    val visibleHistory get() = if (demo) examples else reports

    val hardwareConnected get() = activeDeviceLabel != null && !connecting && !demo
    val connected get() = demo || hardwareConnected
    val deviceName get() = activeDeviceLabel ?: peer?.name ?: if (demo) "PM3_RDV4.0" else "Proxmark"
    val busy get() = progress != null || connecting
    val detail get() = result != null || test != null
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

    // Legacy quick-check controls preserved for compatibility
    var command by mutableStateOf(TestKind.LINK)
        private set
    var pingCount by mutableStateOf(1)
        private set

    // Interactive terminal state
    var output by mutableStateOf("")
        private set
    var terminalLines by mutableStateOf<List<TerminalLine>>(emptyList())
        private set
    var terminalWordWrap by mutableStateOf(true)
    var terminalFontSizeSp by mutableStateOf(prefs.getInt("term_font_sp", 12).coerceIn(10, 18))
        private set
    var terminalMacros by mutableStateOf(macroStore.load())
        private set
    var terminalInput by mutableStateOf("")
    var commandHistory by mutableStateOf(loadCommandHistory())
        private set
    private var historyCursor = -1
    var vocabulary by mutableStateOf<List<String>>(emptyList())
        private set
    var activeCommandLabel by mutableStateOf<String?>(null)
        private set
    var cancelRequested by mutableStateOf(false)
        private set

    // Live RF tune gauge, LF oscilloscope (GraphBuffer + DemodBuffer) & Visual RF Trace Timeline
    var liveTune by mutableStateOf<LiveTuneState?>(null)
        private set
    var waveformSamples by mutableStateOf(IntArray(0))
        private set
    var waveformDemodBits by mutableStateOf(ByteArray(0))
        private set
    var showWaveformPlot by mutableStateOf(false)
    var traceFrames by mutableStateOf<List<TraceFrame>>(emptyList())
        private set
    var showTraceTimeline by mutableStateOf(false)

    // Tools, Guided Workflow, Saved Tag Wallet, Lua scripts & Workspace Vault state
    var toolCategory by mutableStateOf(ToolCategory.GUIDED)
    var toolSearch by mutableStateOf("")
    var showAllHardwareTools by mutableStateOf(false)
    var workflow by mutableStateOf(WorkflowContext())
        private set
    var guidedLiveOutput by mutableStateOf("")
        private set
    var savedTags by mutableStateOf(walletStore.load())
        private set
    private var demoSavedTags by mutableStateOf<List<SavedTag>>(emptyList())
    val visibleSavedTags: List<SavedTag> get() = if (demo) demoSavedTags else savedTags
    var luaScripts by mutableStateOf<List<String>>(emptyList())
        private set
    var cmdScripts by mutableStateOf<List<String>>(emptyList())
        private set
    var savedDumps by mutableStateOf<List<String>>(emptyList())
        private set
    var savedKeys by mutableStateOf<List<String>>(emptyList())
        private set
    var savedTraces by mutableStateOf<List<String>>(emptyList())
        private set
    var dictionaries by mutableStateOf<List<String>>(emptyList())
        private set
    var keyDictionarySummaries by mutableStateOf<List<KeyDictionarySummary>>(emptyList())
        private set
    var workspacePath by mutableStateOf("")
        private set
    var workspaceEntries by mutableStateOf<List<WorkspaceEntry>>(emptyList())
        private set
    var previewFile by mutableStateOf<WorkspaceEntry?>(null)
        private set
    var previewContent by mutableStateOf("")
        private set
    var previewBytes by mutableStateOf<ByteArray?>(null)
        private set
    var previewDumpSummary by mutableStateOf<MifareDumpSummary?>(null)
        private set
    var previewStructuredDump by mutableStateOf<StructuredDump?>(null)
        private set

    init {
        Pm3ForegroundService.onStopRequested = {
            viewModelScope.launch { cancel() }
        }
        viewModelScope.launch {
            try {
                session.ensureReady { count ->
                    viewModelScope.launch {
                        extractingResources = true
                        extractedFileCount = count
                    }
                }
                extractingResources = false
                if (!ownsSession && session.isConnected() && !session.isDemoActive) {
                    // Reattach seamlessly to an active process-scoped hardware link after Activity recreation.
                    transport = session.currentTransport
                    isPm5 = session.isPm5()
                    activeDeviceLabel = lastConnection?.label ?: session.currentTransport.label
                    syncConnectedCapabilities(fromNative = session.hasNativeEngine)
                    syncForegroundService()
                } else if (!session.isConnected() && !session.isDemoActive) {
                    session.openOffline()
                }
                clientVersion = session.clientVersion()
                vocabulary = session.vocabulary(onlyAvailable = false)
                refreshResourcesState()
                resourcesReady = true
            } catch (t: Throwable) {
                extractingResources = false
                clientVersion = "Unavailable"
                resourcesReady = false
                appendOutput("\u001B[31m[!] Engine initialization failed: ${t.message ?: t::class.java.simpleName}\u001B[0m\n")
            }
        }
    }

    fun refreshResourcesState() {
        val app = getApplication<Application>()
        luaScripts = Pm3Resources.listLuaScripts(app)
        cmdScripts = Pm3Resources.listCmdScripts(app)
        savedDumps = Pm3Resources.listDumps(app)
        savedKeys = Pm3Resources.listKeyFiles(app)
        savedTraces = Pm3Resources.listTraces(app)
        dictionaries = Pm3Resources.listDictionaries(app)
        keyDictionarySummaries = KeyDictionaryStore.listDictionaries(File(Pm3Resources.pm3Dir(app), "dictionaries"))
        workspaceEntries = Pm3Resources.listWorkspace(app, workspacePath)
    }

    fun filesForParam(kind: ParamFileKind): List<String> = when (kind) {
        ParamFileKind.DUMP -> (listOfNotNull(workflow.lastDumpFile) + savedDumps).distinct()
        ParamFileKind.KEY -> (listOfNotNull(workflow.lastKeyFile) + savedKeys).distinct()
        ParamFileKind.DICTIONARY -> dictionaries
        ParamFileKind.TRACE -> savedTraces
        ParamFileKind.NONE -> emptyList()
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

    fun startGuidedScan(scanCmd: String = "auto") {
        page = Page.TOOLS
        toolCategory = ToolCategory.GUIDED
        toolSearch = ""
        test = null
        result = null
        refreshResourcesState()
        if (connected) {
            runTerminalCommand(scanCmd, switchToTerminal = false)
        }
    }

    fun openWorkspaceDir(relativePath: String) {
        workspacePath = relativePath
        workspaceEntries = Pm3Resources.listWorkspace(getApplication(), workspacePath)
    }

    fun navigateWorkspaceUp() {
        if (workspacePath.isEmpty()) return
        val idx = workspacePath.lastIndexOf('/')
        openWorkspaceDir(if (idx <= 0) "" else workspacePath.substring(0, idx))
    }

    fun previewWorkspaceEntry(entry: WorkspaceEntry) {
        if (entry.isDirectory) {
            openWorkspaceDir(entry.relativePath)
            return
        }
        previewFile = entry
        previewBytes = null
        previewDumpSummary = null
        previewStructuredDump = null
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val text = Pm3Resources.formatPreview(entry.file)
                val bytes = DumpInspector.readDumpBytes(entry.file)
                val structured = bytes?.let { DumpInspector.inspectAnyBytes(it) }
                Triple(text, bytes, structured)
            }
            if (previewFile?.file == entry.file) {
                previewContent = loaded.first
                previewBytes = loaded.second
                previewStructuredDump = loaded.third
                previewDumpSummary = (loaded.third as? StructuredDump.Mifare)?.summary
            }
        }
    }

    fun closePreview() {
        previewFile = null
        previewContent = ""
        previewBytes = null
        previewDumpSummary = null
        previewStructuredDump = null
    }

    fun otherDumpFiles(excluding: File): List<File> {
        val base = Pm3Resources.pm3Dir(getApplication())
        val exts = setOf("bin", "eml", "mfd", "dump")
        return base.listFiles().orEmpty()
            .filter {
                it.isFile &&
                    it.extension.lowercase() in exts &&
                    it.absolutePath != excluding.absolutePath &&
                    !it.name.contains("key", ignoreCase = true)
            }
            .sortedByDescending { it.lastModified() }
            .take(20)
    }

    fun saveModifiedDump(suggestedName: String, bytes: ByteArray, cloneCommand: String? = null): File? {
        val safeName = suggestedName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "edited_dump.bin" }
        val base = Pm3Resources.pm3Dir(getApplication())
        base.mkdirs()
        val target = File(base, safeName)
        val saved = runCatching {
            target.writeBytes(bytes)
            refreshResourcesState()
            target
        }.getOrNull()
        if (saved != null && !cloneCommand.isNullOrBlank()) {
            closePreview()
            runTerminalCommand(cloneCommand, switchToTerminal = true)
        }
        return saved
    }

    fun createKeyDictionary(rawName: String, initialKeys: String): File? {
        val dictDir = File(Pm3Resources.pm3Dir(getApplication()), "dictionaries")
        val file = runCatching {
            val f = KeyDictionaryStore.createDictionary(dictDir, rawName)
            if (initialKeys.isNotBlank()) KeyDictionaryStore.addKeys(f, initialKeys)
            f
        }.getOrNull()
        refreshResourcesState()
        return file
    }

    fun addKeysToDictionary(file: File, rawKeys: String): Pair<Int, List<String>> {
        val res = runCatching { KeyDictionaryStore.addKeys(file, rawKeys) }.getOrDefault(0 to emptyList())
        refreshResourcesState()
        return res
    }

    fun removeKeyFromDictionary(file: File, key: String): Boolean {
        val ok = runCatching { KeyDictionaryStore.removeKey(file, key) }.getOrDefault(false)
        refreshResourcesState()
        return ok
    }

    fun deleteWorkspaceEntry(entry: WorkspaceEntry) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { entry.file.deleteRecursively() }
            withContext(Dispatchers.Main) {
                if (previewFile?.file == entry.file) closePreview()
                refreshResourcesState()
            }
        }
    }

    fun importWorkspaceFile(name: String, bytes: ByteArray): File? {
        val safeName = name.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "imported.bin" }
        val base = Pm3Resources.pm3Dir(getApplication())
        val targetDir = if (workspacePath.isBlank()) base else File(base, workspacePath)
        targetDir.mkdirs()
        val target = File(targetDir, safeName)
        return runCatching {
            target.writeBytes(bytes)
            refreshResourcesState()
            target
        }.getOrNull()
    }

    fun saveCurrentTagToWallet(label: String, notes: String = ""): SavedTag? {
        val saved = SavedTag.fromWorkflow(workflow, label, notes, demo = demo) ?: return null
        if (demo) {
            demoSavedTags = (listOf(saved) + demoSavedTags).take(TagWalletStore.LIMIT)
        } else {
            val next = (listOf(saved) + savedTags).take(TagWalletStore.LIMIT)
            savedTags = next
            walletStore.save(next)
        }
        return saved
    }

    fun loadSavedTagIntoWorkflow(saved: SavedTag) {
        workflow = saved.toWorkflowContext(workflow.capabilities)
        page = Page.TOOLS
        toolCategory = ToolCategory.GUIDED
        toolSearch = ""
    }

    fun deleteSavedTag(id: String) {
        if (demo) {
            demoSavedTags = demoSavedTags.filterNot { it.id == id }
        } else {
            val next = savedTags.filterNot { it.id == id }
            savedTags = next
            walletStore.save(next)
        }
    }

    fun choose(kind: TestKind) {
        if (!busy) command = kind
    }

    fun setRepetitions(count: Int) {
        if (!busy && count in listOf(1, 5, 10)) pingCount = count
    }

    fun clearOutput() {
        if (!busy) {
            lineBuffer.clear()
            terminalLines = emptyList()
            output = ""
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

    private fun log(line: String) {
        if (page != Page.COMMANDS) return
        appendOutput(if (output.isEmpty() || output.endsWith("\n")) "$line\n" else "\n$line\n")
    }

    fun appearance(value: Theme) {
        theme = value
        prefs.edit().putString("theme", value.name).apply()
    }

    fun navigate(destination: Page) {
        if (progress != null && destination != Page.COMMANDS) return
        page = destination
        test = null
        result = null
        dismissPicker()
        if (destination == Page.TOOLS) {
            refreshResourcesState()
        }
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

    fun bleScanPermitted(): Boolean = if (Build.VERSION.SDK_INT >= 31) {
        getApplication<Application>().checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) ==
            PackageManager.PERMISSION_GRANTED && permitted()
    } else {
        getApplication<Application>().checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun selectPickerTab(tab: PickerTab) {
        stopBleScanning()
        pickerTab = tab
        when (tab) {
            PickerTab.CLASSIC -> refreshClassicDevices()
            PickerTab.USB -> refreshUsbDevices()
            PickerTab.BLE -> startBleScanning()
            PickerTab.TCP -> Unit
        }
    }

    fun refreshUsbDevices() {
        usbDevices = UsbSerialFinder.connectedDevices(getApplication())
    }

    private fun refreshClassicDevices() {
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
        } catch (_: SecurityException) {
            Picker.PERMISSION
        }
    }

    fun showDevices(initialTab: PickerTab? = null) {
        if (connected || busy) return
        refreshUsbDevices()
        val chosen = initialTab ?: when {
            usbDevices.isNotEmpty() -> PickerTab.USB
            lastConnection != null -> lastConnection!!.toPickerTab()
            else -> PickerTab.CLASSIC
        }
        pickerTab = chosen
        if (chosen == PickerTab.CLASSIC) {
            refreshClassicDevices()
        } else {
            picker = Picker.PAIRED
            if (chosen == PickerTab.BLE) startBleScanning()
        }
    }

    fun startBleScanning() {
        stopBleScanning()
        if (!radio.available() || !radio.enabled() || !bleScanPermitted()) return
        bleDevices = emptyList()
        bleScanning = true
        stopBleScan = BleScanner.scan(getApplication()) { list ->
            viewModelScope.launch {
                bleDevices = list
            }
        }
    }

    fun stopBleScanning() {
        stopBleScan?.invoke()
        stopBleScan = null
        bleScanning = false
    }

    fun dismissPicker() {
        stopBleScanning()
        picker = Picker.NONE
    }

    fun refresh() {
        refreshUsbDevices()
        if (picker != Picker.NONE && pickerTab == PickerTab.CLASSIC) refreshClassicDevices()
        if (peer != null && transport == TransportKind.BLUETOOTH_CLASSIC) {
            val enabled = try { permitted() && radio.enabled() } catch (_: SecurityException) { false }
            if (!enabled) lostConnection()
        }
    }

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
    }

    private fun syncForegroundService() {
        val app = getApplication<Application>()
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
                context = app,
                title = title,
                detail = detail,
                busy = activeCommandLabel != null || flashing,
                preferConnectedDevice = preferConnectedDevice
            )
        } else {
            Pm3ForegroundService.stop(app)
        }
    }

    private fun loadLastConnection(): LastConnection? {
        val kindName = prefs.getString("last_transport", null) ?: return null
        val kind = runCatching { TransportKind.valueOf(kindName) }.getOrNull() ?: return null
        val label = prefs.getString("last_label", null)?.takeIf { it.isNotBlank() } ?: return null
        val addr = prefs.getString("last_address", null)?.takeIf { it.isNotBlank() } ?: return null
        val port = prefs.getInt("last_port", 18888)
        return LastConnection(kind, label, addr, port)
    }

    private fun saveLastConnection(kind: TransportKind, label: String, address: String, port: Int = 18888) {
        val conn = LastConnection(kind, label, address, port)
        lastConnection = conn
        prefs.edit()
            .putString("last_transport", kind.name)
            .putString("last_label", label)
            .putString("last_address", address)
            .putInt("last_port", port)
            .apply()
    }

    fun reconnectLast(onNeedBluetoothPermission: () -> Unit = {}) {
        if (busy || connected) return
        val last = lastConnection ?: return
        when (last.kind) {
            TransportKind.BLUETOOTH_CLASSIC -> {
                if (!permitted()) {
                    onNeedBluetoothPermission()
                    return
                }
                connect(Peer(last.label, last.address))
            }
            TransportKind.BLE -> {
                if (!bleScanPermitted()) {
                    showDevices(PickerTab.BLE)
                    return
                }
                connectBle(BleDeviceInfo(last.label, last.address, 0))
            }
            TransportKind.WIFI_TCP -> connectTcp(last.address, last.port.toString())
            else -> showDevices(last.toPickerTab())
        }
    }

    private suspend fun awaitPendingDisconnect() {
        disconnectJob?.join()
        disconnectJob = null
    }

    fun connect(device: Peer) {
        if (busy || connected) return
        dismissPicker()
        clearOutput()
        peer = device
        activeDeviceLabel = device.name
        transport = TransportKind.BLUETOOTH_CLASSIC
        connecting = true
        perform {
            awaitPendingDisconnect()
            if (session.hasNativeEngine) {
                val link = radio.openClassicLink(device)
                val start = System.nanoTime()
                session.openHardwareLink(
                    link = link,
                    onDisconnected = { viewModelScope.launch { lostConnection() } },
                    onChunk = { chunk -> viewModelScope.launch { appendOutput(chunk) } }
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
            saveLastConnection(TransportKind.BLUETOOTH_CLASSIC, device.name, device.address)
            connecting = false
            syncForegroundService()
        }
    }

    fun connectUsb(reader: UsbReaderDevice) {
        if (busy || connected) return
        dismissPicker()
        clearOutput()
        activeUsbDevice = reader.device
        activeDeviceLabel = reader.name
        transport = TransportKind.USB_OTG
        connecting = true
        perform {
            awaitPendingDisconnect()
            val link = withContext(Dispatchers.IO) {
                UsbSerialFinder.open(getApplication(), reader.device)
            }
            val start = System.nanoTime()
            if (session.hasNativeEngine) {
                session.openHardwareLink(
                    link = link,
                    onDisconnected = { viewModelScope.launch { lostConnection() } },
                    onChunk = { chunk -> viewModelScope.launch { appendOutput(chunk) } }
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

    fun connectBle(device: BleDeviceInfo) {
        if (busy || connected) return
        dismissPicker()
        clearOutput()
        activeDeviceLabel = device.name
        transport = TransportKind.BLE
        connecting = true
        perform {
            awaitPendingDisconnect()
            val link = withContext(Dispatchers.IO) {
                BleScanner.connect(getApplication(), device.address, device.name)
            }
            val start = System.nanoTime()
            if (session.hasNativeEngine) {
                session.openHardwareLink(
                    link = link,
                    onDisconnected = { viewModelScope.launch { lostConnection() } },
                    onChunk = { chunk -> viewModelScope.launch { appendOutput(chunk) } }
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
            saveLastConnection(TransportKind.BLE, device.name, device.address)
            connecting = false
            syncForegroundService()
        }
    }

    fun connectTcp(host: String = tcpHost, portText: String = tcpPort) {
        if (busy || connected) return
        val portNum = portText.trim().toIntOrNull()
        if (host.trim().isEmpty() || portNum == null || portNum !in 1..65535) {
            error = "Enter a valid IP/hostname and TCP port (1–65535)."
            return
        }
        tcpHost = host.trim()
        tcpPort = portNum.toString()
        prefs.edit().putString("tcp_host", tcpHost).putString("tcp_port", tcpPort).apply()
        dismissPicker()
        clearOutput()
        activeDeviceLabel = "$tcpHost:$portNum"
        transport = TransportKind.WIFI_TCP
        connecting = true
        perform {
            awaitPendingDisconnect()
            val start = System.nanoTime()
            if (session.hasNativeEngine) {
                session.openTcp(tcpHost, portNum) { chunk ->
                    viewModelScope.launch { appendOutput(chunk) }
                }
                latency = ((System.nanoTime() - start + 999_999) / 1_000_000).toInt().coerceAtLeast(1)
                isPm5 = session.isPm5()
                clientVersion = session.clientVersion()
                vocabulary = session.vocabulary(onlyAvailable = false)
                syncConnectedCapabilities(fromNative = true)
            } else {
                throw IOException("Wi-Fi TCP requires the native Proxmark3 engine.")
            }
            saveLastConnection(TransportKind.WIFI_TCP, "$tcpHost:$portNum", tcpHost, portNum)
            connecting = false
            syncForegroundService()
        }
    }

    fun startDemo() {
        if (busy || connected) return
        dismissPicker()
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
        viewModelScope.launch {
            awaitPendingDisconnect()
            session.openDemo { chunk -> viewModelScope.launch { appendOutput(chunk) } }
            clientVersion = session.clientVersion()
            vocabulary = session.vocabulary(onlyAvailable = false)
        }
    }

    fun disconnect() {
        task?.cancel()
        execGeneration++
        // P0-2: Unblock any stalled native read/bridge immediately WITHOUT acquiring g_api_lock
        // on the Android Main Thread, then serialize nativeClose + openOffline on Dispatchers.IO.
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
        guidedLiveOutput = ""
        liveTune = liveTune?.copy(active = false)
        if (test != null) result = null
        if (demo) {
            demo = false
            examples = emptyList()
            demoSavedTags = emptyList()
            lineBuffer.clear()
            terminalLines = emptyList()
            output = ""
            liveTune = null
            waveformSamples = IntArray(0)
            waveformDemodBits = ByteArray(0)
            showWaveformPlot = false
            traceFrames = emptyList()
            showTraceTimeline = false
            navigate(Page.DEVICE)
        }
        syncForegroundService()
        val prevDisconnect = disconnectJob
        disconnectJob = viewModelScope.launch {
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

    fun cancel() {
        if (activeCommandLabel != null && !connecting && !cancelRequested) {
            // Soft Ctrl+C interrupt first via kbd_set_hook + stdin newline so the link stays open.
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
            if (progress != null) log("Cancelled. Connection closed.")
            disconnect()
        } else {
            task?.cancel()
            progress = null
            activeCommandLabel = null
            cancelRequested = false
            liveTune = liveTune?.copy(active = false)
            log("Cancelled.")
        }
    }

    fun forceDisconnect() {
        appendOutput("\n\u001B[31m[!] Connection forcibly closed.\u001B[0m\n")
        disconnect()
    }

    fun lostConnection() {
        if (!hardwareConnected && !connecting) return
        log("Connection closed.")
        disconnect()
        error = "The reader connection closed. Check power, cable or wireless range and reconnect."
    }

    fun resetLiveTunePeak() {
        liveTune = liveTune?.let { it.copy(peakMv = it.latestMv) }
    }

    fun dismissLiveTune() {
        liveTune = null
    }

    fun refreshWaveform(autoShow: Boolean = true) {
        viewModelScope.launch {
            val samples = runCatching { session.graphBuffer() }.getOrDefault(IntArray(0))
            val demod = runCatching { session.demodBuffer() }.getOrDefault(ByteArray(0))
            waveformSamples = samples
            waveformDemodBits = demod
            if (autoShow && samples.isNotEmpty()) {
                showWaveformPlot = true
            }
        }
    }

    fun saveWaveformToVault(): File? {
        val samples = waveformSamples
        if (samples.isEmpty()) return null
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val base = Pm3Resources.pm3Dir(getApplication()).apply { mkdirs() }
        val file = File(base, "lf_capture_$stamp.pm3")
        return runCatching {
            file.writeText(samples.joinToString("\n") + "\n", Charsets.UTF_8)
            refreshResourcesState()
            appendOutput("\u001B[32m[+] Saved ${samples.size} LF samples to Vault: ${file.name}\u001B[0m\n")
            file
        }.getOrNull()
    }

    fun saveTranscriptToVault(): File? {
        val text = plainOutputText()
        if (text.isBlank()) return null
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val logsDir = File(Pm3Resources.pm3Dir(getApplication()), "logs").apply { mkdirs() }
        val file = File(logsDir, "session_$stamp.log")
        return runCatching {
            file.writeText(text + "\n", Charsets.UTF_8)
            refreshResourcesState()
            file
        }.getOrNull()
    }

    fun increaseTerminalFont() {
        val next = (terminalFontSizeSp + 1).coerceAtMost(18)
        terminalFontSizeSp = next
        prefs.edit().putInt("term_font_sp", next).apply()
    }

    fun decreaseTerminalFont() {
        val next = (terminalFontSizeSp - 1).coerceAtLeast(10)
        terminalFontSizeSp = next
        prefs.edit().putInt("term_font_sp", next).apply()
    }

    fun addTerminalMacro(label: String, command: String) {
        val cleanLabel = label.trim()
        val cleanCmd = command.trim()
        if (cleanLabel.isEmpty() || cleanCmd.isEmpty()) return
        val macro = TerminalMacro(UUID.randomUUID().toString(), cleanLabel, cleanCmd)
        val next = (listOf(macro) + terminalMacros).take(TerminalMacroStore.LIMIT)
        terminalMacros = next
        macroStore.save(next)
    }

    fun deleteTerminalMacro(id: String) {
        val next = terminalMacros.filterNot { it.id == id }
        terminalMacros = next
        macroStore.save(next)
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

    /**
     * Runs any arbitrary RRG/Iceman command in the interactive pm3> terminal or Guided flow,
     * streaming ANSI-colored output live from libpm3_jni.so (or DemoPm3Engine) and updating
     * WorkflowContext automatically with detected tags, dumps, keys, live RF tuning, traces, and waveforms.
     */
    fun runTerminalCommand(raw: String, switchToTerminal: Boolean = false) {
        val cmd = raw.trim()
        if (cmd.isEmpty() || busy) return
        if (switchToTerminal) {
            page = Page.COMMANDS
            test = null
            result = null
        }
        if (cmd.equals("clear", ignoreCase = true) || cmd.equals("cls", ignoreCase = true)) {
            execGeneration++
            lineBuffer.clear()
            terminalLines = emptyList()
            output = ""
            guidedLiveOutput = ""
            terminalInput = ""
            return
        }
        val lowerCmd = cmd.lowercase()
        // Allow `data plot` to open our native Android touch-zoomable GraphBuffer plotter directly.
        if (lowerCmd == "data plot") {
            recordCommandHistory(cmd)
            terminalInput = ""
            appendOutput("\u001B[1;36m[$promptTag] pm3 -->\u001B[0m $cmd\n")
            refreshWaveform(autoShow = true)
            return
        }
        recordCommandHistory(cmd)
        historyCursor = -1
        terminalInput = ""
        val gen = ++execGeneration
        val header = "\u001B[1;36m[$promptTag] pm3 -->\u001B[0m $cmd\n"
        appendOutput(header)
        guidedLiveOutput = header

        // If connected via legacy Radio Diagnostics (JVM test mode without native .so), handle hw commands directly.
        if (legacyRadioConnected && !session.hasNativeEngine) {
            when {
                lowerCmd.startsWith("hw version") -> { command = TestKind.FIRMWARE; runCheck(); return }
                lowerCmd.startsWith("hw tune") -> { command = TestKind.ANTENNA; runCheck(); return }
                lowerCmd.startsWith("hw ping") -> { command = TestKind.LINK; runCheck(); return }
            }
        }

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
        task = viewModelScope.launch {
            try {
                awaitPendingDisconnect()
                val res = session.execute(cmd) { chunk ->
                    viewModelScope.launch {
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
                    if (lowerCmd.startsWith("lf read") || lowerCmd.startsWith("data load") || lowerCmd.startsWith("lf ") || lowerCmd.startsWith("data ")) {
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
                    refreshResourcesState()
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

    fun sendTerminalInput(text: String) {
        if (activeCommandLabel == null) return
        val payload = text.trimEnd('\r', '\n')
        session.sendInput("$payload\n")
        if (payload.isNotEmpty()) {
            appendOutput("\u001B[33m> $payload\u001B[0m\n")
        }
        terminalInput = ""
    }

    fun sendTerminalEnter() {
        if (activeCommandLabel != null) {
            session.sendInput("\n")
        }
    }

    fun historyPrevious() {
        if (commandHistory.isEmpty()) return
        historyCursor = (historyCursor + 1).coerceAtMost(commandHistory.lastIndex)
        terminalInput = commandHistory[historyCursor]
    }

    fun historyNext() {
        if (historyCursor <= 0) {
            historyCursor = -1
            terminalInput = ""
            return
        }
        historyCursor--
        terminalInput = commandHistory[historyCursor]
    }

    fun autocompleteSuggestions(query: String): List<String> {
        val trimmedStart = query.trimStart()
        val q = trimmedStart.lowercase()
        if (q.isEmpty()) return emptyList()

        // 1. Flag-level autocomplete after a complete command (e.g. "hf mf autopwn " or "hf mf autopwn -")
        val flagSuggestions = flagCompletionsFor(trimmedStart)

        // 2. Command vocabulary prefix/substring matching
        val exactPrefix = mutableListOf<String>()
        val containsMatch = mutableListOf<String>()
        for (item in vocabulary) {
            val lower = item.lowercase()
            if (lower == q.trimEnd()) continue
            when {
                lower.startsWith(q) -> exactPrefix.add(item)
                q.length >= 3 && !q.contains(" -") && lower.contains(q.trimEnd()) -> containsMatch.add(item)
            }
            if (exactPrefix.size >= 10) break
        }
        return (flagSuggestions + exactPrefix + containsMatch).distinct().take(10)
    }

    private fun flagCompletionsFor(trimmedStart: String): List<String> {
        val endsWithSpace = trimmedStart.endsWith(" ")
        val lastToken = if (endsWithSpace) "" else trimmedStart.substringAfterLast(' ', "")
        val prefixWithoutLast = if (endsWithSpace) trimmedStart.trimEnd()
        else if (trimmedStart.contains(' ')) trimmedStart.substringBeforeLast(' ').trimEnd()
        else return emptyList()

        val typingFlag = endsWithSpace || lastToken.startsWith("-")
        if (!typingFlag) return emptyList()

        val lowerBase = prefixWithoutLast.lowercase()
        // Match longest tool command that is a prefix of lowerBase
        val matchingTools = ToolCatalog.tools.filter { tool ->
            val tc = tool.command.lowercase()
            lowerBase == tc || lowerBase.startsWith("$tc ")
        }.sortedByDescending { it.command.length }

        val flags = LinkedHashSet<String>()
        matchingTools.firstOrNull()?.params?.forEach { param ->
            if (param.flag.isNotBlank()) flags.add(param.flag)
            param.choices.filter { it.startsWith("-") }.forEach { flags.add(it) }
        }
        // Only suggest generic flags when the base itself is a real command in vocabulary or catalog
        val knownCommand = matchingTools.isNotEmpty() ||
            vocabulary.any { it.equals(lowerBase, ignoreCase = true) || lowerBase.startsWith("${it.lowercase()} ") }
        if (!knownCommand) return emptyList()

        flags.add("-h")
        val usedTokens = lowerBase.split(Regex("\\s+")).toSet()
        return flags
            .filter { f -> f.lowercase() !in usedTokens && (lastToken.isEmpty() || f.startsWith(lastToken, ignoreCase = true)) }
            .map { f -> "$prefixWithoutLast $f" }
            .take(8)
    }

    private fun openBootloaderUsbLink(initialDevice: UsbDevice, attempt: Int): dev.proxmark.pocket.transport.HardwareLink? {
        val app = getApplication<Application>()
        if (attempt == 0 && UsbSerialFinder.hasPermission(app, initialDevice)) {
            return runCatching { UsbSerialFinder.open(app, initialDevice) }.getOrNull()
        }
        // After CMD_START_FLASH resets the Proxmark into bootloader mode, Android re-enumerates
        // the USB device. Poll briefly for any permitted Proxmark/CDC-ACM USB reader to appear.
        val deadline = System.currentTimeMillis() + 10_000L
        while (System.currentTimeMillis() < deadline && flashing) {
            val candidate = UsbSerialFinder.connectedDevices(app)
                .firstOrNull { UsbSerialFinder.hasPermission(app, it.device) }
            if (candidate != null) {
                val opened = runCatching { UsbSerialFinder.open(app, candidate.device) }.getOrNull()
                if (opened != null) return opened
            }
            runCatching { Thread.sleep(200L) }
        }
        return null
    }

    fun flashFirmware(imagePaths: List<String>, unlockBootloader: Boolean, force: Boolean) {
        if (busy || imagePaths.isEmpty()) return
        page = Page.COMMANDS
        test = null
        result = null
        val names = imagePaths.map { File(it).name }.joinToString(", ")
        appendOutput("\u001B[1;33m[flash]\u001B[0m Flashing $names…\n")
        progress = "Flashing firmware…"
        activeCommandLabel = "pm3_flash"
        cancelRequested = false
        flashing = true
        syncForegroundService()
        task = viewModelScope.launch {
            try {
                awaitPendingDisconnect()
                val res = when {
                    demo -> session.flashOverTcp("demo", 18888, imagePaths, unlockBootloader, force) { c ->
                        viewModelScope.launch { appendOutput(c) }
                    }
                    activeUsbDevice != null -> {
                        val dev = activeUsbDevice!!
                        session.closeAsync()
                        session.flashOverUsb(
                            linkProvider = { attempt -> openBootloaderUsbLink(dev, attempt) },
                            imagePaths = imagePaths,
                            unlockBootloader = unlockBootloader,
                            force = force
                        ) { c ->
                            viewModelScope.launch { appendOutput(c) }
                        }
                    }
                    transport == TransportKind.WIFI_TCP -> {
                        session.flashOverTcp(tcpHost, tcpPort.toIntOrNull() ?: 18888, imagePaths, unlockBootloader, force) { c ->
                            viewModelScope.launch { appendOutput(c) }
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
                        val elapsed = when {
                            demo -> demoTimes[index % demoTimes.size]
                            legacyRadioConnected -> radio.ping()
                            else -> {
                                val t0 = System.nanoTime()
                                val r = session.execute("hw ping") {}
                                if (!r.ok) throw IOException(r.error ?: "Ping failed")
                                ((System.nanoTime() - t0 + 999_999) / 1_000_000).toInt().coerceAtLeast(1)
                            }
                        }
                        log("Reply ${index + 1}/$count   $elapsed ms")
                        elapsed
                    }
                    latency = times.average().roundToInt()
                    Report.link(deviceName, times, demo)
                }
                TestKind.FIRMWARE -> when {
                    demo -> {
                        delay(500)
                        Report.firmware(deviceName, "Proxmark3 RDV4\nOS 4.9237 (sample)", 0x270B0A40, 327680, 524288, true)
                    }
                    legacyRadioConnected -> {
                        val data = radio.firmware()
                        Report.firmware(deviceName, data.version, data.chipId, data.usedBytes, data.totalBytes, false)
                    }
                    else -> {
                        val r = session.execute("hw version") {}
                        if (!r.ok && r.output.isBlank()) throw IOException(r.error ?: "Firmware query failed")
                        ReportParser.parseFirmware(deviceName, r.output, false)
                    }
                }
                TestKind.ANTENNA -> {
                    progress = "Measuring antennas…"
                    when {
                        demo -> {
                            delay(850)
                            val samples = List(256) { (2 + 46 * exp(-((it - 94) / 13.0).pow(2))).toInt() }
                            Report.antenna(deviceName, 24100, 21970, 18420, 24580, 94, samples, true)
                        }
                        legacyRadioConnected -> Report.antenna(deviceName, radio.antenna())
                        else -> {
                            val r = session.execute("hw tune") {}
                            if (!r.ok && r.output.isBlank()) throw IOException(r.error ?: "Antenna test failed")
                            ReportParser.parseAntenna(deviceName, r.output, false)
                        }
                    }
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
                disconnect()
                error = e.message?.takeIf { it.isNotBlank() } ?: "The reader stopped responding. Reconnect and try again."
            } catch (_: SecurityException) {
                log("Nearby devices permission required.")
                disconnect()
                error = "Allow Nearby devices in Android settings to use Bluetooth."
            }
        }
    }

    private fun loadCommandHistory(): List<String> = runCatching {
        val arr = JSONArray(prefs.getString("cmd_history", "[]"))
        List(arr.length()) { arr.getString(it) }
    }.getOrDefault(emptyList())

    private fun recordCommandHistory(cmd: String) {
        val next = (listOf(cmd) + commandHistory.filterNot { it == cmd }).take(100)
        commandHistory = next
        prefs.edit().putString("cmd_history", JSONArray(next).toString()).apply()
    }

    fun plainOutputText(): String = lineBuffer.plainText()

    override fun onCleared() {
        stopBleScanning()
        val keepAlive = !ownsSession && (hardwareConnected || flashing)
        if (keepAlive) {
            // Keep the Application-owned Pm3SessionManager and Foreground Service alive across
            // Activity/ViewModel teardown so background sniffs/hardnested/flashes are not dropped.
            Pm3ForegroundService.onStopRequested = { session.cancel() }
            return
        }
        Pm3ForegroundService.onStopRequested = null
        Pm3ForegroundService.stop(getApplication())
        task?.cancel()
        disconnectJob?.cancel()
        session.abortBridgeNonBlocking()
        radio.close()
        if (ownsSession) {
            Thread({ session.close() }, "pm3-cleanup").apply { isDaemon = true; start() }
        }
    }

    companion object {
        private const val TERMINAL_MAX_CHARS = 65_536
    }
}
