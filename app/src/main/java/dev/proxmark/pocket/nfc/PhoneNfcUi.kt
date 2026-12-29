package dev.proxmark.pocket.nfc

import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.toggleable
import dev.proxmark.pocket.ui.CheckRow
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.provider.Settings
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
import dev.proxmark.pocket.LocalPocketExtras
import dev.proxmark.pocket.PocketModel
import dev.proxmark.pocket.R
import dev.proxmark.pocket.Symbol
import dev.proxmark.pocket.groupShape
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.tools.WriteSource
import dev.proxmark.pocket.tools.DumpKind
import dev.proxmark.pocket.tools.CardVault
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full standalone native Android NFC suite (`Tools → Phone NFC`), sharing the exact same
 * Vault (`~/.proxmark3/`), Dump Editor, `.dic` Key Dictionaries, and Tag Wallet as Proxmark mode.
 */
@Composable
internal fun PhoneNfcSuiteSection(
    model: PocketModel,
    onStartTask: (PhoneNfcTask) -> Unit
) {
    val context = LocalContext.current
    val extras = LocalPocketExtras.current
    val caps = remember(context) { PhoneNfcOperations.capabilities(context) }

    var showMfcDumpConfig by remember { mutableStateOf(false) }
    var showMfcWriteConfig by remember { mutableStateOf(false) }
    var showNtagDumpConfig by remember { mutableStateOf(false) }
    var showNtagWriteConfig by remember { mutableStateOf(false) }
    var showNdefWriter by remember { mutableStateOf(false) }
    var showApduRunner by remember { mutableStateOf(false) }
    var showHceConfig by remember { mutableStateOf(false) }

    // Capability status strip
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = extras.cardBorderAlpha))
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val dot = when {
                    caps.hasNfcRadio && caps.nfcEnabled -> extras.statusConnected
                    caps.hasNfcRadio -> Color(0xFFF59E0B)
                    else -> colorScheme.error
                }
                Box(Modifier.size(8.dp).background(dot, CircleShape))
                Spacer(Modifier.width(8.dp))
                Text(
                    when {
                        caps.hasNfcRadio && caps.nfcEnabled -> "Phone NFC Radio Active (13.56 MHz)"
                        caps.hasNfcRadio -> "Phone NFC Disabled in Android Settings"
                        else -> "No Built-in NFC Radio Detected"
                    },
                    style = typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                if (caps.hasNfcRadio && !caps.nfcEnabled) {
                    TextButton(
                        onClick = { runCatching { context.startActivity(Intent(Settings.ACTION_NFC_SETTINGS)) } },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) { Text("Enable", fontSize = 12.sp) }
                }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                CapabilityPill("ISO 14443-A/B", caps.hasNfcRadio)
                CapabilityPill("NTAG / Ultralight", caps.hasNfcRadio)
                CapabilityPill("MIFARE Classic", caps.hasMifareClassicSupport)
                CapabilityPill("IsoDep / EMV", caps.hasNfcRadio)
                CapabilityPill("ISO 15693", caps.hasNfcRadio)
                CapabilityPill("HCE Emulation", caps.hasHce)
            }
            Text(
                "Standalone HF suite — dumps save directly to Vault for editing, diffing, and cloning. LF 125 kHz & Crypto1 cracking require a Proxmark.",
                style = typography.bodySmall,
                color = colorScheme.onSurfaceVariant
            )
        }
    }

    // Active HCE Emulation / HF Reader Field Probe Banner
    if (PocketHceEngine.active) {
        Spacer(Modifier.height(10.dp))
        Surface(
            Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = colorScheme.primaryContainer,
            border = BorderStroke(1.5.dp, colorScheme.primary.copy(alpha = 0.6f))
        ) {
            Row(
                Modifier.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "HCE Active · HF Reader Probe Live",
                        style = typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = colorScheme.onPrimaryContainer
                    )
                    Text(
                        "${PocketHceEngine.payloadLabel}  ·  ${PocketHceEngine.apduHits} APDU(s)",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                    )
                    if (PocketHceEngine.lastApduSummary.isNotBlank()) {
                        Text(
                            PocketHceEngine.lastApduSummary,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            color = colorScheme.onPrimaryContainer.copy(alpha = 0.75f)
                        )
                    }
                }
                FilledTonalButton(
                    onClick = PocketHceEngine::stop,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) { Text("Stop", fontSize = 12.sp) }
            }
        }
    }

    Spacer(Modifier.height(12.dp))
    NfcSectionHeading("Read & Dump → Vault")
    NfcActionGroup(
        items = listOf(
            NfcToolRow(
                title = "Quick Identify Tag",
                subtitle = "UID, ATQA, SAK, NTAG GET_VERSION, NDEF, DESFire/EMV → Guided & Wallet",
                badge = "READ",
                onClick = { onStartTask(PhoneNfcTask.Identify) }
            ),
            NfcToolRow(
                title = "MIFARE Classic Dict Dump",
                subtitle = "Check keys from custom_keys.dic & bundled .dic files, dump sectors → Vault",
                badge = "MFC",
                onClick = { showMfcDumpConfig = true }
            ),
            NfcToolRow(
                title = "NTAG / Ultralight Full Dump",
                subtitle = "Auto-size via GET_VERSION + optional 4B PWD_AUTH → Vault .bin",
                badge = "NTAG",
                onClick = { showNtagDumpConfig = true }
            ),
            NfcToolRow(
                title = "DESFire & EMV Deep Probe",
                subtitle = "Read DESFire HW/SW/UID/AIDs and EMV contactless PPSE/AID/masked PAN",
                badge = "ISO-DEP",
                onClick = { onStartTask(PhoneNfcTask.ProbeDesfireEmv) }
            ),
            NfcToolRow(
                title = "ISO 15693 (NfcV) Full Dump",
                subtitle = "Read ICODE SLIX / ST25TV / Tag-it system info and memory blocks → Vault",
                badge = "15693",
                onClick = { onStartTask(PhoneNfcTask.DumpIso15693) }
            )
        )
    )

    Spacer(Modifier.height(12.dp))
    NfcSectionHeading("Write & Clone")
    NfcActionGroup(
        items = listOf(
            NfcToolRow(
                title = "Clone MIFARE → Gen2 / CUID",
                subtitle = "Write a Vault dump (.bin/.json/.nfc/.mct) + optional Block 0 UID & trailers",
                badge = "WRITE",
                isWrite = true,
                onClick = { showMfcWriteConfig = true }
            ),
            NfcToolRow(
                title = "Write NTAG / Ultralight Dump",
                subtitle = "Flash user pages from a Vault NTAG dump onto a blank or unlocked tag",
                badge = "WRITE",
                isWrite = true,
                onClick = { showNtagWriteConfig = true }
            ),
            NfcToolRow(
                title = "Write NDEF Tag (URL / Text / Wi-Fi)",
                subtitle = "Encode & write URLs, plain text, or tap-to-join Wi-Fi credentials",
                badge = "NDEF",
                isWrite = true,
                onClick = { showNdefWriter = true }
            )
        )
    )

    Spacer(Modifier.height(12.dp))
    NfcSectionHeading("Emulate & Raw APDU")
    NfcActionGroup(
        items = listOf(
            NfcToolRow(
                title = "Phone HCE Tag & HF Reader Probe",
                subtitle = "Emulate Type 4 NDEF tag from your phone & detect 13.56 MHz ISO-DEP readers",
                badge = if (PocketHceEngine.active) "LIVE" else "HCE",
                onClick = { showHceConfig = true }
            ),
            NfcToolRow(
                title = "Raw ISO-DEP APDU Console",
                subtitle = "Send custom hex C-APDUs on tap with decoded ISO 7816-4 SW1/SW2 status",
                badge = "APDU",
                onClick = { showApduRunner = true }
            )
        )
    )

    // Config Sheets
    if (showMfcDumpConfig) {
        MfcDumpConfigSheet(
            dictionaries = model.dictionaries,
            onDismiss = { showMfcDumpConfig = false },
            onStart = { dict ->
                showMfcDumpConfig = false
                onStartTask(PhoneNfcTask.DumpMifareClassic(dict))
            }
        )
    }

    if (showMfcWriteConfig) {
        MfcWriteConfigSheet(
            model = model,
            onDismiss = { showMfcWriteConfig = false },
            onStart = { task ->
                showMfcWriteConfig = false
                onStartTask(task)
            }
        )
    }

    if (showNtagDumpConfig) {
        NtagDumpConfigSheet(
            onDismiss = { showNtagDumpConfig = false },
            onStart = { pwd ->
                showNtagDumpConfig = false
                onStartTask(PhoneNfcTask.DumpNtagUltralight(pwd))
            }
        )
    }

    if (showNtagWriteConfig) {
        NtagWriteConfigSheet(
            model = model,
            onDismiss = { showNtagWriteConfig = false },
            onStart = { task ->
                showNtagWriteConfig = false
                onStartTask(task)
            }
        )
    }

    if (showNdefWriter) {
        NdefWriterConfigSheet(
            onDismiss = { showNdefWriter = false },
            onStart = { task ->
                showNdefWriter = false
                onStartTask(task)
            }
        )
    }

    if (showApduRunner) {
        ApduConsoleSheet(
            onDismiss = { showApduRunner = false },
            onStart = { lines ->
                showApduRunner = false
                onStartTask(PhoneNfcTask.TransceiveApdu(lines))
            }
        )
    }

    if (showHceConfig) {
        HceConfigSheet(
            onDismiss = { showHceConfig = false }
        )
    }
}

