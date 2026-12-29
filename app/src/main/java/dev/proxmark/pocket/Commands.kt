package dev.proxmark.pocket

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.*
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.proxmark.pocket.commands.CommandRisk
import dev.proxmark.pocket.nativebridge.InputPrompts
import dev.proxmark.pocket.nativebridge.Pm3Key
import dev.proxmark.pocket.terminal.Completion
import dev.proxmark.pocket.terminal.TerminalMacro
import dev.proxmark.pocket.tools.NextStepAction
import dev.proxmark.pocket.transport.TransportKind
import java.io.IOException
import kotlinx.coroutines.launch

private val quickTerminalCommands = listOf(
    "help", "auto", "lf search", "hf search", "hf mf autopwn",
    "trace list -t 14a", "lf tune", "hf tune", "lf read", "hw version", "hw tune", "script list"
)

// what a novice most likely wants next, ahead of the alphabet
private val commonWords = listOf(
    "search", "info", "reader", "read", "mf", "mfu", "15", "14a", "iclass", "mfdes", "autopwn", "dump",
    "list", "help", "t55xx", "em", "hid", "tune", "version", "status"
)

internal fun <T> commonFirst(candidates: List<T>, word: (T) -> String): List<T> =
    candidates.sortedBy { candidate -> commonWords.indexOf(word(candidate)).let { if (it < 0) commonWords.size else it } }

// without a reader the client answers these as if offline, which tells a novice nothing
private val readerCommands = setOf(
    "auto", "lf search", "hf search", "hf mf autopwn", "lf tune", "hf tune", "lf read", "hw version", "hw tune"
)

