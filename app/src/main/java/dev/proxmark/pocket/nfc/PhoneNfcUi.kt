package dev.proxmark.pocket.nfc

import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.toggleable
import dev.proxmark.pocket.ui.CheckRow
import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.nfc.cardemulation.CardEmulation
import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import dev.proxmark.pocket.PhoneNfcScanResult
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.os.Build
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.launch
import dev.proxmark.pocket.ui.Progress
import dev.proxmark.pocket.ui.Select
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
    val caps = rememberNfcCapabilities()

    var showMfcDumpConfig by rememberSaveable { mutableStateOf(false) }
    var showMfcWriteConfig by rememberSaveable { mutableStateOf(false) }
    var showNtagDumpConfig by rememberSaveable { mutableStateOf(false) }
    var showNtagWriteConfig by rememberSaveable { mutableStateOf(false) }
    var showNdefWriter by rememberSaveable { mutableStateOf(false) }
    var showApduRunner by rememberSaveable { mutableStateOf(false) }
    var showHceConfig by rememberSaveable { mutableStateOf(false) }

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
                        onClick = { openNfcSettings(context) },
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
            if (caps.hasNfcRadio && !caps.hasMifareClassicSupport) {
                Text(
                    "This phone's NFC chip cannot read or write MIFARE Classic cards. Use a Proxmark for those.",
                    style = typography.bodySmall,
                    color = colorScheme.error
                )
            }
            Text(
                "Standalone HF suite — dumps save straight to Dumps and keys for editing, diffing, and cloning. LF 125 kHz & Crypto1 cracking require a Proxmark.",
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
                        "This phone is acting as a tag",
                        style = typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = colorScheme.onPrimaryContainer
                    )
                    Text(
                        if (caps.nfcEnabled) "Stays on after you leave the app, also on the lock screen, until you stop it."
                        else "NFC is off, so no reader can see it.",
                        style = typography.bodySmall,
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
    NfcSectionHeading("Read & Dump")
    NfcActionGroup(
        items = listOf(
            NfcToolRow(
                title = "Identify a tag",
                subtitle = "See what it is and what can be done: UID, ATQA, SAK, NDEF",
                badge = "READ",
                onClick = { onStartTask(PhoneNfcTask.Identify) }
            ),
            NfcToolRow(
                title = "Back up a key card",
                subtitle = "MIFARE Classic dictionary dump: try your key lists, save every sector they open",
                badge = "MFC",
                onClick = { showMfcDumpConfig = true }
            ),
            NfcToolRow(
                title = "Back up a sticker or ticket",
                subtitle = "NTAG / Ultralight full dump to a .bin file; a password is optional",
                badge = "NTAG",
                onClick = { showNtagDumpConfig = true }
            ),
            NfcToolRow(
                title = "Check a bank or transit card",
                subtitle = "DESFire and EMV probe: versions, applications, masked card number",
                badge = "ISO-DEP",
                onClick = { onStartTask(PhoneNfcTask.ProbeDesfireEmv) }
            ),
            NfcToolRow(
                title = "Back up a library tag or ski pass",
                subtitle = "ISO 15693 (NfcV) full dump: ICODE SLIX, ST25TV, Tag-it",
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
                title = "Copy a backup onto a card",
                subtitle = "MIFARE Classic clone, with UID and keys on Gen2 / CUID blanks",
                badge = "WRITE",
                isWrite = true,
                onClick = { showMfcWriteConfig = true }
            ),
            NfcToolRow(
                title = "Copy a backup onto a sticker",
                subtitle = "Write an NTAG / Ultralight dump to a blank or unlocked tag",
                badge = "WRITE",
                isWrite = true,
                onClick = { showNtagWriteConfig = true }
            ),
            NfcToolRow(
                title = "Put a link, text or Wi-Fi on a tag",
                subtitle = "NDEF: a tap opens the link, shows the text or joins the Wi-Fi",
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
                title = "Use this phone as a tag",
                subtitle = "Card emulation (HCE) of a link, text or Wi-Fi tag, and see who reads it",
                badge = if (PocketHceEngine.active) "LIVE" else "HCE",
                onClick = { showHceConfig = true }
            ),
            NfcToolRow(
                title = "Send raw commands (expert)",
                subtitle = "ISO-DEP APDU console: hex commands and status words",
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
    /** A Verify step opened this sheet: what it reads is the copy being checked, on a retry too. */
    var verify = false
    /** [request] with the options chosen on the sheet. */
    var task by mutableStateOf(request)
    var progress by mutableStateOf<String?>(null)
    var result by mutableStateOf<PhoneNfcOpResult?>(null)
    /** Why the dump just saved did not become the card to copy. */
    var note by mutableStateOf<String?>(null)
    /** Whether the next tag is acted on. A write waits for Start. */
    var armed by mutableStateOf(!writes(request))
    /** Between the tag being taken and its result: closing or recreating the sheet now would lose it. */
    val running: Boolean get() = progress != null && result == null
    /** Taken by the first tag of an attempt. */
    var claim by mutableStateOf(AtomicBoolean(false))
        private set

    /** Another attempt, which only the person asks for. */
    fun restart(next: PhoneNfcTask) {
        // Anything that changes a card, or sends a password again, is confirmed again.
        armed = !repeatNeedsStart(next)
        task = next
        progress = null
        result = null
        note = null
        claim = AtomicBoolean(false)
    }

    companion object {
        private fun writes(task: PhoneNfcTask) = task is PhoneNfcTask.WriteMifareClassic ||
            task is PhoneNfcTask.WriteNtagUltralight || task is PhoneNfcTask.WriteNdef

        fun repeatNeedsStart(task: PhoneNfcTask) = writes(task) || task is PhoneNfcTask.TransceiveApdu ||
            (task is PhoneNfcTask.DumpNtagUltralight && !task.passwordHex.isNullOrBlank())
    }
}

/** What Start is about to do, in the words of the person holding the card. */
private fun startSummary(task: PhoneNfcTask): String = when (task) {
    is PhoneNfcTask.WriteMifareClassic ->
        "Writes ${task.sourceName} to the MIFARE Classic card you hold to the phone next. " +
            "What is on that card is replaced." + partial(task.unknown)
    is PhoneNfcTask.WriteNtagUltralight ->
        "Writes ${task.sourceName} to the NTAG / Ultralight tag you hold to the phone next. " +
            "What is on that tag is replaced. The tag keeps its own UID." + partial(task.unknown)
    is PhoneNfcTask.WriteNdef ->
        "Writes “${task.primaryValue}” to the tag you hold to the phone next. It replaces what the tag holds, " +
            "and a blank tag is formatted, which on most tags cannot be undone."
    is PhoneNfcTask.TransceiveApdu ->
        "Sends the ${task.apduLines.count { it.isNotBlank() }} command(s) again to the card you hold to the phone next. " +
            "Commands that change a card change it again."
    else -> "Sends the password to the tag you hold to the phone next. Wrong attempts can lock a tag for good."
}

private fun partial(unknown: Set<Int>) = if (unknown.isEmpty()) "" else
    " ${unknown.size} bytes of this file were never read, so the copy will not be complete."

/** NFC on or off can change while a screen is open: in Android settings, or from quick settings. */
@Composable
private fun rememberNfcCapabilities(): PhoneNfcCapabilities {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var caps by remember(context) { mutableStateOf(PhoneNfcOperations.capabilities(context)) }
    DisposableEffect(context, owner) {
        fun refresh() {
            caps = PhoneNfcOperations.capabilities(context)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = refresh()
        }
        val filter = IntentFilter(NfcAdapter.ACTION_ADAPTER_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else context.registerReceiver(receiver, filter)
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) refresh() }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            context.unregisterReceiver(receiver)
        }
    }
    return caps
}

private fun openNfcSettings(context: Context) {
    runCatching { context.startActivity(Intent(Settings.ACTION_NFC_SETTINGS)) }
}

/**
 * Other apps may claim the same NDEF AID. While Pocket is in front and emulating, ask Android to hand the
 * reader to Pocket's service. Android only accepts this from the activity on screen.
 */
private fun preferPocketService(context: Context, prefer: Boolean) {
    val activity = generateSequence(context) { (it as? ContextWrapper)?.baseContext }
        .filterIsInstance<Activity>().firstOrNull() ?: return
    // Not every phone has card emulation, and then there is nothing to prefer.
    runCatching {
        val emulation = CardEmulation.getInstance(NfcAdapter.getDefaultAdapter(activity) ?: return)
        if (prefer) emulation.setPreferredService(activity, ComponentName(activity, PocketHceService::class.java))
        else emulation.unsetPreferredService(activity)
    }
}

/** Shown on every page while this phone answers readers as a tag, which it goes on doing outside the app. */
@Composable
fun HceActiveBanner() {
    if (!PocketHceEngine.active) return
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    // A reader only gets an answer while the screen is on.
    val view = LocalView.current
    DisposableEffect(view) {
        val before = view.keepScreenOn
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = before }
    }
    // The notification is put back after its permission was granted, or after it was swiped away.
    DisposableEffect(context, owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && PocketHceEngine.active) {
                HceNotice.show(context)
                preferPocketService(context, true)
            }
            if (event == Lifecycle.Event.ON_PAUSE) preferPocketService(context, false)
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            preferPocketService(context, false)
        }
    }
    Surface(Modifier.fillMaxWidth(), color = colorScheme.primaryContainer) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "This phone is emulating a tag: ${PocketHceEngine.payloadLabel}. " +
                    "Hold the back of this phone against the other phone or reader. " +
                    "The screen stays on while Pocket is open. Closing Pocket ends it.",
                Modifier.weight(1f),
                style = typography.bodyMedium,
                color = colorScheme.onPrimaryContainer,
                maxLines = 5,
                overflow = TextOverflow.Ellipsis
            )
            TextButton(onClick = PocketHceEngine::stop) { Text("Stop emulating") }
        }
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
    val caps = rememberNfcCapabilities()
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

    val armed = sheet.armed
    val running = sheet.running

    // A long read or write ends as "card moved" if the screen goes off under it.
    val view = LocalView.current
    val awaiting = caps.nfcEnabled && armed && result == null
    DisposableEffect(view, awaiting) {
        val before = view.keepScreenOn
        if (awaiting) view.keepScreenOn = true
        onDispose { view.keepScreenOn = before }
    }
    // Turning the phone would recreate the screen and drop the card in the middle of the job.
    DisposableEffect(activity, running) {
        val before = activity?.requestedOrientation
        if (running) activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
        onDispose { if (running && before != null) activity.requestedOrientation = before }
    }

    DisposableEffect(activity, caps.hasNfcRadio, caps.nfcEnabled, activeTask, claim, armed) {
        val disable = if (activity != null && caps.hasNfcRadio && caps.nfcEnabled && armed && sheet.result == null) {
            PhoneNfcOperations.startReaderTask(
                activity = activity,
                task = activeTask,
                pm3Dir = pm3Dir,
                handled = claim,
                onProgress = { msg -> sheet.progress = msg },
                onComplete = { res ->
                    sheet.progress = null
                    sheet.note = model.ingestPhoneNfcOpResult(res, activeTask)
                    sheet.result = res
                }
            )
        } else {
            {}
        }
        onDispose { disable() }
    }

    // Neither a swipe, a tap outside nor Back closes the sheet while a card is being worked on.
    val busy = rememberUpdatedState(running)
    val mayClose = remember { { target: SheetValue -> target != SheetValue.Hidden || !busy.value } }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true, confirmValueChange = mayClose)
    val scope = rememberCoroutineScope()
    ModalBottomSheet(
        // Android 13+ keeps the Back handling the sheet was created with, before anything ran: it slides the
        // sheet away and only then asks. So while a card is being worked on, bring it back.
        onDismissRequest = { if (!sheet.running) onDismiss() else scope.launch { sheetState.show() } },
        sheetState = sheetState,
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = !running)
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
                        onClick = { openNfcSettings(context) },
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
                                progress ?: if (armed) "Ready — hold card steady against phone NFC antenna" else "Check before writing",
                                style = typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = colorScheme.onPrimaryContainer
                            )
                            Text(
                                if (armed) activeTask.instruction else startSummary(activeTask),
                                style = typography.bodySmall,
                                color = colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                            )
                        }
                    }

                    // said wherever the read was started from, the guided step or not
                    val reads = activeTask is PhoneNfcTask.DumpMifareClassic || activeTask is PhoneNfcTask.DumpNtagUltralight
                    // resuming the saved card's own read is not reading another card
                    val resumed = (activeTask as? PhoneNfcTask.DumpMifareClassic)?.resumeState?.uidCompact
                    model.workflow.lastHfDump?.takeIf {
                        reads && !it.uidOrId.filter(Char::isLetterOrDigit).equals(resumed, ignoreCase = true)
                    }?.let { saved ->
                        Text(
                            "A whole read of another card here makes it the card to copy, in place of the saved " +
                                "${saved.title} (UID ${saved.uidOrId}).",
                            style = typography.bodySmall,
                            color = colorScheme.error
                        )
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

                    if (!armed) {
                        Button(
                            onClick = { sheet.armed = true },
                            colors = ButtonDefaults.buttonColors(containerColor = colorScheme.error, contentColor = colorScheme.onError),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                when (activeTask) {
                                    is PhoneNfcTask.TransceiveApdu -> "Start sending"
                                    is PhoneNfcTask.DumpNtagUltralight -> "Start reading"
                                    else -> "Start writing"
                                }
                            )
                        }
                    } else {
                        if (!running) {
                            Text(
                                "Hold the card flat against the back of the phone and move it slowly. Nothing happening? " +
                                    "Many key fobs and door cards are 125 kHz, which no phone can read: use a Proxmark.",
                                style = typography.bodySmall,
                                color = colorScheme.onSurfaceVariant
                            )
                        } else {
                            Text(
                                "Keep the card on the phone until this finishes. Lifting it stops the job.",
                                style = typography.bodySmall,
                                color = colorScheme.onSurfaceVariant
                            )
                        }
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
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
                    sheet.note?.let { Text(it, style = typography.bodyMedium, color = colorScheme.error) }
                    res.nextStep?.let { Text(it, style = typography.bodyMedium) }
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
                    // With every sector read only keys are missing, and a search that tried them all has no second go.
                    if (partial != null && !partial.isComplete && currentDumpTask != null &&
                        (!partial.allSectorsRead || !currentDumpTask.exhaustiveKeyB || res.tagLost)
                    ) {
                        Button(
                            onClick = {
                                sheet.restart(currentDumpTask.copy(
                                    resumeState = partial,
                                    exhaustiveKeyB = currentDumpTask.exhaustiveKeyB || partial.allSectorsRead
                                ))
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                if (partial.allSectorsRead) "Find the missing keys (slower)"
                                else "Resume from Sector ${partial.nextRemainingSector + 1} (${partial.completedCount}/${partial.sectorCount} saved)"
                            )
                        }
                    }
                    // A protected tag can be read again with its password without leaving this sheet.
                    val ntagRead = activeTask as? PhoneNfcTask.DumpNtagUltralight
                    if (ntagRead != null && !res.ok && !res.tagLost) {
                        var typed by rememberSaveable { mutableStateOf("") }
                        OutlinedTextField(
                            value = typed,
                            onValueChange = { typed = it },
                            label = { Text("Password (8 hex digits, if the tag has one)") },
                            isError = passwordProblem(typed) != null,
                            supportingText = passwordProblem(typed)?.let { { Text(it) } },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedButton(
                            onClick = { sheet.restart(ntagRead.copy(passwordHex = typed.trim())) },
                            enabled = typed.isNotBlank() && passwordProblem(typed) == null,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Read with password") }
                    }
                    if (res.sameCard) {
                        val task = activeTask
                        OutlinedButton(
                            onClick = {
                                sheet.restart(when (task) {
                                    is PhoneNfcTask.WriteMifareClassic -> task.copy(allowSameCard = true)
                                    is PhoneNfcTask.WriteNtagUltralight -> task.copy(allowSameCard = true)
                                    else -> task
                                })
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Write over it anyway") }
                    }
                    if (activeTask == PhoneNfcTask.Identify && res.ok && res.scan != null) {
                        ReadActions(res.scan, model)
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
                        // A refused password is not offered again: each try can bring the tag closer to locking.
                        if (!(res.passwordRejected && !res.ok) && !res.sameCard) {
                            val repeat = currentDumpTask?.copy(resumeState = null) ?: activeTask
                            // The copy now has the source's UID, which must not count against writing it again.
                            val again = when {
                                res.tookSourceUid && repeat is PhoneNfcTask.WriteMifareClassic ->
                                    repeat.copy(allowSameCard = true)
                                // A password the tag refused is never sent again.
                                res.passwordRejected && repeat is PhoneNfcTask.DumpNtagUltralight ->
                                    repeat.copy(passwordHex = null)
                                else -> repeat
                            }
                            OutlinedButton(
                                onClick = { sheet.restart(again) },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    when {
                                        again is PhoneNfcTask.TransceiveApdu -> "Send again…"
                                        PhoneNfcSheetState.repeatNeedsStart(again) &&
                                            again !is PhoneNfcTask.DumpNtagUltralight -> "Write again…"
                                        else -> "Scan Again"
                                    }
                                )
                            }
                        }
                    }
                }
            }

            OutlinedButton(
                onClick = onDismiss,
                enabled = !running,
                modifier = Modifier.fillMaxWidth()
            ) { Text("Close") }
        }
    }
}

