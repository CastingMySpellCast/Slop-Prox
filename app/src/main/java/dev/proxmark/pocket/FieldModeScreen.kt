package dev.proxmark.pocket

import android.content.ClipData
import android.content.ClipboardManager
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.proxmark.pocket.terminal.AnsiParser
import dev.proxmark.pocket.tools.DetectedTag
import dev.proxmark.pocket.tools.NextStepAction
import dev.proxmark.pocket.tools.SavedTag
import dev.proxmark.pocket.tools.TagFamily
import dev.proxmark.pocket.tools.ToolCategory
import dev.proxmark.pocket.transport.TransportKind

/**
 * Focused, one-handed Field Mode cockpit designed for live badge/reader work:
 * - Compact live connection strip (1-tap connect/disconnect)
 * - Oversized detected tag readout (tap UID to copy) + 1-tap Next Steps
 * - Quick swipeable Tag Wallet strip
 * - Sticky bottom thumb dock for Scan Auto / HF / LF / T5577 / Phone NFC without scrolling
 */
@Composable
internal fun FieldModeScreen(
    model: PocketModel,
    connect: () -> Unit,
    requestBluetoothPermission: () -> Unit,
    onOpenSettings: () -> Unit,
    onExitFieldMode: () -> Unit
) {
    val extras = LocalPocketExtras.current
    val workflow = model.workflow
    val tag = workflow.detectedTag
    val steps = remember(workflow) { workflow.nextSteps() }
    val wallet = model.visibleSavedTags

    var showPhoneNfc by remember { mutableStateOf(false) }
    var savingTag by remember { mutableStateOf(false) }
    var pendingStep by remember { mutableStateOf<NextStepAction?>(null) }
    var keySyncNotice by remember(workflow.lastDumpFile, workflow.lastKeyFile) { mutableStateOf<String?>(null) }

    Scaffold(
        topBar = {
            FieldTopBar(
                model = model,
                extras = extras,
                connect = connect,
                onExitFieldMode = onExitFieldMode,
                onOpenSettings = onOpenSettings
            )
        },
        bottomBar = {
            FieldThumbDock(
                model = model,
                extras = extras,
                onOpenPhoneNfc = { showPhoneNfc = true },
                onOpenVault = {
                    model.setFieldMode(false)
                    model.navigate(Page.TOOLS)
                    model.toolCategory = ToolCategory.VAULT
                },
                onOpenTerminal = {
                    model.setFieldMode(false)
                    model.navigate(Page.COMMANDS)
                }
            )
        }
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 1. Active running job banner with giant Send Enter + Stop (^C) controls
            if (model.busy) {
                FieldRunningCard(model = model, extras = extras)
            }

            // 2. Detected Card Focus Card OR Idle Readiness Card
            if (tag != null) {
                FieldDetectedCard(
                    tag = tag,
                    dumpFile = workflow.lastDumpFile,
                    keyFile = workflow.lastKeyFile,
                    keySyncNotice = keySyncNotice,
                    extras = extras,
                    onSave = { savingTag = true },
                    onSyncKeys = {
                        val added = model.syncWorkflowRecoveredKeys()
                        keySyncNotice = if (added > 0) {
                            "Synced $added key(s) → custom_keys.dic"
                        } else {
                            "All keys already in custom_keys.dic"
                        }
                    },
                    onClear = model::clearWorkflowTag
                )
            } else if (!model.busy) {
                FieldReadyCard(
                    model = model,
                    extras = extras,
                    connect = connect,
                    requestBluetoothPermission = requestBluetoothPermission,
                    onOpenPhoneNfc = { showPhoneNfc = true }
                )
            }

            // Remembered LF credential prompt for rapid T5577 cloning
            val rememberedLf = workflow.lastCloneableLfTag
            if (rememberedLf != null &&
                (tag == null || (tag.family != rememberedLf.family && tag.family != TagFamily.T55XX))
            ) {
                Surface(
                    Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = colorScheme.secondaryContainer,
                    border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = extras.cardBorderAlpha))
                ) {
                    Row(
                        Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Ready to clone: ${rememberedLf.title}",
                                style = typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = colorScheme.onSecondaryContainer
                            )
                            Text(
                                rememberedLf.summaryBadge,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = colorScheme.onSecondaryContainer.copy(alpha = 0.85f)
                            )
                        }
                        FilledTonalButton(
                            onClick = { model.runTerminalCommand("lf t55xx detect", switchToTerminal = false) },
                            enabled = !model.busy,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                        ) { Text("Check T5577", fontSize = 12.sp) }
                    }
                }
            }

            // 3. Inline live RF tools if triggered (`lf tune`, `lf read`, `trace list`)
            model.liveTune?.let { tuneState ->
                LiveTuneCard(
                    state = tuneState,
                    onResetPeak = model::resetLiveTunePeak,
                    onDismiss = model::dismissLiveTune
                )
            }
            if (model.showWaveformPlot && model.waveformSamples.isNotEmpty()) {
                WaveformPlotCard(
                    samples = model.waveformSamples,
                    demodBits = model.waveformDemodBits,
                    onRefresh = { model.refreshWaveform(autoShow = true) },
                    onSaveWave = { model.saveWaveformToVault() },
                    onDismiss = { model.showWaveformPlot = false }
                )
            }
            if (model.showTraceTimeline && model.traceFrames.isNotEmpty()) {
                TraceTimelineCard(
                    frames = model.traceFrames,
                    onDismiss = { model.showTraceTimeline = false }
                )
            }

            // 4. Smart Next-Step Actions (oversized primary button + clean secondary rows)
            if (steps.isNotEmpty()) {
                Text(
                    "NEXT ACTIONS",
                    Modifier.padding(start = 4.dp),
                    style = typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.9.sp,
                    color = colorScheme.onSurfaceVariant
                )
                steps.forEachIndexed { idx, step ->
                    FieldStepCard(
                        step = step,
                        prominent = idx == 0 || step.isPrimary,
                        busy = model.busy,
                        extras = extras,
                        onRun = {
                            if (step.isDestructive) pendingStep = step
                            else model.runTerminalCommand(step.command, switchToTerminal = false)
                        },
                        onEdit = {
                            model.terminalInput = step.command
                            model.setFieldMode(false)
                            model.navigate(Page.COMMANDS)
                        }
                    )
                }
            }

            // 5. Quick Tag Wallet Strip (1-tap reload for instant clone/emulate in the field)
            if (wallet.isNotEmpty()) {
                Text(
                    "TAG WALLET (${wallet.size})",
                    Modifier.padding(start = 4.dp),
                    style = typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.9.sp,
                    color = colorScheme.onSurfaceVariant
                )
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    wallet.forEach { saved ->
                        FieldWalletChip(
                            saved = saved,
                            extras = extras,
                            onSelect = { model.loadSavedTagIntoWorkflow(saved) }
                        )
                    }
                }
            }

            // 6. Compact Mini Live Output Strip
            if (model.guidedLiveOutput.isNotBlank()) {
                FieldMiniConsole(
                    text = model.guidedLiveOutput,
                    extras = extras,
                    onOpenFullTerminal = {
                        model.setFieldMode(false)
                        model.navigate(Page.COMMANDS)
                    }
                )
            }

            Spacer(Modifier.height(6.dp))
        }
    }

    if (showPhoneNfc) {
        PhoneNfcScanSheet(
            onDismiss = { showPhoneNfc = false },
            onTagScanned = { scan ->
                showPhoneNfc = false
                model.ingestPhoneNfcScan(scan)
            }
        )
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
                            Column(Modifier.padding(10.dp)) {
                                Text(
                                    "Card & Antenna Placement",
                                    style = typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colorScheme.onPrimaryContainer
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    step.placementPrompt,
                                    style = typography.bodySmall,
                                    color = colorScheme.onPrimaryContainer
                                )
                            }
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = extras.terminalBackground,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            step.command,
                            Modifier.padding(10.dp),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = extras.terminalAccent
                        )
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingStep = null }) { Text("Cancel") }
            },
            confirmButton = {
                TextButton(onClick = {
                    val chosen = step
                    pendingStep = null
                    model.runTerminalCommand(chosen.command, switchToTerminal = false)
                }) { Text("Run Write", color = colorScheme.error) }
            }
        )
    }
}

