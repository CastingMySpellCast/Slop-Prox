package dev.proxmark.pocket

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.tools.ParamFileKind
import dev.proxmark.pocket.tools.ProxTool

/**
 * Reusable Tools modal sheets and cards extracted from [ToolsScreen]:
 * - [FirmwareFlashCard]
 * - [ToolParamDialog]
 * - [ScriptRunSheet]
 * - [EmptyToolsCard]
 */
@Composable
internal fun FirmwareFlashCard(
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
internal fun ToolParamDialog(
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
internal fun ScriptRunSheet(
    scriptName: String,
    source: String,
    onDismiss: () -> Unit,
    onRun: (String) -> Unit,
    onHelp: () -> Unit
) {
    var args by remember { mutableStateOf("") }
    var showSource by remember { mutableStateOf(false) }
    val takesArgs = !scriptName.endsWith(".cmd", ignoreCase = true)
    val hasHelp = Pm3Resources.scriptHasHelp(scriptName, source)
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
                when {
                    !takesArgs -> "Run sends every command in this file to the reader. It takes no arguments."
                    hasHelp -> "Pass optional script arguments below, or tap Script -h to view usage first."
                    else -> "This script has no help option, so passing -h would run it. View it first."
                },
                style = typography.bodySmall,
                color = colorScheme.onSurfaceVariant
            )
            if (takesArgs) OutlinedTextField(
                value = args,
                onValueChange = { args = it },
                label = { Text("Arguments (optional)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                textStyle = typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
            )
            if (showSource) Text(
                source.take(20_000).ifEmpty { "The script file could not be read." },
                fontFamily = FontFamily.Monospace,
                style = typography.bodySmall
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = { if (hasHelp) onHelp() else showSource = !showSource },
                    modifier = Modifier.weight(1f)
                ) { Text(if (hasHelp) "Script -h" else if (showSource) "Hide script" else "View script") }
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
