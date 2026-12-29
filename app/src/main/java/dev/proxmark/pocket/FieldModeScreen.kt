package dev.proxmark.pocket

import android.content.pm.PackageManager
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.proxmark.pocket.nfc.PhoneNfcTask
import dev.proxmark.pocket.nfc.PocketHceEngine
import dev.proxmark.pocket.terminal.AnsiParser
import dev.proxmark.pocket.tools.TagFrequency
import dev.proxmark.pocket.tools.DetectedTag
import dev.proxmark.pocket.tools.NextStepAction
import dev.proxmark.pocket.tools.SavedTag
import dev.proxmark.pocket.tools.TagFamily
import dev.proxmark.pocket.tools.TagParser
import java.util.Locale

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
    val context = LocalContext.current
    val hasNfc = remember(context) { context.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC) }
    val steps = remember(workflow, model.connected, hasNfc) { workflow.nextSteps(model.connected, hasNfc) }
    val wallet = model.visibleSavedTags

    var savingTag by rememberSaveable { mutableStateOf(false) }
    var pendingStep by rememberPendingStep(steps)
    var traceNotice by remember(model.waveformSamples) { mutableStateOf<String?>(null) }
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

            WorkflowNotices(workflow)

            // 2. Detected Card Focus Card OR Crisp Readiness Card
            if (tag != null) {
                FieldDetectedCard(
                    tag = tag,
                    dumpFile = workflow.lastDumpFile,
                    keyFile = workflow.lastKeyFile,
                    keySyncNotice = keySyncNotice,
                    extras = extras,
                    onSave = { savingTag = true },
                    onSyncKeys = { keySyncNotice = model.syncWorkflowKeysNotice() },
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
                            if (rememberedLf.cloneTarget != "T5577") {
                                Text(
                                    otherBlankNeeded(rememberedLf),
                                    style = typography.bodySmall,
                                    color = colorScheme.onSecondaryContainer
                                )
                            }
                        }
                        if (rememberedLf.cloneTarget == "T5577") {
                            FilledTonalButton(
                                onClick = { model.runTerminalCommand("lf t55xx detect", switchToTerminal = false) },
                                enabled = !model.busy,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) { Text("Check T5577", fontSize = 12.sp) }
                        }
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
                    onOpenVault = { model.openVaultFile(known.dumpFile) },
                    replaces = workflow.lastHfDump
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
                    onSaveWave = { traceNotice = savedTraceNotice(model.saveWaveformToVault(), model.demo) },
                    onDismiss = { model.showWaveformPlot = false },
                    plot = model.controller.plotGraph,
                    onOpenPlot = { model.controller.plot.open() },
                    onRead = { model.runTerminalCommand("lf read") }
                )
                traceNotice?.let { Text(it, style = typography.bodySmall, color = colorScheme.primary) }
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
                        // being first does not make a write the thing to do
                        prominent = step.isPrimary || (idx == 0 && !step.isDestructive),
                        busy = model.busy,
                        needsReader = step.needsReader && !model.connected,
                        extras = extras,
                        onRun = {
                            // a phone write is confirmed by the Phone NFC sheet before it arms the reader
                            if (step.asksFirst) pendingStep = step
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
        val earlier = model.savedEntry(tag.family, tag.uidOrId)
        SaveTagDialog(
            defaultLabel = earlier?.label ?: "${tag.title} (${tag.uidOrId})",
            defaultNotes = earlier?.notes.orEmpty(),
            // a fob is copied from its ID alone
            idOnly = tag.frequency != TagFrequency.HF_13_56 && tag.cloneCommand != null,
            hasFiles = workflow.lastDumpFile != null || workflow.lastKeyFile != null,
            onDismiss = { savingTag = false },
            onSave = { label, notes ->
                model.saveCurrentTagToWallet(label, notes)
                savingTag = false
            }
        )
    }

    pendingStep?.let { step ->
        ConfirmWriteDialog(
            PendingWrite(step.title, step.command, step.placementPrompt, switchToTerminal = false, guidedStep = step),
            model
        ) { pendingStep = null }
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
    var disconnecting by remember { mutableStateOf(false) }
    if (disconnecting) ConfirmDisconnect(model) { disconnecting = false }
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
                model.listening != null -> "Waiting for a reader · Stop"
                model.connecting -> "Connecting…"
                else -> "Phone NFC · Connect PM3"
            }
            Surface(
                onClick = {
                    when {
                        model.connected -> disconnecting = true
                        model.listening != null -> model.cancelListen()
                        else -> connect()
                    }
                },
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
                            tel.lf125Mv?.let { "LF%.0fV".format(Locale.US, it / 1000.0) },
                            tel.hfMv?.let { "HF%.0fV".format(Locale.US, it / 1000.0) }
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
                // Enter ends a crack or a dump, so it is only offered to a command that waits for input
                if (model.inputPrompt != null || model.takesText) {
                    OutlinedButton(
                        onClick = model::sendTerminalEnter,
                        modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = extras.terminalAccent)
                    ) { Text("Send Enter", fontWeight = FontWeight.SemiBold) }
                }
                val armed = forceResetArmed(model.cancelRequested)
                Button(
                    onClick = { if (model.cancelRequested) model.forceDisconnect() else model.cancel() },
                    enabled = !model.cancelRequested || armed,
                    modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colorScheme.error,
                        contentColor = colorScheme.onError
                    )
                ) {
                    Text(
                        if (armed) "FORCE RESET" else if (model.cancelRequested) "Stopping…" else "STOP (^C)",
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
                if (tag.uidOrId != TagParser.T55XX_UNREAD) {
                    TextButton(
                        onClick = onSave,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) { Text("Save Tag", fontWeight = FontWeight.SemiBold) }
                }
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
                enabled = tag.uidOrId != TagParser.T55XX_UNREAD,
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
                    if (tag.uidOrId != TagParser.T55XX_UNREAD) Text(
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
                        label = { Text("Save keys to my list", fontSize = 11.sp) }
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
                    "Ready for HF (13.56 MHz) and LF (125/134 kHz) cards. Hold one on the reader and tap SCAN AUTO below."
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
    needsReader: Boolean,
    extras: PocketExtras,
    onRun: () -> Unit,
    onEdit: () -> Unit
) {
    val enabled = !busy && !needsReader
    Surface(
        onClick = { if (enabled) onRun() },
        enabled = enabled,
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
            val textColor = if (prominent && !step.isDestructive) colorScheme.onPrimaryContainer else colorScheme.onSurfaceVariant
            Text(step.subtitle, style = typography.bodySmall, color = textColor)
            step.placementPrompt?.takeIf { it.isNotBlank() }?.let {
                Text("Placement: ${it.replace('\n', ' ')}", style = typography.labelSmall, color = textColor)
            }
            Text(
                step.command,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = if (prominent && !step.isDestructive) colorScheme.onPrimaryContainer else colorScheme.primary
            )
            if (needsReader) {
                Text("Needs a Proxmark reader.", style = typography.labelMedium, color = colorScheme.error)
            } else if (prominent) {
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
                            step.isDestructive -> step.writeLabel
                            step.phoneNfcKind != null -> "Run with Phone NFC"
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

/** One action of the dock. The row it is in decides how it is drawn. */
private class DockAction(
    val label: String,
    val enabled: Boolean = true,
    /** Its share of the width, where the rows fill the screen. */
    val weight: Float = 1f,
    val textSize: TextUnit = 12.sp,
    val onClick: () -> Unit
)

@Composable
private fun FieldThumbDock(
    model: PocketModel,
    extras: PocketExtras,
    onOpenPhoneNfcSuite: () -> Unit,
    onOpenVault: () -> Unit,
    onOpenTerminal: () -> Unit
) {
    val idle = !model.busy
    fun command(line: String) = { model.runTerminalCommand(line, switchToTerminal = false) }
    fun phoneNfc(task: PhoneNfcTask) = { model.activePhoneNfcTask = task }
    val pages = listOf(DockAction(Page.VAULT.title, onClick = onOpenVault), DockAction("CLI", onClick = onOpenTerminal))
    val chips: List<DockAction>
    val scan: DockAction
    val beside: DockAction
    val more: List<DockAction>
    if (model.connected) {
        // Proxmark Live Dual-Band Dock
        chips = listOf(
            DockAction("HW Tune", idle, onClick = command("hw tune")),
            DockAction("LF Live", idle, onClick = command("lf tune")),
            DockAction("Sniff 14A", idle, onClick = command("hf 14a sniff -i")),
            DockAction("Scope", idle, onClick = command("lf read"))
        ) + pages
        scan = DockAction("SCAN AUTO", idle, 1.7f, onClick = command("auto"))
        beside = DockAction("Phone NFC", onClick = phoneNfc(PhoneNfcTask.Identify))
        more = listOf(
            DockAction("HF Search", idle, onClick = command("hf search")),
            DockAction("LF Search", idle, onClick = command("lf search")),
            DockAction("T5577", idle, onClick = command("lf t55xx detect"))
        )
    } else {
        // Standalone Phone NFC Thumb Dock (100% functional with zero Proxmark)
        chips = listOf(
            DockAction("DESFire/EMV", onClick = phoneNfc(PhoneNfcTask.ProbeDesfireEmv)),
            DockAction("ISO 15693", onClick = phoneNfc(PhoneNfcTask.DumpIso15693))
        ) + pages
        scan = DockAction("SCAN NFC", weight = 1.6f, onClick = phoneNfc(PhoneNfcTask.Identify))
        beside = DockAction("Dump MFC", onClick = phoneNfc(PhoneNfcTask.DumpMifareClassic(null)))
        more = listOf(
            DockAction("Dump NTAG", onClick = phoneNfc(PhoneNfcTask.DumpNtagUltralight(null))),
            DockAction("Write & more", onClick = onOpenPhoneNfcSuite)
        )
    }
    // a phone on its side has no height for three rows
    val short = LocalConfiguration.current.screenHeightDp < 480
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
            if (short) {
                // everything in one row, the scan first
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    DockScan(scan, Modifier)
                    DockSecond(beside, Modifier)
                    more.forEach { DockMore(it, Modifier) }
                    chips.forEach { DockChip(it) }
                }
            } else {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) { chips.forEach { DockChip(it) } }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DockScan(scan, Modifier.weight(scan.weight))
                    DockSecond(beside, Modifier.weight(beside.weight))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    more.forEach { DockMore(it, Modifier.weight(it.weight)) }
                }
            }
        }
    }
    }
}