private data class NfcToolRow(
    val title: String,
    val subtitle: String,
    val badge: String,
    val isWrite: Boolean = false,
    val onClick: () -> Unit
)

@Composable
private fun NfcSectionHeading(title: String) {
    Text(
        title,
        Modifier.padding(start = 4.dp, bottom = 6.dp),
        style = typography.labelLarge,
        fontWeight = FontWeight.SemiBold,
        color = colorScheme.onSurfaceVariant
    )
}

@Composable
private fun CapabilityPill(label: String, supported: Boolean) {
    Surface(
        shape = CircleShape,
        color = if (supported) colorScheme.primaryContainer else colorScheme.surfaceContainer
    ) {
        Text(
            label,
            Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            style = typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = if (supported) colorScheme.onPrimaryContainer else colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun NfcActionGroup(items: List<NfcToolRow>) {
    val extras = LocalPocketExtras.current
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        items.forEachIndexed { idx, item ->
            Surface(
                onClick = item.onClick,
                shape = groupShape(idx, items.size),
                color = colorScheme.surfaceContainerLowest,
                border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = extras.cardBorderAlpha))
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(item.title, style = typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            item.subtitle,
                            Modifier.padding(top = 2.dp),
                            style = typography.bodySmall,
                            color = colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Surface(
                        shape = CircleShape,
                        color = if (item.isWrite) colorScheme.errorContainer else colorScheme.secondaryContainer
                    ) {
                        Text(
                            item.badge,
                            Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (item.isWrite) colorScheme.onErrorContainer else colorScheme.onSecondaryContainer
                        )
                    }
                }
            }
        }
    }
}