@Composable
private fun FieldTopBar(
    model: PocketModel,
    extras: PocketExtras,
    connect: () -> Unit,
    onExitFieldMode: () -> Unit,
    onOpenSettings: () -> Unit
) {
    Surface(
        color = colorScheme.surfaceContainerLow,
        tonalElevation = 0.dp
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val dotColor = when {
                model.hardwareConnected -> extras.statusConnected
                model.demo || model.connecting -> colorScheme.primary
                else -> colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
            }
            val statusText = when {
                model.hardwareConnected -> "${model.deviceName} · ${model.transport.shortLabel}"
                model.demo -> "Demo · RDV4"
                model.connecting -> "Connecting…"
                else -> "Offline · Connect"
            }
            Surface(
                onClick = {
                    if (model.connected) model.disconnect() else connect()
                },
                shape = CircleShape,
                color = colorScheme.surfaceContainerLowest,
                border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = extras.cardBorderAlpha)),
                modifier = Modifier.weight(1f)
            ) {
                Row(
                    Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.size(8.dp).background(dotColor, CircleShape))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        statusText,
                        style = typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (model.hardwareConnected && model.latency != null) {
                        Text(
                            "${model.latency}ms",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            FilledTonalButton(
                onClick = onExitFieldMode,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                shape = CircleShape
            ) {
                Text("Full UI", style = typography.labelMedium, fontWeight = FontWeight.SemiBold)
            }
            IconButton(onClick = onOpenSettings, modifier = Modifier.size(38.dp)) {
                Symbol(R.drawable.ic_settings, "Settings", modifier = Modifier.size(21.dp))
            }
        }
    }
}

