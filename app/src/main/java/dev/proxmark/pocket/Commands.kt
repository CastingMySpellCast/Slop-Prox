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
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.proxmark.pocket.terminal.TerminalMacro
import dev.proxmark.pocket.tools.NextStepAction
import dev.proxmark.pocket.transport.TransportKind
import kotlinx.coroutines.launch

private val quickTerminalCommands = listOf(
    "help", "auto", "lf search", "hf search", "hf mf autopwn",
    "trace list -t 14a", "lf tune", "hf tune", "lf read", "hw version", "hw tune", "script list"
)

@Composable
fun ColumnScope.Commands(
    model: PocketModel,
    connect: () -> Unit,
    shareText: (String) -> Unit = {}
) {
    val status = when {
        model.demo -> "Demo mode  ·  Sample data"
        model.connecting -> "Checking connection…"
        model.hardwareConnected -> "${model.deviceName}  ·  ${model.transport.shortLabel}"
        else -> "Offline Iceman Engine  ·  ${model.clientVersion}"
    }
    var showQuickChecks by remember { mutableStateOf(false) }
    var showMacrosSheet by remember { mutableStateOf(false) }
    var pendingStep by remember { mutableStateOf<NextStepAction?>(null) }

    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 4.dp, bottom = 6.dp)
            .heightIn(min = 42.dp),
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
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (model.waveformSamples.isNotEmpty() && !model.showWaveformPlot) {
            TextButton(
                onClick = { model.showWaveformPlot = true },
                contentPadding = PaddingValues(horizontal = 6.dp)
            ) { Text("Plot", fontSize = 12.sp) }
        }
        if (model.traceFrames.isNotEmpty() && !model.showTraceTimeline) {
            TextButton(
                onClick = { model.showTraceTimeline = true },
                contentPadding = PaddingValues(horizontal = 6.dp)
            ) { Text("Trace", fontSize = 12.sp) }
        }
        if (!model.busy) {
            when {
                model.demo -> TextButton(onClick = model::disconnect) { Text("Exit demo") }
                model.hardwareConnected -> TextButton(onClick = model::disconnect) { Text("Disconnect") }
                else -> TextButton(onClick = connect) { Text("Connect") }
            }
        }
    }

    // Live RF antenna voltage meter during/after `lf tune`, `hf tune`, or `hw tune`
    model.liveTune?.let { tuneState ->
        LiveTuneCard(
            state = tuneState,
            onResetPeak = model::resetLiveTunePeak,
            onDismiss = model::dismissLiveTune,
            modifier = Modifier.padding(bottom = 8.dp)
        )
    }

    // Oscilloscope LF waveform plot with A/B cursors & DemodBuffer overlay
    if (model.showWaveformPlot) {
        WaveformPlotCard(
            samples = model.waveformSamples,
            demodBits = model.waveformDemodBits,
            onRefresh = { model.refreshWaveform(autoShow = true) },
            onSaveWave = { model.saveWaveformToVault() },
            onDismiss = { model.showWaveformPlot = false },
            modifier = Modifier.padding(bottom = 8.dp)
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
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f)
    )

    Spacer(Modifier.height(8.dp))

    // Contextual 1-line command/flag autocomplete OR "If This → Then That" suggestion bar
    val nextSteps = remember(model.workflow) { model.workflow.nextSteps().take(3) }
    val suggestions = remember(model.terminalInput, model.vocabulary) {
        model.autocompleteSuggestions(model.terminalInput)
    }
    if (suggestions.isNotEmpty() && !model.busy) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            suggestions.forEach { candidate ->
                SuggestionChip(
                    onClick = { model.terminalInput = "$candidate " },
                    label = {
                        Text(
                            candidate,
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
                        if (step.isDestructive) pendingStep = step
                        else model.runTerminalCommand(step.command)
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
                    Text("This command writes or erases tag memory:", style = typography.bodySmall)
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
                    model.runTerminalCommand(chosen.command)
                }) { Text("Run", color = colorScheme.error) }
            }
        )
    }

    // Command & live stdin input bar
    val interactiveStdin = model.busy && model.activeCommandLabel != null
    Surface(
        color = colorScheme.surfaceContainerLowest,
        shape = RoundedCornerShape(22.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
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
                        color = if (interactiveStdin) colorScheme.onTertiaryContainer else colorScheme.onPrimaryContainer
                    )
                }
                Spacer(Modifier.weight(1f))
                TextButton(
                    onClick = { showMacrosSheet = true },
                    enabled = !model.busy,
                    contentPadding = PaddingValues(horizontal = 6.dp)
                ) { Text("Macros", fontSize = 12.sp) }
                TextButton(
                    onClick = model::historyPrevious,
                    enabled = !model.busy && model.commandHistory.isNotEmpty(),
                    contentPadding = PaddingValues(horizontal = 6.dp)
                ) { Text("↑ Prev", fontSize = 12.sp) }
                TextButton(
                    onClick = model::historyNext,
                    enabled = !model.busy && model.commandHistory.isNotEmpty(),
                    contentPadding = PaddingValues(horizontal = 6.dp)
                ) { Text("↓ Next", fontSize = 12.sp) }
            }

            Spacer(Modifier.height(4.dp))

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = model.terminalInput,
                    onValueChange = { model.terminalInput = it },
                    modifier = Modifier.weight(1f),
                    enabled = !model.connecting,
                    singleLine = true,
                    placeholder = {
                        Text(
                            if (interactiveStdin) "Send input to running command…"
                            else "Type any pm3 command (e.g. hf search, help)",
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
                    if (model.cancelRequested && model.hardwareConnected) {
                        TextButton(
                            onClick = model::forceDisconnect,
                            contentPadding = PaddingValues(horizontal = 8.dp)
                        ) { Text("Force disconnect", color = colorScheme.error, fontSize = 12.sp) }
                    }
                }
            }
        }
    }

    Spacer(Modifier.height(6.dp))

    // One-tap saved macros + quick command chips
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        model.terminalMacros.take(4).forEach { macro ->
            FilledTonalButton(
                onClick = { model.runTerminalCommand(macro.command) },
                enabled = !model.busy,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.height(32.dp)
            ) {
                Text(macro.label, fontSize = 11.sp, maxLines = 1)
            }
        }
        quickTerminalCommands.forEach { cmd ->
            AssistChip(
                onClick = { model.runTerminalCommand(cmd) },
                enabled = !model.busy,
                label = {
                    Text(cmd, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                }
            )
        }
    }

    Spacer(Modifier.height(6.dp))

    // Collapsible Quick Diagnostics card (saves structured reports to History)
    Surface(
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
                model.runTerminalCommand(cmd)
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

@Composable
private fun TerminalConsole(
    model: PocketModel,
    shareText: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val lines = model.terminalLines
    val listState = rememberLazyListState()
    val horizScroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var copied by remember(lines.size) { mutableStateOf(false) }
    var savedToast by remember(lines.size) { mutableStateOf(false) }
    var findOpen by remember { mutableStateOf(false) }
    var findQuery by remember { mutableStateOf("") }
    var activeMatchCursor by remember { mutableIntStateOf(0) }

    val matchingIndices = remember(lines, findQuery) {
        val q = findQuery.trim()
        if (q.isEmpty()) emptyList()
        else lines.indices.filter { idx -> lines[idx].styled.text.contains(q, ignoreCase = true) }
    }
    LaunchedEffect(matchingIndices.size, findQuery) {
        if (matchingIndices.isNotEmpty()) {
            activeMatchCursor = activeMatchCursor.coerceIn(0, matchingIndices.lastIndex)
            listState.scrollToItem(matchingIndices[activeMatchCursor])
        } else {
            activeMatchCursor = 0
        }
    }

    // Track whether the viewport is pinned to the live tail so scrolling up to read earlier output
    // is never overridden by incoming streaming chunks.
    val atBottom by remember {
        derivedStateOf {
            val total = listState.layoutInfo.totalItemsCount
            if (total == 0) true
            else {
                val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                lastVisible >= total - 2
            }
        }
    }
    var followTail by remember { mutableStateOf(true) }
    LaunchedEffect(listState.isScrollInProgress, atBottom) {
        if (listState.isScrollInProgress) {
            followTail = atBottom
        }
    }
    LaunchedEffect(lines.size, lines.lastOrNull()?.raw) {
        if (followTail && !findOpen && lines.isNotEmpty()) {
            listState.scrollToItem(lines.lastIndex)
        }
    }

    val extras = LocalPocketExtras.current
    val fontSizeSp = model.terminalFontSizeSp.sp
    val lineHeightSp = (model.terminalFontSizeSp + 6).sp

    Surface(
        modifier = modifier,
        color = extras.terminalBackground,
        contentColor = extras.terminalText,
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, extras.terminalDivider)
    ) {
        Column(Modifier.fillMaxSize().padding(horizontal = 14.dp).padding(top = 2.dp, bottom = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(8.dp)
                        .background(
                            when {
                                model.hardwareConnected -> extras.statusConnected
                                model.demo -> Color(0xFFFFD43B)
                                else -> extras.terminalAccent
                            },
                            CircleShape
                        )
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "pm3 terminal",
                    Modifier.weight(1f),
                    style = typography.titleSmall,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val colors = ButtonDefaults.textButtonColors(
                    contentColor = extras.terminalAccent,
                    disabledContentColor = extras.terminalText.copy(alpha = 0.42f)
                )
                TextButton(
                    onClick = { model.terminalWordWrap = !model.terminalWordWrap },
                    colors = colors,
                    contentPadding = PaddingValues(horizontal = 5.dp)
                ) { Text(if (model.terminalWordWrap) "Wrap" else "Wide", fontSize = 11.sp) }
                TextButton(
                    onClick = {
                        context.getSystemService(ClipboardManager::class.java)?.let { clipboard ->
                            clipboard.setPrimaryClip(ClipData.newPlainText("Proxmark Terminal", model.plainOutputText()))
                            copied = true
                        }
                    },
                    enabled = lines.isNotEmpty(),
                    colors = colors,
                    contentPadding = PaddingValues(horizontal = 5.dp)
                ) { Text(if (copied) "Copied" else "Copy", fontSize = 11.sp) }
                TextButton(
                    onClick = { shareText(model.plainOutputText()) },
                    enabled = lines.isNotEmpty(),
                    colors = colors,
                    contentPadding = PaddingValues(horizontal = 5.dp)
                ) { Text("Share", fontSize = 11.sp) }
                TextButton(
                    onClick = model::clearOutput,
                    enabled = lines.isNotEmpty() && !model.busy,
                    colors = colors,
                    contentPadding = PaddingValues(horizontal = 5.dp)
                ) { Text("Clear", fontSize = 11.sp) }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                val colors = ButtonDefaults.textButtonColors(
                    contentColor = Color(0xFFD9C7BD),
                    disabledContentColor = Color(0xFF7A706A)
                )
                TextButton(
                    onClick = {
                        findOpen = !findOpen
                        if (!findOpen) findQuery = ""
                    },
                    enabled = lines.isNotEmpty(),
                    colors = colors,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.height(30.dp)
                ) { Text(if (findOpen) "Close Find" else "Find", fontSize = 11.sp) }
                TextButton(
                    onClick = model::decreaseTerminalFont,
                    enabled = model.terminalFontSizeSp > 10,
                    colors = colors,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.height(30.dp)
                ) { Text("A−", fontSize = 11.sp) }
                TextButton(
                    onClick = model::increaseTerminalFont,
                    enabled = model.terminalFontSizeSp < 18,
                    colors = colors,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.height(30.dp)
                ) { Text("A+", fontSize = 11.sp) }
                TextButton(
                    onClick = {
                        if (model.saveTranscriptToVault() != null) savedToast = true
                    },
                    enabled = lines.isNotEmpty(),
                    colors = colors,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.height(30.dp)
                ) { Text(if (savedToast) "Saved log" else "Save log", fontSize = 11.sp) }
            }

            if (findOpen) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    OutlinedTextField(
                        value = findQuery,
                        onValueChange = { findQuery = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        placeholder = {
                            Text("Find in terminal output…", fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                        },
                        textStyle = typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            color = extras.terminalText
                        ),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = extras.terminalAccent,
                            unfocusedBorderColor = extras.terminalDivider,
                            focusedTextColor = extras.terminalText,
                            unfocusedTextColor = extras.terminalText
                        )
                    )
                    Text(
                        if (matchingIndices.isEmpty()) "0/0" else "${activeMatchCursor + 1}/${matchingIndices.size}",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = Color(0xFFFFD43B)
                    )
                    TextButton(
                        onClick = {
                            if (matchingIndices.isNotEmpty()) {
                                activeMatchCursor = (activeMatchCursor - 1 + matchingIndices.size) % matchingIndices.size
                                scope.launch { listState.scrollToItem(matchingIndices[activeMatchCursor]) }
                            }
                        },
                        enabled = matchingIndices.isNotEmpty(),
                        colors = ButtonDefaults.textButtonColors(contentColor = extras.terminalAccent),
                        contentPadding = PaddingValues(horizontal = 5.dp)
                    ) { Text("↑", fontSize = 13.sp) }
                    TextButton(
                        onClick = {
                            if (matchingIndices.isNotEmpty()) {
                                activeMatchCursor = (activeMatchCursor + 1) % matchingIndices.size
                                scope.launch { listState.scrollToItem(matchingIndices[activeMatchCursor]) }
                            }
                        },
                        enabled = matchingIndices.isNotEmpty(),
                        colors = ButtonDefaults.textButtonColors(contentColor = extras.terminalAccent),
                        contentPadding = PaddingValues(horizontal = 5.dp)
                    ) { Text("↓", fontSize = 13.sp) }
                }
            }

            HorizontalDivider(color = extras.terminalDivider)
            Box(Modifier.fillMaxWidth().weight(1f)) {
                SelectionContainer(Modifier.fillMaxSize()) {
                    if (lines.isEmpty()) {
                        Text(
                            "Ready. Run any RRG/Iceman command below (type `help` or tap a chip).\n" +
                                "Offline tools, Lua scripts, Wiegand, trace and dump analyzers work without hardware.",
                            Modifier
                                .fillMaxSize()
                                .padding(top = 10.dp)
                                .semantics { liveRegion = LiveRegionMode.Polite },
                            style = typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            fontSize = fontSizeSp,
                            lineHeight = lineHeightSp,
                            color = extras.terminalText.copy(alpha = 0.65f)
                        )
                    } else {
                        val matchSet = remember(matchingIndices) { matchingIndices.toHashSet() }
                        val activeLineIdx = matchingIndices.getOrNull(activeMatchCursor)
                        val listModifier = if (model.terminalWordWrap) {
                            Modifier.fillMaxSize()
                        } else {
                            Modifier.fillMaxSize().horizontalScroll(horizScroll)
                        }
                        LazyColumn(
                            state = listState,
                            modifier = listModifier.padding(top = 8.dp),
                            contentPadding = PaddingValues(bottom = 8.dp)
                        ) {
                            itemsIndexed(lines, key = { _, line -> line.id }) { idx, line ->
                                val bg = when {
                                    activeLineIdx == idx -> Color(0xFF4A3618)
                                    idx in matchSet -> Color(0xFF2D251A)
                                    else -> Color.Transparent
                                }
                                Text(
                                    text = line.styled,
                                    softWrap = model.terminalWordWrap,
                                    modifier = if (bg != Color.Transparent) {
                                        Modifier.fillMaxWidth().background(bg)
                                    } else Modifier,
                                    style = typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = fontSizeSp,
                                    lineHeight = lineHeightSp,
                                    color = extras.terminalText
                                )
                            }
                        }
                    }
                }
                if (!followTail && lines.isNotEmpty()) {
                    FilledTonalButton(
                        onClick = {
                            followTail = true
                            scope.launch { listState.scrollToItem(lines.lastIndex) }
                        },
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(6.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Text("↓ Follow", fontSize = 11.sp)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CommandMacrosSheet(
    macros: List<TerminalMacro>,
    initialCommand: String,
    onDismiss: () -> Unit,
    onRun: (String) -> Unit,
    onLoad: (String) -> Unit,
    onAdd: (label: String, command: String) -> Unit,
    onDelete: (String) -> Unit
) {
    var label by remember { mutableStateOf("") }
    var command by remember(initialCommand) { mutableStateOf(initialCommand) }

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
            Text("Saved Command Macros", style = typography.headlineSmall)
            Text(
                "Save frequently used pm3 command sequences for 1-tap execution.",
                style = typography.bodySmall,
                color = colorScheme.onSurfaceVariant
            )

            Surface(
                shape = RoundedCornerShape(16.dp),
                color = colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = label,
                        onValueChange = { label = it },
                        label = { Text("Macro name") },
                        placeholder = { Text("e.g. Sniff & List 14A") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = command,
                        onValueChange = { command = it },
                        label = { Text("pm3 command") },
                        placeholder = { Text("hf mf autopwn --1k -f my_keys") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        textStyle = typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                    )
                    Button(
                        onClick = {
                            onAdd(label, command)
                            label = ""
                            command = ""
                        },
                        enabled = label.isNotBlank() && command.isNotBlank(),
                        modifier = Modifier.align(Alignment.End)
                    ) { Text("Save Macro") }
                }
            }

            macros.forEachIndexed { idx, macro ->
                Surface(
                    onClick = { onRun(macro.command) },
                    shape = groupShape(idx, macros.size),
                    color = colorScheme.surfaceContainerLowest
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(macro.label, style = typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                macro.command,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        IconButton(onClick = { onLoad(macro.command) }) {
                            Symbol(R.drawable.ic_commands, "Load into input", tint = colorScheme.onSurfaceVariant)
                        }
                        IconButton(onClick = { onDelete(macro.id) }) {
                            Symbol(R.drawable.ic_delete_outline, "Delete macro", tint = colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}
