package dev.proxmark.pocket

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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.proxmark.pocket.tools.KeyDictionarySummary
import dev.proxmark.pocket.tools.NextStepAction
import dev.proxmark.pocket.tools.ParamFileKind
import dev.proxmark.pocket.tools.ProxTool
import dev.proxmark.pocket.tools.TagWorkflowEngine
import dev.proxmark.pocket.tools.ToolCatalog
import dev.proxmark.pocket.tools.ToolCategory
import java.io.File

private data class PendingWrite(
    val title: String,
    val command: String,
    val placementPrompt: String? = null,
    val switchToTerminal: Boolean = true,
    val guidedStep: NextStepAction? = null
)

@Composable
fun ColumnScope.ToolsScreen(
    model: PocketModel,
    connect: () -> Unit,
    pickImportFile: () -> Unit,
    pickFirmwareFiles: (unlockBootloader: Boolean, force: Boolean) -> Unit,
    shareFile: (File) -> Unit
) {
    var activeTool by remember { mutableStateOf<ProxTool?>(null) }
    var pendingDestructive by remember { mutableStateOf<PendingWrite?>(null) }
    var activeScript by remember { mutableStateOf<String?>(null) }
    var unlockBootloader by remember { mutableStateOf(false) }
    var forceFlash by remember { mutableStateOf(false) }

    // Vault sub-tab & dictionary sheets hosted cleanly outside LazyColumn items
    var vaultTab by remember { mutableStateOf(VaultTab.FILES) }
    var editingDict by remember { mutableStateOf<KeyDictionarySummary?>(null) }
    var creatingDict by remember { mutableStateOf(false) }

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
        ToolCategory.entries.forEach { cat ->
            FilterChip(
                selected = model.toolCategory == cat,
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

    val listState = rememberLazyListState()
    LaunchedEffect(model.toolCategory, model.toolSearch) {
        listState.scrollToItem(0)
    }

    val query = model.toolSearch.trim()
    val matchingTools = remember(query) {
        if (query.isEmpty()) emptyList() else ToolCatalog.search(query)
    }
    val matchingScripts = remember(query, model.luaScripts, model.cmdScripts) {
        if (query.isEmpty()) emptyList()
        else {
            val q = query.lowercase()
            buildList {
                for (s in model.luaScripts) if (s.lowercase().contains(q)) add(s)
                for (s in model.cmdScripts) if (s.lowercase().contains(q)) add(s)
            }
        }
    }

    val categoryTools = remember(model.toolCategory, model.workflow.capabilities, model.showAllHardwareTools) {
        when (model.toolCategory) {
            ToolCategory.GUIDED, ToolCategory.PHONE_NFC, ToolCategory.SCRIPTS, ToolCategory.VAULT -> emptyList()
            ToolCategory.HARDWARE -> TagWorkflowEngine.filterHardwareTools(
                ToolCatalog.byCategory(ToolCategory.HARDWARE),
                model.workflow.capabilities,
                model.showAllHardwareTools
            )
            else -> ToolCatalog.byCategory(model.toolCategory)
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
                tool.params.isNotEmpty() -> activeTool = tool
                tool.destructive -> pendingDestructive = PendingWrite(
                    title = tool.title,
                    command = tool.command,
                    placementPrompt = tool.placementHint,
                    switchToTerminal = true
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

            model.toolCategory == ToolCategory.GUIDED -> {
                item(key = "guided_root", contentType = "guided") {
                    Column(Modifier.fillMaxWidth()) {
                        GuidedWorkflowSection(
                            model = model,
                            connect = connect,
                            onRunStep = { step ->
                                if (step.isDestructive && step.phoneNfcKind == null) {
                                    pendingDestructive = PendingWrite(
                                        title = step.title,
                                        command = step.command,
                                        placementPrompt = step.placementPrompt,
                                        switchToTerminal = false,
                                        guidedStep = step
                                    )
                                } else {
                                    model.executeGuidedStep(step, switchToTerminal = false)
                                }
                            },
                            onEditStep = onLoadToTerminal
                        )
                    }
                }
            }

            model.toolCategory == ToolCategory.PHONE_NFC -> {
                item(key = "phone_nfc_root", contentType = "phone_nfc") {
                    Column(Modifier.fillMaxWidth()) {
                        dev.proxmark.pocket.nfc.PhoneNfcSuiteSection(
                            model = model,
                            onStartTask = { task -> model.activePhoneNfcTask = task }
                        )
                    }
                }
            }

            model.toolCategory == ToolCategory.SCRIPTS -> {
                item(key = "scripts_summary", contentType = "scripts_hdr") {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "${model.luaScripts.size} Lua · ${model.cmdScripts.size} Cmd scripts",
                            Modifier.weight(1f),
                            style = typography.titleSmall,
                            color = colorScheme.onSurfaceVariant
                        )
                        TextButton(onClick = { model.runTerminalCommand("script list", switchToTerminal = true) }) {
                            Text("Run script list")
                        }
                    }
                }
                if (model.luaScripts.isEmpty() && model.cmdScripts.isEmpty()) {
                    item(key = "scripts_empty", contentType = "empty") {
                        EmptyToolsCard(
                            "Bundled scripts",
                            "Lua and command scripts unpack automatically from APK assets into ~/.proxmark3/."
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
            }

            model.toolCategory == ToolCategory.VAULT -> {
                vaultSectionItems(
                    model = model,
                    vaultTab = vaultTab,
                    onSelectTab = { tab ->
                        vaultTab = tab
                        model.refreshResourcesState()
                    },
                    pickImportFile = pickImportFile,
                    onCreateDict = { creatingDict = true },
                    onEditDict = { editingDict = it }
                )
            }

            else -> {
                if (!model.connected && model.toolCategory != ToolCategory.ANALYZE) {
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

                if (model.toolCategory == ToolCategory.HARDWARE) {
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
                    prefix = model.toolCategory.name,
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
            onCreate = { name, initialKeys ->
                val created = model.createKeyDictionary(name, initialKeys)
                creatingDict = false
                if (created != null) {
                    editingDict = KeyDictionarySummary(
                        name = created.nameWithoutExtension,
                        file = created,
                        keyCount = 0,
                        sampleKeys = emptyList()
                    )
                }
            }
        )
    }

    editingDict?.let { dict ->
        KeyDictionaryEditorSheet(
            summary = dict,
            onDismiss = { editingDict = null },
            onAddKeys = { rawKeys -> model.addKeysToDictionary(dict.file, rawKeys) },
            onRemoveKey = { key -> model.removeKeyFromDictionary(dict.file, key) },
            onUseWithAutopwn = {
                editingDict = null
                model.runTerminalCommand("hf mf autopwn -f ${dict.name}", switchToTerminal = true)
            }
        )
    }

    // Parameter builder sheet
    activeTool?.let { tool ->
        ToolParamDialog(
            tool = tool,
            model = model,
            onDismiss = { activeTool = null },
            onLoadInTerminal = { built ->
                activeTool = null
                model.terminalInput = built
                model.navigate(Page.COMMANDS)
            },
            onRun = { built ->
                activeTool = null
                if (tool.destructive) {
                    pendingDestructive = PendingWrite(tool.title, built, tool.placementHint, true)
                } else {
                    model.runTerminalCommand(built, switchToTerminal = true)
                }
            }
        )
    }

    // Lua / Cmd script argument bottom sheet
    activeScript?.let { scriptName ->
        ScriptRunSheet(
            scriptName = scriptName,
            onDismiss = { activeScript = null },
            onRun = { args ->
                activeScript = null
                val cmd = if (args.isBlank()) "script run $scriptName" else "script run $scriptName $args"
                model.runTerminalCommand(cmd, switchToTerminal = true)
            },
            onHelp = {
                activeScript = null
                model.runTerminalCommand("script run $scriptName -h", switchToTerminal = true)
            }
        )
    }

    // Destructive write / wipe confirmation dialog with card-swap placement guidance
    pendingDestructive?.let { pending ->
        AlertDialog(
            onDismissRequest = { pendingDestructive = null },
            title = { Text("Confirm ${pending.title}?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!pending.placementPrompt.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = colorScheme.primaryContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.padding(10.dp)) {
                                Text(
                                    "Card & Antenna Placement",
                                    style = typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colorScheme.onPrimaryContainer
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    pending.placementPrompt,
                                    style = typography.bodySmall,
                                    color = colorScheme.onPrimaryContainer
                                )
                            }
                        }
                    }
                    Text(
                        "This command writes or erases tag/device memory:",
                        style = typography.bodySmall,
                        color = colorScheme.onSurfaceVariant
                    )
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = Color(0xFF1A1614),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            pending.command,
                            Modifier.padding(10.dp),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF69DB7C)
                        )
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDestructive = null }) { Text("Cancel") }
            },
            confirmButton = {
                TextButton(onClick = {
                    val chosen = pending
                    pendingDestructive = null
                    val guided = chosen.guidedStep
                    if (guided != null) {
                        model.executeGuidedStep(guided, switchToTerminal = chosen.switchToTerminal)
                    } else {
                        model.runTerminalCommand(chosen.command, switchToTerminal = chosen.switchToTerminal)
                    }
                }) { Text("Run", color = colorScheme.error) }
            }
        )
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
            onSaveModifiedDump = { suggestedName, bytes, cloneCmd ->
                model.saveModifiedDump(suggestedName, bytes, cloneCmd)
            },
            onSyncKeysToDictionary = { file -> model.syncKeysFromFileToDictionary(file) },
            onWriteViaPhoneNfc = { name, bytes, structured ->
                model.closePreview()
                model.activePhoneNfcTask = when (structured) {
                    is dev.proxmark.pocket.tools.StructuredDump.Mifare ->
                        dev.proxmark.pocket.nfc.PhoneNfcTask.WriteMifareClassic(
                            sourceName = name,
                            dumpBytes = bytes,
                            writeBlock0Cuid = true,
                            writeTrailers = false,
                            dictName = null
                        )
                    is dev.proxmark.pocket.tools.StructuredDump.Ntag ->
                        dev.proxmark.pocket.nfc.PhoneNfcTask.WriteNtagUltralight(
                            sourceName = name,
                            dumpBytes = bytes,
                            passwordHex = null,
                            includeConfigPages = false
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
                                        "Offline",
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

private fun LazyListScope.scriptsItems(
    prefix: String,
    scripts: List<String>,
    onSelect: (String) -> Unit
) {
    itemsIndexed(
        items = scripts,
        key = { _, name -> "${prefix}_$name" },
        contentType = { _, _ -> "script_row" }
    ) { idx, name ->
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
                Text(
                    name,
                    Modifier.weight(1f),
                    fontFamily = FontFamily.Monospace,
                    style = typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Symbol(R.drawable.ic_play_arrow, tint = colorScheme.primary)
            }
        }
    }
}

@Composable
private fun FirmwareFlashCard(
    model: PocketModel,
    unlockBootloader: Boolean,
    onUnlockChanged: (Boolean) -> Unit,
    forceFlash: Boolean,
    onForceChanged: (Boolean) -> Unit,
    onPickAndFlash: () -> Unit
) {
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = colorScheme.primaryContainer
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Symbol(R.drawable.ic_flash, tint = colorScheme.primary)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text("Firmware Flasher", style = typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Flash bootrom.elf / fullimage.elf via USB OTG or Wi-Fi TCP using upstream pm3_flash.",
                        style = typography.bodySmall,
                        color = colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = unlockBootloader, onCheckedChange = onUnlockChanged)
                Text("Unlock bootloader (-b)", style = typography.bodySmall)
                Spacer(Modifier.width(12.dp))
                Checkbox(checked = forceFlash, onCheckedChange = onForceChanged)
                Text("Force", style = typography.bodySmall)
            }
            Spacer(Modifier.height(6.dp))
            Button(
                onClick = onPickAndFlash,
                enabled = !model.busy,
                modifier = Modifier.fillMaxWidth()
            ) {
                Symbol(R.drawable.ic_flash, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Select .elf Firmware & Flash")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ToolParamDialog(
    tool: ProxTool,
    model: PocketModel,
    onDismiss: () -> Unit,
    onLoadInTerminal: (String) -> Unit,
    onRun: (String) -> Unit
) {
    val workflow = model.workflow
    var values by remember(tool.id, workflow.lastDumpFile, workflow.lastKeyFile) {
        mutableStateOf(
            tool.params.associate { param ->
                val initial = when {
                    param.defaultValue.isNotBlank() -> param.defaultValue
                    param.fileKind == ParamFileKind.DUMP && !workflow.lastDumpFile.isNullOrBlank() ->
                        workflow.lastDumpFile
                    param.fileKind == ParamFileKind.KEY && !workflow.lastKeyFile.isNullOrBlank() ->
                        workflow.lastKeyFile
                    param.fileKind == ParamFileKind.TRACE ->
                        model.savedTraces.firstOrNull().orEmpty()
                    else -> ""
                }
                param.id to initial
            }
        )
    }
    val built = tool.buildCommand(values)
    val missingRequired = tool.params.any { it.required && values[it.id].isNullOrBlank() }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            Modifier
                .padding(horizontal = 20.dp)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 28.dp)
        ) {
            Text(tool.title, style = typography.headlineSmall)
            Text(
                tool.summary,
                Modifier.padding(top = 6.dp),
                style = typography.bodySmall,
                color = colorScheme.onSurfaceVariant
            )
            if (!tool.placementHint.isNullOrBlank()) {
                Spacer(Modifier.height(10.dp))
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        "Placement: ${tool.placementHint}",
                        Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        style = typography.bodySmall,
                        color = colorScheme.onSecondaryContainer
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Color(0xFF1A1614),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    built,
                    Modifier.padding(10.dp),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    color = Color(0xFF69DB7C)
                )
            }
            Spacer(Modifier.height(12.dp))
            tool.params.forEach { param ->
                when {
                    param.isFlagOnly -> {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = values[param.id] == "true",
                                onCheckedChange = {
                                    values = values + (param.id to if (it) "true" else "false")
                                }
                            )
                            Text("${param.label} (${param.flag})", style = typography.bodyMedium)
                        }
                    }
                    param.choices.isNotEmpty() -> {
                        Text(param.label, style = typography.labelLarge, modifier = Modifier.padding(top = 6.dp))
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            param.choices.forEach { choice ->
                                FilterChip(
                                    selected = values[param.id] == choice,
                                    onClick = { values = values + (param.id to choice) },
                                    label = { Text(choice.ifBlank { "Auto" }, fontFamily = FontFamily.Monospace) }
                                )
                            }
                        }
                    }
                    else -> {
                        OutlinedTextField(
                            value = values[param.id].orEmpty(),
                            onValueChange = { values = values + (param.id to it) },
                            label = {
                                Text(if (param.required) "${param.label} *" else param.label)
                            },
                            placeholder = {
                                if (param.placeholder.isNotEmpty()) {
                                    Text(param.placeholder, fontFamily = FontFamily.Monospace)
                                }
                            },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            textStyle = typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
                        )
                        if (param.fileKind != ParamFileKind.NONE) {
                            val fileChoices = remember(
                                param.fileKind,
                                model.savedDumps,
                                model.savedKeys,
                                model.savedTraces,
                                model.dictionaries,
                                workflow.lastDumpFile,
                                workflow.lastKeyFile
                            ) {
                                model.filesForParam(param.fileKind).take(12)
                            }
                            if (fileChoices.isNotEmpty()) {
                                val pickCaption = when (param.fileKind) {
                                    ParamFileKind.DICTIONARY -> "Tap to pick dictionary:"
                                    ParamFileKind.DUMP -> "Tap to pick saved dump:"
                                    ParamFileKind.KEY -> "Tap to pick key file:"
                                    ParamFileKind.TRACE -> "Tap to pick saved trace:"
                                    ParamFileKind.NONE -> ""
                                }
                                Text(
                                    pickCaption,
                                    Modifier.padding(top = 2.dp),
                                    style = typography.labelSmall,
                                    color = colorScheme.onSurfaceVariant
                                )
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState())
                                        .padding(bottom = 4.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    fileChoices.forEach { fileItem ->
                                        val displayLabel = fileItem.substringAfterLast('/')
                                        FilterChip(
                                            selected = values[param.id] == fileItem,
                                            onClick = { values = values + (param.id to fileItem) },
                                            label = {
                                                Text(
                                                    displayLabel,
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 11.sp,
                                                    maxLines = 1
                                                )
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = { onLoadInTerminal(built) },
                    modifier = Modifier.weight(1f)
                ) { Text("Edit in Terminal") }
                Button(
                    onClick = { onRun(built) },
                    enabled = !missingRequired,
                    modifier = Modifier.weight(1f)
                ) { Text("Run") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ScriptRunSheet(
    scriptName: String,
    onDismiss: () -> Unit,
    onRun: (String) -> Unit,
    onHelp: () -> Unit
) {
    var args by remember { mutableStateOf("") }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(scriptName, fontFamily = FontFamily.Monospace, style = typography.titleLarge)
            Text(
                "Pass optional script arguments below, or tap Script -h to view usage first.",
                style = typography.bodySmall,
                color = colorScheme.onSurfaceVariant
            )
            OutlinedTextField(
                value = args,
                onValueChange = { args = it },
                label = { Text("Arguments (optional)") },
                placeholder = { Text("-h", fontFamily = FontFamily.Monospace) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                textStyle = typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(onClick = onHelp, modifier = Modifier.weight(1f)) { Text("Script -h") }
                Button(onClick = { onRun(args.trim()) }, modifier = Modifier.weight(1f)) { Text("Run") }
            }
        }
    }
}

@Composable
internal fun EmptyToolsCard(title: String, subtitle: String) {
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = colorScheme.surfaceContainerLowest
    ) {
        Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, style = typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            Text(subtitle, style = typography.bodySmall, color = colorScheme.onSurfaceVariant)
        }
    }
}

internal fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.1f KiB".format(bytes / 1024.0)
    else -> "%.2f MiB".format(bytes / (1024.0 * 1024.0))
}
