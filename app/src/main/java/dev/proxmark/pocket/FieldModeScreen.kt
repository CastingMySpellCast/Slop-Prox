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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.proxmark.pocket.nfc.PhoneNfcTask
import dev.proxmark.pocket.nfc.PocketHceEngine
import dev.proxmark.pocket.terminal.AnsiParser
import dev.proxmark.pocket.tools.DetectedTag
import dev.proxmark.pocket.tools.NextStepAction
import dev.proxmark.pocket.tools.SavedTag
import dev.proxmark.pocket.tools.TagFamily

/**
 * Focused, one-handed Field Mode cockpit that adapts dynamically:
 * - **Phone-only mode** (no Proxmark): active 13.56 MHz native NFC cockpit with 1-thumb
 *   `SCAN NFC`, `DUMP MFC`, `DUMP NTAG`, `DESFire/EMV`, `HCE` controls.
 * - **Proxmark Live mode**: upgrades live with dual-band LF+HF antenna readout, `SCAN AUTO`,
 *   `HF`, `LF`, `T5577`, `Sniff`, `Scope`, and 1-tap `Next Actions`.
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
    val steps = remember(workflow, model.connected) { workflow.nextSteps(model.connected) }
    val wallet = model.visibleSavedTags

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
                onOpenPhoneNfcSuite = {
                    model.setFieldMode(false)
                    model.openPhoneNfcSuite()
                },
                onOpenVault = {
                    model.setFieldMode(false)
                    model.navigate(Page.VAULT)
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
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // 0. Live HCE indicator if active
            if (PocketHceEngine.active) {
                Surface(
                    Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = colorScheme.primaryContainer,
                    border = BorderStroke(1.dp, colorScheme.primary.copy(alpha = 0.5f))
                ) {
                    Row(
                        Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(Modifier.size(8.dp).background(extras.statusConnected, CircleShape))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "HCE Live · ${PocketHceEngine.apduHits} APDU(s) · ${PocketHceEngine.payloadLabel}",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = PocketHceEngine::stop,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                        ) { Text("Stop", fontSize = 11.sp) }
                    }
                }
            }

            // 1. Active running Proxmark job banner with Send Enter + Stop (^C)
            if (model.busy) {
                FieldRunningCard(model = model, extras = extras)
            }

            // 2. Detected Card Focus Card OR Crisp Readiness Card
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
                    requestBluetoothPermission = requestBluetoothPermission
                )
            }

            // Remembered LF credential prompt for rapid T5577 cloning (Proxmark connected)
            val rememberedLf = workflow.lastCloneableLfTag
            if (model.connected && rememberedLf != null &&
                (tag == null || (tag.family != rememberedLf.family && tag.family != TagFamily.T55XX))
            ) {
                Surface(
                    Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = colorScheme.secondaryContainer,
                    border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = extras.cardBorderAlpha))
                ) {
                    Row(
                        Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Clone ready: ${rememberedLf.title}",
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
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) { Text("Check T5577", fontSize = 12.sp) }
                    }
                }
            }

            // 3. Inline live RF instruments & smartphone brain HUD
            model.autopwnStage?.let { stage ->
                AutopwnStageCard(
                    state = stage,
                    cancelRequested = model.cancelRequested,
                    onStop = model::cancel,
                    onForceReset = model::forceDisconnect
                )
            }
            model.knownVaultCard?.let { known ->
                KnownVaultCardBanner(
                    known = known,
                    onUseExisting = { model.loadKnownVaultDump(known) },
                    onOpenVault = { model.openVaultFile(known.dumpFile) }
                )
            }
            model.lastDumpIntel?.let { intel ->
                DumpIntelCard(
                    intel = intel,
                    autoHarvestedKeys = model.lastAutoHarvestCount
                )
            }
            model.liveTune?.let { tuneState ->
                LiveTuneCard(
                    state = tuneState,
                    onResetPeak = model::resetLiveTunePeak,
                    onDismiss = model::dismissLiveTune,
                    hapticRadarEnabled = model.hapticRadarEnabled,
                    onToggleHapticRadar = model::toggleHapticRadar
                )
            }
            if (model.showWaveformPlot && model.waveformSamples.isNotEmpty()) {
                WaveformPlotCard(
                    samples = model.waveformSamples,
                    demodBits = model.waveformDemodBits,
                    onRefresh = { model.refreshWaveform(autoShow = true) },
                    onSaveWave = { model.saveWaveformToVault() },
                    onDismiss = { model.showWaveformPlot = false },
                    plot = model.controller.plotGraph,
                    onOpenPlot = { model.controller.plot.open() }
                )
            }
            if (model.showTraceTimeline && model.traceFrames.isNotEmpty()) {
                TraceTimelineCard(
                    frames = model.traceFrames,
                    onDismiss = { model.showTraceTimeline = false }
                )
            }

            // 4. Smart Next-Step Actions (adapts live between Phone NFC and Proxmark)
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
                            if (step.isDestructive && step.phoneNfcKind == null) pendingStep = step
                            else model.executeGuidedStep(step, switchToTerminal = false)
                        },
                        onEdit = {
                            model.terminalInput = step.command
                            model.setFieldMode(false)
                            model.navigate(Page.COMMANDS)
                        }
                    )
                }
            }

            // 5. Quick Tag Wallet Strip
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

            // 6. Compact Mini Live Output Strip (uses pre-parsed incremental lines)
            if (model.guidedLines.isNotEmpty()) {
                FieldMiniConsole(
                    lines = model.guidedLines,
                    extras = extras,
                    onOpenFullTerminal = {
                        model.setFieldMode(false)
                        model.navigate(Page.COMMANDS)
                    }
                )
            }

            Spacer(Modifier.height(4.dp))
        }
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
                    step.warning?.let { Text(it, style = typography.bodySmall, color = colorScheme.error) }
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
                    model.executeGuidedStep(chosen, switchToTerminal = false)
                }) { Text(if (step.warning != null) "Run" else "Run Write", color = colorScheme.error) }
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
    val tel = model.telemetry
    Surface(color = colorScheme.surfaceContainerLow, tonalElevation = 0.dp) {
        Row(
            Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val dotColor = when {
                model.connected -> extras.statusConnected
                model.connecting -> colorScheme.primary
                else -> colorScheme.primary
            }
            val statusText = when {
                model.connected -> "PM3 · ${model.linkLabel}" + (model.latency?.let { " · ${it}ms" } ?: "")
                model.connecting -> "Connecting…"
                else -> "Phone NFC · Connect PM3"
            }
            Surface(
                onClick = { if (model.connected) model.disconnect() else connect() },
                shape = CircleShape,
                color = colorScheme.surfaceContainerLowest,
                border = BorderStroke(
                    width = if (model.connected) 1.5.dp else 1.dp,
                    color = if (model.connected) extras.statusConnected.copy(alpha = 0.65f)
                    else colorScheme.outlineVariant.copy(alpha = extras.cardBorderAlpha)
                ),
                modifier = Modifier.weight(1f)
            ) {
                Row(
                    Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.size(8.dp).background(dotColor, CircleShape))
                    Spacer(Modifier.width(7.dp))
                    CappedTextScale(1.3f) {
                    Text(
                        statusText,
                        style = typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    }
                    if (model.connected && (tel.lf125Mv != null || tel.hfMv != null)) {
                        val vText = listOfNotNull(
                            tel.lf125Mv?.let { "LF%.0fV".format(it / 1000.0) },
                            tel.hfMv?.let { "HF%.0fV".format(it / 1000.0) }
                        ).joinToString(" ")
                        Text(
                            vText,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            color = extras.statusConnected
                        )
                    }
                }
            }
            FilledTonalButton(
                onClick = onExitFieldMode,
                contentPadding = PaddingValues(horizontal = 11.dp, vertical = 4.dp),
                shape = CircleShape
            ) {
                Text("Full UI", style = typography.labelMedium, fontWeight = FontWeight.SemiBold)
            }
            IconButton(onClick = onOpenSettings) {
                Symbol(R.drawable.ic_settings, "Settings", modifier = Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun FieldRunningCard(model: PocketModel, extras: PocketExtras) {
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = extras.terminalBackground,
        border = BorderStroke(1.dp, extras.terminalAccent.copy(alpha = 0.5f))
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
            val tailLines = remember(model.guidedLines) {
                model.guidedLines.filter { it.styled.text.isNotBlank() }.takeLast(3)
            }
            if (tailLines.isNotEmpty()) {
                Column {
                    tailLines.forEach { line ->
                        Text(
                            line.styled,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            color = extras.terminalText.copy(alpha = 0.85f)
                        )
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = model::sendTerminalEnter,
                    modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = extras.terminalAccent)
                ) { Text("Send Enter", fontWeight = FontWeight.SemiBold) }
                Button(
                    onClick = { if (model.cancelRequested) model.forceDisconnect() else model.cancel() },
                    modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colorScheme.error,
                        contentColor = colorScheme.onError
                    )
                ) {
                    Text(
                        if (model.cancelRequested) "FORCE RESET" else "STOP (^C)",
                        fontWeight = FontWeight.Bold
                    )
                }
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
        shape = RoundedCornerShape(20.dp),
        color = colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.5.dp, colorScheme.primary.copy(alpha = 0.6f))
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(shape = CircleShape, color = colorScheme.primaryContainer) {
                    Text(
                        tag.frequency.label,
                        Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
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
                style = typography.titleLarge,
                fontWeight = FontWeight.Bold
            )

            Surface(
                onClick = {
                    val cm = context.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("Tag UID", tag.uidOrId))
                    copied = true
                },
                shape = RoundedCornerShape(12.dp),
                color = colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = extras.cardBorderAlpha)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        tag.summaryBadge,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 14.sp,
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
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    tag.fields.take(5).forEach { (k, v) ->
                        Row(Modifier.fillMaxWidth()) {
                            Text(
                                k,
                                Modifier.width(84.dp),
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
                                Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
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
                                Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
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
                    Text(keySyncNotice, style = typography.labelSmall, color = colorScheme.primary)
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
    requestBluetoothPermission: () -> Unit
) {
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = extras.cardBorderAlpha))
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Symbol(R.drawable.ic_sensors, tint = colorScheme.primary, modifier = Modifier.size(21.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    if (model.connected) "Proxmark Field Ready" else "Phone NFC Field Ready",
                    style = typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            }
            Text(
                if (model.connected) {
                    "Dual-band HF (13.56 MHz) + LF (125/134 kHz) active. Hold any badge on the reader and tap SCAN AUTO below."
                } else {
                    "Use the dock below to scan, dump MIFARE/NTAG, or probe DESFire/EMV directly with your phone — or connect a Proxmark for LF 125 kHz, hardnested, and sniffing."
                },
                style = typography.bodySmall,
                color = colorScheme.onSurfaceVariant
            )
            if (!model.connected) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilledTonalButton(
                        onClick = connect,
                        modifier = Modifier.weight(1f).heightIn(min = 42.dp)
                    ) { Text("Connect Proxmark", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
                    model.lastConnection?.let { last ->
                        OutlinedButton(
                            onClick = { model.reconnectLast(requestBluetoothPermission) },
                            modifier = Modifier.weight(1f).heightIn(min = 42.dp)
                        ) {
                            Text("Reconnect ${last.label}", fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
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
        shape = RoundedCornerShape(18.dp),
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
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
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
                        Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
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
                if (step.phoneNfcKind == null) {
                    IconButton(onClick = onEdit) {
                        Symbol(
                            R.drawable.ic_commands,
                            "Edit in terminal",
                            modifier = Modifier.size(16.dp),
                            tint = colorScheme.onSurfaceVariant
                        )
                    }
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
                    modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                    shape = RoundedCornerShape(13.dp),
                    colors = if (step.isDestructive) {
                        ButtonDefaults.buttonColors(containerColor = colorScheme.error, contentColor = colorScheme.onError)
                    } else {
                        ButtonDefaults.buttonColors()
                    }
                ) {
                    Symbol(R.drawable.ic_play_arrow, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        when {
                            step.phoneNfcKind != null && step.isDestructive -> "Tap Card to Write"
                            step.phoneNfcKind != null -> "Run with Phone NFC"
                            step.id == "t55_chk_pwd" -> "Check Passwords"
                            step.isDestructive -> "Swap Card & Write"
                            else -> "Run Now"
                        },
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
        shape = RoundedCornerShape(14.dp),
        color = colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = extras.cardBorderAlpha))
    ) {
        Column(Modifier.padding(horizontal = 11.dp, vertical = 8.dp)) {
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
    lines: List<dev.proxmark.pocket.terminal.TerminalLine>,
    extras: PocketExtras,
    onOpenFullTerminal: () -> Unit
) {
    val tailLines = remember(lines) { lines.takeLast(7) }

    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = extras.terminalBackground,
        border = BorderStroke(1.dp, extras.terminalDivider)
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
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
                Column(Modifier.padding(top = 6.dp)) {
                    tailLines.forEach { line ->
                        Text(
                            text = line.styled,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            color = extras.terminalText
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FieldThumbDock(
    model: PocketModel,
    extras: PocketExtras,
    onOpenPhoneNfcSuite: () -> Unit,
    onOpenVault: () -> Unit,
    onOpenTerminal: () -> Unit
) {
    // the dock has a fixed place at the bottom, so its labels stop growing before they break apart
    CappedTextScale(1.3f) {
    Surface(
        color = colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = extras.cardBorderAlpha * 0.8f))
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            if (model.connected) {
                // Proxmark Live Dual-Band Dock
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    AssistChip(onClick = { model.runTerminalCommand("hw tune", switchToTerminal = false) }, enabled = !model.busy, label = { Text("HW Tune", fontSize = 11.sp) })
                    AssistChip(onClick = { model.runTerminalCommand("lf tune", switchToTerminal = false) }, enabled = !model.busy, label = { Text("LF Live", fontSize = 11.sp) })
                    AssistChip(onClick = { model.runTerminalCommand("hf 14a sniff", switchToTerminal = false) }, enabled = !model.busy, label = { Text("Sniff 14A", fontSize = 11.sp) })
                    AssistChip(onClick = { model.runTerminalCommand("lf read", switchToTerminal = false) }, enabled = !model.busy, label = { Text("Scope", fontSize = 11.sp) })
                    AssistChip(onClick = onOpenVault, label = { Text(Page.VAULT.title, fontSize = 11.sp) })
                    AssistChip(onClick = onOpenTerminal, label = { Text("CLI", fontSize = 11.sp) })
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { model.runTerminalCommand("auto", switchToTerminal = false) },
                        enabled = !model.busy,
                        modifier = Modifier.weight(1.7f).heightIn(min = 52.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Symbol(R.drawable.ic_sensors, modifier = Modifier.size(19.dp))
                        Spacer(Modifier.width(7.dp))
                        Text("SCAN AUTO", fontWeight = FontWeight.Bold, fontSize = 15.sp, textAlign = TextAlign.Center)
                    }
                    FilledTonalButton(
                        onClick = { model.activePhoneNfcTask = PhoneNfcTask.Identify },
                        modifier = Modifier.weight(1f).heightIn(min = 52.dp),
                        shape = RoundedCornerShape(14.dp),
                        contentPadding = PaddingValues(horizontal = 6.dp)
                    ) { Text("Phone NFC", fontWeight = FontWeight.SemiBold, fontSize = 12.sp, textAlign = TextAlign.Center) }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        onClick = { model.runTerminalCommand("hf search", switchToTerminal = false) },
                        enabled = !model.busy,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        shape = RoundedCornerShape(11.dp),
                        contentPadding = PaddingValues(horizontal = 4.dp)
                    ) { Text("HF Search", fontSize = 12.sp, textAlign = TextAlign.Center) }
                    OutlinedButton(
                        onClick = { model.runTerminalCommand("lf search", switchToTerminal = false) },
                        enabled = !model.busy,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        shape = RoundedCornerShape(11.dp),
                        contentPadding = PaddingValues(horizontal = 4.dp)
                    ) { Text("LF Search", fontSize = 12.sp, textAlign = TextAlign.Center) }
                    OutlinedButton(
                        onClick = { model.runTerminalCommand("lf t55xx detect", switchToTerminal = false) },
                        enabled = !model.busy,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        shape = RoundedCornerShape(11.dp),
                        contentPadding = PaddingValues(horizontal = 4.dp)
                    ) { Text("T5577", fontSize = 12.sp, textAlign = TextAlign.Center) }
                }
            } else {
                // Standalone Phone NFC Thumb Dock (100% functional with zero Proxmark)
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    AssistChip(onClick = { model.activePhoneNfcTask = PhoneNfcTask.ProbeDesfireEmv }, label = { Text("DESFire/EMV", fontSize = 11.sp) })
                    AssistChip(onClick = { model.activePhoneNfcTask = PhoneNfcTask.DumpIso15693 }, label = { Text("ISO 15693", fontSize = 11.sp) })
                    AssistChip(onClick = onOpenPhoneNfcSuite, label = { Text("Write / HCE", fontSize = 11.sp) })
                    AssistChip(onClick = onOpenVault, label = { Text(Page.VAULT.title, fontSize = 11.sp) })
                    AssistChip(onClick = onOpenTerminal, label = { Text("CLI", fontSize = 11.sp) })
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { model.activePhoneNfcTask = PhoneNfcTask.Identify },
                        modifier = Modifier.weight(1.6f).heightIn(min = 52.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Symbol(R.drawable.ic_sensors, modifier = Modifier.size(19.dp))
                        Spacer(Modifier.width(7.dp))
                        Text("SCAN NFC", fontWeight = FontWeight.Bold, fontSize = 15.sp, textAlign = TextAlign.Center)
                    }
                    FilledTonalButton(
                        onClick = { model.activePhoneNfcTask = PhoneNfcTask.DumpMifareClassic(null) },
                        modifier = Modifier.weight(1f).heightIn(min = 52.dp),
                        shape = RoundedCornerShape(14.dp),
                        contentPadding = PaddingValues(horizontal = 6.dp)
                    ) { Text("Dump MFC", fontWeight = FontWeight.SemiBold, fontSize = 12.sp, textAlign = TextAlign.Center) }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        onClick = { model.activePhoneNfcTask = PhoneNfcTask.DumpNtagUltralight(null) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        shape = RoundedCornerShape(11.dp),
                        contentPadding = PaddingValues(horizontal = 4.dp)
                    ) { Text("Dump NTAG", fontSize = 12.sp, textAlign = TextAlign.Center) }
                    OutlinedButton(
                        onClick = onOpenPhoneNfcSuite,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        shape = RoundedCornerShape(11.dp),
                        contentPadding = PaddingValues(horizontal = 4.dp)
                    ) { Text("Write / Clone", fontSize = 12.sp, textAlign = TextAlign.Center) }
                    OutlinedButton(
                        onClick = onOpenPhoneNfcSuite,
                        modifier = Modifier.weight(0.9f).heightIn(min = 48.dp),
                        shape = RoundedCornerShape(11.dp),
                        contentPadding = PaddingValues(horizontal = 4.dp)
                    ) { Text("HCE / APDU", fontSize = 11.sp, textAlign = TextAlign.Center) }
                }
            }
        }
    }
    }
}