/** The terminal's parts, one under another. [console] sizes the output, which takes the room that's left. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Commands(
    model: PocketModel,
    connect: () -> Unit,
    shareText: (String) -> Unit = {},
    console: Modifier = Modifier
) {
    val status = when {
        model.demo -> "Demo mode  ·  nothing is sent to a reader"
        model.connecting -> "Checking connection…"
        model.hardwareConnected -> "${model.deviceName}  ·  ${model.linkLabel}"
        else -> "Offline Iceman Engine  ·  ${model.clientVersion}"
    }
    var showQuickChecks by remember { mutableStateOf(false) }
    var showMacrosSheet by remember { mutableStateOf(false) }
    var pendingStep by remember { mutableStateOf<NextStepAction?>(null) }
    var pendingMacro by remember { mutableStateOf<PendingWrite?>(null) }
    // with the keyboard up there is only room for the output and the input field
    @OptIn(ExperimentalLayoutApi::class)
    val typing = WindowInsets.isImeVisible

    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 4.dp, bottom = 6.dp)
            .heightIn(min = 38.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val statusIcon = when {
            model.hardwareConnected && model.transport == TransportKind.USB_OTG -> R.drawable.ic_usb
            model.hardwareConnected && model.transport == TransportKind.WIFI_TCP -> R.drawable.ic_wifi
            model.hardwareConnected -> R.drawable.ic_bluetooth_connected
            else -> R.drawable.ic_commands
        }
        Symbol(statusIcon, tint = colorScheme.primary)
        Text(
            status,
            Modifier
                .weight(1f)
                .padding(horizontal = 10.dp),
            style = typography.titleSmall,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis
        )
        if (model.waveformSamples.isNotEmpty() && !model.showWaveformPlot) {
            TextButton(
                onClick = { model.showWaveformPlot = true },
                contentPadding = PaddingValues(horizontal = 6.dp)
            ) { Text("Plot", fontSize = 12.sp) }
        }
        if (model.controller.gallery.pictures.isNotEmpty() && !model.controller.gallery.shown) {
            TextButton(
                onClick = { model.controller.gallery.open() },
                contentPadding = PaddingValues(horizontal = 6.dp)
            ) { Text("Pictures", fontSize = 12.sp) }
        }
        if (model.traceFrames.isNotEmpty() && !model.showTraceTimeline) {
            TextButton(
                onClick = { model.showTraceTimeline = true },
                contentPadding = PaddingValues(horizontal = 6.dp)
            ) { Text("Trace", fontSize = 12.sp) }
        }
        if (!model.busy) {
            if (model.connected) {
                TextButton(onClick = model::disconnect) { Text("Disconnect") }
            } else {
                TextButton(onClick = connect) { Text("Connect") }
            }
        }
    }

    // Live multi-core ARM NEON stage HUD during autopwn / hardnested / loclass
    model.autopwnStage?.let { stage ->
        AutopwnStageCard(
            state = stage,
            cancelRequested = model.cancelRequested,
            onStop = model::cancel,
            onForceReset = model::forceDisconnect,
            modifier = Modifier.padding(bottom = 8.dp)
        )
    }

    // Live RF antenna voltage meter during/after `lf tune`, `hf tune`, or `hw tune`
    model.liveTune?.let { tuneState ->
        LiveTuneCard(
            state = tuneState,
            onResetPeak = model::resetLiveTunePeak,
            onDismiss = model::dismissLiveTune,
            hapticRadarEnabled = model.hapticRadarEnabled,
            onToggleHapticRadar = model::toggleHapticRadar,
            modifier = Modifier.padding(bottom = 8.dp)
        )
    }

    // Oscilloscope LF waveform plot with A/B cursors & DemodBuffer overlay
    if (model.showWaveformPlot) {
        WaveformPlotCard(
            samples = model.waveformSamples,
            demodBits = model.waveformDemodBits,
            onRefresh = { model.refreshWaveform(autoShow = true) },
            onSaveWave = {
                model.notice = Notice(savedTraceNotice(model.saveWaveformToVault(), model.demo), null) {}
            },
            onDismiss = { model.showWaveformPlot = false },
            modifier = Modifier.padding(bottom = 8.dp),
            plot = model.controller.plotGraph,
            onOpenPlot = { model.controller.plot.open() },
            onRead = { model.runTerminalCommand("lf read") }
        )
    }

    // Visual RF Trace Timeline for `trace list` output
    if (model.showTraceTimeline && model.traceFrames.isNotEmpty()) {
        TraceTimelineCard(
            frames = model.traceFrames,
            onDismiss = { model.showTraceTimeline = false },
            modifier = Modifier.padding(bottom = 8.dp)
        )
    }

    // Full-height interactive ANSI terminal console with O(1) LazyColumn lines,
    // Find-in-output, font size stepper, wrap/wide toggle, and 1-tap Save transcript to Vault.
    TerminalConsole(
        model = model,
        shareText = shareText,
        modifier = console.fillMaxWidth()
    )

    Spacer(Modifier.height(8.dp))

    // Contextual 1-line command/flag autocomplete OR "If This → Then That" suggestion bar
    val nextSteps = remember(model.workflow, model.connected) { model.workflow.nextSteps(model.connected).take(3) }
    // commands, options, choices and file names that could come next
    var completion by remember { mutableStateOf(Completion("")) }
    LaunchedEffect(model.terminalInput, model.busy, model.connected) {
        completion = if (model.busy || model.terminalInput.isBlank()) Completion("")
        else try {
            model.complete(model.terminalInput)
        } catch (_: IOException) {
            Completion("")
        }
    }
    // commands run before that hold what's typed, ahead of the completions
    val earlier = remember(model.terminalInput, model.commandHistory) {
        val typed = model.terminalInput.trim()
        if (typed.length < 2) emptyList() else model.searchHistory(typed).filter { it != typed }.take(3)
    }
    completion.hint?.takeIf { !model.busy }?.let {
        Text(it, Modifier.padding(start = 4.dp, bottom = 4.dp), style = typography.labelSmall,
            color = colorScheme.onSurfaceVariant)
    }
    if ((completion.candidates.isNotEmpty() || earlier.isNotEmpty()) && !model.busy) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            earlier.forEach { line ->
                SuggestionChip(
                    onClick = { model.terminalInput = line },
                    modifier = Modifier.semantics { contentDescription = "Earlier command: $line" },
                    label = { Text("↺ $line", fontFamily = FontFamily.Monospace, fontSize = 12.sp, maxLines = 1) }
                )
            }
            commonFirst(completion.candidates) { it.label }.take(120).forEach { candidate ->
                SuggestionChip(
                    onClick = { model.terminalInput = candidate.line },
                    label = {
                        Text(
                            candidate.label,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp
                        )
                    }
                )
            }
        }
    } else if (nextSteps.isNotEmpty() && !model.busy) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Surface(
                shape = CircleShape,
                color = colorScheme.primaryContainer
            ) {
                Text(
                    model.workflow.detectedTag?.title ?: "Next",
                    Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                    style = typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = colorScheme.onPrimaryContainer,
                    maxLines = 1
                )
            }
            nextSteps.forEach { step ->
                AssistChip(
                    onClick = {
                        if (step.isDestructive && step.phoneNfcKind == null) pendingStep = step
                        else model.executeGuidedStep(step)
                    },
                    label = {
                        Text(
                            step.title,
                            fontSize = 12.sp,
                            maxLines = 1
                        )
                    }
                )
            }
        }
    }

    pendingStep?.let { step ->
        AlertDialog(
            onDismissRequest = { pendingStep = null },
            title = { Text("Confirm ${step.title}?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!step.placementPrompt.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = colorScheme.primaryContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                step.placementPrompt,
                                Modifier.padding(10.dp),
                                style = typography.bodySmall,
                                color = colorScheme.onPrimaryContainer
                            )
                        }
                    }
                    Text(
                        step.warning ?: "This command writes or erases tag memory:",
                        style = typography.bodySmall,
                        color = if (step.warning != null) colorScheme.error else colorScheme.onSurface
                    )
                    Text(step.command, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingStep = null }) { Text("Cancel") }
            },
            confirmButton = {
                TextButton(onClick = {
                    val chosen = step
                    pendingStep = null
                    model.executeGuidedStep(chosen)
                }) { Text("Run", color = colorScheme.error) }
            }
        )
    }

    // Command & live stdin input bar
    val interactiveStdin = model.busy && model.activeCommandLabel != null
    if (interactiveStdin) model.inputPrompt?.let { prompt ->
        Surface(
            color = colorScheme.tertiaryContainer,
            contentColor = colorScheme.onTertiaryContainer,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)
        ) {
            Column(Modifier.padding(12.dp)) {
                Text(
                    prompt.question,
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = typography.bodyMedium,
                    fontFamily = FontFamily.Monospace
                )
                if (prompt.answers.isNotEmpty()) {
                    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        prompt.answers.forEach { answer ->
                            FilledTonalButton(onClick = { model.sendTerminalInput(answer.send) }) { Text(answer.label) }
                        }
                    }
                }
            }
        }
    }
    // `hf iclass tagsim` is steered with keys rather than lines
    if (interactiveStdin && model.runningCommand?.let(InputPrompts::readsArrowKeys) == true) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("↑" to Pm3Key.UP, "↓" to Pm3Key.DOWN, "←" to Pm3Key.LEFT, "→" to Pm3Key.RIGHT, "Esc" to Pm3Key.ESCAPE)
                .forEach { (label, key) -> OutlinedButton(onClick = { model.sendTerminalKey(key) }) { Text(label) } }
        }
    }
    Surface(
        color = colorScheme.surfaceContainerLowest,
        shape = RoundedCornerShape(22.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(10.dp)) {
            CappedTextScale {
            // on a narrow phone the buttons wrap below the prompt rather than squeeze it away
            FlowRow(
                Modifier.fillMaxWidth(),
            ) {
                Box(Modifier.align(Alignment.CenterVertically).padding(end = 4.dp)) {
                    Surface(
                        shape = CircleShape,
                        color = if (interactiveStdin) colorScheme.tertiaryContainer else colorScheme.primaryContainer
                    ) {
                        Text(
                            if (interactiveStdin) "stdin>" else "[${model.promptTag}] pm3>",
                            Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = if (interactiveStdin) colorScheme.onTertiaryContainer else colorScheme.onPrimaryContainer
                        )
                    }
                }
                TextButton(
                    onClick = { model.showCommandBrowser = true },
                    contentPadding = PaddingValues(horizontal = 6.dp)
                ) { Text("Browse", fontSize = 12.sp, maxLines = 1) }
                TextButton(
                    onClick = { showMacrosSheet = true },
                    enabled = !model.busy,
                    contentPadding = PaddingValues(horizontal = 6.dp)
                ) { Text("Macros", fontSize = 12.sp, maxLines = 1) }
                TextButton(
                    onClick = model::historyPrevious,
                    enabled = !model.busy && model.commandHistory.isNotEmpty(),
                    contentPadding = PaddingValues(horizontal = 6.dp)
                ) { Text("↑ Prev", fontSize = 12.sp, maxLines = 1) }
                TextButton(
                    onClick = model::historyNext,
                    enabled = !model.busy && model.commandHistory.isNotEmpty(),
                    contentPadding = PaddingValues(horizontal = 6.dp)
                ) { Text("↓ Next", fontSize = 12.sp, maxLines = 1) }
            }
            }

            Spacer(Modifier.height(4.dp))

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // a line put there by a chip or the history is continued at its end
                var field by remember { mutableStateOf(TextFieldValue()) }
                val shown = if (field.text == model.terminalInput) field
                    else TextFieldValue(model.terminalInput, TextRange(model.terminalInput.length))
                SideEffect { field = shown }
                OutlinedTextField(
                    value = shown,
                    onValueChange = {
                        field = it
                        model.terminalInput = it.text
                    },
                    modifier = Modifier.weight(1f),
                    enabled = !model.connecting,
                    singleLine = true,
                    placeholder = {
                        Text(
                            when {
                                !interactiveStdin -> "Type any pm3 command (e.g. hf search, help)"
                                model.takesText -> "Answer the running command…"
                                else -> "Send Enter or Stop"
                            },
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    textStyle = typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    shape = RoundedCornerShape(16.dp),
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Send
                    ),
                    keyboardActions = KeyboardActions(
                        onSend = {
                            if (interactiveStdin) model.sendTerminalInput(model.terminalInput)
                            else model.runTerminalCommand(model.terminalInput)
                        }
                    )
                )
                if (interactiveStdin) {
                    FilledTonalIconButton(
                        onClick = { model.sendTerminalInput(model.terminalInput) }
                    ) {
                        Symbol(R.drawable.ic_send, "Send stdin")
                    }
                    FilledTonalIconButton(
                        onClick = model::cancel,
                        enabled = !model.cancelRequested,
                        colors = IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = colorScheme.errorContainer,
                            contentColor = colorScheme.onErrorContainer
                        )
                    ) {
                        Symbol(R.drawable.ic_stop, "Stop command")
                    }
                } else if (model.busy) {
                    FilledTonalIconButton(
                        onClick = model::cancel,
                        enabled = !model.cancelRequested,
                        colors = IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = colorScheme.errorContainer,
                            contentColor = colorScheme.onErrorContainer
                        )
                    ) {
                        Symbol(R.drawable.ic_stop, "Stop command")
                    }
                } else {
                    FilledIconButton(
                        onClick = { model.runTerminalCommand(model.terminalInput) },
                        enabled = model.terminalInput.isNotBlank()
                    ) {
                        Symbol(R.drawable.ic_send, "Run command")
                    }
                }
            }

            if (model.busy) {
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        model.progress ?: "Running…",
                        Modifier
                            .weight(1f)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                        style = typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (model.activeCommandLabel != null) {
                        TextButton(
                            onClick = model::sendTerminalEnter,
                            contentPadding = PaddingValues(horizontal = 8.dp)
                        ) { Text("Send Enter", fontSize = 12.sp) }
                    }
                    if (model.cancelRequested) {
                        TextButton(
                            onClick = model::forceDisconnect,
                            contentPadding = PaddingValues(horizontal = 8.dp)
                        ) { Text("Force Reset", color = colorScheme.error, fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                    }
                }
            }
        }
    }

    Spacer(Modifier.height(6.dp))

    // a chip for the reader leads to connecting it when there is none; one that writes asks first
    fun runChip(command: String, title: String = command) {
        val needsReader = command in readerCommands || command.startsWith("hf mf autopwn")
        if (needsReader && !model.hardwareConnected && !model.demo) connect()
        else if (CommandRisk.lineNeedsConfirmation(command)) {
            pendingMacro = PendingWrite(title, command, switchToTerminal = false)
        } else model.runTerminalCommand(command)
    }
    pendingMacro?.let { pending -> ConfirmWriteDialog(pending, model) { pendingMacro = null } }

    // One-tap saved macros + quick command chips
    if (!typing) Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        model.terminalMacros.take(4).forEach { macro ->
            FilledTonalButton(
                onClick = { runChip(macro.command, macro.label) },
                enabled = !model.busy,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.heightIn(min = 32.dp)
            ) {
                Text(macro.label, fontSize = 11.sp, maxLines = 1)
            }
        }
        quickTerminalCommands.forEach { cmd ->
            AssistChip(
                onClick = { runChip(cmd) },
                enabled = !model.busy,
                label = {
                    Text(cmd, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                }
            )
        }
    }

    Spacer(Modifier.height(6.dp))

    // Collapsible Quick Diagnostics card (saves structured reports to History)
    if (!typing) Surface(
        color = colorScheme.surfaceContainerLowest,
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp)
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Structured Hardware Checks",
                    Modifier.weight(1f),
                    style = typography.titleSmall,
                    fontWeight = FontWeight.Medium
                )
                TextButton(onClick = { showQuickChecks = !showQuickChecks }) {
                    Text(if (showQuickChecks) "Hide" else "Show")
                }
            }
            if (showQuickChecks) {
                val kind = model.command
                Spacer(Modifier.height(6.dp))
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    TestKind.entries.forEachIndexed { index, option ->
                        SegmentedButton(
                            selected = kind == option,
                            onClick = { model.choose(option) },
                            enabled = !model.busy,
                            shape = SegmentedButtonDefaults.itemShape(index, TestKind.entries.size),
                            icon = {}
                        ) {
                            Text(option.command.substringAfter("hw ").replaceFirstChar { it.uppercase() })
                        }
                    }
                }
                if (kind == TestKind.LINK) {
                    Row(
                        Modifier.padding(top = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("Pings", style = typography.labelLarge)
                        listOf(1, 5, 10).forEach { count ->
                            FilterChip(
                                selected = model.pingCount == count,
                                onClick = { model.setRepetitions(count) },
                                enabled = !model.busy,
                                label = { Text(count.toString()) }
                            )
                        }
                    }
                } else {
                    Text(
                        kind.hint,
                        Modifier.padding(top = 8.dp),
                        style = typography.bodySmall,
                        color = colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(8.dp))
                when {
                    model.busy && model.cancelRequested ->
                        Action("Force Reset", R.drawable.ic_stop, model::forceDisconnect)
                    model.busy -> Action("Stop", R.drawable.ic_stop, model::cancel)
                    model.connected -> Action("Run " + kind.command, R.drawable.ic_play_arrow, model::runCheck)
                    else -> Action("Connect device", R.drawable.ic_bluetooth, connect)
                }
            }
        }
    }

    if (showMacrosSheet) {
        CommandMacrosSheet(
            macros = model.terminalMacros,
            initialCommand = model.terminalInput.ifBlank { model.commandHistory.firstOrNull().orEmpty() },
            onDismiss = { showMacrosSheet = false },
            onRun = { cmd ->
                showMacrosSheet = false
                runChip(cmd)
            },
            onLoad = { cmd ->
                showMacrosSheet = false
                model.terminalInput = cmd
            },
            onAdd = { label, cmd -> model.addTerminalMacro(label, cmd) },
            onDelete = { id -> model.deleteTerminalMacro(id) }
        )
    }
}
