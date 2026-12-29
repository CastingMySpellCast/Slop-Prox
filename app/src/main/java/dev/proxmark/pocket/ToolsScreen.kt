package dev.proxmark.pocket

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.proxmark.pocket.tools.HostTool
import dev.proxmark.pocket.tools.HostToolCatalog
import dev.proxmark.pocket.tools.KeyDictionarySummary
import dev.proxmark.pocket.tools.ParamFileKind
import dev.proxmark.pocket.tools.ProxTool
import dev.proxmark.pocket.tools.SampleTrace
import dev.proxmark.pocket.tools.TagWorkflowEngine
import dev.proxmark.pocket.tools.ToolCatalog
import dev.proxmark.pocket.tools.ToolCategory
import java.io.File
import dev.proxmark.pocket.tools.ScriptLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun ColumnScope.ToolsScreen(
    model: PocketModel,
    connect: () -> Unit,
    pickImportFile: () -> Unit,
    pickFirmwareFiles: (unlockBootloader: Boolean, force: Boolean) -> Unit,
    shareFile: (File) -> Unit,
    /** The categories this page offers. With only one, there is nothing to search or choose. */
    categories: List<ToolCategory> = catalogCategories
) {
    val browsing = categories.size > 1
    val category = categories.singleOrNull() ?: model.toolCategory
    // An open sheet is kept by name, so that turning the phone leaves it open with what was typed.
    // A yes to a write is asked again instead.
    var activeToolId by rememberSaveable { mutableStateOf<String?>(null) }
    val activeTool = activeToolId?.let { id -> ToolCatalog.tools.firstOrNull { it.id == id } }
    var pendingDestructive by remember { mutableStateOf<PendingWrite?>(null) }
    var activeScript by rememberSaveable { mutableStateOf<String?>(null) }
    var hostBinary by rememberSaveable { mutableStateOf<String?>(null) }
    var openProducedFile by rememberSaveable { mutableStateOf<File?>(null) }
    var unlockBootloader by rememberSaveable { mutableStateOf(false) }
    var forceFlash by rememberSaveable { mutableStateOf(false) }

    // Vault sub-tab & dictionary sheets hosted cleanly outside LazyColumn items
    var vaultTab by rememberSaveable { mutableStateOf(VaultTab.FILES) }
    // Back inside a folder goes up one, not off the page
    BackHandler(model.page == Page.VAULT && vaultTab == VaultTab.FILES && model.workspacePath.isNotEmpty()) {
        model.navigateWorkspaceUp()
    }
    var editedDictionary by rememberSaveable { mutableStateOf<String?>(null) }
    var creatingDict by rememberSaveable { mutableStateOf(false) }

    // First-launch resource extraction progress banner
    if (model.extractingResources) {
        Surface(
            Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp),
            shape = RoundedCornerShape(16.dp),
            color = colorScheme.primaryContainer
        ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                Text(
                    "Unpacking bundled Iceman Lua scripts & key dictionaries (${model.extractedFileCount} files)…",
                    style = typography.labelMedium,
                    color = colorScheme.onPrimaryContainer
                )
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
    }

    if (browsing) {
        // Search bar across all tools & scripts
        OutlinedTextField(
            value = model.toolSearch,
            onValueChange = { model.toolSearch = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            shape = RoundedCornerShape(20.dp),
            placeholder = { Text("Filter tools, commands, or Lua scripts…") },
            trailingIcon = {
                if (model.toolSearch.isNotEmpty()) {
                    IconButton(onClick = { model.toolSearch = "" }) {
                        Symbol(R.drawable.ic_close, "Clear filter")
                    }
                }
            }
        )

        Spacer(Modifier.height(8.dp))

        // Category tabs
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            AssistChip(onClick = { model.showCommandBrowser = true }, label = { Text("All commands") })
            categories.forEach { cat ->
                FilterChip(
                    selected = category == cat,
                    onClick = {
                        model.toolCategory = cat
                        if (cat == ToolCategory.VAULT || cat == ToolCategory.SCRIPTS) {
                            model.refreshResourcesState()
                        }
                    },
                    label = { Text(cat.title) }
                )
            }
        }

        Spacer(Modifier.height(10.dp))
    }

    val listState = rememberLazyListState()
    // a notice sits at the top of the list, so go there when one arrives
    LaunchedEffect(model.vaultNotice) {
        if (model.vaultNotice != null && category == ToolCategory.VAULT) listState.animateScrollToItem(0)
    }
    // To the top for another category or search, not again when the page is rebuilt around the same one.
    val shown = "${category.name}|${model.toolSearch}"
    var scrolledFor by rememberSaveable { mutableStateOf(shown) }
    LaunchedEffect(shown) {
        if (shown != scrolledFor) {
            scrolledFor = shown
            listState.scrollToItem(0)
        }
    }

    val query = if (browsing) model.toolSearch.trim() else ""
    val matchingTools = remember(query) {
        if (query.isEmpty()) emptyList() else ToolCatalog.search(query)
    }
    val matchingScripts = remember(query, model.luaScripts, model.cmdScripts, model.pyScripts) {
        if (query.isEmpty()) emptyList()
        else {
            val q = query.lowercase()
            buildList {
                for (s in model.luaScripts) if (s.lowercase().contains(q)) add(s)
                for (s in model.cmdScripts) if (s.lowercase().contains(q)) add(s)
                for (s in model.pyScripts) if (s.lowercase().contains(q)) add(s)
            }
        }
    }

    val categoryTools = remember(category, model.workflow.capabilities, model.showAllHardwareTools) {
        when (category) {
            ToolCategory.GUIDED, ToolCategory.PHONE_NFC, ToolCategory.VAULT -> emptyList()
            ToolCategory.HARDWARE -> TagWorkflowEngine.filterHardwareTools(
                ToolCatalog.byCategory(ToolCategory.HARDWARE),
                model.workflow.capabilities,
                model.showAllHardwareTools
            )
            else -> ToolCatalog.byCategory(category)
        }
    }
    val groupedCategoryTools = remember(categoryTools) {
        categoryTools.groupBy { it.group }.entries.toList()
    }
    val groupedSearchTools = remember(matchingTools) {
        matchingTools.groupBy { it.group }.entries.toList()
    }

    val onSelectTool: (ProxTool) -> Unit = remember {
        { tool ->
            when {
                // a sheet is where a tool without options says what to do first
                tool.params.isNotEmpty() || tool.placementHint != null && !tool.destructive -> activeToolId = tool.id
                tool.requiresDevice && !model.connected -> connect()
                tool.destructive -> pendingDestructive = PendingWrite(
                    title = tool.title,
                    command = tool.command,
                    placementPrompt = tool.placementHint,
                    switchToTerminal = true,
                    warning = tool.warning
                )
                else -> model.runTerminalCommand(tool.command, switchToTerminal = true)
            }
        }
    }
    val onLoadToTerminal: (String) -> Unit = remember {
        { cmd ->
            model.terminalInput = cmd
            model.navigate(Page.COMMANDS)
        }
    }

    // Virtualized LazyColumn keeps every category tap, script list, Vault list, and search instant!
    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f)
            .testTag("tools_lazy_list"),
        contentPadding = PaddingValues(bottom = 26.dp)
    ) {
        when {
            query.isNotEmpty() -> {
                item(key = "search_all_commands", contentType = "browse") {
                    TextButton(onClick = {
                        model.commandBrowser.selected = null
                        model.commandBrowser.query = query
                        model.showCommandBrowser = true
                    }) { Text("Search all client commands for \"$query\"") }
                }
                if (matchingTools.isEmpty() && matchingScripts.isEmpty()) {
                    item(key = "empty_search", contentType = "empty") {
                        EmptyToolsCard(
                            "No matching tools",
                            "You can still run any Iceman command directly in the Terminal tab."
                        )
                    }
                } else {
                    if (groupedSearchTools.isNotEmpty()) {
                        toolGroupItems(
                            prefix = "search",
                            groups = groupedSearchTools,
                            onSelectTool = onSelectTool,
                            onLoadToTerminal = onLoadToTerminal
                        )
                    }
                    if (matchingScripts.isNotEmpty()) {
                        item(key = "search_scripts_hdr", contentType = "header") {
                            Text(
                                "Matching Scripts",
                                Modifier.padding(start = 4.dp, top = 12.dp, bottom = 6.dp),
                                style = typography.titleMedium,
                                fontWeight = FontWeight.Medium
                            )
                        }
                        scriptsItems(
                            prefix = "search_scr",
                            scripts = matchingScripts,
                            onSelect = { activeScript = it }
                        )
                    }
                }
            }

            category == ToolCategory.SCRIPTS -> {
                if (groupedCategoryTools.isNotEmpty()) {
                    toolGroupItems(
                        prefix = "trace_calc",
                        groups = groupedCategoryTools,
                        onSelectTool = onSelectTool,
                        onLoadToTerminal = onLoadToTerminal
                    )
                }
                item(key = "scripts_summary", contentType = "scripts_hdr") {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "${model.luaScripts.size} Lua · ${model.pyScripts.size} Python · ${model.cmdScripts.size} Cmd scripts",
                            Modifier.weight(1f),
                            style = typography.titleSmall,
                            color = colorScheme.onSurfaceVariant
                        )
                        ImportScriptButton(model)
                        TextButton(onClick = { model.runTerminalCommand("script list", switchToTerminal = true) }) {
                            Text("script list")
                        }
                    }
                }
                if (model.luaScripts.isEmpty() && model.cmdScripts.isEmpty() && model.pyScripts.isEmpty()) {
                    item(key = "scripts_empty", contentType = "empty") {
                        EmptyToolsCard(
                            "Bundled scripts",
                            "Lua, Python and command scripts unpack automatically from APK assets into ~/.proxmark3/."
                        )
                    }
                } else {
                    if (model.luaScripts.isNotEmpty()) {
                        item(key = "lua_hdr", contentType = "header") {
                            Text(
                                "Lua Scripts",
                                Modifier.padding(start = 4.dp, bottom = 6.dp),
                                style = typography.titleMedium,
                                fontWeight = FontWeight.Medium
                            )
                        }
                        scriptsItems("lua", model.luaScripts) { activeScript = it }
                    }
                    if (model.pyScripts.isNotEmpty()) {
                        item(key = "py_hdr", contentType = "header") {
                            Text(
                                "Python Scripts",
                                Modifier.padding(start = 4.dp, top = 14.dp, bottom = 6.dp),
                                style = typography.titleMedium,
                                fontWeight = FontWeight.Medium
                            )
                        }
                        scriptsItems("py", model.pyScripts) { activeScript = it }
                    }
                    if (model.cmdScripts.isNotEmpty()) {
                        item(key = "cmd_hdr", contentType = "header") {
                            Text(
                                "Command Scripts",
                                Modifier.padding(start = 4.dp, top = 14.dp, bottom = 6.dp),
                                style = typography.titleMedium,
                                fontWeight = FontWeight.Medium
                            )
                        }
                        scriptsItems("cmd", model.cmdScripts) { activeScript = it }
                    }
                }
                item(key = "host_tools_hdr", contentType = "header") {
                    Column(Modifier.fillMaxWidth()) {
                        Text(
                            "Host Tools",
                            Modifier.padding(start = 4.dp, top = 18.dp, bottom = 2.dp),
                            style = typography.titleMedium,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            "Bundled native key-recovery helpers (mfkey32, hitag2crack, …), run offline on captured data.",
                            Modifier.padding(start = 4.dp, bottom = 8.dp),
                            style = typography.bodySmall,
                            color = colorScheme.onSurfaceVariant
                        )
                    }
                }
                hostToolItems(model.hostToolNames, model.hostToolsListed) { tool -> hostBinary = tool.binary }

                if (model.sampleTraces.isNotEmpty()) {
                    item(key = "sample_traces_hdr", contentType = "header") {
                        Text(
                            "Sample Traces",
                            Modifier.padding(start = 4.dp, top = 18.dp, bottom = 6.dp),
                            style = typography.titleMedium,
                            fontWeight = FontWeight.Medium
                        )
                    }
                    sampleTraceItems(model.sampleTraces) { sample ->
                        model.runTerminalCommand(dev.proxmark.pocket.tools.SampleTraceLibrary.openCommand(sample), switchToTerminal = true)
                    }
                }

                producedFileItems(model) { file -> openProducedFile = file }
            }

            category == ToolCategory.VAULT -> {
                vaultSectionItems(
                    model = model,
                    vaultTab = vaultTab,
                    onSelectTab = { tab ->
                        vaultTab = tab
                        model.refreshResourcesState()
                    },
                    pickImportFile = pickImportFile,
                    onCreateDict = { creatingDict = true },
                    onEditDict = { editedDictionary = it.file.path }
                )
            }

            else -> {
                if (!model.connected) {
                    item(key = "connect_banner", contentType = "banner") {
                        Surface(
                            Modifier
                                .fillMaxWidth()
                                .padding(bottom = 10.dp),
                            shape = RoundedCornerShape(16.dp),
                            color = colorScheme.secondaryContainer
                        ) {
                            Row(
                                Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "Connect a Proxmark for live RF commands, or use Phone NFC / offline tools.",
                                    Modifier.weight(1f),
                                    style = typography.bodySmall,
                                    color = colorScheme.onSecondaryContainer
                                )
                                TextButton(onClick = connect) { Text("Connect") }
                            }
                        }
                    }
                }

                if (category == ToolCategory.HARDWARE) {
                    item(key = "fw_flash_card", contentType = "flash_card") {
                        FirmwareFlashCard(
                            model = model,
                            unlockBootloader = unlockBootloader,
                            onUnlockChanged = { unlockBootloader = it },
                            forceFlash = forceFlash,
                            onForceChanged = { forceFlash = it },
                            onPickAndFlash = { pickFirmwareFiles(unlockBootloader, forceFlash) }
                        )
                        Spacer(Modifier.height(10.dp))
                    }
                    val allHwSize = ToolCatalog.byCategory(ToolCategory.HARDWARE).size
                    val hiddenCount = allHwSize - categoryTools.size
                    if (hiddenCount > 0 || model.showAllHardwareTools) {
                        item(key = "hw_filter_bar", contentType = "filter_bar") {
                            val caps = model.workflow.capabilities
                            val hwLabel = when {
                                model.showAllHardwareTools -> "Showing all hardware tools"
                                caps.isPm5 -> "Filtered for Proxmark5"
                                caps.hasRdv4Flash || caps.hasRdv4Smartcard -> "Filtered for RDV4"
                                else -> "Filtered for connected reader"
                            }
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 4.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    hwLabel,
                                    Modifier.weight(1f),
                                    style = typography.labelMedium,
                                    color = colorScheme.onSurfaceVariant
                                )
                                FilterChip(
                                    selected = model.showAllHardwareTools,
                                    onClick = { model.showAllHardwareTools = !model.showAllHardwareTools },
                                    label = {
                                        Text(
                                            if (model.showAllHardwareTools) "Show all hardware tools"
                                            else "Show all (+$hiddenCount)"
                                        )
                                    }
                                )
                            }
                        }
                    }
                }

                toolGroupItems(
                    prefix = category.name,
                    groups = groupedCategoryTools,
                    onSelectTool = onSelectTool,
                    onLoadToTerminal = onLoadToTerminal
                )
            }
        }
    }

    // Vault Dictionary Sheets
    if (creatingDict) {
        CreateDictionarySheet(
            onDismiss = { creatingDict = false },
            existingNames = model.dictionaries.toSet(),
            onCreate = { name, initialKeys ->
                val created = model.createKeyDictionary(name, initialKeys)
                creatingDict = false
                if (created != null) {
                    editedDictionary = created.path
                }
            }
        )
    }

    // A sheet can come back after the app was away, naming a file that has gone since.
    editedDictionary?.let { path ->
        val file = File(path)
        if (!file.isFile) {
            Gone(model, file.name) { editedDictionary = null }
            return@let
        }
        val dict = KeyDictionarySummary(file.nameWithoutExtension, file, keyCount = 0, sampleKeys = emptyList())
        KeyDictionaryEditorSheet(
            summary = dict,
            onDismiss = { editedDictionary = null },
            onAddKeys = { rawKeys, done -> model.addKeysToDictionary(dict.file, rawKeys, done) },
            onRemoveKey = { key, done -> model.removeKeyFromDictionary(dict.file, key) { done() } },
            onRename = { name ->
                model.renameWorkspaceEntry(model.dictionaryEntry(dict.file), name) { renamed ->
                    if (renamed != null) editedDictionary = renamed.path
                }
            },
            onDelete = {
                editedDictionary = null
                model.deleteWorkspaceEntry(model.dictionaryEntry(dict.file))
            },
            onUseWithAutopwn = {
                editedDictionary = null
                model.runTerminalCommand("hf mf autopwn -f ${dict.name}", switchToTerminal = true)
            }
        )
    }

    // Parameter builder sheet
    activeTool?.let { tool ->
        ToolParamDialog(
            tool = tool,
            model = model,
            onDismiss = { activeToolId = null },
            onLoadInTerminal = { built ->
                activeToolId = null
                model.terminalInput = built
                model.navigate(Page.COMMANDS)
            },
            onRun = { built ->
                // the sheet stays until the yes, so that a Cancel loses nothing typed
                if (tool.destructive) {
                    pendingDestructive = PendingWrite(tool.title, built, tool.placementHint, true, warning = tool.warning)
                } else {
                    activeToolId = null
                    model.runTerminalCommand(built, switchToTerminal = true)
                }
            },
            connect = connect
        )
    }

    // Lua / Python / Cmd script argument bottom sheet. Never sends `-h` for a `.cmd` script: that
    // would really run it (see ScriptActionSheet's doc comment), so the sheet shows its source
    // instead and only offers "Run -h" for kinds where it is a real, non-executing convention.
    activeScript?.let { scriptName ->
        ScriptActionSheet(
            model = model,
            scriptName = scriptName,
            onDismiss = { activeScript = null },
            onRun = { args, helpOnly ->
                val command = model.buildScriptRunCommand(scriptName, args)
                if (helpOnly) {
                    activeScript = null
                    model.runTerminalCommand(command, switchToTerminal = true)
                } else {
                    pendingDestructive = PendingWrite(scriptName, command, warning = SCRIPT_WARNING)
                }
            }
        )
    }

    // Host tool argument entry, streaming output and Stop
    hostBinary?.let { binary ->
        val tool = remember(binary) { HostToolCatalog.forBinary(binary) }
        HostToolRunSheet(model = model, tool = tool, onDismiss = { hostBinary = null })
    }

    // Format-aware viewer for a file a command/script/tool produced (text, JSON, CSV, HTML, SVG, PNG)
    openProducedFile?.let { file ->
        if (!file.isFile) Gone(model, file.name) { openProducedFile = null }
        else ProducedFileViewerSheet(file = file, shareFile = shareFile, onDismiss = { openProducedFile = null })
    }

    // Destructive write / wipe confirmation dialog with card-swap placement guidance
    pendingDestructive?.let { pending ->
        ConfirmWriteDialog(pending, model, confirmed = {
            activeToolId = null
            activeScript = null
        }) { pendingDestructive = null }
    }

    // Interactive Vault Inspector / Dump Editor / Diff sheet (loads diff candidates off Main thread)
    model.previewFile?.let { entry ->
        val others by produceState<List<File>>(emptyList(), entry.file.absolutePath, model.savedDumps) {
            value = model.loadOtherDumpFiles(entry.file)
        }
        WorkspaceInspectorSheet(
            entry = entry,
            rawContent = model.previewContent,
            initialBytes = model.previewBytes,
            initialStructured = model.previewStructuredDump,
            otherDumps = others,
            onDismiss = model::closePreview,
            onShare = { shareFile(entry.file) },
            onDelete = { model.deleteWorkspaceEntry(entry) },
            onRename = { model.renameWorkspaceEntry(entry, it) },
            onSaveModifiedDump = { suggestedName, bytes, cloneCmd ->
                model.saveModifiedDump(suggestedName, bytes, cloneCmd, beside = entry.file)
            },
            onOpenCopy = model::previewSavedCopy,
            onSyncKeysToDictionary = { file -> model.syncKeysFromFileToDictionary(file) },
            busy = model.busy,
            edits = model.previewEdits,
            onWriteViaPhoneNfc = { name, bytes, structured, unknown, mfuHeader ->
                model.closePreview()
                model.activePhoneNfcTask = when (structured) {
                    is dev.proxmark.pocket.tools.StructuredDump.Mifare ->
                        dev.proxmark.pocket.nfc.PhoneNfcTask.WriteMifareClassic(
                            sourceName = name,
                            dumpBytes = bytes,
                            writeBlock0Cuid = true,
                            writeTrailers = true,
                            dictName = null,
                            unknown = unknown
                        )
                    is dev.proxmark.pocket.tools.StructuredDump.Ntag ->
                        dev.proxmark.pocket.nfc.PhoneNfcTask.WriteNtagUltralight(
                            sourceName = name,
                            dumpBytes = bytes,
                            passwordHex = null,
                            includeConfigPages = false,
                            unknown = unknown,
                            mfuHeader = mfuHeader
                        )
                    else -> null
                }
            },
            onRunCommand = { cmd ->
                model.closePreview()
                model.runTerminalCommand(cmd, switchToTerminal = true)
            }
        )
    }
}

