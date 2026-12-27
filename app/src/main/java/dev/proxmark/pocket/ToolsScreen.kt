package dev.proxmark.pocket

import androidx.compose.foundation.BorderStroke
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
import dev.proxmark.pocket.terminal.AnsiParser
import dev.proxmark.pocket.tools.DetectedTag
import dev.proxmark.pocket.tools.MifareDumpSummary
import dev.proxmark.pocket.tools.NextStepAction
import dev.proxmark.pocket.tools.ParamFileKind
import dev.proxmark.pocket.tools.ProxTool
import dev.proxmark.pocket.tools.SavedTag
import dev.proxmark.pocket.tools.TagFamily
import dev.proxmark.pocket.tools.TagWorkflowEngine
import dev.proxmark.pocket.tools.ToolCatalog
import dev.proxmark.pocket.tools.ToolCategory
import java.io.File

private data class PendingWrite(
    val title: String,
    val command: String,
    val placementPrompt: String? = null,
    val switchToTerminal: Boolean = true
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
                                else if (tool.destructive) {
                                    pendingDestructive = PendingWrite(tool.title, tool.command, tool.placementHint, true)
                                } else {
                                    model.runTerminalCommand(tool.command, switchToTerminal = true)
                                }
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
            model.toolCategory == ToolCategory.GUIDED -> {
                GuidedWorkflowSection(
                    model = model,
                    connect = connect,
                    onRunStep = { step ->
                        if (step.isDestructive) {
                            pendingDestructive = PendingWrite(
                                title = step.title,
                                command = step.command,
                                placementPrompt = step.placementPrompt,
                                switchToTerminal = false
                            )
                        } else {
                            model.runTerminalCommand(step.command, switchToTerminal = false)
                        }
                    },
                    onEditStep = { cmd ->
                        model.terminalInput = cmd
                        model.navigate(Page.COMMANDS)
                    }
                )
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
                    pickImportFile = pickImportFile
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

                val toolsToShow = if (model.toolCategory == ToolCategory.HARDWARE) {
                    FirmwareFlashCard(
                        model = model,
                        unlockBootloader = unlockBootloader,
                        onUnlockChanged = { unlockBootloader = it },
                        forceFlash = forceFlash,
                        onForceChanged = { forceFlash = it },
                        onPickAndFlash = { pickFirmwareFiles(unlockBootloader, forceFlash) }
                    )
                    Spacer(Modifier.height(12.dp))
                    val allHw = ToolCatalog.byCategory(ToolCategory.HARDWARE)
                    val filteredHw = TagWorkflowEngine.filterHardwareTools(
                        allHw,
                        model.workflow.capabilities,
                        model.showAllHardwareTools
                    )
                    val hiddenCount = allHw.size - filteredHw.size
                    if (hiddenCount > 0 || model.showAllHardwareTools) {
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
                    filteredHw
                } else {
                    ToolCatalog.byCategory(model.toolCategory)
                }

                ToolGroupList(
                    tools = toolsToShow,
                    model = model,
                    onSelectTool = { tool ->
                        if (tool.params.isNotEmpty()) activeTool = tool
                        else if (tool.destructive) {
                            pendingDestructive = PendingWrite(tool.title, tool.command, tool.placementHint, true)
                        } else {
                            model.runTerminalCommand(tool.command, switchToTerminal = true)
                        }
                    },
                    onLoadToTerminal = { cmd ->
                        model.terminalInput = cmd
                        model.navigate(Page.COMMANDS)
                    }
                )
            }
        }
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
                    model.runTerminalCommand(chosen.command, switchToTerminal = chosen.switchToTerminal)
                }) { Text("Run", color = colorScheme.error) }
            }
        )
    }

    // Workspace file preview dialog
    model.previewFile?.let { entry ->
        WorkspacePreviewDialog(
            entry = entry,
            content = model.previewContent,
            dumpSummary = model.previewDumpSummary,
            onDismiss = model::closePreview,
            onShare = { shareFile(entry.file) },
            onDelete = { model.deleteWorkspaceEntry(entry) },
            onRunCommand = { cmd ->
                model.closePreview()
                model.runTerminalCommand(cmd, switchToTerminal = true)
            }
        )
    }
}

