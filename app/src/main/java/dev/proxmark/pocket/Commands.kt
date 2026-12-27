package dev.proxmark.pocket

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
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
import dev.proxmark.pocket.terminal.AnsiParser
import dev.proxmark.pocket.tools.NextStepAction
import dev.proxmark.pocket.transport.TransportKind

private val quickTerminalCommands = listOf(
    "help", "auto", "lf search", "hf search", "hf mf autopwn",
    "hw version", "hw status", "hw tune", "lf t55xx detect", "script list"
)

@Composable
fun Commands(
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
    var pendingStep by remember { mutableStateOf<NextStepAction?>(null) }

    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 4.dp, bottom = 6.dp)
            .heightIn(min = 44.dp),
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
        if (!model.busy) {
            when {
                model.demo -> TextButton(onClick = model::disconnect) { Text("Exit demo") }
                model.hardwareConnected -> TextButton(onClick = model::disconnect) { Text("Disconnect") }
                else -> {
                    TextButton(onClick = connect) { Text("Connect") }
                }
            }
        }
    }

    // Main interactive ANSI terminal console
    TerminalConsole(
        model = model,
        shareText = shareText
    )

    Spacer(Modifier.height(10.dp))

    // Contextual 1-line "If This → Then That" suggestion bar for the detected tag or trace
    val nextSteps = remember(model.workflow) { model.workflow.nextSteps().take(3) }
    val suggestions = remember(model.terminalInput, model.vocabulary) {
        model.autocompleteSuggestions(model.terminalInput)
    }
    if (suggestions.isNotEmpty() && !model.busy) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(bottom = 8.dp),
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
                .padding(bottom = 8.dp),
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

    // Command input bar with prompt badge, history arrows, Send / Stop controls
    Surface(
        color = colorScheme.surfaceContainerLowest,
        shape = RoundedCornerShape(22.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = CircleShape,
                    color = colorScheme.primaryContainer
                ) {
                    Text(
                        "[${model.promptTag}] pm3>",
                        Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        color = colorScheme.onPrimaryContainer
                    )
                }
                Spacer(Modifier.weight(1f))
                TextButton(
                    onClick = model::historyPrevious,
                    enabled = !model.busy && model.commandHistory.isNotEmpty(),
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) { Text("↑ Prev", fontSize = 12.sp) }
                TextButton(
                    onClick = model::historyNext,
                    enabled = !model.busy && model.commandHistory.isNotEmpty(),
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) { Text("↓ Next", fontSize = 12.sp) }
            }

            Spacer(Modifier.height(6.dp))

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = model.terminalInput,
                    onValueChange = { model.terminalInput = it },
                    modifier = Modifier.weight(1f),
                    enabled = !model.busy,
                    singleLine = true,
                    placeholder = {
                        Text(
                            "Type any pm3 command (e.g. hf search, help)",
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
                        onSend = { model.runTerminalCommand(model.terminalInput) }
                    )
                )
                if (model.busy) {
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
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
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

    Spacer(Modifier.height(10.dp))

    // One-tap quick command chips
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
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

    Spacer(Modifier.height(10.dp))

    // Collapsible Quick Diagnostics card (saves structured reports to History)
    Surface(
        color = colorScheme.surfaceContainerLowest,
        shape = RoundedCornerShape(22.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp)) {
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
                Spacer(Modifier.height(8.dp))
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
                Spacer(Modifier.height(10.dp))
                when {
                    model.busy -> Action("Stop", R.drawable.ic_stop, model::cancel)
                    model.connected -> Action("Run " + kind.command, R.drawable.ic_play_arrow, model::runCheck)
                    else -> Action("Connect device", R.drawable.ic_bluetooth, connect)
                }
            }
        }
    }
}

@Composable
private fun TerminalConsole(
    model: PocketModel,
    shareText: (String) -> Unit
) {
    val text = model.output
    val scroll = rememberScrollState()
    val context = LocalContext.current
    var copied by remember(text) { mutableStateOf(false) }
    val styled = remember(text) {
        if (text.isBlank()) null else AnsiParser.parse(text.trimEnd())
    }
    LaunchedEffect(text, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }

    Surface(
        Modifier.fillMaxWidth(),
        color = Color(0xFF1A1614),
        contentColor = Color(0xFFFFF8F4),
        shape = RoundedCornerShape(24.dp)
    ) {
        Column(Modifier.padding(horizontal = 16.dp).padding(top = 4.dp, bottom = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(8.dp)
                        .background(
                            when {
                                model.hardwareConnected -> Color(0xFF69DB7C)
                                model.demo -> Color(0xFFFFD43B)
                                else -> Color(0xFF74C0FC)
                            },
                            CircleShape
                        )
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "pm3 terminal",
                    Modifier.weight(1f),
                    style = typography.titleSmall,
                    fontFamily = FontFamily.Monospace
                )
                val colors = ButtonDefaults.textButtonColors(
                    contentColor = Color(0xFFFFB693),
                    disabledContentColor = Color(0xFF8C827B)
                )
                TextButton(
                    onClick = {
                        context.getSystemService(ClipboardManager::class.java)?.let { clipboard ->
                            clipboard.setPrimaryClip(ClipData.newPlainText("Proxmark Terminal", model.plainOutputText()))
                            copied = true
                        }
                    },
                    enabled = text.isNotBlank(),
                    colors = colors,
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) {
                    Text(if (copied) "Copied" else "Copy", fontSize = 12.sp)
                }
                TextButton(
                    onClick = { shareText(model.plainOutputText()) },
                    enabled = text.isNotBlank(),
                    colors = colors,
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) {
                    Text("Share", fontSize = 12.sp)
                }
                TextButton(
                    onClick = model::clearOutput,
                    enabled = text.isNotBlank() && !model.busy,
                    colors = colors,
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) {
                    Text("Clear", fontSize = 12.sp)
                }
            }
            HorizontalDivider(color = Color(0xFF3E3733))
            SelectionContainer {
                if (styled == null) {
                    Text(
                        "Ready. Run any RRG/Iceman command below (type `help` or tap a chip).\n" +
                            "Offline tools, Lua scripts, Wiegand, trace and dump analyzers work without hardware.",
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp)
                            .heightIn(min = 200.dp, max = 340.dp)
                            .verticalScroll(scroll)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                        style = typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 19.sp,
                        color = Color(0xFFAFA49C)
                    )
                } else {
                    Text(
                        text = styled,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp)
                            .heightIn(min = 200.dp, max = 340.dp)
                            .verticalScroll(scroll)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                        style = typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 18.sp,
                        color = Color(0xFFF4EEE8)
                    )
                }
            }
        }
    }
}