private fun defaultDictionary(dictionaries: List<String>): String? =
    dictionaries.firstOrNull { it.contains("mfc_default_keys", true) } ?: dictionaries.firstOrNull()

/** Every dictionary there is, the person's own included. */
@Composable
private fun DictionaryChoice(dictionaries: List<String>, selected: String?, select: (String) -> Unit) {
    val current = selected ?: defaultDictionary(dictionaries) ?: return
    Text("Key dictionary (custom_keys is always tried first)", style = typography.labelLarge)
    Select(dictionaries, current, { it.removeSuffix(".dic") }, select = select)
}

/** What can be done with a tag that was just read: keep it, and use the text stored on it. */
@Composable
private fun ReadActions(scan: PhoneNfcScanResult, model: PocketModel) {
    val context = LocalContext.current
    var saved by remember(scan) { mutableStateOf(false) }
    scan.ndefPreview?.let { text ->
        Text(text, style = typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                context.getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("Tag text", text))
            }) { Text("Copy text") }
            // What a tag holds is anyone's: only a web address is opened.
            if (Regex("(?i)https?://\\S+").matches(text)) {
                OutlinedButton(onClick = {
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(text))) }
                }) { Text("Open link") }
            }
        }
    }
    OutlinedButton(
        onClick = { saved = model.savePhoneScanToWallet(scan, "${scan.cardTypeHint} (${scan.uidHex})") != null },
        enabled = !saved,
        modifier = Modifier.fillMaxWidth()
    ) { Text(if (saved) "Saved to Cards" else "Save to Cards") }
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun MfcDumpConfigSheet(
    dictionaries: List<String>,
    onDismiss: () -> Unit,
    onStart: (dictName: String?) -> Unit
) {
    var selectedDict by rememberSaveable { mutableStateOf(defaultDictionary(dictionaries)) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp).padding(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Back up a key card", style = typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(
                "Tries your custom_keys and the chosen dictionary on every sector, saves every sector that opens, and writes a key file.",
                style = typography.bodySmall,
                color = colorScheme.onSurfaceVariant
            )
            DictionaryChoice(dictionaries, selectedDict) { selectedDict = it }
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
    // Null until read, so that the sheet does not say there are no dumps while it is still looking.
    val loaded by produceState<List<WriteSource>?>(null, model.savedDumps) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            CardVault(pm3Dir).writeSources(DumpKind.MIFARE_CLASSIC)
        }
    }
    val mfcFiles = loaded.orEmpty()
    var selectedName by rememberSaveable { mutableStateOf<String?>(null) }
    var writeBlock0 by rememberSaveable { mutableStateOf(true) }
    var writeTrailers by rememberSaveable { mutableStateOf(true) }
    var dictName by rememberSaveable { mutableStateOf(defaultDictionary(model.dictionaries)) }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp).padding(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Copy a backup onto a card", style = typography.titleLarge, fontWeight = FontWeight.SemiBold)
            if (loaded == null) {
                Progress("Reading your saved dumps…")
            } else if (mfcFiles.isEmpty()) {
                Text(
                    "No MIFARE Classic dumps yet. Dump a card first or import a .bin/.json/.nfc/.mct file under Cards → Dumps and keys.",
                    style = typography.bodyMedium,
                    color = colorScheme.onSurfaceVariant
                )
            } else {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    mfcFiles.forEach { source ->
                        FilterChip(
                            selected = source.file.name == (selectedName ?: mfcFiles.first().file.name),
                            onClick = { selectedName = source.file.name },
                            label = { Text(source.file.name, fontSize = 11.sp) }
                        )
                    }
                }
                CheckRow("Write Block 0 UID (Gen2 / CUID magic card)", writeBlock0, { writeBlock0 = it }, Modifier.fillMaxWidth(),
                    detail = "Copies manufacturer block & UID onto direct-write CUID cards.")
                CheckRow("Write Sector Trailers (Keys & Access Bits)", writeTrailers, { writeTrailers = it }, Modifier.fillMaxWidth(),
                    detail = "Copies the keys. A trailer that was never read or would brick the sector is left out, and the result says so.")
                DictionaryChoice(model.dictionaries, dictName) { dictName = it }
                val chosen = mfcFiles.firstOrNull { it.file.name == selectedName } ?: mfcFiles.first()
                Button(
                    onClick = {
                        onStart(
                            PhoneNfcTask.WriteMifareClassic(
                                sourceName = chosen.file.name,
                                dumpBytes = chosen.document.bytes,
                                writeBlock0Cuid = writeBlock0,
                                writeTrailers = writeTrailers,
                                dictName = dictName,
                                unknown = chosen.document.unknown
                            )
                        )
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = colorScheme.error, contentColor = colorScheme.onError),
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Continue") }
            }
        }
    }
}

