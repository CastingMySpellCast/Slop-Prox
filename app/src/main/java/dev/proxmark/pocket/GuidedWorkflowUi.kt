package dev.proxmark.pocket

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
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
import dev.proxmark.pocket.tools.TagParser
import dev.proxmark.pocket.ui.Confirm
import dev.proxmark.pocket.screens.cramped

@Composable
internal fun GuidedWorkflowSection(
    model: PocketModel,
    connect: () -> Unit,
    onRunStep: (NextStepAction) -> Unit,
    onEditStep: (String) -> Unit,
    /** False where the page already offers to connect. */
    showConnectHint: Boolean = true
) {
    val workflow = model.workflow
    val tag = workflow.detectedTag
    val steps = remember(workflow, model.connected) { workflow.nextSteps(model.connected) }
    var savingTag by rememberSaveable { mutableStateOf(false) }
    var traceNotice by remember(model.waveformSamples) { mutableStateOf<String?>(null) }
    var keySyncNotice by remember(workflow.lastDumpFile, workflow.lastKeyFile) { mutableStateOf<String?>(null) }

    if (!model.connected && showConnectHint) {
        Surface(
            Modifier
                .fillMaxWidth()
                .padding(bottom = 10.dp),
            shape = RoundedCornerShape(16.dp),
            color = colorScheme.secondaryContainer
        ) {
            Row(
                Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Connect a Proxmark for LF cards and key recovery, or use Phone NFC below.",
                    Modifier.weight(1f),
                    style = typography.bodySmall,
                    color = colorScheme.onSecondaryContainer
                )
                Spacer(Modifier.width(8.dp))
                FilledTonalButton(
                    onClick = connect,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) { Text("Connect", fontSize = 12.sp) }
            }
        }
    }

    // Step 1: Compact Scan Hero Card
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = colorScheme.primaryContainer
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Symbol(R.drawable.ic_sensors, tint = colorScheme.primary, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        "Scan & Identify Tag",
                        style = typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = colorScheme.onPrimaryContainer
                    )
                    Text(
                        if (model.connected) "Hold card on HF (flat) or LF (coil) antenna — next steps adapt automatically."
                        else "Tap Phone NFC to read/dump HF cards directly, or connect a Proxmark for HF+LF.",
                        style = typography.bodySmall,
                        color = colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Button(
                onClick = {
                    if (model.connected) model.runTerminalCommand("auto", switchToTerminal = false)
                    else model.activePhoneNfcTask = dev.proxmark.pocket.nfc.PhoneNfcTask.Identify
                },
                enabled = !model.busy,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 46.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Symbol(R.drawable.ic_sensors, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    when {
                        !model.connected -> "Scan with Phone NFC"
                        tag == null -> "Scan Tag (Auto)"
                        else -> "Scan Another Tag"
                    },
                    fontWeight = FontWeight.SemiBold
                )
            }
            Spacer(Modifier.height(6.dp))
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                maxItemsInEachRow = if (cramped()) 2 else 4
            ) {
                FilledTonalButton(
                    onClick = { model.runTerminalCommand("hf search", switchToTerminal = false) },
                    enabled = !model.busy && model.connected,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
                ) { Text("HF", maxLines = 1, fontSize = 12.sp) }
                FilledTonalButton(
                    onClick = { model.runTerminalCommand("lf search", switchToTerminal = false) },
                    enabled = !model.busy && model.connected,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
                ) { Text("LF", maxLines = 1, fontSize = 12.sp) }
                FilledTonalButton(
                    onClick = { model.runTerminalCommand("lf t55xx detect", switchToTerminal = false) },
                    enabled = !model.busy && model.connected,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
                ) { Text("T5577", maxLines = 1, fontSize = 12.sp) }
                OutlinedButton(
                    onClick = { model.openPhoneNfcSuite() },
                    modifier = Modifier.weight(1.25f),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
                ) { Text("NFC Suite", maxLines = 1, fontSize = 11.sp) }
            }
        }
    }

    val localCtx = LocalContext.current
    // Live multi-core ARM NEON stage HUD during autopwn / hardnested / loclass
    model.autopwnStage?.let { stage ->
        Spacer(Modifier.height(10.dp))
        AutopwnStageCard(
            state = stage,
            cancelRequested = model.cancelRequested,
            onStop = model::cancel,
            onForceReset = model::forceDisconnect
        )
    }

    // Live RF Tune Gauge / LF Oscilloscope / Trace Timeline if active
    model.liveTune?.let { tuneState ->
        Spacer(Modifier.height(10.dp))
        LiveTuneCard(
            state = tuneState,
            onResetPeak = model::resetLiveTunePeak,
            onDismiss = model::dismissLiveTune,
            hapticRadarEnabled = model.hapticRadarEnabled,
            onToggleHapticRadar = model::toggleHapticRadar
        )
    }
    if (model.showWaveformPlot && model.waveformSamples.isNotEmpty()) {
        Spacer(Modifier.height(10.dp))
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
        Spacer(Modifier.height(10.dp))
        TraceTimelineCard(
            frames = model.traceFrames,
            onDismiss = { model.showTraceTimeline = false }
        )
    }

    WorkflowNotices(workflow)

    // Detected Card Banner
    if (tag != null) {
        Spacer(Modifier.height(10.dp))
        DetectedTagBanner(
            tag = tag,
            dumpFile = workflow.lastDumpFile,
            keyFile = workflow.lastKeyFile,
            keySyncNotice = keySyncNotice,
            onSyncKeys = { keySyncNotice = model.syncWorkflowKeysNotice() },
            onSave = { savingTag = true },
            onClear = model::clearWorkflowTag
        )
    }

    // Known Vault UID shortcut (skip re-cracking cards already dumped in ~/.proxmark3/)
    model.knownVaultCard?.let { known ->
        Spacer(Modifier.height(8.dp))
        KnownVaultCardBanner(
            known = known,
            onUseExisting = { model.loadKnownVaultDump(known) },
            onOpenVault = { model.openVaultFile(known.dumpFile) }
        )
    }

    // Instant <5ms Post-Dump Intelligence Card
    model.lastDumpIntel?.let { intel ->
        Spacer(Modifier.height(8.dp))
        DumpIntelCard(
            intel = intel,
            autoHarvestedKeys = model.lastAutoHarvestCount,
            onOpenEditor = workflow.lastDumpFile?.let { name ->
                {
                    val base = dev.proxmark.pocket.nativebridge.Pm3Resources.pm3Dir(localCtx)
                    val f = if (java.io.File(name).isAbsolute) java.io.File(name) else java.io.File(base, name)
                    model.openVaultFile(f)
                }
            }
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
                "Remembered LF credential: ${rememberedLf.title} (${rememberedLf.summaryBadge}). " +
                    if (rememberedLf.cloneTarget == "T5577") "Swap to a blank T5577 and tap T5577 for 1-tap cloning."
                    else otherBlankNeeded(rememberedLf),
                Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                style = typography.bodySmall,
                color = colorScheme.onSecondaryContainer
            )
        }
    }

    // Remembered HF dump pill for 2-card HF cloning across Gen1A / Gen2 / NTAG blanks
    val rememberedHf = workflow.lastHfDump
    if (rememberedHf != null &&
        (tag == null || (!tag.uidOrId.equals(rememberedHf.uidOrId, ignoreCase = true) && tag.family != rememberedHf.family))
    ) {
        Spacer(Modifier.height(8.dp))
        Surface(
            Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = colorScheme.secondaryContainer.copy(alpha = 0.7f)
        ) {
            Text(
                "Ready HF dump: ${rememberedHf.title} (${rememberedHf.dumpFile.substringAfterLast('/')}). Swap to a blank card and tap HF to clone in 1 tap.",
                Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                style = typography.bodySmall,
                color = colorScheme.onSecondaryContainer
            )
        }
    }

    // Progress, Stop and output of a step: next to the steps, and brought into view when a command starts
    if (model.guidedLines.isNotEmpty() || model.busy) {
        val console = remember { BringIntoViewRequester() }
        LaunchedEffect(model.busy) {
            if (model.busy) console.bringIntoView()
        }
        Spacer(Modifier.height(14.dp))
        Box(Modifier.bringIntoViewRequester(console)) { GuidedLiveConsole(model = model) }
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
                    needsReader = step.needsReader && !model.connected,
                    onRun = { onRunStep(step) },
                    onEdit = { onEditStep(step.command) }
                )
            }
        }
    } else if (tag == null) {
        GuidedIntroCard(model.connected)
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

    if (savingTag && tag != null) {
        SaveTagDialog(
            defaultLabel = "${tag.title} (${tag.uidOrId})",
            hasFiles = workflow.lastDumpFile != null || workflow.lastKeyFile != null,
            onDismiss = { savingTag = false },
            onSave = { label, notes ->
                model.saveCurrentTagToWallet(label, notes)
                savingTag = false
            }
        )
    }
}