@Composable
private fun DockChip(action: DockAction) {
    AssistChip(onClick = action.onClick, enabled = action.enabled, label = { Text(action.label, fontSize = 11.sp) })
}

@Composable
private fun DockScan(action: DockAction, modifier: Modifier) {
    Button(
        onClick = action.onClick,
        enabled = action.enabled,
        modifier = modifier.heightIn(min = 52.dp),
        shape = RoundedCornerShape(14.dp)
    ) {
        Symbol(R.drawable.ic_sensors, modifier = Modifier.size(19.dp))
        Spacer(Modifier.width(7.dp))
        Text(action.label, fontWeight = FontWeight.Bold, fontSize = 15.sp, textAlign = TextAlign.Center)
    }
}

@Composable
private fun DockSecond(action: DockAction, modifier: Modifier) {
    FilledTonalButton(
        onClick = action.onClick,
        enabled = action.enabled,
        modifier = modifier.heightIn(min = 52.dp),
        shape = RoundedCornerShape(14.dp),
        contentPadding = PaddingValues(horizontal = 6.dp)
    ) { Text(action.label, fontWeight = FontWeight.SemiBold, fontSize = action.textSize, textAlign = TextAlign.Center) }
}

@Composable
private fun DockMore(action: DockAction, modifier: Modifier) {
    OutlinedButton(
        onClick = action.onClick,
        enabled = action.enabled,
        modifier = modifier.heightIn(min = 48.dp),
        shape = RoundedCornerShape(11.dp),
        contentPadding = PaddingValues(horizontal = 4.dp)
    ) { Text(action.label, fontSize = action.textSize, textAlign = TextAlign.Center) }
}