/** Closes a sheet whose file is no longer there, and says so. */
@Composable
internal fun Gone(model: PocketModel, name: String, close: () -> Unit) {
    LaunchedEffect(name) {
        model.actionFailed("$name is no longer there.")
        close()
    }
}

private fun LazyListScope.toolGroupItems(
    prefix: String,
    groups: List<Map.Entry<String, List<ProxTool>>>,
    onSelectTool: (ProxTool) -> Unit,
    onLoadToTerminal: (String) -> Unit
) {
    groups.forEach { (groupName, items) ->
        item(key = "${prefix}_grp_$groupName", contentType = "tool_hdr") {
            Text(
                groupName,
                Modifier.padding(start = 4.dp, top = 10.dp, bottom = 6.dp),
                style = typography.titleMedium,
                fontWeight = FontWeight.Medium
            )
        }
        itemsIndexed(
            items = items,
            key = { _, tool -> "${prefix}_tool_${tool.id}" },
            contentType = { _, _ -> "tool_row" }
        ) { idx, tool ->
            Surface(
                onClick = { onSelectTool(tool) },
                shape = groupShape(idx, items.size),
                color = colorScheme.surfaceContainerLowest,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = if (idx == items.lastIndex) 6.dp else 3.dp)
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(tool.title, style = typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            if (!tool.requiresDevice) {
                                Spacer(Modifier.width(6.dp))
                                Surface(shape = CircleShape, color = colorScheme.secondaryContainer) {
                                    Text(
                                        "No reader needed",
                                        Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                        fontSize = 10.sp,
                                        color = colorScheme.onSecondaryContainer
                                    )
                                }
                            }
                            if (tool.destructive) {
                                Spacer(Modifier.width(6.dp))
                                Surface(shape = CircleShape, color = colorScheme.errorContainer) {
                                    Text(
                                        "Write",
                                        Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                        fontSize = 10.sp,
                                        color = colorScheme.onErrorContainer
                                    )
                                }
                            }
                        }
                        Text(
                            tool.command,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            color = colorScheme.primary,
                            modifier = Modifier.padding(top = 2.dp)
                        )
                        Text(
                            tool.summary,
                            style = typography.bodySmall,
                            color = colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp)
                        )
                    }
                    IconButton(onClick = { onLoadToTerminal(tool.command) }) {
                        Symbol(R.drawable.ic_commands, "Edit in terminal", tint = colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

internal fun LazyListScope.scriptsItems(
    prefix: String,
    scripts: List<String>,
    onSelect: (String) -> Unit
) {
    itemsIndexed(
        items = scripts,
        key = { _, name -> "${prefix}_$name" },
        contentType = { _, _ -> "script_row" }
    ) { idx, name ->
        val context = LocalContext.current
        val about by produceState("", name) {
            value = withContext(Dispatchers.IO) { ScriptLibrary.describe(context, name) }
        }
        Surface(
            onClick = { onSelect(name) },
            shape = groupShape(idx, scripts.size),
            color = colorScheme.surfaceContainerLowest,
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 3.dp)
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 15.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        name,
                        fontFamily = FontFamily.Monospace,
                        style = typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (about.isNotEmpty()) {
                        Text(
                            about,
                            style = typography.bodySmall,
                            color = colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Symbol(R.drawable.ic_play_arrow, tint = colorScheme.primary)
            }
        }
    }
}