/**
 * What an open Phone NFC sheet holds. [PocketModel] keeps it, so that a rotated or recreated activity shows
 * the same attempt instead of arming the reader again for the task as it was first asked for.
 */
internal class PhoneNfcSheetState(val request: PhoneNfcTask) {
    /** [request] with the options chosen on the sheet. */
    var task by mutableStateOf(request)
    var progress by mutableStateOf<String?>(null)
    var result by mutableStateOf<PhoneNfcOpResult?>(null)
    /** Taken by the first tag of an attempt. */
    var claim by mutableStateOf(AtomicBoolean(false))
        private set

    /** Another attempt, which only the person asks for. */
    fun restart(next: PhoneNfcTask) {
        task = next
        progress = null
        result = null
        claim = AtomicBoolean(false)
    }
}

/**
 * Reusable modal bottom sheet executing any [PhoneNfcTask] using Android's `enableReaderMode`,
 * showing live sector/page progress and letting users inspect saved Vault dumps immediately.
 */
@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun PhoneNfcTaskSheet(
    sheet: PhoneNfcSheetState,
    model: PocketModel,
    onDismiss: () -> Unit,
    onOpenSavedFile: (File) -> Unit = {}
) {
    val context = LocalContext.current
    val extras = LocalPocketExtras.current
    val activity = remember(context) { context.findNfcActivity() }
    val caps = remember(context) { PhoneNfcOperations.capabilities(context) }
    val pm3Dir = remember(context) { Pm3Resources.pm3Dir(context) }

    val activeTask = sheet.task
    val progress = sheet.progress
    val result = sheet.result
    val claim = sheet.claim

    val dumpIntel by produceState<dev.proxmark.pocket.tools.DumpIntelReport?>(
        initialValue = null,
        key1 = result?.savedDumpFile
    ) {
        val f = result?.savedDumpFile
        value = if (f != null && f.isFile) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                dev.proxmark.pocket.tools.DumpIntelligence.analyzeFile(f)
            }
        } else null
    }

    DisposableEffect(activity, caps.hasNfcRadio, caps.nfcEnabled, activeTask, claim) {
        val disable = if (activity != null && caps.hasNfcRadio && caps.nfcEnabled && sheet.result == null) {
            PhoneNfcOperations.startReaderTask(
                activity = activity,
                task = activeTask,
                pm3Dir = pm3Dir,
                handled = claim,
                onProgress = { msg -> sheet.progress = msg },
                onComplete = { res ->
                    sheet.progress = null
                    sheet.result = res
                    model.ingestPhoneNfcOpResult(res)
                }
            )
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
                .fillMaxWidth()
                .padding(horizontal = 18.dp)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Symbol(R.drawable.ic_sensors, tint = colorScheme.primary)
                Spacer(Modifier.width(8.dp))
                Text(activeTask.title, style = typography.titleLarge, fontWeight = FontWeight.SemiBold)
            }

            when {
                !caps.hasNfcRadio -> {
                    Text(
                        "This device does not have an Android NFC radio. Connect a Proxmark over USB OTG, Blue Shark, BLE, or Wi-Fi TCP.",
                        style = typography.bodyMedium,
                        color = colorScheme.onSurfaceVariant
                    )
                }
                !caps.nfcEnabled -> {
                    Text(
                        "NFC is turned off in Android Settings. Enable NFC to read/write HF tags directly with your phone.",
                        style = typography.bodyMedium,
                        color = colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = { runCatching { context.startActivity(Intent(Settings.ACTION_NFC_SETTINGS)) } },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Open NFC Settings") }
                }
                result == null -> {
                    Surface(
                        Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = colorScheme.primaryContainer
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                progress ?: "Ready — hold card steady against phone NFC antenna",
                                style = typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = colorScheme.onPrimaryContainer
                            )
                            Text(
                                activeTask.instruction,
                                style = typography.bodySmall,
                                color = colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                            )
                        }
                    }

                    // Live pre-tap controls for MIFARE Classic Dump & Clone tasks
                    when (val cur = activeTask) {
                        is PhoneNfcTask.DumpMifareClassic -> {
                            Row(
                                Modifier.fillMaxWidth().toggleable(cur.exhaustiveKeyB, enabled = progress == null, role = Role.Switch,
                                    onValueChange = { sheet.task = cur.copy(exhaustiveKeyB = it) }),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("Exhaustive Key B search", style = typography.bodyMedium, fontWeight = FontWeight.Medium)
                                    Text(
                                        if (cur.exhaustiveKeyB) "Checks every dictionary key for Key B too (slower)."
                                        else "Fast mode (recommended): reads sector right after Key A & checks trailer Key B.",
                                        style = typography.bodySmall,
                                        color = colorScheme.onSurfaceVariant
                                    )
                                }
                                Switch(
                                    checked = cur.exhaustiveKeyB,
                                    enabled = progress == null,
                                    onCheckedChange = null
                                )
                            }
                        }
                        is PhoneNfcTask.WriteMifareClassic -> {
                            Row(
                                Modifier.fillMaxWidth().toggleable(cur.writeBlock0Cuid, enabled = progress == null, role = Role.Switch,
                                    onValueChange = { sheet.task = cur.copy(writeBlock0Cuid = it) }),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("Write Block 0 (Gen2 / CUID UID)", style = typography.bodyMedium, fontWeight = FontWeight.Medium)
                                    Text(
                                        "Copies original UID & manufacturer bytes onto a Gen2/CUID blank.",
                                        style = typography.bodySmall,
                                        color = colorScheme.onSurfaceVariant
                                    )
                                }
                                Switch(
                                    checked = cur.writeBlock0Cuid,
                                    enabled = progress == null,
                                    onCheckedChange = null
                                )
                            }
                            Row(
                                Modifier.fillMaxWidth().toggleable(cur.writeTrailers, enabled = progress == null, role = Role.Switch,
                                    onValueChange = { sheet.task = cur.copy(writeTrailers = it) }),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("Write Sector Trailers (Keys & Access Bits)", style = typography.bodyMedium, fontWeight = FontWeight.Medium)
                                    Text(
                                        "Enable when cloning non-default sector keys (access-bit validation prevents bricking).",
                                        style = typography.bodySmall,
                                        color = colorScheme.onSurfaceVariant
                                    )
                                }
                                Switch(
                                    checked = cur.writeTrailers,
                                    enabled = progress == null,
                                    onCheckedChange = null
                                )
                            }
                        }
                        else -> Unit
                    }

                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                else -> {
                    val res = result
                    Surface(
                        Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = if (res.ok) colorScheme.primaryContainer else colorScheme.errorContainer
                    ) {
                        Text(
                            res.headline,
                            Modifier.padding(12.dp),
                            style = typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = if (res.ok) colorScheme.onPrimaryContainer else colorScheme.onErrorContainer
                        )
                    }
                    dumpIntel?.let { intel ->
                        dev.proxmark.pocket.DumpIntelCard(
                            intel = intel,
                            autoHarvestedKeys = res.syncedKeyCount
                        )
                    }
                    Surface(
                        Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = extras.terminalBackground,
                        border = BorderStroke(1.dp, extras.terminalDivider)
                    ) {
                        SelectionContainer {
                            Text(
                                res.logText.trimEnd(),
                                Modifier
                                    .padding(10.dp)
                                    .heightIn(max = 220.dp)
                                    .verticalScroll(rememberScrollState()),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                                color = extras.terminalText
                            )
                        }
                    }
                    val currentDumpTask = activeTask as? PhoneNfcTask.DumpMifareClassic
                    // An attempt that failed before reading (another tag, no connection) keeps what was saved.
                    val partial = res.partialMfcState ?: currentDumpTask?.resumeState?.takeIf { !res.ok }
                    if (partial != null && !partial.isComplete && currentDumpTask != null) {
                        Button(
                            onClick = { sheet.restart(currentDumpTask.copy(resumeState = partial)) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Resume from Sector ${partial.nextRemainingSector + 1} (${partial.completedCount}/${partial.sectorCount} saved)")
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (res.savedDumpFile != null) {
                            Button(
                                onClick = {
                                    val f = res.savedDumpFile
                                    onDismiss()
                                    onOpenSavedFile(f)
                                },
                                modifier = Modifier.weight(1f)
                            ) { Text("Inspect Dump") }
                        }
                        OutlinedButton(
                            onClick = { sheet.restart(currentDumpTask?.copy(resumeState = null) ?: activeTask) },
                            modifier = Modifier.weight(1f)
                        ) { Text("Scan Again") }
                    }
                }
            }

            OutlinedButton(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth()
            ) { Text("Close") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun MfcDumpConfigSheet(
    dictionaries: List<String>,
    onDismiss: () -> Unit,
    onStart: (dictName: String?) -> Unit
) {
    var selectedDict by remember {
        mutableStateOf(
            dictionaries.firstOrNull { it.contains("mfc_default_keys", true) } ?: dictionaries.firstOrNull()
        )
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp).padding(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("MIFARE Classic Dictionary Dump", style = typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(
                "Tests `custom_keys.dic` + your chosen dictionary against every sector, dumps all readable sectors to Vault, and saves a `*-key.bin` keyfile.",
                style = typography.bodySmall,
                color = colorScheme.onSurfaceVariant
            )
            if (dictionaries.isNotEmpty()) {
                Text("Key Dictionary", style = typography.labelLarge)
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    dictionaries.take(12).forEach { dict ->
                        FilterChip(
                            selected = selectedDict == dict,
                            onClick = { selectedDict = dict },
                            label = { Text(dict.removeSuffix(".dic"), fontSize = 12.sp) }
                        )
                    }
                }
            }
            Button(
                onClick = { onStart(selectedDict) },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Tap Card to Dump") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun MfcWriteConfigSheet(
    model: PocketModel,
    onDismiss: () -> Unit,
    onStart: (PhoneNfcTask.WriteMifareClassic) -> Unit
) {
    val pm3Dir = remember { Pm3Resources.pm3Dir(model.getApplication()) }
    val mfcFiles by produceState<List<WriteSource>>(emptyList(), model.savedDumps) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            CardVault(pm3Dir).writeSources(DumpKind.MIFARE_CLASSIC)
        }
    }
    var selectedIdx by remember { mutableIntStateOf(0) }
    var writeBlock0 by remember { mutableStateOf(true) }
    var writeTrailers by remember { mutableStateOf(false) }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp).padding(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Clone MIFARE Classic via Phone NFC", style = typography.titleLarge, fontWeight = FontWeight.SemiBold)
            if (mfcFiles.isEmpty()) {
                Text(
                    "No MIFARE Classic dumps found in Vault yet. Dump a card first or import a .bin/.json/.nfc/.mct file under Cards → Dumps and keys.",
                    style = typography.bodyMedium,
                    color = colorScheme.onSurfaceVariant
                )
            } else {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    mfcFiles.forEachIndexed { idx, source ->
                        FilterChip(
                            selected = selectedIdx == idx,
                            onClick = { selectedIdx = idx },
                            label = { Text(source.file.name, fontSize = 11.sp) }
                        )
                    }
                }
                CheckRow("Write Block 0 UID (Gen2 / CUID magic card)", writeBlock0, { writeBlock0 = it }, Modifier.fillMaxWidth(),
                    detail = "Copies manufacturer block & UID onto direct-write CUID cards.")
                CheckRow("Write Sector Trailers (Keys & Access Bits)", writeTrailers, { writeTrailers = it }, Modifier.fillMaxWidth(),
                    detail = "Validated against NXP complement bits before every write to prevent bricking.")
                val chosen = mfcFiles[selectedIdx.coerceIn(mfcFiles.indices)]
                Button(
                    onClick = {
                        onStart(
                            PhoneNfcTask.WriteMifareClassic(
                                sourceName = chosen.file.name,
                                dumpBytes = chosen.document.bytes,
                                writeBlock0Cuid = writeBlock0,
                                writeTrailers = writeTrailers,
                                dictName = null,
                                unknown = chosen.document.unknown
                            )
                        )
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = colorScheme.error, contentColor = colorScheme.onError),
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Tap Target Card to Write") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun NtagDumpConfigSheet(
    onDismiss: () -> Unit,
    onStart: (passwordHex: String?) -> Unit
) {
    var pwd by remember { mutableStateOf("") }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp).padding(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Dump NTAG / Ultralight", style = typography.titleLarge, fontWeight = FontWeight.SemiBold)
            OutlinedTextField(
                value = pwd,
                onValueChange = { pwd = it.filter { ch -> ch.isLetterOrDigit() || ch == ' ' }.take(11) },
                label = { Text("Optional 4-byte PWD_AUTH hex") },
                placeholder = { Text("e.g. FFFFFFFF (leave blank if unlocked)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Button(
                onClick = { onStart(pwd.trim().ifBlank { null }) },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Tap NTAG to Dump") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun NtagWriteConfigSheet(
    model: PocketModel,
    onDismiss: () -> Unit,
    onStart: (PhoneNfcTask.WriteNtagUltralight) -> Unit
) {
    val pm3Dir = remember { Pm3Resources.pm3Dir(model.getApplication()) }
    val ntagFiles by produceState<List<WriteSource>>(emptyList(), model.savedDumps) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            CardVault(pm3Dir).writeSources(DumpKind.MIFARE_ULTRALIGHT)
        }
    }
    var selectedIdx by remember { mutableIntStateOf(0) }
    var pwd by remember { mutableStateOf("") }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp).padding(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Write NTAG / Ultralight Dump", style = typography.titleLarge, fontWeight = FontWeight.SemiBold)
            if (ntagFiles.isEmpty()) {
                Text(
                    "No NTAG / Ultralight dumps found in Vault yet. Dump an NTAG first or import a .bin/.json/.nfc file in Vault.",
                    style = typography.bodyMedium,
                    color = colorScheme.onSurfaceVariant
                )
            } else {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ntagFiles.forEachIndexed { idx, source ->
                        FilterChip(
                            selected = selectedIdx == idx,
                            onClick = { selectedIdx = idx },
                            label = { Text(source.file.name, fontSize = 11.sp) }
                        )
                    }
                }
                OutlinedTextField(
                    value = pwd,
                    onValueChange = { pwd = it.take(11) },
                    label = { Text("Optional 4-byte PWD_AUTH hex") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                val chosen = ntagFiles[selectedIdx.coerceIn(ntagFiles.indices)]
                Button(
                    onClick = {
                        onStart(
                            PhoneNfcTask.WriteNtagUltralight(
                                sourceName = chosen.file.name,
                                dumpBytes = chosen.document.bytes,
                                passwordHex = pwd.trim().ifBlank { null },
                                includeConfigPages = false,
                                unknown = chosen.document.unknown,
                                mfuHeader = chosen.document.mfuHeader
                            )
                        )
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = colorScheme.error, contentColor = colorScheme.onError),
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Tap Blank NTAG to Write User Pages") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun NdefWriterConfigSheet(
    onDismiss: () -> Unit,
    onStart: (PhoneNfcTask.WriteNdef) -> Unit
) {
    var kind by remember { mutableStateOf(NdefDraftKind.URL) }
    var primary by remember { mutableStateOf("https://proxmark.org") }
    var secondary by remember { mutableStateOf("") }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp).padding(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Write NDEF Tag", style = typography.titleLarge, fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                NdefDraftKind.entries.forEach { opt ->
                    FilterChip(
                        selected = kind == opt,
                        onClick = {
                            kind = opt
                            primary = if (opt == NdefDraftKind.URL) "https://" else ""
                        },
                        label = { Text(opt.label, fontSize = 12.sp) }
                    )
                }
            }
            OutlinedTextField(
                value = primary,
                onValueChange = { primary = it },
                label = { Text(kind.primaryLabel) },
                placeholder = { Text(kind.primaryHint) },
                singleLine = kind != NdefDraftKind.TEXT,
                modifier = Modifier.fillMaxWidth()
            )
            if (kind == NdefDraftKind.WIFI) {
                OutlinedTextField(
                    value = secondary,
                    onValueChange = { secondary = it },
                    label = { Text("Wi-Fi Passphrase (blank for Open)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            val problem = PhoneNfcProtocol.draftProblem(kind, primary, secondary).takeIf { primary.isNotBlank() }
            if (problem != null) {
                Text(problem, style = typography.bodySmall, color = colorScheme.error)
            }
            Text(
                "A blank tag is formatted for NDEF first. On most tags that cannot be undone.",
                style = typography.bodySmall,
                color = colorScheme.onSurfaceVariant
            )
            Button(
                onClick = { onStart(PhoneNfcTask.WriteNdef(kind, primary.trim(), secondary)) },
                enabled = primary.isNotBlank() && problem == null,
                modifier = Modifier.fillMaxWidth()
            ) { Text("Tap Tag to Write NDEF") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun ApduConsoleSheet(
    onDismiss: () -> Unit,
    onStart: (List<String>) -> Unit
) {
    var apduText by remember { mutableStateOf("00 A4 04 00 0E 32 50 41 59 2E 53 59 53 2E 44 44 46 30 31 00") }
    val presets = listOf(
        "EMV PPSE" to "00 A4 04 00 0E 32 50 41 59 2E 53 59 53 2E 44 44 46 30 31 00",
        "DESFire Ver" to "90 60 00 00 00\n90 AF 00 00 00\n90 AF 00 00 00",
        "DESFire AIDs" to "90 6A 00 00 00",
        "NDEF T4T" to "00 A4 04 00 07 D2 76 00 00 85 01 01 00",
        "PIV Select" to "00 A4 04 00 09 A0 00 00 03 08 00 00 10 00 00"
    )
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp).padding(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Raw ISO-DEP APDU Runner", style = typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                presets.forEach { (label, hex) ->
                    AssistChip(onClick = { apduText = hex }, label = { Text(label, fontSize = 11.sp) })
                }
            }
            val bad = PhoneNfcProtocol.badHexLines(apduText.lines())
            OutlinedTextField(
                value = apduText,
                onValueChange = { apduText = it },
                label = { Text("Hex APDUs (one per line)") },
                textStyle = typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                isError = bad.isNotEmpty(),
                minLines = 3,
                maxLines = 6,
                // room for the label, which takes two lines with large text
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
            )
            if (bad.isNotEmpty()) {
                Text("Not hex: line ${bad.joinToString()}", style = typography.bodySmall, color = colorScheme.error)
            }
            Button(
                onClick = { onStart(apduText.lines()) },
                enabled = apduText.isNotBlank() && bad.isEmpty(),
                modifier = Modifier.fillMaxWidth()
            ) { Text("Tap Smartcard to Send APDUs") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun HceConfigSheet(onDismiss: () -> Unit) {
    var kind by remember { mutableStateOf(PocketHceEngine.kind) }
    var primary by remember { mutableStateOf(PocketHceEngine.primary) }
    var secondary by remember { mutableStateOf(PocketHceEngine.secondary) }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp).padding(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Phone HCE Emulator & HF Reader Probe", style = typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(
                "Emulates an NFC Forum Type 4 NDEF Tag (`AID D2760000850101`) from your Android phone. Tap another phone or a 13.56 MHz ISO-DEP wall reader to transfer the payload & count live reader polls (UID is Android-randomized; fixed UID or LF 125 kHz emulation requires a Proxmark).",
                style = typography.bodySmall,
                color = colorScheme.onSurfaceVariant
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                NdefDraftKind.entries.forEach { opt ->
                    FilterChip(
                        selected = kind == opt,
                        onClick = {
                            if (kind != opt) {
                                // What is stored for this kind, or a blank start as in the NDEF writer.
                                val stored = opt == PocketHceEngine.kind
                                kind = opt
                                primary = when {
                                    stored -> PocketHceEngine.primary
                                    opt == NdefDraftKind.URL -> "https://"
                                    else -> ""
                                }
                                secondary = if (stored) PocketHceEngine.secondary else ""
                            }
                        },
                        label = { Text(opt.label, fontSize = 12.sp) }
                    )
                }
            }
            OutlinedTextField(
                value = primary,
                onValueChange = { primary = it },
                label = { Text(kind.primaryLabel) },
                singleLine = kind != NdefDraftKind.TEXT,
                modifier = Modifier.fillMaxWidth()
            )
            if (kind == NdefDraftKind.WIFI) {
                OutlinedTextField(
                    value = secondary,
                    onValueChange = { secondary = it },
                    label = { Text("Wi-Fi Passphrase") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            val problem = PhoneNfcProtocol.emulationProblem(kind, primary, secondary).takeIf { primary.isNotBlank() }
            if (problem != null) {
                Text(problem, style = typography.bodySmall, color = colorScheme.error)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (PocketHceEngine.active) {
                    OutlinedButton(
                        onClick = {
                            PocketHceEngine.stop()
                            onDismiss()
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text("Stop HCE") }
                }
                Button(
                    onClick = {
                        PocketHceEngine.configureAndStart(kind, primary.trim(), secondary)
                        onDismiss()
                    },
                    enabled = primary.isNotBlank() && problem == null,
                    modifier = Modifier.weight(1f)
                ) { Text(if (PocketHceEngine.active) "Update Live HCE" else "Start HCE Emulation") }
            }
        }
    }
}

private tailrec fun Context.findNfcActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findNfcActivity()
    else -> null
}