@Composable
private fun FieldRunningCard(model: PocketModel, extras: PocketExtras) {
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = extras.terminalBackground,
        border = BorderStroke(1.dp, extras.terminalAccent.copy(alpha = 0.5f))
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).background(Color(0xFFFFD43B), CircleShape))
                Spacer(Modifier.width(8.dp))
                Text(
                    model.activeCommandLabel ?: model.progress ?: "Running…",
                    fontFamily = FontFamily.Monospace,
                    style = typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = extras.terminalText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }
            LinearProgressIndicator(Modifier.fillMaxWidth())
            val tail = remember(model.guidedLiveOutput) {
                AnsiParser.stripAnsi(model.guidedLiveOutput)
                    .lines()
                    .filter { it.isNotBlank() }
                    .takeLast(3)
                    .joinToString("\n")
            }
            if (tail.isNotBlank()) {
                Text(
                    tail,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    color = extras.terminalText.copy(alpha = 0.85f)
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = model::sendTerminalEnter,
                    modifier = Modifier.weight(1f).heightIn(min = 46.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = extras.terminalAccent)
                ) { Text("Send Enter", fontWeight = FontWeight.SemiBold) }
                Button(
                    onClick = model::cancel,
                    modifier = Modifier.weight(1f).heightIn(min = 46.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colorScheme.error,
                        contentColor = colorScheme.onError
                    )
                ) { Text("STOP (^C)", fontWeight = FontWeight.Bold) }
            }
        }
    }
}

@Composable
private fun FieldDetectedCard(
    tag: DetectedTag,
    dumpFile: String?,
    keyFile: String?,
    keySyncNotice: String?,
    extras: PocketExtras,
    onSave: () -> Unit,
    onSyncKeys: () -> Unit,
    onClear: () -> Unit
) {
    val context = LocalContext.current
    var copied by remember(tag.uidOrId) { mutableStateOf(false) }

    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.5.dp, colorScheme.primary.copy(alpha = 0.6f))
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(shape = CircleShape, color = colorScheme.primaryContainer) {
                    Text(
                        tag.frequency.label,
                        Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        style = typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = colorScheme.onPrimaryContainer
                    )
                }
                Spacer(Modifier.weight(1f))
                TextButton(
                    onClick = onSave,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) { Text("Save Tag", fontWeight = FontWeight.SemiBold) }
                TextButton(
                    onClick = onClear,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) { Text("Clear") }
            }

            Text(
                tag.title,
                style = typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )

            // Oversized tap-to-copy UID / Credential ID pill
            Surface(
                onClick = {
                    val cm = context.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("Tag UID", tag.uidOrId))
                    copied = true
                },
                shape = RoundedCornerShape(14.dp),
                color = colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = extras.cardBorderAlpha)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        tag.summaryBadge,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = colorScheme.primary,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        if (copied) "Copied" else "Tap to copy",
                        style = typography.labelSmall,
                        color = colorScheme.onSurfaceVariant
                    )
                }
            }

            if (tag.fields.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    tag.fields.take(5).forEach { (k, v) ->
                        Row(Modifier.fillMaxWidth()) {
                            Text(
                                k,
                                Modifier.width(88.dp),
                                style = typography.labelMedium,
                                color = colorScheme.onSurfaceVariant
                            )
                            Text(
                                v,
                                Modifier.weight(1f),
                                fontFamily = FontFamily.Monospace,
                                style = typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            if (!dumpFile.isNullOrBlank() || !keyFile.isNullOrBlank()) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    dumpFile?.takeIf { it.isNotBlank() }?.let { dump ->
                        Surface(shape = CircleShape, color = colorScheme.secondaryContainer) {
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
                        Surface(shape = CircleShape, color = colorScheme.secondaryContainer) {
                            Text(
                                "Keys: ${key.substringAfterLast('/')}",
                                Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = colorScheme.onSecondaryContainer
                            )
                        }
                    }
                    AssistChip(
                        onClick = onSyncKeys,
                        label = { Text("Sync keys → .dic", fontSize = 11.sp) }
                    )
                }
                if (!keySyncNotice.isNullOrBlank()) {
                    Text(
                        keySyncNotice,
                        style = typography.labelSmall,
                        color = colorScheme.primary
                    )
                }
            }
        }
    }
}