@Composable
private fun GuidedWorkflowSection(
    model: PocketModel,
    connect: () -> Unit,
    onRunStep: (NextStepAction) -> Unit,
    onEditStep: (String) -> Unit
) {
    val workflow = model.workflow
    val tag = workflow.detectedTag
    val steps = remember(workflow) { workflow.nextSteps() }
    var savingTag by remember { mutableStateOf(false) }

    if (!model.connected) {
        Surface(
            Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp),
            shape = RoundedCornerShape(20.dp),
            color = colorScheme.secondaryContainer
        ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                Text(
                    "Connect a reader to scan live tags, or try Demo mode to walk through the guided flow.",
                    style = typography.bodySmall,
                    color = colorScheme.onSecondaryContainer
                )
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick = connect,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) { Text("Connect") }
                    TextButton(
                        onClick = model::startDemo,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) { Text("Try demo") }
                }
            }
        }
    }

    // Step 1: Scan Hero Card
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = colorScheme.primaryContainer
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Symbol(R.drawable.ic_sensors, tint = colorScheme.primary)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        "Scan & Identify Tag",
                        style = typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = colorScheme.onPrimaryContainer
                    )
                    Text(
                        "Place a card on the HF (flat) or LF (coil) antenna — the next steps update automatically.",
                        style = typography.bodySmall,
                        color = colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = { model.runTerminalCommand("auto", switchToTerminal = false) },
                enabled = !model.busy,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
            ) {
                Symbol(R.drawable.ic_sensors, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    if (tag == null) "Scan Tag (Auto)" else "Scan Another Tag",
                    fontWeight = FontWeight.SemiBold
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilledTonalButton(
                    onClick = { model.runTerminalCommand("hf search", switchToTerminal = false) },
                    enabled = !model.busy,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
                ) { Text("HF Only", maxLines = 1, fontSize = 12.sp) }
                FilledTonalButton(
                    onClick = { model.runTerminalCommand("lf search", switchToTerminal = false) },
                    enabled = !model.busy,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
                ) { Text("LF Only", maxLines = 1, fontSize = 12.sp) }
                FilledTonalButton(
                    onClick = { model.runTerminalCommand("lf t55xx detect", switchToTerminal = false) },
                    enabled = !model.busy,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
                ) { Text("T5577 Blank", maxLines = 1, fontSize = 12.sp) }
            }
        }
    }

    // Live RF Tune Gauge / LF Waveform Plot if active
    model.liveTune?.let { tuneState ->
        Spacer(Modifier.height(12.dp))
        LiveTuneCard(
            state = tuneState,
            onResetPeak = model::resetLiveTunePeak,
            onDismiss = model::dismissLiveTune
        )
    }
    if (model.showWaveformPlot && model.waveformSamples.isNotEmpty()) {
        Spacer(Modifier.height(12.dp))
        WaveformPlotCard(
            samples = model.waveformSamples,
            onRefresh = { model.refreshWaveform(autoShow = true) },
            onDismiss = { model.showWaveformPlot = false }
        )
    }

    // Detected Card Banner
    if (tag != null) {
        Spacer(Modifier.height(12.dp))
        DetectedTagBanner(
            tag = tag,
            dumpFile = workflow.lastDumpFile,
            keyFile = workflow.lastKeyFile,
            onSave = { savingTag = true },
            onClear = model::clearWorkflowTag
        )
    }

    // Remembered LF credential pill when scanning other cards / before checking blank T5577
    val rememberedLf = workflow.lastCloneableLfTag
    if (rememberedLf != null &&
        (tag == null || (tag.family != rememberedLf.family && tag.family != TagFamily.T55XX))
    ) {
        Spacer(Modifier.height(8.dp))
        Surface(
            Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = colorScheme.secondaryContainer.copy(alpha = 0.7f)
        ) {
            Text(
                "Remembered LF credential: ${rememberedLf.title} (${rememberedLf.summaryBadge}). Swap to a blank T5577 and tap T5577 Blank for 1-tap cloning.",
                Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                style = typography.bodySmall,
                color = colorScheme.onSecondaryContainer
            )
        }
    }

    // Contextual "If This → Then That" Next Steps
    Spacer(Modifier.height(14.dp))
    if (steps.isNotEmpty()) {
        Text(
            "Recommended Next Steps",
            Modifier.padding(start = 4.dp, bottom = 8.dp),
            style = typography.titleMedium,
            fontWeight = FontWeight.SemiBold
        )
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            steps.forEach { step ->
                GuidedStepCard(
                    step = step,
                    busy = model.busy,
                    onRun = { onRunStep(step) },
                    onEdit = { onEditStep(step.command) }
                )
            }
        }
    } else if (tag == null) {
        GuidedIntroCard()
    }

    // Persistent Saved Tag Wallet for 1-tap reload into Clone / Emulate / Dump Inspect
    val wallet = model.visibleSavedTags
    if (wallet.isNotEmpty()) {
        Spacer(Modifier.height(16.dp))
        SavedTagWalletSection(
            tags = wallet,
            onLoad = model::loadSavedTagIntoWorkflow,
            onDelete = model::deleteSavedTag
        )
    }

    // Inline Live ANSI Output Console so users stay in Guided view while steps run
    if (model.guidedLiveOutput.isNotBlank() || model.busy) {
        Spacer(Modifier.height(14.dp))
        GuidedLiveConsole(model = model)
    }

    if (savingTag && tag != null) {
        SaveTagDialog(
            defaultLabel = "${tag.title} (${tag.uidOrId})",
            onDismiss = { savingTag = false },
            onSave = { label, notes ->
                model.saveCurrentTagToWallet(label, notes)
                savingTag = false
            }
        )
    }
}

