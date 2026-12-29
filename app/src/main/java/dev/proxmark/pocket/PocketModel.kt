package dev.proxmark.pocket

import android.os.Bundle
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
import dev.proxmark.pocket.firmware.FirmwarePlanner
import dev.proxmark.pocket.firmware.FirmwareTargets
import dev.proxmark.pocket.firmware.FlashJob
import dev.proxmark.pocket.firmware.FlashOptions
import dev.proxmark.pocket.firmware.FlashPlan
import dev.proxmark.pocket.firmware.FlashSource
import dev.proxmark.pocket.firmware.StagedImage
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.nativebridge.Pm3SessionManager
import dev.proxmark.pocket.nativebridge.WorkspaceEntry
import dev.proxmark.pocket.terminal.CommandHistory
import dev.proxmark.pocket.terminal.Completion
import dev.proxmark.pocket.terminal.TerminalLine
import dev.proxmark.pocket.terminal.TerminalMacro
import dev.proxmark.pocket.terminal.TerminalMacroStore
import dev.proxmark.pocket.tools.TagFamily
import dev.proxmark.pocket.tools.DumpDocument
import dev.proxmark.pocket.tools.DumpInspector
import dev.proxmark.pocket.tools.DumpInterop
import dev.proxmark.pocket.tools.KeyDictionaryStore
import dev.proxmark.pocket.tools.KeyDictionarySummary
import dev.proxmark.pocket.tools.MifareDumpSummary
import dev.proxmark.pocket.tools.ParamFileKind
import dev.proxmark.pocket.tools.SafeFiles
import dev.proxmark.pocket.tools.SavedTag
import dev.proxmark.pocket.tools.ScriptLibrary
import dev.proxmark.pocket.tools.StructuredDump
import dev.proxmark.pocket.tools.CardVault
import dev.proxmark.pocket.tools.TagParser
import dev.proxmark.pocket.tools.TagWalletStore
import dev.proxmark.pocket.tools.TagWorkflowEngine
import dev.proxmark.pocket.tools.ToolCatalog
import dev.proxmark.pocket.settings.ClientStartOptions
import dev.proxmark.pocket.settings.PreferenceChange
import dev.proxmark.pocket.tools.ToolCategory
import dev.proxmark.pocket.tools.WorkflowContext
import dev.proxmark.pocket.transport.BleDeviceInfo
import dev.proxmark.pocket.transport.BleScanner
import dev.proxmark.pocket.transport.NetworkEndpoint
import dev.proxmark.pocket.transport.NetworkProtocol
import dev.proxmark.pocket.transport.TransportKind
import dev.proxmark.pocket.transport.UsbAdapters
import dev.proxmark.pocket.transport.UsbReaderDevice
import dev.proxmark.pocket.transport.UsbSerialFinder
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The command catalog's categories. Guided is on Home; Phone NFC and the vault have their own pages. */
internal val catalogCategories = listOf(ToolCategory.HF, ToolCategory.LF, ToolCategory.SCRIPTS, ToolCategory.HARDWARE)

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

private const val BLUETOOTH_OFF = "Bluetooth is off. Turn it on in Bluetooth settings."

/**
 * UI ViewModel coordinating navigation, pickers, Vault, Tag Wallet, History, and Terminal QoL,
 * while delegating hardware connections and long-running RF/flash execution to the process-scoped
 * [SessionController] owned by [PocketApplication].
 */
class PocketModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("pocket", Context.MODE_PRIVATE)
    private val history = History(prefs)
    private val walletStore = TagWalletStore(prefs)
    private val macroStore = TerminalMacroStore(prefs)
    private val ownsController = app !is PocketApplication
    internal val controller: SessionController =
        (app as? PocketApplication)?.sessionController ?: SessionController(app)
    internal val session: Pm3SessionManager get() = controller.session

    private var stopBleScan: (() -> Unit)? = null

    // UI navigation & sheet state
    var theme by mutableStateOf(
        runCatching { Theme.valueOf(prefs.getString("theme", "System")!!) }.getOrDefault(Theme.System)
    )
        private set
    var themeStyle by mutableStateOf(
        runCatching { ThemeStyle.valueOf(prefs.getString("theme_style", ThemeStyle.POCKET.name)!!) }
            .getOrDefault(ThemeStyle.POCKET)
    )
        private set
    var fieldMode by mutableStateOf(prefs.getBoolean("field_mode", false))
        private set
    /** Open pages with the current one last. The start page is always first. */
    private var stack by mutableStateOf(listOf(Page.start))
    val page get() = stack.last()
    /** The current page and the ones Back returns to. */
    val openPages: List<Page> get() = stack
    private var hiddenPages by mutableStateOf(prefs.getStringSet("hidden", emptySet())!!.toSet())
    /** Pages in the quick menu. */
    val menu get() = Page.available.filter {
        it.place == Place.Menu || (it.place == Place.OptionalMenu && it.name !in hiddenPages)
    }
    /** The 3D model greets people on Home until their first connection, or until they hide it. */
    var showModel by mutableStateOf(prefs.getBoolean("model", true))
        private set
    var notice by mutableStateOf<Notice?>(null)

    /**
     * An action that did not work, said where the user is. [error] is for the reader link:
     * its dialog says the connection ended and offers the pairing guide.
     */
    fun actionFailed(message: String, retry: (() -> Unit)? = null) {
        notice = Notice(message, retry?.let { "Retry" }, retry ?: {})
    }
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
    /** The speed a serial adapter is opened at; a Proxmark's own USB port ignores it. */
    var adapterBaud by mutableStateOf(
        prefs.getInt("usb_adapter_baud", UsbAdapters.DEFAULT_BAUD)
            .takeIf { it in UsbAdapters.BAUD_RANGE } ?: UsbAdapters.DEFAULT_BAUD
    )
        private set
    var bleDevices by mutableStateOf(emptyList<BleDeviceInfo>())
        private set
    var bleScanning by mutableStateOf(false)
        private set
    /** Why the last scan could not run. */
    var bleError by mutableStateOf<String?>(null)
        private set
    private var bleScan = 0
    // a permission is not Compose state: this changes whenever it is worth asking Android again
    private var permissionChecks by mutableStateOf(0)
    private var scanRefused = false
    var tcpHost by mutableStateOf(prefs.getString("tcp_host", "") ?: "")
    var tcpPort by mutableStateOf(prefs.getString("tcp_port", "18888") ?: "18888")
    var networkProtocol by mutableStateOf(
        NetworkProtocol.entries.firstOrNull { it.name == prefs.getString("net_protocol", null) } ?: NetworkProtocol.TCP
    )
        private set
    var networkPath by mutableStateOf(prefs.getString("net_path", "") ?: "")
    var networkBind by mutableStateOf(prefs.getString("net_bind", "") ?: "")
    /** Where [listenForReader] waits for the reader. */
    var listenPort by mutableStateOf(prefs.getString("listen_port", "18888") ?: "18888")
    // kept here so a rotation while Android asks for permission does not forget the reader
    internal var pendingUsbReader: UsbReaderDevice? = null

    /**
     * Connects the reader whose permission was granted while no activity was there
     * to hear of it, as happens when the screen rotates under Android's dialog.
     */
    fun resumePendingUsb(hasPermission: (UsbDevice) -> Boolean) {
        val pending = pendingUsbReader ?: return
        if (!hasPermission(pending.device)) return
        pendingUsbReader = null
        if (!connected && !busy && !flashing) connectUsb(pending)
    }
    var lastConnection by mutableStateOf(loadLastConnection())
        private set
    /** The full-screen firmware and standalone page is open. */
    var firmwareScreen by mutableStateOf(false)

    // the "All commands" browser
    val commandBrowser = dev.proxmark.pocket.commands.CommandBrowserState()
    var showCommandBrowser by mutableStateOf(false)

    // Diagnostics & Tag Wallet state
    var reports by mutableStateOf(history.load())
        private set
    private var examples by mutableStateOf(emptyList<Report>())
    val visibleHistory get() = if (demo) examples else reports

    /** Clearing is offered only while the list it removes is on screen. */
    val canClearHistory
        get() = page == Page.HISTORY && !detail && visibleHistory.isNotEmpty()

    fun clearHistoryWarning() = clearHistoryWarning(visibleHistory.size, if (demo) 0 else history.unreadableCount())

    var command by mutableStateOf(TestKind.LINK)
        private set
    var pingCount by mutableStateOf(1)
        private set

    // Delegated live session, hardware, terminal, oscilloscope & workflow state (survives Activity recreation)
    val peer get() = controller.peer
    val activeUsbDevice get() = controller.activeUsbDevice
    val activeAdapter get() = controller.activeAdapter
    val activeDeviceLabel get() = controller.activeDeviceLabel
    val transport get() = controller.transport
    val linkLabel get() = controller.linkLabel
    val clientPreferences get() = controller.clientPreferences
    val preferencesError get() = controller.preferencesError
    val preferencesNotice get() = controller.preferencesNotice
    val preferencesBusy get() = controller.preferencesBusy
    fun loadClientPreferences() { controller.loadClientPreferences() }
    fun applyPreference(change: PreferenceChange) { controller.applyPreference(change) }
    val startOptions get() = controller.startOptions
    val firmwareWarning get() = controller.firmwareWarning
    val listening get() = controller.listening
    fun dismissFirmwareWarning() { controller.dismissFirmwareWarning() }

    /** Restarts the client with [options] and reconnects the reader that was in use. */
    fun applyStartOptions(options: ClientStartOptions) {
        if (options == startOptions) return
        val reconnect = hardwareConnected
        val endpoint = controller.networkEndpoint
        val refused = controller.applyStartOptions(options)
        if (refused != null) {
            actionFailed(refused)
            return
        }
        consoleHistory.reload()
        commandHistory = consoleHistory.entries
        if (reconnect) {
            if (endpoint != null) controller.connectNetwork(endpoint, ::log) else reconnectLast()
        }
    }

    /** Deletes the typed commands, here and in the client's own history file. */
    fun clearCommandHistory() {
        consoleHistory.clear()
        commandHistory = consoleHistory.entries
        // the client only ever appends to its file, so what is deleted stays deleted
        File(Pm3Resources.pm3Dir(getApplication()), "history.txt").delete()
    }
    val isPm5 get() = controller.isPm5
    val clientVersion get() = controller.clientVersion
    val resourcesReady get() = controller.resourcesReady
    val extractingResources get() = controller.extractingResources
    val extractedFileCount get() = controller.extractedFileCount
    val flashing get() = controller.flashing
    val connecting get() = controller.connecting
    val progress get() = controller.progress
    val latency get() = controller.latency
    val demo get() = controller.demo
    var error: String?
        get() = controller.error
        set(value) { controller.error = value }
    val unlinkedError get() = controller.unlinkedError
    val connectError get() = controller.connectError
    fun notDone(message: String) = controller.notDone(message)
    fun usbRefused(reader: String) =
        controller.usbRefused("USB permission was denied for $reader.") { showDevices(PickerTab.USB) }
    val failedAttempt get() = controller.failedAttempt
    val firmwareReminder get() = controller.firmwareReminder
    fun showFirmwareReminder() = controller.showFirmwareReminder()
    fun connectFailed(message: String) = controller.connectFailed(message)

    val hardwareConnected get() = controller.hardwareConnected
    val connected get() = controller.connected
    val deviceName get() = controller.deviceName
    val busy get() = controller.busy
    val detail get() = result != null || test != null
    val promptTag get() = controller.promptTag

    val output get() = controller.output
    val outputTotalChars get() = controller.outputTotalChars
    fun outputSliceFrom(totalCharsAtStart: Long): String = controller.outputSliceFrom(totalCharsAtStart)
    val terminalLines: List<TerminalLine> get() = controller.terminalLines
    val terminalScreenStart get() = controller.terminalScreenStart
    val vocabulary get() = controller.vocabulary
    val activeCommandLabel get() = controller.activeCommandLabel
    val runningCommand get() = controller.runningCommand
    val inputPrompt get() = controller.inputPrompt
    val takesText get() = controller.takesText
    val cancelRequested get() = controller.cancelRequested
    val liveTune get() = controller.liveTune
    val hapticRadarEnabled get() = controller.hapticRadarEnabled
    val autopwnStage get() = controller.autopwnStage
    val lastDumpIntel
        get() = controller.lastDumpIntel?.takeIf {
            // the advice is about one card: the saved one is only spoken of over a card of its kind
            workflow.lastDumpFile != null || workflow.lastHfDump?.family.let { it != null && it == workflow.detectedTag?.family }
        }
    val lastAutoHarvestCount get() = controller.lastAutoHarvestCount
    /** Only for the card on screen: a saved dump of any other must not be offered for this one. */
    val knownVaultCard get() = controller.knownVaultCard?.takeIf { it.isOf(workflow.detectedTag) }
    val waveformSamples get() = controller.waveformSamples
    val waveformDemodBits get() = controller.waveformDemodBits
    var showWaveformPlot: Boolean
        get() = controller.showWaveformPlot
        set(value) { controller.showWaveformPlot = value }
    val traceFrames get() = controller.traceFrames
    val traceTable get() = controller.traceTable
    var showTraceTimeline: Boolean
        get() = controller.showTraceTimeline
        set(value) { controller.showTraceTimeline = value }
    val workflow: WorkflowContext get() = controller.workflow
    val guidedLiveOutput get() = controller.guidedLiveOutput
    val guidedLines: List<TerminalLine> get() = controller.guidedLines
    val telemetry get() = controller.telemetry

    // Active native Android Phone NFC task modal (works from Device, Field Mode, Tools, or Vault Editor)
    /** The open Phone NFC sheet. Its state is kept here, so that it survives a recreated activity. */
    internal var phoneNfcSheet by mutableStateOf<dev.proxmark.pocket.nfc.PhoneNfcSheetState?>(null)
        private set
    var activePhoneNfcTask: dev.proxmark.pocket.nfc.PhoneNfcTask?
        get() = phoneNfcSheet?.request
        set(task) { phoneNfcSheet = task?.let { dev.proxmark.pocket.nfc.PhoneNfcSheetState(it) } }

    // Terminal UI preferences & history
    var terminalWordWrap by mutableStateOf(prefs.getBoolean("term_wrap", true))
        private set
    var terminalFontSizeSp by mutableStateOf(prefs.getInt("term_font_sp", 12).coerceIn(10, 18))
        private set
    var terminalMacros by mutableStateOf(macroStore.load())
        private set
    var terminalInput by mutableStateOf("")
    /** Counts the commands run from the app, so the console shows each one's output. */
    var terminalRuns by mutableStateOf(0)
        private set
    // an incognito client neither reads nor keeps history
    private val consoleHistory = CommandHistory(prefs) { !controller.startOptions.incognito }
    var commandHistory by mutableStateOf(consoleHistory.entries)
        private set

    // Tools, Wallet, Scripts & Workspace Vault state
    var toolCategory by mutableStateOf(ToolCategory.HF)
    var toolSearch by mutableStateOf("")
    /** A trace loaded from a file is in the client's buffer, so listing it must not fetch the reader's. */
    var traceFromFile by mutableStateOf(false)
        private set
    var showAllHardwareTools by mutableStateOf(false)
    var savedTags by mutableStateOf(walletStore.load())
        private set
    private var demoSavedTags by mutableStateOf<List<SavedTag>>(emptyList())
    val visibleSavedTags: List<SavedTag> get() = if (demo) demoSavedTags else savedTags
    var luaScripts by mutableStateOf<List<String>>(emptyList())
        private set
    var cmdScripts by mutableStateOf<List<String>>(emptyList())
        private set
    var pyScripts by mutableStateOf<List<String>>(emptyList())
        private set
    var hostToolNames by mutableStateOf<List<String>>(emptyList())
        internal set
    /** False until the list has been read, so an empty one is not taken for "none". */
    var hostToolsListed by mutableStateOf(false)
        private set
    /** The host tool last started and where its output begins, so its sheet can be reopened. */
    var lastHostRun: Pair<String, Long>? = null
        internal set
    var sampleTraces by mutableStateOf<List<dev.proxmark.pocket.tools.SampleTrace>>(emptyList())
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
    /** Unsaved edits of the open dump, kept here so that turning the phone does not drop them. */
    internal var previewEdits = InspectorEdits()
        private set
    var previewFile by mutableStateOf<WorkspaceEntry?>(null)
        private set
    /** A vault message for the user: a rename on import, a refused name, a failed write. */
    var vaultNotice by mutableStateOf<String?>(null)
    var previewContent by mutableStateOf("")
        private set
    var previewBytes by mutableStateOf<ByteArray?>(null)
        private set
    var previewDumpSummary by mutableStateOf<MifareDumpSummary?>(null)
        private set
    var previewStructuredDump by mutableStateOf<StructuredDump?>(null)
        private set

    internal var resourcesRefreshJob: kotlinx.coroutines.Job? = null
        private set
    private var lastResourcesRefreshMs: Long = 0L
    private var resourcesDirty: Boolean = true
    private var cachedVocabRef: List<String> = emptyList()
    private var cachedVocabLower: List<Pair<String, String>> = emptyList()

    private data class ResourcesSnapshot(
        val lua: List<String>,
        val cmd: List<String>,
        val py: List<String>,
        val tools: List<String>,
        val samples: List<dev.proxmark.pocket.tools.SampleTrace>,
        val dumps: List<String>,
        val keys: List<String>,
        val traces: List<String>,
        val dicts: List<String>,
        val dictSummaries: List<KeyDictionarySummary>,
        val workspace: List<WorkspaceEntry>
    )

    init {
        controller.onOutcome = { notice = Notice(it, null, {}) }
        controller.onResourcesChanged = {
            resourcesDirty = true
            refreshResourcesState(force = true)
        }
        controller.onLastConnectionSaved = { kind, label, addr, port ->
            viewModelScope.launch {
                saveLastConnection(kind, label, addr, port)
                // Someone who turned the 3D model back on in Settings keeps it.
                if (!prefs.contains("model")) showModelOnHome(false)
            }
        }
        controller.onDemoExited = {
            viewModelScope.launch {
                examples = emptyList()
                demoSavedTags = emptyList()
                navigate(Page.start)
            }
        }
        refreshResourcesState(force = true)
    }

    fun setUsbConnectHandler(handler: ((UsbReaderDevice) -> Unit)?) {
        controller.onConnectUsb = handler
    }

    fun setUsbBootloaderPermissionHandler(handler: ((UsbDevice) -> Unit)?) {
        controller.onRequestUsbPermission = handler
    }

    /**
     * Asynchronously refreshes Workspace, Dumps, Dictionaries, and Scripts on [Dispatchers.IO]
     * so switching tabs or finishing commands NEVER blocks the Compose UI thread.
     */
    fun refreshResourcesState(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && !resourcesDirty && (now - lastResourcesRefreshMs) < 5_000L && dictionaries.isNotEmpty()) {
            return
        }
        val path = workspacePath
        val existingLua = luaScripts
        val existingCmd = cmdScripts
        val existingPy = pyScripts
        val existingTools = hostToolNames
        val existingSamples = sampleTraces
        val reloadScripts = force || existingLua.isEmpty() || existingCmd.isEmpty()
        resourcesRefreshJob?.cancel()
        resourcesRefreshJob = viewModelScope.launch {
            val app = getApplication<Application>()
            val snap = withContext(Dispatchers.IO) {
                val lua = if (reloadScripts) Pm3Resources.listLuaScripts(app) else existingLua
                val cmd = if (reloadScripts) Pm3Resources.listCmdScripts(app) else existingCmd
                val py = if (reloadScripts) Pm3Resources.listPyScripts(app) else existingPy
                // fails when the bundled client cannot be unpacked, which the controller reports
                val tools = if (reloadScripts || existingTools.isEmpty()) {
                    try {
                        session.toolNames()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        existingTools
                    }
                } else existingTools
                val samples = if (reloadScripts || existingSamples.isEmpty()) {
                    dev.proxmark.pocket.tools.SampleTraceLibrary.list(app)
                } else {
                    existingSamples
                }
                val dumps = Pm3Resources.listDumps(app)
                val keys = Pm3Resources.listKeyFiles(app)
                val traces = Pm3Resources.listTraces(app)
                val dicts = Pm3Resources.listDictionaries(app)
                val dictSummaries = KeyDictionaryStore.listDictionaries(File(Pm3Resources.pm3Dir(app), "dictionaries"))
                val entries = Pm3Resources.listWorkspace(app, path)
                ResourcesSnapshot(lua, cmd, py, tools, samples, dumps, keys, traces, dicts, dictSummaries, entries)
            }
            luaScripts = snap.lua
            cmdScripts = snap.cmd
            pyScripts = snap.py
            hostToolNames = snap.tools
            hostToolsListed = true
            sampleTraces = snap.samples
            savedDumps = snap.dumps
            savedKeys = snap.keys
            savedTraces = snap.traces
            dictionaries = snap.dicts
            keyDictionarySummaries = snap.dictSummaries
            if (workspacePath == path) {
                workspaceEntries = snap.workspace
            }
            resourcesDirty = false
            lastResourcesRefreshMs = System.currentTimeMillis()
        }
    }

    fun filesForParam(kind: ParamFileKind): List<String> = when (kind) {
        ParamFileKind.DUMP -> (listOfNotNull(workflow.lastDumpFile) + savedDumps).distinct()
        ParamFileKind.KEY -> (listOfNotNull(workflow.lastKeyFile) + savedKeys).distinct()
        ParamFileKind.DICTIONARY -> dictionaries
        ParamFileKind.TRACE -> savedTraces
        ParamFileKind.NR_MAC -> savedDumps.filter { it.startsWith("iclass_mac_attack") && it.endsWith(".bin") }
        ParamFileKind.NONE -> emptyList()
    }

    fun clearWorkflowTag() = controller.clearWorkflowTag()

    /** Shows the scan card on Home and, with a reader connected, starts [scanCmd]. */
    fun startGuidedScan(scanCmd: String = "auto") {
        show(Page.HOME)
        if (connected) {
            runTerminalCommand(scanCmd, switchToTerminal = false)
        }
    }

    fun openPhoneNfcSuite() = show(Page.PHONE_NFC)

    /** Opens the command catalog on one category. */
    fun openCatalog(category: ToolCategory) {
        if (!canOpen(Page.CATALOG)) return
        toolCategory = category
        toolSearch = ""
        show(Page.CATALOG)
    }

    /** Executes either a Proxmark CLI guided step or a standalone/dual-radio native Phone NFC step. */
    fun executeGuidedStep(step: dev.proxmark.pocket.tools.NextStepAction, switchToTerminal: Boolean = false) {
        val phoneKind = step.phoneNfcKind
        // the step said its dump replaces the saved one, and was confirmed before it got here
        val asked = step.readsCard && step.asksFirst
        val askedUid = workflow.detectedTag?.uidOrId.takeIf { asked }
        if (phoneKind == null) {
            // these look at the next blank, which is not held against the last write
            if (!busy && step.id in setOf("mf_step2_blank", "mf_blank_check")) {
                controller.workflow = controller.workflow.copy(expected = null, verify = null)
            }
            runTerminalCommand(step.command, switchToTerminal = switchToTerminal, asked = asked)
            return
        }
        when (phoneKind) {
            dev.proxmark.pocket.tools.PhoneNfcStepKind.IDENTIFY_VERIFY -> {
                activePhoneNfcTask = dev.proxmark.pocket.nfc.PhoneNfcTask.Identify
                phoneNfcSheet?.verify = true
            }
            dev.proxmark.pocket.tools.PhoneNfcStepKind.DUMP_MIFARE_CLASSIC -> {
                activePhoneNfcTask = dev.proxmark.pocket.nfc.PhoneNfcTask.DumpMifareClassic(null, askedUid = askedUid)
            }
            dev.proxmark.pocket.tools.PhoneNfcStepKind.DUMP_NTAG -> {
                activePhoneNfcTask = dev.proxmark.pocket.nfc.PhoneNfcTask.DumpNtagUltralight(null, askedUid = askedUid)
            }
            dev.proxmark.pocket.tools.PhoneNfcStepKind.PROBE_DESFIRE_EMV -> {
                activePhoneNfcTask = dev.proxmark.pocket.nfc.PhoneNfcTask.ProbeDesfireEmv
            }
            dev.proxmark.pocket.tools.PhoneNfcStepKind.DUMP_ISO15693 -> {
                activePhoneNfcTask = dev.proxmark.pocket.nfc.PhoneNfcTask.DumpIso15693
            }
            dev.proxmark.pocket.tools.PhoneNfcStepKind.OPEN_VAULT_DUMP -> {
                val targetName = step.fileArg ?: workflow.lastDumpFile ?: return
                val base = Pm3Resources.pm3Dir(getApplication())
                val file = if (File(targetName).isAbsolute) File(targetName) else File(base, targetName)
                openVaultFile(file)
            }
            dev.proxmark.pocket.tools.PhoneNfcStepKind.WRITE_MIFARE_CLASSIC,
            dev.proxmark.pocket.tools.PhoneNfcStepKind.WRITE_NTAG -> {
                val targetName = step.fileArg ?: workflow.lastDumpFile ?: return
                viewModelScope.launch {
                    val base = Pm3Resources.pm3Dir(getApplication())
                    val file = if (File(targetName).isAbsolute) File(targetName) else File(base, targetName)
                    val document = withContext(Dispatchers.IO) { runCatching { DumpDocument.load(file) }.getOrNull() }
                    if (document == null) {
                        actionFailed("Could not load saved dump ${file.name} for Phone NFC write.")
                        return@launch
                    }
                    val bytes = document.bytes
                    activePhoneNfcTask = if (phoneKind == dev.proxmark.pocket.tools.PhoneNfcStepKind.WRITE_MIFARE_CLASSIC) {
                        dev.proxmark.pocket.nfc.PhoneNfcTask.WriteMifareClassic(
                            sourceName = file.name,
                            dumpBytes = bytes,
                            writeBlock0Cuid = true,
                            writeTrailers = true,
                            dictName = null,
                            unknown = document.unknown
                        )
                    } else {
                        dev.proxmark.pocket.nfc.PhoneNfcTask.WriteNtagUltralight(
                            sourceName = file.name,
                            dumpBytes = bytes,
                            passwordHex = null,
                            includeConfigPages = false,
                            unknown = document.unknown,
                            mfuHeader = document.mfuHeader
                        )
                    }
                }
            }
        }
    }

    fun ingestPhoneNfcScan(scan: PhoneNfcScanResult) {
        // the running command's results belong to the card it started on
        if (busy) return
        val text = PhoneNfcScanner.toSyntheticScanOutput(scan)
        controller.appendOutput(text)
        controller.setGuidedOutput(text)
        // the parser does not see what the tag stores, which could name another card
        val parsed = PhoneNfcScanner.toSyntheticScanOutput(scan.copy(ndefPreview = null))
        controller.workflow = TagWorkflowEngine.ingest(controller.workflow, "hf 14a info", parsed)
        controller.checkKnownVaultUidAsync(
            controller.workflow.detectedTag?.uidOrId,
            hasCurrentDump = !controller.workflow.lastDumpFile.isNullOrBlank()
        )
    }

    /** Returns what the sheet should add to the result: why a saved dump did not become the card to copy. */
    fun ingestPhoneNfcOpResult(
        result: dev.proxmark.pocket.nfc.PhoneNfcOpResult,
        task: dev.proxmark.pocket.nfc.PhoneNfcTask? = null
    ): String? {
        var note: String? = null
        if (result.logText.isNotBlank()) {
            controller.appendOutput(result.logText)
            if (!busy) controller.setGuidedOutput(result.logText)
        }
        val written = when (task) {
            is dev.proxmark.pocket.nfc.PhoneNfcTask.WriteMifareClassic -> task.sourceName
            is dev.proxmark.pocket.nfc.PhoneNfcTask.WriteNtagUltralight -> task.sourceName
            else -> null
        }
        // A write's scan is of the card as it was before the write, so it does not become the card on
        // screen; and while a command runs, the card on screen is the one it works on.
        // recorded even while a command runs: the card may have changed
        if (written != null) controller.noteCardWritten(written)
        if (written != null && !busy) notePhoneWrite(result.ok, written, task)
        result.scan?.takeIf { written == null && !busy }?.let { scan ->
            val synthetic = PhoneNfcScanner.toSyntheticScanOutput(scan.copy(ndefPreview = null))
            var nextWf = TagWorkflowEngine.ingest(
                controller.workflow, "hf 14a info", synthetic, verifyRead = phoneNfcSheet?.verify == true
            )
            result.savedDumpFile?.let { f ->
                val askedUid = (task as? dev.proxmark.pocket.nfc.PhoneNfcTask.DumpMifareClassic)?.askedUid
                    ?: (task as? dev.proxmark.pocket.nfc.PhoneNfcTask.DumpNtagUltralight)?.askedUid
                val asked = askedUid != null && sameCardId(askedUid, scan.uidHex)
                val resumed = (task as? dev.proxmark.pocket.nfc.PhoneNfcTask.DumpMifareClassic)?.resumeState?.uidCompact
                // the person set out to finish the saved card's read, and held another card to the phone
                val mixedUp = resumed != null && !sameCardId(resumed, scan.uidHex) &&
                    nextWf.lastHfDump?.let { sameCardId(it.uidOrId, resumed) } == true
                if (!mixedUp) nextWf = TagWorkflowEngine.adoptPhoneDump(
                    nextWf, f.name, result.savedKeyFile?.name, ev1 = f.length() == 1152L, asked = asked
                )
                val kept = nextWf.lastHfDump
                if (nextWf.lastDumpFile != f.name && kept != null) {
                    val why = if (mixedUp) "This is not the card being resumed"
                        else if ("-partial" in f.name) "Only part of this card was read"
                        else "This may be your copy"
                    note = "$why, so the card to copy is still the dump of ${kept.title} " +
                        "(UID ${kept.uidOrId}) read before. The new one is in the vault."
                    controller.appendGuidedOutput("\u001B[33m[!] $note\u001B[0m\n")
                }
            }
            controller.workflow = nextWf
            controller.lastAutoHarvestCount = result.syncedKeyCount
            if (result.savedDumpFile != null) {
                controller.knownVaultCard = null
                controller.analyzeDumpFileAsync(result.savedDumpFile)
            } else {
                controller.checkKnownVaultUidAsync(nextWf.detectedTag?.uidOrId, hasCurrentDump = !nextWf.lastDumpFile.isNullOrBlank())
            }
        }
        resourcesDirty = true
        refreshResourcesState(force = true)
        return note
    }

    // a random ID is a new one at each read, so two of them may well be the same card
    private fun sameCardId(a: String, b: String): Boolean {
        fun plain(uid: String) = uid.filter(Char::isLetterOrDigit).uppercase()
        return plain(a) == plain(b) || TagParser.isRandomId(plain(a)) && TagParser.isRandomId(plain(b))
    }

    private fun notePhoneWrite(ok: Boolean, sourceName: String, task: dev.proxmark.pocket.nfc.PhoneNfcTask?) {
        // only a MIFARE Classic write copies the UID, so only its copy can be told apart from the blank
        val source = workflow.lastHfDump?.takeIf {
            task is dev.proxmark.pocket.nfc.PhoneNfcTask.WriteMifareClassic && task.writeBlock0Cuid &&
                File(it.dumpFile).name == sourceName
        }
        controller.workflow = controller.workflow.copy(
            lastWriteSucceeded = ok,
            expected = source?.takeIf { ok }?.let { TagWorkflowEngine.writtenCard(it) },
            verify = null,
            scanMissed = false,
            otherCardUid = null
        )
    }

    fun loadKnownVaultDump(known: dev.proxmark.pocket.tools.KnownVaultCard) = controller.loadKnownVaultDump(known)
    fun toggleHapticRadar() { controller.hapticRadarEnabled = !controller.hapticRadarEnabled }

    fun openVaultFile(file: File) {
        if (!file.isFile) {
            actionFailed(
                if (demo) "The demo saves no files, so there is nothing to open."
                else "${file.name} is no longer on this phone."
            )
            return
        }
        setFieldMode(false)
        show(Page.VAULT)
        previewSavedCopy(file)
    }

    fun openWorkspaceDir(relativePath: String) {
        workspacePath = relativePath
        viewModelScope.launch {
            val app = getApplication<Application>()
            val entries = withContext(Dispatchers.IO) {
                Pm3Resources.listWorkspace(app, relativePath)
            }
            if (workspacePath == relativePath) {
                workspaceEntries = entries
            }
        }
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
        previewEdits = InspectorEdits()
        previewFile = entry
        previewBytes = null
        previewDumpSummary = null
        previewStructuredDump = null
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                // the file may be gone or unreadable by now
                val text = runCatching { Pm3Resources.formatPreview(entry.file) }.getOrDefault("Could not read this file.")
                val bytes = DumpInspector.readDumpBytes(entry.file)
                val structured = DumpInspector.inspectAnyFile(entry.file)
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

    /** Turns the open sheet to a file saved from it. */
    fun previewSavedCopy(file: File) {
        // the sheet's files are compared with the vault's own, which are resolved
        val entry = cardVault().entry(file.canonicalFile)
        previewWorkspaceEntry(
            WorkspaceEntry(entry.file.name, entry.relativePath, entry.file, false, entry.sizeBytes, entry.lastModified)
        )
    }

    /** The open sheet and its unsaved edits, for Android ending the process behind the app. */
    fun savePreview(): Bundle? {
        val entry = previewFile ?: return null
        return previewEdits.save()?.apply { putString("file", entry.file.absolutePath) }
    }

    fun restorePreview(state: Bundle) {
        // a model that outlived the screen still has its own
        if (previewFile != null) return
        val file = state.getString("file")?.let { File(it) } ?: return
        if (!file.isFile || !cardVault().isInside(file)) return
        previewSavedCopy(file)
        previewEdits.restore(state)
    }

    fun closePreview() {
        previewEdits = InspectorEdits()
        previewFile = null
        previewContent = ""
        previewBytes = null
        previewDumpSummary = null
        previewStructuredDump = null
    }

    fun otherDumpFiles(excluding: File): List<File> = cardVault().comparisonCandidates(excluding).take(20)

    suspend fun loadOtherDumpFiles(excluding: File): List<File> = withContext(Dispatchers.IO) {
        otherDumpFiles(excluding)
    }

    /** Saves next to any file of the same name, never over it; the result carries the name used. */
    fun saveModifiedDump(
        suggestedName: String,
        bytes: ByteArray,
        cloneCommand: String? = null,
        beside: File? = null
    ): File? {
        val safeName = CardVault.safeName(suggestedName, "edited_dump.bin")
        // a copy of a file in a folder stays with it
        val base = beside?.absoluteFile?.parentFile?.takeIf { cardVault().isInside(it) }
            ?: Pm3Resources.pm3Dir(getApplication())
        val saved = runCatching { SafeFiles.writeNew(base, safeName, bytes) }.getOrNull()
        if (saved != null) {
            resourcesDirty = true
            refreshResourcesState(force = true)
        }
        if (saved != null && !cloneCommand.isNullOrBlank()) {
            closePreview()
            runTerminalCommand(cloneCommand.replace(suggestedName, saved.name), switchToTerminal = true)
        }
        return saved
    }

    fun createKeyDictionary(rawName: String, initialKeys: String): File? {
        val dictDir = File(Pm3Resources.pm3Dir(getApplication()), "dictionaries")
        val file = runCatching {
            val f = KeyDictionaryStore.createDictionary(dictDir, rawName)
            if (initialKeys.isNotBlank()) KeyDictionaryStore.addKeys(f, initialKeys)
            f
        }.onFailure { vaultNotice = "Dictionary not created: ${it.message}" }.getOrNull()
        resourcesDirty = true
        refreshResourcesState(force = true)
        return file
    }

    /**
     * [done] gets how many keys were added and which words were not keys, or null when the file could not be
     * written. A big dictionary takes a while to rewrite, so not on the main thread.
     */
    fun addKeysToDictionary(file: File, rawKeys: String, done: (Pair<Int, List<String>>?) -> Unit = {}) {
        editDictionary({ KeyDictionaryStore.addKeys(file, rawKeys) }, done)
    }

    fun removeKeyFromDictionary(file: File, key: String, done: (Boolean) -> Unit = {}) {
        editDictionary({ KeyDictionaryStore.removeKey(file, key) }) { done(it == true) }
    }

    private fun <T> editDictionary(change: () -> T, done: (T?) -> Unit) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching(change).getOrNull() }
            resourcesDirty = true
            refreshResourcesState(force = true)
            done(result)
        }
    }

    /** Extracts valid MIFARE keys from a dump or `*-key.bin` file and appends them to `custom_keys.dic`. */
    fun syncKeysFromFileToDictionary(sourceFile: File, dictName: String = "custom_keys"): Int {
        val added = runCatching { cardVault().addKeysFrom(sourceFile, dictName) }
            .onFailure { vaultNotice = "Could not add the keys of ${sourceFile.name}: ${it.message}" }
            .getOrDefault(-1)
        resourcesDirty = true
        refreshResourcesState(force = true)
        return added
    }

    fun syncWorkflowRecoveredKeys(dictName: String = "custom_keys"): Int {
        val base = Pm3Resources.pm3Dir(getApplication())
        val candidates = listOfNotNull(workflow.lastKeyFile, workflow.lastDumpFile)
            .map { path -> if (File(path).isAbsolute) File(path) else File(base, path) }
            .filter { it.isFile }
        var totalAdded = 0
        for (file in candidates) {
            totalAdded += syncKeysFromFileToDictionary(file, dictName).coerceAtLeast(0)
        }
        return totalAdded
    }

    /** Copies the card's keys into `custom_keys.dic` and says what that came to. */
    fun syncWorkflowKeysNotice(): String {
        val files = listOfNotNull(workflow.lastKeyFile, workflow.lastDumpFile).map(::vaultPath).filter { it.isFile }
        var found = 0
        var added = 0
        for (file in files) {
            runCatching {
                found += DumpInterop.extractKeysFromFile(file).size
                added += cardVault().addKeysFrom(file)
            }.onFailure { return "Could not save the keys of ${file.name}: ${it.message}" }
        }
        resourcesDirty = true
        refreshResourcesState(force = true)
        return when {
            added > 0 -> "Added $added key(s) to custom_keys.dic"
            found > 0 -> "These keys are already in custom_keys.dic"
            else -> "No keys were found in this card's files"
        }
    }

    /** Gives a saved file another name; what remembers it by name follows. */
    fun renameWorkspaceEntry(entry: WorkspaceEntry, newName: String, done: (File?) -> Unit = {}) {
        viewModelScope.launch {
            // taken while the file still has its old name: links in the path are resolved by it
            val old = entry.file.canonicalFile
            val renamed = withContext(Dispatchers.IO) { runCatching { cardVault().rename(entry.file, newName) } }
            val target = renamed.getOrNull()
            if (target == null) {
                vaultNotice = "Could not rename ${entry.name}: ${renamed.exceptionOrNull()?.message}"
            } else {
                // the old file is gone, so only the folder of a name can be resolved
                fun isOld(file: File) = file.absoluteFile.let { File(it.parentFile!!.canonicalFile, it.name) } == old
                fun follow(name: String?) = name?.takeIf { isOld(vaultPath(it)) }
                    ?.let { File(it).parent?.let { dir -> "$dir/${target.name}" } ?: target.name } ?: name
                if (!demo) {
                    val next = savedTags.map { it.copy(dumpFile = follow(it.dumpFile), keyFile = follow(it.keyFile)) }
                    if (next != savedTags) {
                        savedTags = next
                        walletStore.save(next)
                    }
                }
                val now = controller.workflow
                controller.workflow = now.copy(
                    lastDumpFile = follow(now.lastDumpFile),
                    lastKeyFile = follow(now.lastKeyFile),
                    ev1Dump = follow(now.ev1Dump),
                    lastMacCapture = follow(now.lastMacCapture),
                    lastHfDump = now.lastHfDump?.let {
                        it.copy(dumpFile = follow(it.dumpFile)!!, keyFile = follow(it.keyFile))
                    }
                )
                controller.knownVaultCard = controller.knownVaultCard?.let { card ->
                    card.copy(
                        dumpFile = if (isOld(card.dumpFile)) target else card.dumpFile,
                        keyFile = card.keyFile?.let { if (isOld(it)) target else it }
                    )
                }
                if (previewFile?.file == entry.file) closePreview()
                forgetDeletedFiles()
                vaultNotice = "Renamed to ${target.name}."
                resourcesDirty = true
                refreshResourcesState(force = true)
            }
            done(target)
        }
    }

    fun deleteWorkspaceEntry(entry: WorkspaceEntry) {
        viewModelScope.launch(Dispatchers.IO) {
            val deleted = runCatching { cardVault().delete(entry.file) }.getOrDefault(false)
            withContext(Dispatchers.Main) {
                if (!deleted) vaultNotice = "Could not delete ${entry.name}. It may already be gone."
                if (previewFile?.file == entry.file) closePreview()
                if (deleted) forgetDeletedFiles()
                resourcesDirty = true
                refreshResourcesState(force = true)
            }
        }
    }

    /** The card on screen must not go on offering a dump or key file that has just been deleted. */
    private fun forgetDeletedFiles() {
        fun gone(name: String?) = name != null && !vaultPath(name).exists()
        val now = controller.workflow
        controller.workflow = now.copy(
            lastDumpFile = now.lastDumpFile.takeUnless(::gone),
            lastKeyFile = now.lastKeyFile.takeUnless(::gone),
            lastHfDump = now.lastHfDump?.takeUnless { gone(it.dumpFile) }
                ?.let { if (gone(it.keyFile)) it.copy(keyFile = null) else it }
        )
        if (controller.knownVaultCard?.dumpFile?.exists() == false) controller.knownVaultCard = null
        if (!demo) {
            val next = savedTags.map {
                it.copy(dumpFile = it.dumpFile.takeUnless(::gone), keyFile = it.keyFile.takeUnless(::gone))
            }
            if (next != savedTags) {
                savedTags = next
                walletStore.save(next)
            }
        }
    }

    /** Set while Import was tapped under Key Dictionaries, where a plain text list is a dictionary. */
    var importingKeys = false

    fun importWorkspaceFile(picked: String, bytes: ByteArray): File? {
        val asKeys = importingKeys && picked.substringAfterLast('.', "").lowercase() in setOf("", "txt", "keys", "lst") &&
            String(bytes, Charsets.ISO_8859_1).lineSequence().any { KeyDictionaryStore.normalizeKey(it.substringBefore('#')) != null }
        val forKeys = importingKeys
        importingKeys = false
        val name = if (asKeys) picked.substringBeforeLast('.') + ".dic" else picked
        val safeName = CardVault.safeName(name, "imported.bin")
        // a key list imported at the top belongs where Key Dictionaries looks
        val folder = if (safeName.endsWith(".dic", ignoreCase = true) && !workspacePath.startsWith("dictionaries")) {
            "dictionaries"
        } else workspacePath
        return runCatching {
            if (folder != workspacePath) File(Pm3Resources.pm3Dir(getApplication()), folder).mkdirs()
            cardVault().import(folder, name, bytes)
        }
            .onSuccess { saved ->
                if (forKeys && !saved.name.endsWith(".dic", ignoreCase = true)) {
                    vaultNotice = "${saved.name} was not added as a key list, so it is under Workspace Files. " +
                        "A key list is a .dic, .txt, .keys or .lst file with one key per line."
                } else if (saved.name != safeName) vaultNotice = "$safeName already exists, so the import is ${saved.name}."
                else if (folder != workspacePath) vaultNotice = "${saved.name} is now under Key Dictionaries."
                else vaultNotice = "Imported ${saved.name}."
                resourcesDirty = true
                refreshResourcesState(force = true)
            }
            .onFailure { vaultNotice = "Could not import $safeName: ${it.message}" }
            .getOrNull()
    }

    fun dictionaryEntry(file: File) = WorkspaceEntry(
        file.name, "dictionaries/${file.name}", file, false, file.length(), file.lastModified()
    )

    private fun cardVault() = CardVault(Pm3Resources.pm3Dir(getApplication()))

    /** [notes] as the save sheet has them, empty included; null keeps what the card was saved with. */
    fun saveCurrentTagToWallet(label: String, notes: String? = null): SavedTag? =
        saveToWallet(workflow, label, notes)

    /**
     * Saves the tag the phone just read. The card on screen may be another one (a command was running when
     * this one was tapped), so it is used only if it is the same tag, for the files that go with it.
     */
    fun savePhoneScanToWallet(scan: PhoneNfcScanResult, label: String): SavedTag? {
        fun plain(uid: String) = uid.filter(Char::isLetterOrDigit).uppercase()
        val from = workflow.takeIf { plain(it.detectedTag?.uidOrId.orEmpty()) == plain(scan.uidHex) }
            ?: TagWorkflowEngine.ingest(
                WorkflowContext(capabilities = workflow.capabilities),
                "hf 14a info",
                PhoneNfcScanner.toSyntheticScanOutput(scan.copy(ndefPreview = null))
            )
        val named = from.detectedTag?.let { savedEntry(it.family, it.uidOrId) }?.label
        return saveToWallet(from, named ?: label, null)
    }

    /** The wallet's entry for a card, which saving it again updates. */
    fun savedEntry(family: TagFamily, uid: String): SavedTag? =
        visibleSavedTags.firstOrNull { it.family == family && it.uidOrId.equals(uid, ignoreCase = true) }

    private fun saveToWallet(from: WorkflowContext, label: String, notes: String?): SavedTag? {
        val now = SavedTag.fromWorkflow(from, label, notes.orEmpty(), demo = demo) ?: return null
        val list = if (demo) demoSavedTags else savedTags
        // saving a card again updates its entry, and does not lose the files saved with it before
        val earlier = savedEntry(now.family, now.uidOrId)
        val saved = if (earlier == null) now else now.copy(
            id = earlier.id,
            notes = if (notes == null) earlier.notes else now.notes,
            dumpFile = now.dumpFile ?: earlier.dumpFile,
            keyFile = now.keyFile ?: earlier.keyFile
        )
        val next = listOf(saved) + list.filter { it !== earlier }
        if (demo) {
            demoSavedTags = next
        } else {
            savedTags = next
            walletStore.save(next)
        }
        notice = Notice("Saved ${saved.label} to the wallet.", null) {}
        return saved
    }

    fun loadSavedTagIntoWorkflow(saved: SavedTag) {
        // the running command reads or writes the card on screen, not the one tapped now
        if (busy) {
            actionFailed("Wait for the running command to finish, or stop it, before switching to another card.")
            return
        }
        val before = controller.workflow
        controller.clearWorkflowTag()
        controller.workflow = saved.toWorkflowContext(controller.workflow.capabilities).copy(
            ev1Dump = saved.dumpFile?.takeIf { vaultPath(it).length() == 1152L }?.substringAfterLast('/'),
            // written from or over before, here or before a restart: a card with its ID may be the copy
            writtenSinceDump = controller.wasWritten(saved.uidOrId) || before.writtenSinceDump &&
                before.lastHfDump?.uidOrId.equals(saved.uidOrId, ignoreCase = true)
        )
        saved.dumpFile?.let { controller.analyzeDumpFileAsync(vaultPath(it)) }
        show(Page.HOME)
    }

    internal fun vaultPath(name: String): File =
        File(name).takeIf { it.isAbsolute } ?: File(Pm3Resources.pm3Dir(getApplication()), name)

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

    fun clearOutput() = controller.clearOutput()
    fun appendOutput(chunk: String) = controller.appendOutput(chunk)
    fun plainOutputText(): String = controller.plainOutputText()

    private fun log(line: String) {
        if (page != Page.COMMANDS) return
        appendOutput(if (output.isEmpty() || output.endsWith("\n")) "$line\n" else "\n$line\n")
    }

    fun appearance(value: Theme) {
        theme = value
        prefs.edit().putString("theme", value.name).apply()
    }

    @JvmName("updateThemeStyle")
    fun setThemeStyle(value: ThemeStyle) {
        themeStyle = value
        prefs.edit().putString("theme_style", value.name).apply()
    }

    @JvmName("updateFieldMode")
    fun setFieldMode(enabled: Boolean) {
        fieldMode = enabled
        prefs.edit().putBoolean("field_mode", enabled).apply()
        // The cockpit takes the place of what is open, so close Settings or the guide if they are.
        if (enabled) stack = stack.filterNot { it.besideCockpit }
    }

    fun showInMenu(page: Page, show: Boolean) {
        hiddenPages = if (show) hiddenPages - page.name else hiddenPages + page.name
        prefs.edit().putStringSet("hidden", hiddenPages).apply()
    }

    fun showModelOnHome(show: Boolean) {
        showModel = show
        prefs.edit().putBoolean("model", show).apply()
    }

    /** While a command runs, only the pages marked [Page.whileBusy] can be opened. */
    fun canOpen(page: Page) = progress == null || page.whileBusy

    /** Opens a page from a menu, or returns to it if it's already open. Closes any diagnostic. */
    fun navigate(destination: Page) {
        if (canOpen(destination)) show(destination)
    }

    private fun show(destination: Page) {
        stack = when (destination) {
            in menu -> listOf(Page.start, destination).distinct()
            in stack -> stack.take(stack.indexOf(destination) + 1)
            else -> stack + destination
        }
        test = null
        result = null
        dismissPicker()
        when (destination) {
            Page.VAULT -> {
                toolCategory = ToolCategory.VAULT
                toolSearch = ""
            }
            Page.CATALOG -> if (toolCategory !in catalogCategories) toolCategory = ToolCategory.HF
            else -> {}
        }
        if (destination == Page.HOME || destination == Page.CATALOG || destination == Page.VAULT ||
            destination == Page.PHONE_NFC) {
            refreshResourcesState()
        }
    }

    /** Closes the diagnostic if one is open, otherwise the current page. */
    fun back() {
        show(if (detail) page else stack.getOrElse(stack.size - 2) { Page.start })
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

    fun bleScanPermitted(): Boolean = if (permissionChecks >= 0 && Build.VERSION.SDK_INT >= 31) {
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
        val manager = getApplication<Application>().getSystemService(android.hardware.usb.UsbManager::class.java)
        val known = usbDevices.map { it.device.deviceName }.toSet()
        unknownUsbDevices = manager?.deviceList?.values.orEmpty().filterNot { it.deviceName in known }
            .map { String.format(Locale.US, "%04x:%04x", it.vendorId, it.productId) }
    }

    /** USB devices Android lists that are neither a reader nor a serial adapter this app knows. */
    var unknownUsbDevices by mutableStateOf(emptyList<String>())
        private set
    val usbHostSupported: Boolean
        get() = getApplication<Application>().packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)
    val bluetoothOff get() = bleError == BLUETOOTH_OFF

    fun selectAdapterBaud(baudRate: Int) {
        if (baudRate !in UsbAdapters.BAUD_RANGE) return
        adapterBaud = baudRate
        prefs.edit().putInt("usb_adapter_baud", baudRate).apply()
    }

    private fun refreshClassicDevices() {
        paired = emptyList()
        picker = try {
            when {
                !controller.radio.available() -> Picker.UNAVAILABLE
                !permitted() -> Picker.PERMISSION
                !controller.radio.enabled() -> Picker.OFF
                else -> {
                    paired = controller.radio.paired()
                    Picker.PAIRED
                }
            }
        } catch (_: SecurityException) {
            Picker.PERMISSION
        }
    }

    private fun hasPairedReader(): Boolean = try {
        controller.radio.available() && permitted() && controller.radio.enabled() && controller.radio.paired().isNotEmpty()
    } catch (_: SecurityException) {
        false
    }

    fun showDevices(initialTab: PickerTab? = null) {
        // the way back to a wait for a reader that the sheet was closed over
        if (listening != null) {
            pickerTab = PickerTab.TCP
            picker = Picker.PAIRED
            return
        }
        if (connected || busy) return
        refreshUsbDevices()
        val chosen = initialTab ?: when {
            usbDevices.isNotEmpty() -> PickerTab.USB
            lastConnection != null -> lastConnection!!.toPickerTab()
            // someone with a cable and no paired reader is asked to plug it in, not for Bluetooth access
            usbHostSupported && !hasPairedReader() -> PickerTab.USB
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
        permissionChecks++
        scanRefused = !bleScanPermitted()
        if (!controller.radio.available() || scanRefused) return
        if (!controller.radio.enabled()) {
            bleDevices = emptyList()
            bleError = BLUETOOTH_OFF
            return
        }
        bleDevices = emptyList()
        bleScanning = true
        val scan = bleScan
        stopBleScan = BleScanner.scan(getApplication(), onFailed = { message ->
            viewModelScope.launch {
                // not for a scan that has been stopped or restarted since
                if (scan != bleScan) return@launch
                stopBleScanning()
                bleError = message
            }
        }) { list ->
            viewModelScope.launch {
                bleDevices = list
            }
        }
    }

    fun stopBleScanning() {
        stopBleScan?.invoke()
        stopBleScan = null
        bleScanning = false
        bleError = null
        bleScan++
    }

    fun dismissPicker() {
        stopBleScanning()
        picker = Picker.NONE
    }

    fun refresh() {
        refreshUsbDevices()
        if (picker != Picker.NONE && pickerTab == PickerTab.CLASSIC) refreshClassicDevices()
        // Bluetooth switched off under a scan stops it, and switched on again it starts
        if (picker != Picker.NONE && pickerTab == PickerTab.BLE && bleScanPermitted()) {
            val on = runCatching { controller.radio.enabled() }.getOrDefault(false)
            // allowed in Android's settings since the tab was opened
            if (scanRefused || !on && bleError != BLUETOOTH_OFF || on && bleError == BLUETOOTH_OFF) startBleScanning()
        }
        // Android may end no GATT connection when Bluetooth is switched off, so BLE is checked here too
        if (peer != null && transport == TransportKind.BLUETOOTH_CLASSIC ||
            hardwareConnected && transport == TransportKind.BLE
        ) {
            val enabled = try { permitted() && controller.radio.enabled() } catch (_: SecurityException) { false }
            if (!enabled) lostConnection()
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
            TransportKind.USB_OTG -> {
                refreshUsbDevices()
                val same = usbDevices.filter { it.vidPid.equals(last.address, ignoreCase = true) }
                // the port number tells an adapter's serial ports apart
                val match = same.firstOrNull { it.port == last.port } ?: same.firstOrNull()
                    ?: usbDevices.firstOrNull { it.isKnownProxmark }
                if (match != null && UsbSerialFinder.hasPermission(getApplication(), match.device)) {
                    connectUsb(match)
                } else {
                    showDevices(PickerTab.USB)
                }
            }
            TransportKind.BLE -> {
                val on = runCatching { controller.radio.enabled() }.getOrDefault(false)
                // the tab says which of the two is missing
                if (!bleScanPermitted() || !on) {
                    showDevices(PickerTab.BLE)
                    return
                }
                connectBle(BleDeviceInfo(last.label, last.address, 0))
            }
            TransportKind.WIFI_TCP -> if (last.address.startsWith(SessionController.LISTEN_PREFIX)) {
                listenForReader(last.port.toString())
            } else {
                NetworkEndpoint.fromSaved(last.address, last.port)?.let { openEndpoint(it) }
                    ?: showDevices(PickerTab.TCP)
            }
            else -> showDevices(last.toPickerTab())
        }
    }

    fun connect(device: Peer) {
        // choosing a reader also ends a wait for one to call in, which the controller does
        if (busy && listening == null || connected) return
        dismissPicker()
        controller.connectClassic(device, ::log)
    }

    fun connectUsb(reader: UsbReaderDevice) {
        // choosing a reader also ends a wait for one to call in, which the controller does
        if (busy && listening == null || connected) return
        dismissPicker()
        controller.connectUsb(reader, ::log, adapterBaud)
    }

    fun connectBle(device: BleDeviceInfo) {
        // choosing a reader also ends a wait for one to call in, which the controller does
        if (busy && listening == null || connected) return
        dismissPicker()
        controller.connectBle(device, ::log)
    }

    fun connectTcp(host: String = tcpHost, portText: String = tcpPort) =
        connectNetwork(NetworkProtocol.TCP, host, portText)

    fun connectNetwork(
        protocol: NetworkProtocol = networkProtocol,
        host: String = tcpHost,
        portText: String = tcpPort,
        path: String = networkPath,
        bind: String = networkBind
    ) {
        if (busy || connected) return
        val endpoint = try {
            NetworkEndpoint.parse(protocol, host, portText, path, bind)
        } catch (e: IllegalArgumentException) {
            e.message?.let { controller.addressRefused(it) { showDevices(PickerTab.TCP) } }
            return
        }
        openEndpoint(endpoint)
    }

    /** Listens for a reader on [portText], which is remembered. */
    fun listenForReader(portText: String = listenPort) {
        if (busy || connected) return
        val port = portText.trim().toIntOrNull()
        if (port == null || port !in 1..65535) {
            controller.addressRefused("The port must be a number from 1 to 65535.") { showDevices(PickerTab.TCP) }
            return
        }
        listenPort = port.toString()
        prefs.edit().putString("listen_port", listenPort).apply()
        stopBleScanning()
        // the Wi-Fi tab shows where the reader has to connect to, and the way to give up
        pickerTab = PickerTab.TCP
        picker = Picker.PAIRED
        controller.listenForReader(port, ::log)
    }

    fun cancelListen() { controller.cancelListen() }

    fun refreshListenAddresses() { controller.refreshListenAddresses() }

    private fun openEndpoint(endpoint: NetworkEndpoint) {
        // choosing a reader also ends a wait for one to call in, which the controller does
        if (busy && listening == null || connected) return
        selectProtocol(endpoint.protocol)
        tcpHost = endpoint.host
        tcpPort = endpoint.port.toString()
        networkPath = endpoint.path
        networkBind = endpoint.bind
        prefs.edit()
            .putString("tcp_host", tcpHost)
            .putString("tcp_port", tcpPort)
            .putString("net_protocol", endpoint.protocol.name)
            .putString("net_path", networkPath)
            .putString("net_bind", networkBind)
            .apply()
        dismissPicker()
        controller.connectNetwork(endpoint, ::log)
    }

    /** Switches the protocol, moving a default port along with it. */
    fun selectProtocol(protocol: NetworkProtocol) {
        if (tcpPort.isBlank() || tcpPort == networkProtocol.defaultPort.toString()) {
            tcpPort = protocol.defaultPort.toString()
        }
        networkProtocol = protocol
    }

    /** Whether leaving the app stopped a scan for readers, which then goes on when the picker is back. */
    private var scanLeft = false

    fun onAppBackgrounded() {
        scanLeft = bleScanning
        if (scanLeft) stopBleScanning()
    }

    fun onAppForegrounded() {
        if (scanLeft && picker != Picker.NONE && pickerTab == PickerTab.BLE) startBleScanning()
        scanLeft = false
        Pm3ForegroundService.onAppForegrounded()
        controller.syncForegroundService()
    }

    fun startDemo() {
        if (busy || connected) return
        dismissPicker()
        controller.startDemo()
    }

    fun disconnect() {
        if (test != null) result = null
        controller.disconnect(forget = true)
    }

    fun cancel() = controller.cancel(::log)

    /** For a screen that runs its own client command, see [SessionController.holdReader]. */
    suspend fun <T> holdReader(label: String, onStop: (readerGone: Boolean) -> Unit, work: suspend () -> T): T =
        controller.holdReader(label, onStop, work)

    fun stopHolder() = controller.stopHolder()

    fun forceDisconnect() {
        if (test != null) result = null
        controller.forceReset(::log)
    }

    fun lostConnection() = controller.lostConnection(::log)

    fun resetLiveTunePeak() {
        controller.liveTune = controller.liveTune?.let { it.copy(peakMv = it.latestMv) }
    }

    fun dismissLiveTune() {
        controller.liveTune = null
    }

    fun refreshWaveform(autoShow: Boolean = true) = controller.refreshWaveform(autoShow)

    fun saveWaveformToVault(): File? {
        // the demo keeps nothing, and made-up samples must not end up among real captures
        if (demo || waveformSamples.isEmpty()) return null
        // the card shows only the start of a long trace, the whole of it is saved
        val samples = controller.plotGraph?.samples ?: waveformSamples
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val base = Pm3Resources.pm3Dir(getApplication()).apply { mkdirs() }
        val file = File(base, "lf_capture_$stamp.pm3")
        return runCatching {
            file.writeText(samples.joinToString("\n") + "\n", Charsets.UTF_8)
            resourcesDirty = true
            refreshResourcesState(force = true)
            appendOutput("\u001B[32m[+] Saved ${samples.size} LF samples to Dumps and keys: ${file.name}\u001B[0m\n")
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
            resourcesDirty = true
            refreshResourcesState(force = true)
            file
        }.getOrNull()
    }

    fun toggleTerminalWrap() {
        terminalWordWrap = !terminalWordWrap
        prefs.edit().putBoolean("term_wrap", terminalWordWrap).apply()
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
        // a full list is left as it is rather than losing its oldest one unasked
        if (terminalMacros.size >= TerminalMacroStore.LIMIT) return
        val next = listOf(macro) + terminalMacros
        terminalMacros = next
        macroStore.save(next)
    }

    fun deleteTerminalMacro(id: String) {
        val next = terminalMacros.filterNot { it.id == id }
        terminalMacros = next
        macroStore.save(next)
    }

    fun runTerminalCommand(raw: String, switchToTerminal: Boolean = false, asked: Boolean = false) {
        val cmd = raw.trim()
        if (cmd.isEmpty()) return
        if (busy) {
            // Most buttons that start a command are disabled meanwhile. Say why the others did nothing.
            notice = if (connecting) Notice("Still connecting. Try again in a moment.", null) {}
                else Notice("A command is still running. Wait for it or stop it, then try again.", "Terminal") {
                    navigate(Page.COMMANDS)
                }
            return
        }
        if (switchToTerminal) show(Page.COMMANDS)
        // the client's own `clear` keeps the scrollback, `clear -b` drops it; without
        // a client, and for `cls`, the console is wiped here
        val wipe = cmd.equals("cls", ignoreCase = true) ||
            cmd.equals("clear", ignoreCase = true) && (demo || !session.hasNativeEngine)
        if (wipe) {
            controller.clearOutput()
            controller.setGuidedOutput("")
            terminalInput = ""
            return
        }
        val lowerCmd = cmd.lowercase()
        if (lowerCmd.startsWith("trace load")) traceFromFile = true
        else if (lowerCmd.startsWith("hf ") || lowerCmd.startsWith("lf ")) traceFromFile = false
        consoleHistory.record(cmd)
        commandHistory = consoleHistory.entries
        terminalRuns++
        terminalInput = ""

        // Legacy Radio Diagnostics fallback (JVM tests without native .so)
        if (controller.legacyRadioConnected && !session.hasNativeEngine) {
            when {
                lowerCmd.startsWith("hw version") -> { command = TestKind.FIRMWARE; runCheck(); return }
                lowerCmd.startsWith("hw tune") -> { command = TestKind.ANTENNA; runCheck(); return }
                lowerCmd.startsWith("hw ping") -> { command = TestKind.LINK; runCheck(); return }
            }
        }
        controller.executeCommand(cmd, asked)
    }

    /** Answers the running command; the text stays in the field when nothing took it. */
    fun sendTerminalInput(text: String): Boolean =
        controller.sendInput(text).also { if (it) terminalInput = "" }

    fun sendTerminalKey(key: dev.proxmark.pocket.nativebridge.Pm3Key): Boolean = controller.sendKey(key)

    fun sendTerminalEnter() = controller.sendEnter()

    fun historyPrevious() {
        terminalInput = consoleHistory.older(terminalInput)
    }

    fun historyNext() {
        terminalInput = consoleHistory.newer(terminalInput)
    }

    /** Earlier command lines containing [query], newest first. */
    fun searchHistory(query: String): List<String> = consoleHistory.matching(query)

    /** What could follow [line]: commands, options, choices and file names. */
    suspend fun complete(line: String): Completion = controller.complete(line)

    private fun vocabIndex(): List<Pair<String, String>> {
        val current = vocabulary
        if (current !== cachedVocabRef) {
            cachedVocabRef = current
            cachedVocabLower = current.map { it to it.lowercase() }
        }
        return cachedVocabLower
    }

    fun autocompleteSuggestions(query: String): List<String> {
        val trimmedStart = query.trimStart()
        val q = trimmedStart.lowercase()
        if (q.isEmpty()) return emptyList()
        val qTrimEnd = q.trimEnd()

        val flagSuggestions = flagCompletionsFor(trimmedStart)
        val exactPrefix = mutableListOf<String>()
        val containsMatch = mutableListOf<String>()
        val allowContains = q.length >= 3 && !q.contains(" -")
        for ((item, lower) in vocabIndex()) {
            if (lower == qTrimEnd) continue
            when {
                lower.startsWith(q) -> exactPrefix.add(item)
                allowContains && lower.contains(qTrimEnd) -> containsMatch.add(item)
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

        if (!endsWithSpace && !lastToken.startsWith("-")) return emptyList()

        val lowerBase = prefixWithoutLast.lowercase()
        val matchingTools = ToolCatalog.tools.filter { tool ->
            val tc = tool.name.lowercase()
            lowerBase == tc || lowerBase.startsWith("$tc ")
        }.sortedByDescending { it.name.length }

        val flags = LinkedHashSet<String>()
        matchingTools.firstOrNull()?.params?.forEach { param ->
            if (param.flag.isNotBlank()) flags.add(param.flag)
            param.choices.filter { it.startsWith("-") }.forEach { flags.add(it) }
        }
        val knownCommand = matchingTools.isNotEmpty() ||
            vocabIndex().any { (_, lower) -> lower == lowerBase || lowerBase.startsWith("$lower ") }
        if (!knownCommand) return emptyList()

        flags.add("-h")
        val usedTokens = lowerBase.split(Regex("\\s+")).toSet()
        return flags
            .filter { f -> f.lowercase() !in usedTokens && (lastToken.isEmpty() || f.startsWith(lastToken, ignoreCase = true)) }
            .map { f -> "$prefixWithoutLast $f" }
            .take(8)
    }

    /** Why the reader in use cannot be flashed, or null. Ask before offering to flash. */
    fun flashRefusal(): String? = controller.flashRefusal()

    /** Picked images that wait for a yes: nothing is written before it. */
    var quickFlash by mutableStateOf<FlashPlan?>(null)
        private set
    private var quickFlashReader: Any? = null

    /** Asks before [images] are written. Returns why they cannot be flashed, or null. */
    fun offerFlash(images: List<StagedImage>, unlockBootloader: Boolean, force: Boolean): String? {
        if (images.isEmpty()) return null
        // busy since the picker opened: the choice must not vanish without a word
        if (busy) return "The app is busy. Choose the files again when the current command has finished."
        flashRefusal()?.let { return it }
        val job = FlashJob(
            FlashSource.Files(images), FlashOptions(unlockBootloader, force),
            tcpHost = tcpHost, tcpPort = tcpPort.toIntOrNull() ?: FlashJob.DEFAULT_TCP_PORT
        )
        val wireless = FirmwareTargets.currentIsWireless(activeUsbDevice != null, transport)
        // the user's own files need neither the bundled images nor the iCopy-X client
        val plan = FirmwarePlanner.plan(job, null, controller.readerTraits, wireless,
            icopyxBundled = false, bootromAtRisk = controller.bootromAtRisk)
        if (plan.blocker == null) {
            quickFlash = plan
            quickFlashReader = controller.readerKey
        }
        // the planner does not know whether the repair is done and only the question is left
        return if (plan.blocker == FirmwarePlanner.BOOTROM_UNFINISHED_BLOCKER) controller.bootromBlocker()
        else plan.blocker
    }

    fun confirmQuickFlash() {
        val plan = quickFlash ?: return
        quickFlash = null
        if (busy) {
            actionFailed("The app is busy, so nothing was flashed. Choose the files again when it has finished.")
            return
        }
        if (quickFlashReader != controller.readerKey) {
            actionFailed(READER_CHANGED)
            return
        }
        // progress, the bootloader question and what to do next are on the Firmware page
        firmwareScreen = true
        controller.flashFirmware(plan.job)
    }

    fun dropQuickFlash() {
        quickFlash = null
    }

    /**
     * Runs one bundled host tool (mfkey32, hitag2crack helpers, …). Stays on the current screen —
     * unlike [flashFirmware] this never touches the device link, so there is nothing to switch
     * the Terminal tab over for. Output also streams into the terminal, same as any command.
     */
    fun runHostTool(binary: String, args: List<String>) {
        if (busy) return
        lastHostRun = binary to outputTotalChars
        controller.runHostTool(binary, args, ::log)
    }

    /**
     * Builds the `script run` command for the script action sheet's Run button: resolves
     * [scriptName] the same way `script run` itself would, then defers to
     * [ScriptLibrary.buildRunCommand] for the absolute-path and `;`/newline safety it provides.
     * Falls back to a plain, still-sanitized `script run <name> <args>` when the script can no
     * longer be resolved (e.g. it was deleted between opening the sheet and tapping Run), so the
     * terminal reports a normal "not found" instead of the tap silently doing nothing.
     */
    fun buildScriptRunCommand(scriptName: String, args: String): String {
        val context = getApplication<Application>()
        val entry = ScriptLibrary.kindForFileName(scriptName)?.let { ScriptLibrary.resolve(context, it, scriptName) }
        if (entry != null) return ScriptLibrary.buildRunCommand(entry, args)
        val safeArgs = args.filterNot { it == ';' || it == '\n' || it == '\r' }.trim()
        return if (safeArgs.isEmpty()) "script run $scriptName" else "script run $scriptName $safeArgs"
    }

    fun runCheck() {
        val console = page == Page.COMMANDS
        val kind = if (console) command else test ?: return
        if (!connected || busy) return
        val count = if (console) pingCount else 5
        val prefix = if (demo) "DEMO" else deviceName
        log("[$prefix]  ${kind.command}")
        controller.progress = "Reading device…"
        result = null
        controller.launchAction(::log) {
            val report = when (kind) {
                TestKind.LINK -> {
                    val demoTimes = listOf(29, 34, 26, 38, 33)
                    val times = List(count) { index ->
                        controller.progress = "Ping ${index + 1} of $count"
                        if (index != 0) delay(40)
                        val elapsed = when {
                            demo -> demoTimes[index % demoTimes.size]
                            controller.legacyRadioConnected -> controller.radio.ping()
                            else -> {
                                val t0 = System.nanoTime()
                                val r = session.execute("hw ping") {}
                                if (!r.ok) throw IOException(r.error ?: "Ping failed")
                                // the client's own timing leaves out the app's process I/O
                                ReportParser.pingMillis(r.output)
                                    ?: ((System.nanoTime() - t0 + 999_999) / 1_000_000).toInt().coerceAtLeast(1)
                            }
                        }
                        log("Reply ${index + 1}/$count   $elapsed ms")
                        elapsed
                    }
                    controller.latency = times.average().roundToInt()
                    Report.link(deviceName, times, demo)
                }
                TestKind.FIRMWARE -> when {
                    demo -> {
                        delay(200)
                        Report.firmware(deviceName, "Proxmark3 RDV4\nOS 4.9237 (sample)", 0x270B0A40, 327680, 524288, true)
                    }
                    controller.legacyRadioConnected -> {
                        val data = controller.radio.firmware()
                        Report.firmware(deviceName, data.version, data.chipId, data.usedBytes, data.totalBytes, false)
                    }
                    else -> {
                        val r = session.execute("hw version") {}
                        if (!r.ok && r.output.isBlank()) throw IOException(r.error ?: "Firmware query failed")
                        controller.ingestHardwareOutput("hw version", r.output)
                        ReportParser.parseFirmware(deviceName, r.output, false)
                    }
                }
                TestKind.ANTENNA -> {
                    controller.progress = "Measuring antennas…"
                    when {
                        demo -> {
                            delay(250)
                            val samples = List(256) { (2 + 46 * exp(-((it - 94) / 13.0).pow(2))).toInt() }
                            Report.antenna(deviceName, 24100, 21970, 18420, 24580, 94, samples, true)
                        }
                        controller.legacyRadioConnected -> Report.antenna(deviceName, controller.radio.antenna())
                        else -> {
                            val r = session.execute("hw tune") {}
                            if (!r.ok && r.output.isBlank()) throw IOException(r.error ?: "Antenna test failed")
                            // a tune that got no answer must not be kept as two dead antennas
                            if (!ReportParser.hasAntennaReading(r.output)) {
                                throw IOException("The antenna test got no reading. Check the connection and try again.")
                            }
                            controller.ingestHardwareOutput("hw tune", r.output)
                            ReportParser.parseAntenna(deviceName, r.output, false)
                        }
                    }
                }
            }
            if (console) {
                if (kind != TestKind.LINK) report.lines.forEach { (label, value) -> log("$label  $value") }
                log("✓ ${report.summary}\n")
            } else result = report
            controller.progress = null
            if (demo) examples = (listOf(report) + examples).take(History.LIMIT)
            else {
                reports = (listOf(report) + reports).take(History.LIMIT)
                history.save(reports)
            }
        }
    }

    override fun onCleared() {
        stopBleScanning()
        if (ownsController) {
            controller.shutdown()
        } else {
            // Detach UI callbacks cleanly while keeping active hardware connections,
            // running RF/flash coroutines, live terminal buffer, and FGS alive!
            controller.onResourcesChanged = null
            controller.onOutcome = null
            controller.onLastConnectionSaved = null
            controller.onRequestUsbPermission = null
            controller.onDemoExited = null
            if (!hardwareConnected && !flashing && activeCommandLabel == null && listening == null) {
                Pm3ForegroundService.stop(getApplication())
            }
        }
    }
}