@Composable
private fun FieldReadyCard(
    model: PocketModel,
    extras: PocketExtras,
    connect: () -> Unit,
    requestBluetoothPermission: () -> Unit,
    onOpenPhoneNfc: () -> Unit
) {
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = extras.cardBorderAlpha))
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Symbol(R.drawable.ic_sensors, tint = colorScheme.primary)
                Spacer(Modifier.width(10.dp))
                Text(
                    if (model.connected) "Ready for Field Scan" else "Field Cockpit",
                    style = typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
            }
            Text(
                if (model.connected) {
                    "Hold any HF (flat) or LF (coil) credential on the reader and tap SCAN AUTO below. Next steps appear automatically."
                } else {
                    "Connect your Proxmark over USB OTG, Blue Shark, BLE, or Wi-Fi — or tap Phone NFC to identify HF tags directly with your phone."
                },
                style = typography.bodyMedium,
                color = colorScheme.onSurfaceVariant
            )
            if (!model.connected) {
                Spacer(Modifier.height(2.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = connect,
                        modifier = Modifier.weight(1f).heightIn(min = 46.dp)
                    ) { Text("Connect", fontWeight = FontWeight.SemiBold) }
                    OutlinedButton(
                        onClick = onOpenPhoneNfc,
                        modifier = Modifier.weight(1f).heightIn(min = 46.dp)
                    ) { Text("Phone NFC", fontWeight = FontWeight.SemiBold) }
                }
                model.lastConnection?.let { last ->
                    FilledTonalButton(
                        onClick = { model.reconnectLast(requestBluetoothPermission) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)
                    ) {
                        Text("Reconnect ${last.label}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                TextButton(
                    onClick = model::startDemo,
                    modifier = Modifier.align(Alignment.End)
                ) { Text("Try demo mode") }
            }
        }
    }
}