private fun passwordProblem(typed: String): String? =
    if (typed.isBlank() || PhoneNfcProtocol.buildPwdAuth(typed) != null) null
    else "A password is 8 hex digits (0-9, A-F)."

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun NtagDumpConfigSheet(
    onDismiss: () -> Unit,
    onStart: (passwordHex: String?) -> Unit
) {
    var pwd by rememberSaveable { mutableStateOf("") }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp).padding(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Back up a sticker or ticket", style = typography.titleLarge, fontWeight = FontWeight.SemiBold)
            OutlinedTextField(
                value = pwd,
                onValueChange = { pwd = it.filter { ch -> ch.isLetterOrDigit() || ch == ' ' }.take(11) },
                label = { Text("Optional 4-byte PWD_AUTH hex") },
                placeholder = { Text("e.g. FFFFFFFF (leave blank if unlocked)") },
                singleLine = true,
                isError = passwordProblem(pwd) != null,
                supportingText = passwordProblem(pwd)?.let { { Text(it) } },
                modifier = Modifier.fillMaxWidth()
            )
            Button(
                enabled = passwordProblem(pwd) == null,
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
    // Null until read, so that the sheet does not say there are no dumps while it is still looking.
    val loaded by produceState<List<WriteSource>?>(null, model.savedDumps) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            CardVault(pm3Dir).writeSources(DumpKind.MIFARE_ULTRALIGHT)
        }
    }
    val ntagFiles = loaded.orEmpty()
    var selectedName by rememberSaveable { mutableStateOf<String?>(null) }
    var pwd by rememberSaveable { mutableStateOf("") }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp).padding(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Copy a backup onto a sticker", style = typography.titleLarge, fontWeight = FontWeight.SemiBold)
            if (loaded == null) {
                Progress("Reading your saved dumps…")
            } else if (ntagFiles.isEmpty()) {
                Text(
                    "No NTAG / Ultralight dumps yet. Dump an NTAG first or import a .bin/.json/.nfc file under Cards → Dumps and keys.",
                    style = typography.bodyMedium,
                    color = colorScheme.onSurfaceVariant
                )
            } else {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ntagFiles.forEach { source ->
                        FilterChip(
                            selected = source.file.name == (selectedName ?: ntagFiles.first().file.name),
                            onClick = { selectedName = source.file.name },
                            label = { Text(source.file.name, fontSize = 11.sp) }
                        )
                    }
                }
                OutlinedTextField(
                    value = pwd,
                    onValueChange = { pwd = it.take(11) },
                    label = { Text("Optional 4-byte PWD_AUTH hex") },
                    singleLine = true,
                    isError = passwordProblem(pwd) != null,
                    supportingText = passwordProblem(pwd)?.let { { Text(it) } },
                    modifier = Modifier.fillMaxWidth()
                )
                val chosen = ntagFiles.firstOrNull { it.file.name == selectedName } ?: ntagFiles.first()
                Button(
                    enabled = passwordProblem(pwd) == null,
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
                ) { Text("Continue") }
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
    var kind by rememberSaveable { mutableStateOf(NdefDraftKind.URL) }
    var primary by rememberSaveable { mutableStateOf("https://") }
    var secondary by rememberSaveable { mutableStateOf("") }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp).padding(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Put a link, text or Wi-Fi on a tag", style = typography.titleLarge, fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                NdefDraftKind.entries.forEach { opt ->
                    FilterChip(
                        selected = kind == opt,
                        onClick = {
                            if (kind != opt) {
                                kind = opt
                                primary = if (opt == NdefDraftKind.URL) "https://" else ""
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
            // An untouched address field is not yet a mistake to point out.
            val untouched = kind == NdefDraftKind.URL && primary == "https://"
            val problem = PhoneNfcProtocol.draftProblem(kind, primary, secondary).takeIf { primary.isNotBlank() && !untouched }
            if (problem != null) {
                Text(problem, style = typography.bodySmall, color = colorScheme.error)
            }
            val completed = PhoneNfcProtocol.normalizeUrl(primary)
            if (kind == NdefDraftKind.URL && problem == null && primary.isNotBlank() && completed != primary.trim()) {
                Text("Will be written as $completed", style = typography.bodySmall, color = colorScheme.onSurfaceVariant)
            }
            Text(
                "A blank tag is formatted for NDEF first. On most tags that cannot be undone.",
                style = typography.bodySmall,
                color = colorScheme.onSurfaceVariant
            )
            Button(
                onClick = {
                    val value = if (kind == NdefDraftKind.URL) PhoneNfcProtocol.normalizeUrl(primary) else primary.trim()
                    onStart(PhoneNfcTask.WriteNdef(kind, value, secondary))
                },
                enabled = primary.isNotBlank() && !untouched && problem == null,
                modifier = Modifier.fillMaxWidth()
            ) { Text("Continue") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun ApduConsoleSheet(
    onDismiss: () -> Unit,
    onStart: (List<String>) -> Unit
) {
    var apduText by rememberSaveable { mutableStateOf("00 A4 04 00 0E 32 50 41 59 2E 53 59 53 2E 44 44 46 30 31 00") }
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
            Text("Send raw commands (expert)", style = typography.titleLarge, fontWeight = FontWeight.SemiBold)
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
    var kind by rememberSaveable { mutableStateOf(PocketHceEngine.kind) }
    var primary by rememberSaveable { mutableStateOf(PocketHceEngine.primary) }
    var secondary by rememberSaveable { mutableStateOf(PocketHceEngine.secondary) }
    val context = LocalContext.current
    val activity = remember(context) { context.findNfcActivity() }
    val caps = rememberNfcCapabilities()

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp).padding(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Use this phone as a tag", style = typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(
                "Your phone acts as a tag that holds a link, text or Wi-Fi details: tap another phone on it to pass " +
                    "them on. It cannot act as a card you have read, so door and ticket readers will not accept it. " +
                    "For that, use a Proxmark.",
                style = typography.bodySmall,
                color = colorScheme.onSurfaceVariant
            )
            Text(
                "NFC Forum Type 4 NDEF tag, AID D2760000850101, random UID.",
                style = typography.labelSmall,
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
            val canEmulate = caps.hasHce && caps.nfcEnabled
            if (!caps.hasHce) {
                Text("This phone cannot emulate tags.", style = typography.bodySmall, color = colorScheme.error)
            } else if (!caps.nfcEnabled) {
                Text("NFC is off, so no reader could see the tag.", style = typography.bodySmall, color = colorScheme.error)
                OutlinedButton(onClick = { openNfcSettings(context) }, modifier = Modifier.fillMaxWidth()) {
                    Text("Open NFC Settings")
                }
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
                        HceNotice.show(context)
                        // For the notification that stops it from outside the app.
                        if (Build.VERSION.SDK_INT >= 33 &&
                            activity?.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                        ) {
                            activity?.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
                        }
                        onDismiss()
                    },
                    enabled = canEmulate && primary.isNotBlank() && problem == null,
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