@Composable
private fun SavedTagWalletSection(
    tags: List<SavedTag>,
    onLoad: (SavedTag) -> Unit,
    onDelete: (String) -> Unit
) {
    Text(
        "Saved Tag Wallet (${tags.size})",
        Modifier.padding(start = 4.dp, bottom = 8.dp),
        style = typography.titleMedium,
        fontWeight = FontWeight.SemiBold
    )
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        tags.forEachIndexed { idx, item ->
            Surface(
                onClick = { onLoad(item) },
                shape = groupShape(idx, tags.size),
                color = colorScheme.surfaceContainerLowest
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                item.label,
                                style = typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (item.demo) {
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    "Sample",
                                    style = typography.labelSmall,
                                    color = colorScheme.primary
                                )
                            }
                        }
                        Text(
                            "${item.frequency.label}  ·  ${item.summaryBadge}",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (item.notes.isNotBlank()) {
                            Text(
                                item.notes,
                                style = typography.bodySmall,
                                color = colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (!item.dumpFile.isNullOrBlank()) {
                            Text(
                                "Dump: ${item.dumpFile.substringAfterLast('/')}",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                color = colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    IconButton(onClick = { onDelete(item.id) }) {
                        Symbol(R.drawable.ic_delete_outline, "Remove saved tag", tint = colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SaveTagDialog(
    defaultLabel: String,
    onDismiss: () -> Unit,
    onSave: (label: String, notes: String) -> Unit
) {
    var label by remember(defaultLabel) { mutableStateOf(defaultLabel) }
    var notes by remember { mutableStateOf("") }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            Modifier
                .padding(horizontal = 20.dp)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Save to Tag Wallet", style = typography.headlineSmall)
            Text(
                "Keep this card’s UID/ID, clone/sim command, and linked dump/key ready for 1-tap reuse.",
                style = typography.bodySmall,
                color = colorScheme.onSurfaceVariant
            )
            OutlinedTextField(
                value = label,
                onValueChange = { label = it },
                label = { Text("Card label") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = notes,
                onValueChange = { notes = it },
                label = { Text("Notes (optional)") },
                placeholder = { Text("e.g. Office badge, garage fob") },
                maxLines = 2,
                modifier = Modifier.fillMaxWidth()
            )
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f)
                ) { Text("Cancel") }
                Button(
                    onClick = { onSave(label, notes) },
                    modifier = Modifier.weight(1f)
                ) { Text("Save") }
            }
        }
    }
}

@Composable
private fun DetectedTagBanner(
    tag: DetectedTag,
    dumpFile: String?,
    keyFile: String?,
    onSave: () -> Unit,
    onClear: () -> Unit
) {
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.5.dp, colorScheme.primary.copy(alpha = 0.35f))
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = CircleShape,
                    color = colorScheme.primaryContainer
                ) {
                    Text(
                        tag.frequency.label,
                        Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                        style = typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = colorScheme.onPrimaryContainer
                    )
                }
                Spacer(Modifier.weight(1f))
                TextButton(
                    onClick = onSave,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) { Text("Save to Wallet", fontSize = 12.sp) }
                TextButton(
                    onClick = onClear,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) { Text("Clear", fontSize = 12.sp) }
            }
            Text(
                tag.title,
                style = typography.titleLarge,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                tag.summaryBadge,
                Modifier.padding(top = 2.dp),
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                color = colorScheme.primary
            )
            if (tag.fields.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    tag.fields.forEach { (k, v) ->
                        Row(Modifier.fillMaxWidth()) {
                            Text(
                                k,
                                Modifier.width(104.dp),
                                style = typography.labelMedium,
                                color = colorScheme.onSurfaceVariant
                            )
                            Text(
                                v,
                                Modifier.weight(1f),
                                fontFamily = FontFamily.Monospace,
                                style = typography.bodySmall,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
            }
            if (!dumpFile.isNullOrBlank() || !keyFile.isNullOrBlank()) {
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    dumpFile?.takeIf { it.isNotBlank() }?.let { dump ->
                        Surface(
                            shape = CircleShape,
                            color = colorScheme.secondaryContainer
                        ) {
                            Text(
                                "Dump: ${dump.substringAfterLast('/')}",
                                Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = colorScheme.onSecondaryContainer
                            )
                        }
                    }
                    keyFile?.takeIf { it.isNotBlank() }?.let { key ->
                        Surface(
                            shape = CircleShape,
                            color = colorScheme.secondaryContainer
                        ) {
                            Text(
                                "Keys: ${key.substringAfterLast('/')}",
                                Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = colorScheme.onSecondaryContainer
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GuidedStepCard(
    step: NextStepAction,
    busy: Boolean,
    onRun: () -> Unit,
    onEdit: () -> Unit
) {
    val containerColor = if (step.isPrimary) colorScheme.surfaceContainerLowest else colorScheme.surfaceContainerLowest
    val border = if (step.isPrimary) BorderStroke(1.5.dp, colorScheme.primary.copy(alpha = 0.55f)) else null
    Surface(
        onClick = { if (!busy) onRun() },
        enabled = !busy,
        shape = RoundedCornerShape(20.dp),
        color = containerColor,
        border = border,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = CircleShape,
                    color = when {
                        step.isDestructive -> colorScheme.errorContainer
                        step.isPrimary -> colorScheme.primaryContainer
                        else -> colorScheme.secondaryContainer
                    }
                ) {
                    Text(
                        step.stepBadge,
                        Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                        style = typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = when {
                            step.isDestructive -> colorScheme.onErrorContainer
                            step.isPrimary -> colorScheme.onPrimaryContainer
                            else -> colorScheme.onSecondaryContainer
                        }
                    )
                }
                Spacer(Modifier.weight(1f))
                IconButton(
                    onClick = onEdit,
                    modifier = Modifier.size(32.dp)
                ) {
                    Symbol(R.drawable.ic_commands, "Edit in terminal", modifier = Modifier.size(18.dp), tint = colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                step.title,
                style = typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                step.subtitle,
                Modifier.padding(top = 2.dp),
                style = typography.bodySmall,
                color = colorScheme.onSurfaceVariant
            )
            Text(
                step.command,
                Modifier.padding(top = 6.dp),
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                color = colorScheme.primary
            )
            if (!step.placementPrompt.isNullOrBlank()) {
                Text(
                    "Placement: ${step.placementPrompt.replace('\n', ' ')}",
                    Modifier.padding(top = 4.dp),
                    style = typography.labelSmall,
                    color = colorScheme.onSurfaceVariant
                )
            }
            if (step.isPrimary) {
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = onRun,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                    colors = if (step.isDestructive) {
                        ButtonDefaults.buttonColors(containerColor = colorScheme.error, contentColor = colorScheme.onError)
                    } else {
                        ButtonDefaults.buttonColors()
                    }
                ) {
                    Symbol(R.drawable.ic_play_arrow, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (step.isDestructive) "Swap Card & Write" else "Run Next Step")
                }
            }
        }
    }
}

@Composable
private fun GuidedIntroCard() {
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = colorScheme.surfaceContainerLowest
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                "How Guided Flow Works",
                style = typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            GuidedIntroStep("1", "Scan", "Tap Scan Tag (Auto) above. Pocket identifies HF (13.56 MHz) and LF (125/134 kHz) cards automatically.")
            GuidedIntroStep("2", "Attack or Dump", "Only the attacks that apply to your exact card appear next, with card size, UID, and dictionaries pre-filled.")
            GuidedIntroStep("3", "Clone or Emulate", "After cracking/dumping, tap Step 2 to write onto a Gen1A, Gen2/CUID, or T5577 blank with swap-card prompts.")
        }
    }
}

@Composable
private fun GuidedIntroStep(number: String, title: String, detail: String) {
    Row(verticalAlignment = Alignment.Top) {
        Surface(
            shape = CircleShape,
            color = colorScheme.primaryContainer,
            modifier = Modifier.size(24.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    number,
                    style = typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = colorScheme.onPrimaryContainer
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = typography.labelLarge, fontWeight = FontWeight.SemiBold)
            Text(detail, style = typography.bodySmall, color = colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun GuidedLiveConsole(model: PocketModel) {
    val text = model.guidedLiveOutput
    val scroll = rememberScrollState()
    val styled = remember(text) {
        if (text.isBlank()) null else AnsiParser.parse(text.trimEnd())
    }
    LaunchedEffect(text, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }

    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = Color(0xFF1A1614),
        contentColor = Color(0xFFFFF8F4)
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier
                        .size(8.dp)
                        .background(
                            if (model.busy) Color(0xFFFFD43B) else Color(0xFF69DB7C),
                            CircleShape
                        )
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (model.busy) (model.progress ?: "Running…") else "Live Output",
                    Modifier.weight(1f),
                    fontFamily = FontFamily.Monospace,
                    style = typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                TextButton(
                    onClick = { model.navigate(Page.COMMANDS) },
                    colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFFFB693)),
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) { Text("Full Terminal", fontSize = 12.sp) }
            }
            if (model.busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = model::sendTerminalEnter,
                        colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFFFB693)),
                        contentPadding = PaddingValues(horizontal = 8.dp)
                    ) { Text("Send Enter", fontSize = 12.sp) }
                    TextButton(
                        onClick = model::cancel,
                        colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFFF8787)),
                        contentPadding = PaddingValues(horizontal = 8.dp)
                    ) { Text("Stop (^C)", fontSize = 12.sp) }
                }
            }
            HorizontalDivider(color = Color(0xFF3E3733))
            if (styled != null) {
                SelectionContainer {
                    Text(
                        text = styled,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp)
                            .heightIn(min = 76.dp, max = 210.dp)
                            .verticalScroll(scroll),
                        style = typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 17.sp,
                        color = Color(0xFFF4EEE8)
                    )
                }
            }
        }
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
    pickImportFile: () -> Unit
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
    dumpSummary: MifareDumpSummary?,
    onDismiss: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
    onRunCommand: (String) -> Unit
) {
    val ext = entry.file.extension.lowercase()
    var showSectors by remember(entry.file.absolutePath, dumpSummary != null) {
        mutableStateOf(dumpSummary != null)
    }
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
                val safePath = entry.file.absolutePath.let {
                    if (it.any { ch -> ch.isWhitespace() } && !it.startsWith("\"")) "\"$it\"" else it
                }
                val safeName = entry.name.let {
                    if (it.any { ch -> ch.isWhitespace() } && !it.startsWith("\"")) "\"$it\"" else it
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (dumpSummary != null) {
                        FilterChip(
                            selected = showSectors,
                            onClick = { showSectors = true },
                            label = { Text("Sectors") }
                        )
                        FilterChip(
                            selected = !showSectors,
                            onClick = { showSectors = false },
                            label = { Text("Raw Hex") }
                        )
                    }
                    if (ext in listOf("bin", "eml", "json", "mfd")) {
                        AssistChip(
                            onClick = { onRunCommand("hf mf view -f $safePath") },
                            label = { Text("hf mf view") }
                        )
                        AssistChip(
                            onClick = { onRunCommand("nfc decode -f $safePath") },
                            label = { Text("nfc decode") }
                        )
                    }
                    if (ext == "trace") {
                        AssistChip(
                            onClick = { onRunCommand("trace load -f $safePath") },
                            label = { Text("trace load") }
                        )
                    }
                    if (ext == "lua" || ext == "cmd") {
                        AssistChip(
                            onClick = { onRunCommand("script run $safeName") },
                            label = { Text("script run") }
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                if (showSectors && dumpSummary != null) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = Color(0xFF1A1614),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 160.dp, max = 340.dp)
                    ) {
                        Column(
                            Modifier
                                .padding(10.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                dumpSummary.cardSizeLabel,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp,
                                color = Color(0xFF69DB7C)
                            )
                            Text(
                                "UID: ${dumpSummary.uidHex}  ·  SAK: ${dumpSummary.sakHex}  ·  ATQA: ${dumpSummary.atqaHex}" +
                                    if (dumpSummary.bccValid == true) "  ·  BCC OK" else "",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = Color(0xFFFFD43B)
                            )
                            HorizontalDivider(color = Color(0xFF3E3733))
                            dumpSummary.sectors.forEach { sector ->
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        "Sector ${sector.index.toString().padStart(2, '0')} (blocks ${sector.startBlock}–${sector.trailerBlock})",
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 11.sp,
                                        color = Color(0xFF66D9E8)
                                    )
                                    sector.dataBlocks.forEach { (blk, hex) ->
                                        Text(
                                            "${blk.toString().padStart(3, ' ')}: $hex",
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 10.sp,
                                            color = Color(0xFFF4EEE8)
                                        )
                                    }
                                    Text(
                                        "KeyA ${sector.keyA} | Acc ${sector.accessBytes} (${sector.userByte}) | KeyB ${sector.keyB}",
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.sp,
                                        color = if (sector.accessValid) Color(0xFFFFB693) else Color(0xFFFF6B6B)
                                    )
                                    Text(
                                        "  ${sector.accessSummary}",
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.sp,
                                        color = if (sector.accessValid) Color(0xFFAFA49C) else Color(0xFFFF6B6B)
                                    )
                                }
                                HorizontalDivider(color = Color(0xFF2D2724))
                            }
                        }
                    }
                } else {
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
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onDelete) { Text("Delete", color = colorScheme.error) }
                TextButton(onClick = onShare) { Text("Export file") }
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
