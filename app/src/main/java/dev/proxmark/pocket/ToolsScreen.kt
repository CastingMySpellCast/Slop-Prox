package dev.proxmark.pocket

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.proxmark.pocket.nativebridge.WorkspaceEntry
import dev.proxmark.pocket.tools.ProxTool
import dev.proxmark.pocket.tools.ToolCatalog
import dev.proxmark.pocket.tools.ToolCategory

@Composable
fun ColumnScope.ToolsScreen(
    model: PocketModel,
    connect: () -> Unit,
    pickImportFile: () -> Unit,
    pickFirmwareFiles: (unlockBootloader: Boolean, force: Boolean) -> Unit,
    shareFileText: (String) -> Unit
) {
    var activeTool by remember { mutableStateOf<ProxTool?>(null) }
    var pendingDestructive by remember { mutableStateOf<Pair<String, String>?>(null) }
    var activeScript by remember { mutableStateOf<String?>(null) }
    var unlockBootloader by remember { mutableStateOf(false) }
    var forceFlash by remember { mutableStateOf(false) }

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

    Spacer(Modifier.height(10.dp))

    // Category tabs
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        ToolCategory.entries.forEach { cat ->
            FilterChip(
                selected = model.toolCategory == cat,
                onClick = { model.toolCategory = cat },
                label = { Text(cat.title) }
            )
        }
    }

    Spacer(Modifier.height(12.dp))

    val bodyScroll = rememberScrollState()
    LaunchedEffect(model.toolCategory, model.toolSearch) {
        bodyScroll.scrollTo(0)
    }

    val query = model.toolSearch.trim().lowercase()
    Column(
        Modifier
            .fillMaxWidth()
            .weight(1f)
            .verticalScroll(bodyScroll)
            .padding(bottom = 26.dp)
    ) {
        when {
            query.isNotEmpty() -> {
                val matchingTools = ToolCatalog.tools.filter {
                    it.title.lowercase().contains(query) ||
                        it.command.lowercase().contains(query) ||
                        it.summary.lowercase().contains(query) ||
                        it.group.lowercase().contains(query)
                }
                val matchingScripts = (model.luaScripts + model.cmdScripts).filter {
                    it.lowercase().contains(query)
                }
                if (matchingTools.isEmpty() && matchingScripts.isEmpty()) {
                    EmptyToolsCard("No matching tools", "You can still run any Iceman command directly in the Terminal tab.")
                } else {
                    if (matchingTools.isNotEmpty()) {
                        ToolGroupList(
                            tools = matchingTools,
                            model = model,
                            onSelectTool = { tool ->
                                if (tool.params.isNotEmpty()) activeTool = tool
                                else if (tool.destructive) pendingDestructive = tool.title to tool.command
                                else model.runTerminalCommand(tool.command, switchToTerminal = true)
                            },
                            onLoadToTerminal = { cmd ->
                                model.terminalInput = cmd
                                model.navigate(Page.COMMANDS)
                            }
                        )
                    }
                    if (matchingScripts.isNotEmpty()) {
                        Text(
                            "Matching Scripts",
                            Modifier.padding(start = 4.dp, top = 16.dp, bottom = 8.dp),
                            style = typography.titleMedium,
                            fontWeight = FontWeight.Medium
                        )
                        ScriptsList(matchingScripts) { activeScript = it }
                    }
                }
            }
            model.toolCategory == ToolCategory.SCRIPTS -> {
                ScriptsSection(
                    luaScripts = model.luaScripts,
                    cmdScripts = model.cmdScripts,
                    onSelectScript = { activeScript = it },
                    onListInTerminal = { model.runTerminalCommand("script list", switchToTerminal = true) }
                )
            }
            model.toolCategory == ToolCategory.VAULT -> {
                VaultSection(
                    model = model,
                    pickImportFile = pickImportFile,
                    shareFileText = shareFileText
                )
            }
            else -> {
                if (!model.connected && model.toolCategory != ToolCategory.ANALYZE) {
                    Surface(
                        Modifier
                            .fillMaxWidth()
                            .padding(bottom = 12.dp),
                        shape = RoundedCornerShape(20.dp),
                        color = colorScheme.secondaryContainer
                    ) {
                        Row(
                            Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "Offline mode — connect a reader for live RF commands, or try offline tools below.",
                                Modifier.weight(1f),
                                style = typography.bodySmall,
                                color = colorScheme.onSecondaryContainer
                            )
                            TextButton(onClick = connect) { Text("Connect") }
                        }
                    }
                }

                if (model.toolCategory == ToolCategory.HARDWARE) {
                    FirmwareFlashCard(
                        model = model,
                        unlockBootloader = unlockBootloader,
                        onUnlockChanged = { unlockBootloader = it },
                        forceFlash = forceFlash,
                        onForceChanged = { forceFlash = it },
                        onPickAndFlash = { pickFirmwareFiles(unlockBootloader, forceFlash) }
                    )
                    Spacer(Modifier.height(14.dp))
                }

                ToolGroupList(
                    tools = ToolCatalog.byCategory(model.toolCategory),
                    model = model,
                    onSelectTool = { tool ->
                        if (tool.params.isNotEmpty()) activeTool = tool
                        else if (tool.destructive) pendingDestructive = tool.title to tool.command
                        else model.runTerminalCommand(tool.command, switchToTerminal = true)
                    },
                    onLoadToTerminal = { cmd ->
                        model.terminalInput = cmd
                        model.navigate(Page.COMMANDS)
                    }
                )
            }
        }
    }

    // Parameter builder dialog
    activeTool?.let { tool ->
        ToolParamDialog(
            tool = tool,
            onDismiss = { activeTool = null },
            onLoadInTerminal = { built ->
                activeTool = null
                model.terminalInput = built
                model.navigate(Page.COMMANDS)
            },
            onRun = { built ->
                activeTool = null
                if (tool.destructive) {
                    pendingDestructive = tool.title to built
                } else {
                    model.runTerminalCommand(built, switchToTerminal = true)
                }
            }
        )
    }

    // Lua / Cmd script argument dialog
    activeScript?.let { scriptName ->
        ScriptRunDialog(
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

    // Destructive write / wipe confirmation dialog
    pendingDestructive?.let { (title, cmd) ->
        AlertDialog(
            onDismissRequest = { pendingDestructive = null },
            title = { Text("Confirm $title?") },
            text = {
                Column {
                    Text("This command writes or erases tag/device memory:")
                    Spacer(Modifier.height(8.dp))
                    Text(cmd, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDestructive = null }) { Text("Cancel") }
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingDestructive = null
                    model.runTerminalCommand(cmd, switchToTerminal = true)
                }) { Text("Run", color = colorScheme.error) }
            }
        )
    }

    // Workspace file preview dialog
    model.previewFile?.let { entry ->
        WorkspacePreviewDialog(
            entry = entry,
            content = model.previewContent,
            onDismiss = model::closePreview,
            onShare = { shareFileText(model.previewContent) },
            onDelete = { model.deleteWorkspaceEntry(entry) },
            onRunCommand = { cmd ->
                model.closePreview()
                model.runTerminalCommand(cmd, switchToTerminal = true)
            }
        )
    }
}

