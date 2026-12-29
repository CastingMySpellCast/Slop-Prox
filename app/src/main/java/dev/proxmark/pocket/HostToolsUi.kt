package dev.proxmark.pocket

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.proxmark.pocket.commands.FilePickerDialog
import dev.proxmark.pocket.terminal.AnsiParser
import dev.proxmark.pocket.tools.HostTool
import dev.proxmark.pocket.tools.HostToolCatalog

/**
 * Every bundled host tool ([HostToolCatalog.known]) present on this device's ABI
 * ([PocketModel.hostToolNames], from [dev.proxmark.pocket.nativebridge.Pm3Engine.toolNames]),
 * grouped by family, one row each — the Host Tools section of the Scripts tab.
 */
internal fun LazyListScope.hostToolItems(
    toolNames: List<String>,
    listed: Boolean,
    onSelect: (HostTool) -> Unit
) {
    if (toolNames.isEmpty()) {
        item(key = "host_tools_empty", contentType = "empty") {
            EmptyToolsCard(
                "Host tools",
                if (listed) "No bundled native tools were found for this device's ABI." else "Looking for the bundled tools…"
            )
        }
        return
    }
    val tools = toolNames.map { HostToolCatalog.forBinary(it) }
    val grouped = tools.groupBy { it.family }.entries.sortedBy { it.key.ordinal }
    for ((family, group) in grouped) {
        item(key = "host_tool_hdr_${family.name}", contentType = "header") {
            Text(
                family.title,
                Modifier.padding(start = 4.dp, top = 14.dp, bottom = 6.dp),
                style = typography.titleMedium,
                fontWeight = FontWeight.Medium
            )
        }
        val sorted = group.sortedBy { it.binary }
        itemsIndexed(
            items = sorted,
            key = { _, tool -> "host_tool_${tool.binary}" },
            contentType = { _, _ -> "host_tool_row" }
        ) { idx, tool ->
            Surface(
                onClick = { onSelect(tool) },
                shape = groupShape(idx, sorted.size),
                color = colorScheme.surfaceContainerLowest,
                modifier = Modifier.fillMaxWidth().padding(bottom = 3.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(tool.title, fontFamily = FontFamily.Monospace, style = typography.bodyMedium)
                        Text(
                            tool.summary,
                            style = typography.bodySmall,
                            color = colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Symbol(R.drawable.ic_play_arrow, tint = colorScheme.primary)
                }
            }
        }
    }
}

/**
 * Argument entry, then live streaming output with a working Stop, for one host tool run.
 * `runTool` launches an independent process whose working directory is already the user's
 * workspace ([dev.proxmark.pocket.nativebridge.Pm3Runtime.launch] sets it for every process it
 * starts), so any file the tool writes lands where the user can find and share it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HostToolRunSheet(model: PocketModel, tool: HostTool, onDismiss: () -> Unit) {
    var values by rememberSaveable(tool.binary) {
        mutableStateOf(tool.params.associate { it.id to "" } + ("args" to ""))
    }
    // kept, or a file picked while the activity was recreated has nowhere to go
    var choosing by rememberSaveable(tool.binary) { mutableStateOf<String?>(null) }
    // A total-chars snapshot, not a plain string-length index: the terminal buffer truncates from
    // the front once it grows past TERMINAL_MAX_CHARS, which would silently invalidate a plain
    // index (model.output.substring(oldLength) can end up slicing the wrong run's output, or
    // none at all, once that happens). outputSliceFrom accounts for truncation correctly.
    var runStartTotal by rememberSaveable(tool.binary) { mutableStateOf<Long?>(null) }
    var runSession by rememberSaveable(tool.binary) { mutableStateOf<String?>(null) }
    // A run that Android killed along with the app is over and its output gone: offer to run it again.
    // a sheet closed while its tool ran comes back to the output and Stop
    val started = runStartTotal?.takeIf { runSession == model.controller.instanceId }
        ?: model.lastHostRun?.takeIf { it.first == tool.binary && model.activeCommandLabel == tool.binary }?.second
    val running = started != null && model.activeCommandLabel == tool.binary
    // kept, so that the output and Run again are still there when the run ends
    if (running && runSession != model.controller.instanceId) {
        SideEffect {
            runStartTotal = started
            runSession = model.controller.instanceId
        }
    }
    val liveOutput = started?.let { AnsiParser.stripAnsi(model.outputSliceFrom(it)) } ?: ""
    val missing = tool.missingRequired(values)
    val problems = tool.problems(values)
    var confirmRun by remember { mutableStateOf(false) }
    val context = LocalContext.current
    fun start() {
        runStartTotal = model.outputTotalChars
        runSession = model.controller.instanceId
        model.runHostTool(tool.binary, tool.buildArgs(values))
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 28.dp)
        ) {
            tool.params.firstOrNull { it.id == choosing }?.let { param ->
                FilePickerDialog(model, param.fileKind!!, onPick = {
                    values = values + (param.id to it)
                    choosing = null
                }, onDismiss = { choosing = null })
            }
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
                color = colorScheme.secondaryContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    tool.usage,
                    Modifier.padding(10.dp),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    color = colorScheme.onSecondaryContainer
                )
            }
            tool.notes?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, style = typography.labelSmall, color = colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(12.dp))

            if (started == null) {
                if (tool.freeform) {
                    OutlinedTextField(
                        value = values["args"].orEmpty(),
                        onValueChange = { values = values + ("args" to it) },
                        label = { Text("Arguments") },
                        placeholder = { Text("space-separated, same as on a command line", fontFamily = FontFamily.Monospace) },
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        minLines = 2,
                        textStyle = typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
                    )
                } else {
                    tool.params.forEach { param ->
                        OutlinedTextField(
                            value = values[param.id].orEmpty(),
                            onValueChange = { values = values + (param.id to it) },
                            label = { Text(if (param.required) "${param.label} *" else param.label) },
                            placeholder = {
                                if (param.placeholder.isNotEmpty()) {
                                    Text(param.placeholder, fontFamily = FontFamily.Monospace)
                                }
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            textStyle = typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
                        )
                        if (param.fileKind != null) {
                            TextButton(onClick = { choosing = param.id }) { Text("Choose file for ${param.label}") }
                        }
                    }
                }
                if (model.busy) {
                    Text(
                        "Busy — a command or another tool is already running.",
                        style = typography.labelSmall,
                        color = colorScheme.error
                    )
                }
                problems.forEach { Text(it, style = typography.labelSmall, color = colorScheme.error) }
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = { if (tool.runWarning != null) confirmRun = true else start() },
                    enabled = !missing && problems.isEmpty() && !model.busy,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Run") }
            } else {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Color(0xFF1A1614),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 320.dp)
                ) {
                    val scroll = rememberScrollState()
                    LaunchedEffect(liveOutput) { scroll.animateScrollTo(scroll.maxValue) }
                    SelectionContainer {
                        Text(
                            liveOutput.ifBlank { "Running ${tool.binary}…" },
                            Modifier.padding(10.dp).verticalScroll(scroll),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = Color(0xFF69DB7C)
                        )
                    }
                }
                if (liveOutput.isNotBlank()) {
                    TextButton(onClick = {
                        context.getSystemService(ClipboardManager::class.java)
                            ?.setPrimaryClip(ClipData.newPlainText(tool.binary, liveOutput))
                    }) { Text("Copy output") }
                }
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (running) {
                        OutlinedButton(
                            onClick = { model.cancel() },
                            enabled = !model.cancelRequested,
                            modifier = Modifier.weight(1f)
                        ) {
                            Symbol(R.drawable.ic_stop, tint = colorScheme.error)
                            Spacer(Modifier.width(6.dp))
                            Text("Stop")
                        }
                    } else {
                        OutlinedButton(onClick = { runStartTotal = null }, modifier = Modifier.weight(1f)) {
                            Text("Run Again")
                        }
                    }
                    Button(onClick = onDismiss, modifier = Modifier.weight(1f)) { Text("Close") }
                }
            }
        }
    }

    if (confirmRun) {
        AlertDialog(
            onDismissRequest = { confirmRun = false },
            title = { Text("Run ${tool.binary}?") },
            text = { Text(tool.runWarning.orEmpty()) },
            confirmButton = {
                TextButton(onClick = { confirmRun = false; start() }) { Text("Run anyway", color = colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmRun = false }) { Text("Cancel") } }
        )
    }
}