@Composable
private fun FieldStepCard(
    step: NextStepAction,
    prominent: Boolean,
    busy: Boolean,
    extras: PocketExtras,
    onRun: () -> Unit,
    onEdit: () -> Unit
) {
    Surface(
        onClick = { if (!busy) onRun() },
        enabled = !busy,
        shape = RoundedCornerShape(20.dp),
        color = if (prominent && !step.isDestructive) colorScheme.primaryContainer else colorScheme.surfaceContainerLowest,
        border = BorderStroke(
            width = if (prominent) 1.5.dp else 1.dp,
            color = when {
                step.isDestructive -> colorScheme.error.copy(alpha = 0.65f)
                prominent -> colorScheme.primary.copy(alpha = 0.65f)
                else -> colorScheme.outlineVariant.copy(alpha = extras.cardBorderAlpha)
            }
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = CircleShape,
                    color = when {
                        step.isDestructive -> colorScheme.errorContainer
                        prominent -> colorScheme.primary
                        else -> colorScheme.secondaryContainer
                    }
                ) {
                    Text(
                        step.stepBadge,
                        Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                        style = typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = when {
                            step.isDestructive -> colorScheme.onErrorContainer
                            prominent -> colorScheme.onPrimary
                            else -> colorScheme.onSecondaryContainer
                        }
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    step.title,
                    style = typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = if (prominent && !step.isDestructive) colorScheme.onPrimaryContainer else colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = onEdit, modifier = Modifier.size(30.dp)) {
                    Symbol(
                        R.drawable.ic_commands,
                        "Edit in terminal",
                        modifier = Modifier.size(16.dp),
                        tint = colorScheme.onSurfaceVariant
                    )
                }
            }
            Text(
                step.command,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = if (prominent && !step.isDestructive) colorScheme.onPrimaryContainer else colorScheme.primary
            )
            if (prominent) {
                Button(
                    onClick = onRun,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
                    colors = if (step.isDestructive) {
                        ButtonDefaults.buttonColors(containerColor = colorScheme.error, contentColor = colorScheme.onError)
                    } else {
                        ButtonDefaults.buttonColors()
                    }
                ) {
                    Symbol(R.drawable.ic_play_arrow, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (step.isDestructive) "Swap Card & Write" else "Run Now",
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

@Composable
private fun FieldWalletChip(
    saved: SavedTag,
    extras: PocketExtras,
    onSelect: () -> Unit
) {
    Surface(
        onClick = onSelect,
        shape = RoundedCornerShape(16.dp),
        color = colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = extras.cardBorderAlpha))
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
            Text(
                saved.label,
                style = typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                "${saved.frequency.label} · ${saved.summaryBadge}",
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                color = colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun FieldMiniConsole(
    text: String,
    extras: PocketExtras,
    onOpenFullTerminal: () -> Unit
) {
    val tail = remember(text) {
        val lines = text.trimEnd().lines()
        lines.takeLast(8).joinToString("\n")
    }
    val styled = remember(tail) { AnsiParser.parse(tail) }

    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = extras.terminalBackground,
        border = BorderStroke(1.dp, extras.terminalDivider)
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "LAST OUTPUT",
                    style = typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp,
                    color = extras.terminalAccent,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = onOpenFullTerminal,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = extras.terminalAccent)
                ) { Text("Full Terminal", fontSize = 11.sp) }
            }
            HorizontalDivider(color = extras.terminalDivider)
            SelectionContainer {
                Text(
                    text = styled,
                    modifier = Modifier.padding(top = 6.dp),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    color = extras.terminalText
                )
            }
        }
    }
}

@Composable
private fun FieldThumbDock(
    model: PocketModel,
    extras: PocketExtras,
    onOpenPhoneNfc: () -> Unit,
    onOpenVault: () -> Unit,
    onOpenTerminal: () -> Unit
) {
    Surface(
        color = colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = extras.cardBorderAlpha * 0.8f))
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Quick utility jump pills
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                AssistChip(
                    onClick = { model.runTerminalCommand("hw tune", switchToTerminal = false) },
                    enabled = !model.busy,
                    label = { Text("HW Tune", fontSize = 12.sp) }
                )
                AssistChip(
                    onClick = { model.runTerminalCommand("lf tune", switchToTerminal = false) },
                    enabled = !model.busy,
                    label = { Text("LF Live", fontSize = 12.sp) }
                )
                AssistChip(
                    onClick = { model.runTerminalCommand("hf tune", switchToTerminal = false) },
                    enabled = !model.busy,
                    label = { Text("HF Live", fontSize = 12.sp) }
                )
                AssistChip(
                    onClick = onOpenVault,
                    label = { Text("Vault", fontSize = 12.sp) }
                )
                AssistChip(
                    onClick = onOpenTerminal,
                    label = { Text("Terminal", fontSize = 12.sp) }
                )
            }

            // Primary 54 dp one-handed thumb action row
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { model.runTerminalCommand("auto", switchToTerminal = false) },
                    enabled = !model.busy,
                    modifier = Modifier.weight(1.7f).height(54.dp),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Symbol(R.drawable.ic_sensors, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("SCAN AUTO", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                }
                FilledTonalButton(
                    onClick = onOpenPhoneNfc,
                    modifier = Modifier.weight(1f).height(54.dp),
                    shape = RoundedCornerShape(16.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) {
                    Text("Phone NFC", fontWeight = FontWeight.SemiBold, fontSize = 13.sp, maxLines = 1)
                }
            }

            // Targeted 1-tap scan shortcuts
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { model.runTerminalCommand("hf search", switchToTerminal = false) },
                    enabled = !model.busy,
                    modifier = Modifier.weight(1f).height(42.dp),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 4.dp)
                ) { Text("HF Search", fontSize = 12.sp, maxLines = 1) }
                OutlinedButton(
                    onClick = { model.runTerminalCommand("lf search", switchToTerminal = false) },
                    enabled = !model.busy,
                    modifier = Modifier.weight(1f).height(42.dp),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 4.dp)
                ) { Text("LF Search", fontSize = 12.sp, maxLines = 1) }
                OutlinedButton(
                    onClick = { model.runTerminalCommand("lf t55xx detect", switchToTerminal = false) },
                    enabled = !model.busy,
                    modifier = Modifier.weight(1f).height(42.dp),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 4.dp)
                ) { Text("T5577 Blank", fontSize = 12.sp, maxLines = 1) }
            }
        }
    }
}