@Composable
private fun ToolGroupList(
    tools: List<ProxTool>,
    model: PocketModel,
    onSelectTool: (ProxTool) -> Unit,
    onLoadToTerminal: (String) -> Unit
) {
    val grouped = remember(tools) { tools.groupBy { it.group } }
    grouped.forEach { (groupName, items) ->
        Text(
            groupName,
            Modifier.padding(start = 4.dp, top = 10.dp, bottom = 8.dp),
            style = typography.titleMedium,
            fontWeight = FontWeight.Medium
        )
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            items.forEachIndexed { idx, tool ->
                Surface(
                    onClick = { onSelectTool(tool) },
                    shape = groupShape(idx, items.size),
                    color = colorScheme.surfaceContainerLowest
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(tool.title, style = typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                if (!tool.requiresDevice) {
                                    Spacer(Modifier.width(6.dp))
                                    Surface(
                                        shape = CircleShape,
                                        color = colorScheme.secondaryContainer
                                    ) {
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
                                    Surface(
                                        shape = CircleShape,
                                        color = colorScheme.errorContainer
                                    ) {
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
        Spacer(Modifier.height(6.dp))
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
        shape = RoundedCornerShape(24.dp),
        color = colorScheme.primaryContainer
    ) {
        Column(Modifier.padding(16.dp)) {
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
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = unlockBootloader, onCheckedChange = onUnlockChanged)
                Text("Unlock bootloader (-b)", style = typography.bodySmall)
                Spacer(Modifier.width(12.dp))
                Checkbox(checked = forceFlash, onCheckedChange = onForceChanged)
                Text("Force", style = typography.bodySmall)
            }
            Spacer(Modifier.height(8.dp))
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

@Composable
private fun ScriptsSection(
    luaScripts: List<String>,
    cmdScripts: List<String>,
    onSelectScript: (String) -> Unit,
    onListInTerminal: () -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            "${luaScripts.size} Lua · ${cmdScripts.size} Cmd scripts",
            Modifier.weight(1f),
            style = typography.titleSmall,
            color = colorScheme.onSurfaceVariant
        )
        TextButton(onClick = onListInTerminal) { Text("Run script list") }
    }
    if (luaScripts.isEmpty() && cmdScripts.isEmpty()) {
        EmptyToolsCard(
            "Bundled scripts",
            "Lua and command scripts unpack automatically from APK assets into ~/.proxmark3/."
        )
    } else {
        if (luaScripts.isNotEmpty()) {
            Text(
                "Lua Scripts",
                Modifier.padding(start = 4.dp, bottom = 8.dp),
                style = typography.titleMedium,
                fontWeight = FontWeight.Medium
            )
            ScriptsList(luaScripts, onSelectScript)
        }
        if (cmdScripts.isNotEmpty()) {
            Text(
                "Command Scripts",
                Modifier.padding(start = 4.dp, top = 16.dp, bottom = 8.dp),
                style = typography.titleMedium,
                fontWeight = FontWeight.Medium
            )
            ScriptsList(cmdScripts, onSelectScript)
        }
    }
}

@Composable
private fun ScriptsList(scripts: List<String>, onSelect: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        scripts.forEachIndexed { idx, name ->
            Surface(
                onClick = { onSelect(name) },
                shape = groupShape(idx, scripts.size),
                color = colorScheme.surfaceContainerLowest
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 15.dp, vertical = 13.dp),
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
}

@Composable
private fun VaultSection(
    model: PocketModel,
    pickImportFile: () -> Unit,
    shareFileText: (String) -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (model.workspacePath.isNotEmpty()) {
            IconButton(onClick = model::navigateWorkspaceUp) {
                Symbol(R.drawable.ic_arrow_back, "Up folder")
            }
        }
        Text(
            "~/.proxmark3/" + model.workspacePath,
            Modifier.weight(1f),
            fontFamily = FontFamily.Monospace,
            style = typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        FilledTonalButton(onClick = pickImportFile) {
            Text("Import")
        }
    }

    val entries = model.workspaceEntries
    if (entries.isEmpty()) {
        EmptyToolsCard(
            "Folder is empty",
            "Saved tag dumps (.bin/.json/.eml), traces (.trace), keys, and imported files appear here."
        )
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            entries.forEachIndexed { idx, entry ->
                Surface(
                    onClick = { model.previewWorkspaceEntry(entry) },
                    shape = groupShape(idx, entries.size),
                    color = colorScheme.surfaceContainerLowest
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Symbol(
                            if (entry.isDirectory) R.drawable.ic_folder else R.drawable.ic_memory,
                            tint = if (entry.isDirectory) colorScheme.primary else colorScheme.onSurfaceVariant
                        )
                        Column(
                            Modifier
                                .weight(1f)
                                .padding(horizontal = 12.dp)
                        ) {
                            Text(
                                entry.name,
                                fontFamily = FontFamily.Monospace,
                                style = typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                if (entry.isDirectory) "Directory" else formatBytes(entry.sizeBytes),
                                style = typography.bodySmall,
                                color = colorScheme.onSurfaceVariant
                            )
                        }
                        Symbol(R.drawable.ic_chevron_right, tint = colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ToolParamDialog(
    tool: ProxTool,
    onDismiss: () -> Unit,
    onLoadInTerminal: (String) -> Unit,
    onRun: (String) -> Unit
) {
    var values by remember(tool.id) {
        mutableStateOf(tool.params.associate { it.id to it.defaultValue })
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

@Composable
private fun ScriptRunDialog(
    scriptName: String,
    onDismiss: () -> Unit,
    onRun: (String) -> Unit,
    onHelp: () -> Unit
) {
    var args by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(scriptName, fontFamily = FontFamily.Monospace, fontSize = 16.sp) },
        text = {
            Column {
                Text(
                    "Pass optional script arguments below, or tap Script Help (`-h`) first.",
                    style = typography.bodySmall,
                    color = colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = args,
                    onValueChange = { args = it },
                    label = { Text("Arguments (optional)") },
                    placeholder = { Text("-h", fontFamily = FontFamily.Monospace) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onHelp) { Text("Script -h") }
        },
        confirmButton = {
            Button(onClick = { onRun(args.trim()) }) { Text("Run") }
        }
    )
}

@Composable
private fun WorkspacePreviewDialog(
    entry: WorkspaceEntry,
    content: String,
    onDismiss: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
    onRunCommand: (String) -> Unit
) {
    val ext = entry.file.extension.lowercase()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(entry.name, fontFamily = FontFamily.Monospace, fontSize = 15.sp) },
        text = {
            Column {
                Text(
                    "${entry.relativePath}  ·  ${formatBytes(entry.sizeBytes)}",
                    style = typography.labelSmall,
                    color = colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (ext in listOf("bin", "eml", "json", "mfd")) {
                        AssistChip(
                            onClick = { onRunCommand("hf mf view -f ${entry.file.absolutePath}") },
                            label = { Text("hf mf view") }
                        )
                        AssistChip(
                            onClick = { onRunCommand("nfc decode -f ${entry.file.absolutePath}") },
                            label = { Text("nfc decode") }
                        )
                    }
                    if (ext == "trace") {
                        AssistChip(
                            onClick = { onRunCommand("trace load -f ${entry.file.absolutePath}") },
                            label = { Text("trace load") }
                        )
                    }
                    if (ext == "lua" || ext == "cmd") {
                        AssistChip(
                            onClick = { onRunCommand("script run ${entry.name}") },
                            label = { Text("script run") }
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Color(0xFF1A1614),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 120.dp, max = 300.dp)
                ) {
                    SelectionContainer {
                        Text(
                            content.ifBlank { "(empty file)" },
                            Modifier
                                .padding(10.dp)
                                .verticalScroll(rememberScrollState()),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            color = Color(0xFFF4EEE8)
                        )
                    }
                }
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onDelete) { Text("Delete", color = colorScheme.error) }
                TextButton(onClick = onShare) { Text("Share") }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}

@Composable
private fun EmptyToolsCard(title: String, subtitle: String) {
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = colorScheme.surfaceContainerLowest
    ) {
        Column(Modifier.padding(22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, style = typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            Text(subtitle, style = typography.bodySmall, color = colorScheme.onSurfaceVariant)
        }
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.1f KiB".format(bytes / 1024.0)
    else -> "%.2f MiB".format(bytes / (1024.0 * 1024.0))
}