@Composable
internal fun SavedTagWalletSection(
    tags: List<SavedTag>,
    onLoad: (SavedTag) -> Unit,
    onDelete: (String) -> Unit,
    showHeading: Boolean = true
) {
    var removing by remember { mutableStateOf<SavedTag?>(null) }
    removing?.let { tag ->
        Confirm("Remove saved tag?", "${tag.label} leaves the wallet. Dump files on this phone are kept.",
            confirm = "Remove", dismiss = "Cancel", danger = true, onDismiss = { removing = null }) {
            removing = null
            onDelete(tag.id)
        }
    }
    if (showHeading) {
        Text(
            "Saved Tag Wallet (${tags.size})",
            Modifier.padding(start = 4.dp, bottom = 8.dp),
            style = typography.titleMedium,
            fontWeight = FontWeight.SemiBold
        )
    }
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
                        Text(
                            item.label,
                            style = typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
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
                    IconButton(onClick = { removing = item }) {
                        Symbol(R.drawable.ic_delete_outline, "Remove saved tag", tint = colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SaveTagDialog(
    defaultLabel: String,
    hasFiles: Boolean,
    onDismiss: () -> Unit,
    onSave: (label: String, notes: String) -> Unit
) {
    var label by rememberSaveable(defaultLabel) { mutableStateOf(defaultLabel) }
    var notes by rememberSaveable { mutableStateOf("") }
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
                if (hasFiles) "Keeps this card’s ID, its copy and emulate commands, and its dump and key files."
                else "Keeps this card’s ID and its copy and emulate commands. No dump or key file yet: read the " +
                    "card first and save again to keep its contents too.",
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
    keySyncNotice: String?,
    onSyncKeys: () -> Unit,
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
                if (tag.uidOrId != TagParser.T55XX_UNREAD) {
                    TextButton(
                        onClick = onSave,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) { Text("Save to Wallet", fontSize = 12.sp) }
                }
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
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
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
                    AssistChip(
                        onClick = onSyncKeys,
                        label = { Text("Sync keys → .dic", fontSize = 11.sp) }
                    )
                }
                if (!keySyncNotice.isNullOrBlank()) {
                    Text(
                        keySyncNotice,
                        Modifier.padding(top = 6.dp),
                        style = typography.labelSmall,
                        color = colorScheme.primary
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PhoneNfcScanSheet(
    onDismiss: () -> Unit,
    onTagScanned: (PhoneNfcScanResult) -> Unit
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val available = remember(context) { PhoneNfcScanner.isAvailable(context) }
    val enabled = remember(context) { PhoneNfcScanner.isEnabled(context) }

    DisposableEffect(activity, available, enabled) {
        val disable = if (activity != null && available && enabled) {
            PhoneNfcScanner.enableReaderMode(activity, onTagScanned)
        } else {
            {}
        }
        onDispose { disable() }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            Modifier
                .fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Symbol(R.drawable.ic_sensors, tint = colorScheme.primary)
                Spacer(Modifier.width(10.dp))
                Text("Built-in Phone NFC Quick-Scan", style = typography.headlineSmall)
            }
            when {
                !available -> {
                    Text(
                        "This device does not expose an Android NFC radio. Connect your Proxmark via Bluetooth, USB OTG, BLE, or Wi-Fi TCP to scan tags.",
                        style = typography.bodyMedium,
                        color = colorScheme.onSurfaceVariant
                    )
                }
                !enabled -> {
                    Text(
                        "NFC is currently turned off in Android Settings. Enable NFC to tap ISO 14443-A / MIFARE / NTAG / NDEF cards directly against the back of your phone.",
                        style = typography.bodyMedium,
                        color = colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = {
                            runCatching {
                                context.startActivity(Intent(Settings.ACTION_NFC_SETTINGS))
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Open NFC Settings") }
                }
                else -> {
                    Surface(
                        Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        color = colorScheme.primaryContainer
                    ) {
                        Column(
                            Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                "Ready — hold an HF / NFC card to the back of your phone",
                                style = typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = colorScheme.onPrimaryContainer
                            )
                            Text(
                                "Reads UID, ATQA, SAK, card type, and cached NDEF records without needing the Proxmark connected, then loads the card straight into Guided Flow and Tag Wallet.",
                                style = typography.bodySmall,
                                color = colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                            )
                        }
                    }
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            OutlinedButton(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth()
            ) { Text("Close") }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
private fun GuidedStepCard(
    step: NextStepAction,
    busy: Boolean,
    needsReader: Boolean,
    onRun: () -> Unit,
    onEdit: () -> Unit
) {
    val enabled = !busy && !needsReader
    val border = if (step.isPrimary) BorderStroke(1.5.dp, colorScheme.primary.copy(alpha = 0.55f)) else null
    Surface(
        onClick = { if (enabled) onRun() },
        enabled = enabled,
        shape = RoundedCornerShape(20.dp),
        color = colorScheme.surfaceContainerLowest,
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
                if (step.phoneNfcKind == null) {
                    IconButton(
                        onClick = onEdit
                    ) {
                        Symbol(R.drawable.ic_commands, "Edit in terminal", modifier = Modifier.size(18.dp), tint = colorScheme.onSurfaceVariant)
                    }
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
            if (needsReader) {
                Text("Needs a Proxmark reader.", Modifier.padding(top = 6.dp), style = typography.labelMedium,
                    color = colorScheme.error)
            } else if (step.isPrimary) {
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
                    Text(
                        when {
                            step.isDestructive -> step.writeLabel
                            step.phoneNfcKind != null -> "Run with Phone NFC"
                            else -> "Run Next Step"
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun GuidedIntroCard(connected: Boolean) {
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
            val scan = if (connected) "Scan Tag (Auto)" else "Scan with Phone NFC"
            val kinds = if (connected) "Pocket identifies HF (13.56 MHz) and LF (125/134 kHz) cards by itself."
            else "Your phone reads 13.56 MHz cards. Connect a Proxmark for 125/134 kHz cards too."
            GuidedIntroStep("1", "Scan", "Tap $scan above. $kinds")
            GuidedIntroStep("2", "Read", "Only the actions that fit your card appear next, already filled in. Run the first one.")
            GuidedIntroStep("3", "Copy and check", "Put a blank card on for the copy, then check it reads the same.")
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
    val extras = LocalPocketExtras.current
    val lines = model.guidedLines
    val scroll = rememberScrollState()
    LaunchedEffect(lines.size, lines.lastOrNull()?.raw) {
        scroll.scrollTo(scroll.maxValue)
    }

    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = extras.terminalBackground,
        contentColor = extras.terminalText,
        border = BorderStroke(1.dp, extras.terminalDivider)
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
                            if (model.busy) Color(0xFFFFD43B) else extras.statusConnected,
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
                    colors = ButtonDefaults.textButtonColors(contentColor = extras.terminalAccent),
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
                    if (model.inputPrompt != null || model.takesText) {
                        TextButton(
                            onClick = model::sendTerminalEnter,
                            colors = ButtonDefaults.textButtonColors(contentColor = extras.terminalAccent),
                            contentPadding = PaddingValues(horizontal = 8.dp)
                        ) { Text("Send Enter", fontSize = 12.sp) }
                    }
                    val armed = forceResetArmed(model.cancelRequested)
                    if (model.cancelRequested) {
                        TextButton(
                            onClick = model::forceDisconnect,
                            enabled = armed,
                            colors = ButtonDefaults.textButtonColors(contentColor = colorScheme.error),
                            contentPadding = PaddingValues(horizontal = 8.dp)
                        ) { Text(if (armed) "Force Reset" else "Stopping…", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                    } else {
                        TextButton(
                            onClick = model::cancel,
                            colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFFF8787)),
                            contentPadding = PaddingValues(horizontal = 8.dp)
                        ) { Text("Stop (^C)", fontSize = 12.sp) }
                    }
                }
            }
            HorizontalDivider(color = extras.terminalDivider)
            if (lines.isNotEmpty()) {
                val tailLines = remember(lines) { lines.takeLast(32) }
                SelectionContainer {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp)
                            .heightIn(min = 76.dp, max = 210.dp)
                            .verticalScroll(scroll)
                    ) {
                        tailLines.forEach { line ->
                            Text(
                                text = line.styled,
                                style = typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                lineHeight = 17.sp,
                                color = extras.terminalText
                            )
                        }
                    }
                }
            }
        }
    }
}

/** For a credential a T5577 cannot hold. */
internal fun otherBlankNeeded(tag: DetectedTag) =
    "Copying it needs a ${tag.cloneTarget.replace("Hitag2", "Hitag 2")} blank, not a T5577."
