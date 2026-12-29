package dev.proxmark.pocket

import dev.proxmark.pocket.ui.CheckRow
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.nativebridge.WorkspaceEntry
import dev.proxmark.pocket.tools.CardVault
import dev.proxmark.pocket.tools.AccessBitsPreset
import dev.proxmark.pocket.tools.DumpDiff
import dev.proxmark.pocket.tools.DumpDiffResult
import dev.proxmark.pocket.tools.DumpDocument
import dev.proxmark.pocket.tools.DumpExportFormat
import dev.proxmark.pocket.tools.DumpInspector
import dev.proxmark.pocket.tools.DumpKind
import dev.proxmark.pocket.tools.DumpType
import dev.proxmark.pocket.tools.MifareAccess
import dev.proxmark.pocket.tools.MifareDumpSummary
import dev.proxmark.pocket.tools.StructuredDump
import dev.proxmark.pocket.tools.VaultActions
import dev.proxmark.pocket.tools.VaultFile
import dev.proxmark.pocket.ui.Confirm
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class InspectorTab(val label: String) {
    INSPECT("Inspect"),
    EDIT("Edit"),
    DIFF("Diff"),
    RAW("Raw")
}

/** What the open inspector has changed but not saved. */
internal class InspectorEdits {
    var document by mutableStateOf<DumpDocument?>(null)
    var dirty by mutableStateOf(false)
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun WorkspaceInspectorSheet(
    entry: WorkspaceEntry,
    rawContent: String,
    initialBytes: ByteArray?,
    initialStructured: StructuredDump?,
    otherDumps: List<File>,
    onDismiss: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
    onSaveModifiedDump: (suggestedName: String, bytes: ByteArray, cloneCommand: String?) -> File?,
    onSyncKeysToDictionary: (File) -> Int,
    onWriteViaPhoneNfc: (
        name: String, bytes: ByteArray, structured: StructuredDump, unknown: Set<Int>, mfuHeader: ByteArray?
    ) -> Unit = { _, _, _, _, _ -> },
    busy: Boolean = false,
    edits: InspectorEdits = remember(entry.file.absolutePath) { InspectorEdits() },
    onRunCommand: (String) -> Unit
) {
    val ext = entry.file.extension.lowercase()
    val context = LocalContext.current
    var statusMessage by remember(entry.file.absolutePath) { mutableStateOf<String?>(null) }

    // Identification and the lossless form of the dump are read off the main thread.
    val loaded by produceState<Pair<VaultFile, DumpDocument?>?>(null, entry.file.absolutePath, entry.sizeBytes) {
        value = withContext(Dispatchers.IO) {
            runCatching { CardVault(Pm3Resources.pm3Dir(context)).open(entry.file) }
                .map { it.vaultFile to it.document }
                .getOrNull()
        }
    }
    var editedDocument by edits::document
    var dirty by edits::dirty
    // The file on disk stays as it was, saved copy or not: whatever names it does not get the edits.
    val edited = editedDocument != null
    var confirmDiscard by remember(entry.file.absolutePath) { mutableStateOf(false) }
    var confirmUnsavedWrite by remember(entry.file.absolutePath) { mutableStateOf(false) }
    val document = editedDocument ?: loaded?.second
    val workingBytes = document?.bytes ?: initialBytes

    val structured: StructuredDump? = remember(document, initialStructured) {
        document?.let { DumpInspector.inspectAs(it.bytes, it.kind) } ?: initialStructured
    }

    var confirmDelete by remember(entry.file.absolutePath) { mutableStateOf(false) }
    var pendingExport by remember(entry.file.absolutePath) { mutableStateOf<DumpExportFormat?>(null) }
    var pendingClone by remember(entry.file.absolutePath) { mutableStateOf<Pair<VaultFile, String>?>(null) }
    val scope = rememberCoroutineScope()

    fun saveAs(format: DumpExportFormat, source: DumpDocument): File? {
        val data = source.export(format)
        if (data == null) {
            statusMessage = "${source.sourceName} cannot be written as ${format.label}."
            return null
        }
        val suffix = (if (edited) "_edited" else "") + (if (source.hidesUnknown(format)) "-partial" else "")
        val saved = onSaveModifiedDump("${entry.file.nameWithoutExtension}$suffix.${format.extension}", data, null)
        statusMessage = if (saved == null) "Saving failed." else "Saved ${saved.name} to Dumps and keys."
        if (saved != null) dirty = false
        return saved
    }

    val canEdit = document != null && structured != null && structured !is StructuredDump.FlipperRfid
    val availableTabs = remember(structured != null, canEdit, workingBytes != null, otherDumps.isNotEmpty()) {
        buildList {
            if (structured != null) add(InspectorTab.INSPECT)
            if (canEdit) add(InspectorTab.EDIT)
            if (workingBytes != null && otherDumps.isNotEmpty()) add(InspectorTab.DIFF)
            add(InspectorTab.RAW)
        }
    }
    var activeTab by remember(entry.file.absolutePath, availableTabs.first()) {
        mutableStateOf(availableTabs.first())
    }
    var selectedEditBlock by remember(entry.file.absolutePath) { mutableIntStateOf(0) }
    var selectedEditSector by remember(entry.file.absolutePath) { mutableIntStateOf(0) }

    // Diff target state
    var diffTarget by remember(entry.file.absolutePath, otherDumps) {
        mutableStateOf(otherDumps.firstOrNull())
    }
    var diffOnlyChanged by remember { mutableStateOf(true) }
    val diffResult: DumpDiffResult? by produceState<DumpDiffResult?>(null, workingBytes, diffTarget, structured) {
        val base = workingBytes
        val targetFile = diffTarget
        if (base == null || targetFile == null) {
            value = null
        } else {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val otherBytes = DumpInspector.readDumpBytes(targetFile) ?: return@withContext null
                val rowW = if (structured is StructuredDump.Ntag || structured is StructuredDump.T55xx) 4 else 16
                DumpDiff.diff(entry.name, base, targetFile.name, otherBytes, rowWidth = rowW)
            }
        }
    }

    val canSyncKeys = remember(entry.file.absolutePath, structured) {
        structured is StructuredDump.Mifare ||
            entry.name.contains("key", ignoreCase = true) && ext in setOf("bin", "dic")
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    fun close() {
        if (dirty) confirmDiscard = true else onDismiss()
    }

    ModalBottomSheet(
        onDismissRequest = {
            // a swipe, Back or a tap outside has hidden the sheet by now: bring it back to ask
            if (dirty) scope.launch { sheetState.show() }
            close()
        },
        sheetState = sheetState
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 28.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        entry.name,
                        fontFamily = FontFamily.Monospace,
                        style = typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "${entry.relativePath}  ·  ${formatBytes(entry.sizeBytes)}" +
                            if (dirty) "  ·  Modified" else "",
                        style = typography.labelSmall,
                        color = if (dirty) colorScheme.primary else colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = ::close) {
                    Symbol(R.drawable.ic_close, "Close inspector")
                }
            }

            Spacer(Modifier.height(8.dp))

            // Mode chips + upstream CLI & key sync actions
            val safePath = entry.file.absolutePath.let {
                if (it.any { ch -> ch.isWhitespace() } && !it.startsWith("\"")) "\"$it\"" else it
            }
            // script run's name token is read with sscanf's "%s" (cmdscript.c), which has no
            // quoting convention and stops at the first space, so it cannot use safePath's
            // quote-the-whole-thing trick; absolutePath also avoids running the wrong file when
            // this one shares a name with something in the workspace root (searchFinalFile tries
            // the current directory before luascripts/cmdscripts).
            val scriptRunPath = entry.file.absolutePath
            // the same names the client actions below refuse: a ";" in one would start a second command
            val nameable = VaultActions.unsendableReason(entry.file, DumpKind.UNKNOWN) == null
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                availableTabs.forEach { tab ->
                    FilterChip(
                        selected = activeTab == tab,
                        onClick = { activeTab = tab },
                        label = { Text(tab.label) }
                    )
                }
                if (canSyncKeys && !edited) {
                    AssistChip(
                        onClick = {
                            val added = onSyncKeysToDictionary(entry.file)
                            statusMessage = if (added > 0) {
                                "Added $added new key(s) to custom_keys.dic."
                            } else {
                                "All valid keys from ${entry.name} are already in custom_keys.dic."
                            }
                        },
                        label = { Text("Sync keys → .dic") }
                    )
                }
                if (!edited && nameable && ext in listOf("bin", "eml", "json", "mfd")) {
                    AssistChip(
                        onClick = { onRunCommand("hf mf view -f $safePath") },
                        label = { Text("hf mf view") }
                    )
                    AssistChip(
                        onClick = { onRunCommand("nfc decode -f $safePath") },
                        label = { Text("nfc decode") }
                    )
                }
                if (!edited && nameable && ext == "trace") {
                    AssistChip(
                        onClick = { onRunCommand("trace load -f $safePath") },
                        label = { Text("trace load") }
                    )
                }
                if (!edited && nameable && (ext == "lua" || ext == "cmd") && scriptRunPath.none { it.isWhitespace() }) {
                    AssistChip(
                        onClick = { onRunCommand("script run $scriptRunPath") },
                        label = { Text("script run") }
                    )
                }
            }

            // What the client itself can do with this file.
            if (edited) {
                Text(
                    "Client commands read the file as it was, without your edits. Save a copy, then open it " +
                        "from Dumps and keys to use it.",
                    style = typography.labelSmall,
                    color = colorScheme.onSurfaceVariant
                )
            } else loaded?.first?.let { vault ->
                VaultActionsBar(vault, busy, onRunCommand) { statusMessage = it }
            }

            document?.unknownRows?.takeIf { it.isNotEmpty() }?.let { rows ->
                Text(
                    "${document.unknown.size} bytes were never read and show as 00 " +
                        "(${if (document.kind == DumpKind.MIFARE_CLASSIC) "blocks" else "pages"} " +
                        rows.take(16).joinToString() + (if (rows.size > 16) " and ${rows.size - 16} more" else "") + ").",
                    style = typography.labelSmall,
                    color = colorScheme.error
                )
            }

            // Cross-format Export / Convert chips (Iceman JSON, Flipper .nfc, MCT .mct, .bin, .eml)
            if (document != null && structured != null && structured !is StructuredDump.FlipperRfid) {
                Spacer(Modifier.height(6.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text("Save as:", style = typography.labelSmall, color = colorScheme.onSurfaceVariant)
                    document.formats.forEach { fmt ->
                        AssistChip(
                            onClick = {
                                if (document.hidesUnknown(fmt)) pendingExport = fmt else saveAs(fmt, document)
                            },
                            label = { Text(fmt.label, fontSize = 11.sp) }
                        )
                    }
                    if (structured is StructuredDump.Mifare || structured is StructuredDump.Ntag) {
                        AssistChip(
                            onClick = {
                                // writing closes this sheet, and the edits with it
                                if (dirty) confirmUnsavedWrite = true
                                else onWriteViaPhoneNfc(entry.name, document.bytes, structured, document.unknown, document.mfuHeader)
                            },
                            label = { Text("Write via Phone NFC", fontSize = 11.sp) }
                        )
                    }
                }
            }

            statusMessage?.let { msg ->
                Spacer(Modifier.height(6.dp))
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        msg,
                        Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        style = typography.labelMedium,
                        color = colorScheme.onSecondaryContainer
                    )
                }
            }

            if (dirty && document != null) {
                Spacer(Modifier.height(8.dp))
                val format = document.sourceFormat
                val suggestedName = "${entry.file.nameWithoutExtension}_edited.${format.extension}"
                val cloneAction = when (structured) {
                    is StructuredDump.Mifare -> "cload"
                    is StructuredDump.Ntag -> "restore"
                    is StructuredDump.T55xx -> "restore".takeIf { document.bytes.size == 48 }
                    else -> null
                }
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = colorScheme.primaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(10.dp)) {
                        Text(
                            "Unsaved dump edits — the original stays as it is; save them as a new copy",
                            style = typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = colorScheme.onPrimaryContainer
                        )
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    if (document.hidesUnknown(format)) pendingExport = format else saveAs(format, document)
                                },
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) { Text("Save Copy", fontSize = 12.sp) }
                            if (cloneAction != null) {
                                OutlinedButton(
                                    onClick = {
                                        saveAs(format, document)?.let { saved ->
                                            val identity = DumpType.identify(saved)
                                                .copy(kind = document.kind)
                                            pendingClone = VaultFile(saved, identity, document.bytes, document.unknown) to
                                                cloneAction
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                ) { Text("Save & Clone", fontSize = 12.sp) }
                            }
                        }
                    }
                }
                Text(
                    "Copy is saved as $suggestedName (numbered if that name is taken).",
                    style = typography.labelSmall,
                    color = colorScheme.onSurfaceVariant
                )
            }

            Spacer(Modifier.height(10.dp))

            when (activeTab) {
                InspectorTab.INSPECT -> {
                    when (val dump = structured) {
                        is StructuredDump.Mifare -> MifareInspectView(
                            summary = dump.summary,
                            onEditBlock = { blk ->
                                selectedEditBlock = blk
                                activeTab = InspectorTab.EDIT
                            },
                            onEditSector = { sec ->
                                selectedEditSector = sec
                                activeTab = InspectorTab.EDIT
                            }
                        )
                        is StructuredDump.Ntag -> NtagInspectView(
                            summary = dump.summary,
                            onEditPage = { pageIdx ->
                                selectedEditBlock = pageIdx
                                activeTab = InspectorTab.EDIT
                            }
                        )
                        is StructuredDump.T55xx -> T55xxInspectView(
                            summary = dump.summary,
                            onEditBlock = { blkIdx ->
                                selectedEditBlock = blkIdx
                                activeTab = InspectorTab.EDIT
                            }
                        )
                        is StructuredDump.FlipperRfid -> FlipperRfidInspectView(
                            card = dump.card,
                            onRunCommand = onRunCommand
                        )
                        null -> RawHexBox(rawContent)
                    }
                }

                InspectorTab.EDIT -> {
                    val editable = document
                    if (editable == null || structured == null) {
                        RawHexBox(rawContent)
                    } else {
                        val bytes = editable.bytes
                        fun apply(next: ByteArray, edited: IntRange, message: String) {
                            editedDocument = editable.edited(next, edited)
                            dirty = true
                            statusMessage = message
                        }
                        when (structured) {
                            is StructuredDump.Mifare -> MifareDumpEditor(
                                bytes = bytes,
                                summary = structured.summary,
                                selectedBlock = selectedEditBlock,
                                selectedSector = selectedEditSector,
                                onSelectBlock = { selectedEditBlock = it },
                                onSelectSector = { selectedEditSector = it },
                                onApplyBytes = ::apply
                            )
                            is StructuredDump.Ntag -> SimplePageEditor(
                                title = "Edit NTAG / Ultralight 4-byte Page",
                                itemLabel = "Page",
                                count = structured.summary.pageCount,
                                selectedIndex = selectedEditBlock.coerceIn(0, structured.summary.pageCount - 1),
                                onSelectIndex = { selectedEditBlock = it },
                                currentHex = { idx -> DumpInspector.hexCompact(bytes, idx * 4, 4) },
                                onApplyHex = { idx, hex ->
                                    val updated = DumpInspector.withUpdatedNtagPage(bytes, idx, hex)
                                    if (updated != null) {
                                        apply(updated, idx * 4 until idx * 4 + 4, "Updated Page $idx -> ${hex.uppercase()}")
                                        true
                                    } else false
                                }
                            )
                            is StructuredDump.T55xx -> SimplePageEditor(
                                title = "Edit T5577 32-bit Block (4 bytes)",
                                itemLabel = "Block",
                                count = structured.summary.blocks.size,
                                selectedIndex = selectedEditBlock.coerceIn(0, structured.summary.blocks.lastIndex),
                                onSelectIndex = { selectedEditBlock = it },
                                currentHex = { idx -> DumpInspector.hexCompact(bytes, idx * 4, 4) },
                                onApplyHex = { idx, hex ->
                                    val updated = DumpInspector.withUpdatedT55xxBlock(bytes, idx, hex)
                                    if (updated != null) {
                                        apply(updated, idx * 4 until idx * 4 + 4, "Updated T5577 Block $idx -> ${hex.uppercase()}")
                                        true
                                    } else false
                                }
                            )
                            is StructuredDump.FlipperRfid -> RawHexBox(rawContent)
                        }
                    }
                }

                InspectorTab.DIFF -> {
                    DumpDiffView(
                        otherDumps = otherDumps,
                        selectedTarget = diffTarget,
                        onSelectTarget = { diffTarget = it },
                        onlyChanged = diffOnlyChanged,
                        onToggleOnlyChanged = { diffOnlyChanged = !diffOnlyChanged },
                        diff = diffResult
                    )
                }

                InspectorTab.RAW -> {
                    val liveRaw = if (edited && workingBytes != null) {
                        DumpInspector.toEmlString(workingBytes, 16)
                    } else rawContent
                    RawHexBox(liveRaw)
                }
            }

            Spacer(Modifier.height(14.dp))
            // wraps, or large text pushes the last button off the sheet
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
            ) {
                TextButton(onClick = { confirmDelete = true }) {
                    Text("Delete", color = colorScheme.error)
                }
                Spacer(Modifier.weight(1f))
                OutlinedButton(onClick = onShare, enabled = !edited) { Text("Export file") }
                Button(onClick = ::close) { Text("Close") }
            }
        }
    }

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("Discard your edits?") },
            text = { Text("They have not been saved. ${entry.name} stays as it was.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDiscard = false
                    onDismiss()
                }) { Text("Discard", color = colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("Keep editing") } }
        )
    }

    if (confirmUnsavedWrite && document != null && structured != null) {
        Confirm(
            "Write without saving?",
            "The phone writes your edited bytes, but no copy of them is kept. Save a copy first to keep them.",
            confirm = "Write", dismiss = "Keep editing", onDismiss = { confirmUnsavedWrite = false }
        ) {
            confirmUnsavedWrite = false
            onWriteViaPhoneNfc(entry.name, document.bytes, structured, document.unknown, document.mfuHeader)
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete ${entry.name}?") },
            text = {
                Text(
                    if (entry.isDirectory) "The folder and everything in it is removed. This cannot be undone."
                    else "The file is removed from this phone. This cannot be undone."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    onDelete()
                }) { Text("Delete", color = colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } }
        )
    }

    pendingExport?.let { format ->
        val source = document ?: return@let
        AlertDialog(
            onDismissRequest = { pendingExport = null },
            title = { Text("Save with unread bytes?") },
            text = {
                Text(
                    "${source.unknown.size} bytes were never read. ${format.label} cannot mark them, so they are " +
                        "written as 00 (unread MIFARE keys as FFFFFFFFFFFF) in a file named ...-partial. " +
                        "Flipper .nfc and MCT .mct keep them marked."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingExport = null
                    saveAs(format, source)
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { pendingExport = null }) { Text("Cancel") } }
        )
    }

    pendingClone?.let { (vault, actionId) ->
        VaultActionPrompt(
            vault = vault,
            actionId = actionId,
            busy = busy,
            scope = scope,
            onRun = onRunCommand,
            onDismiss = { pendingClone = null },
            onMessage = { statusMessage = it }
        )
    }
}

@Composable
private fun MifareDumpEditor(
    bytes: ByteArray,
    summary: MifareDumpSummary,
    selectedBlock: Int,
    selectedSector: Int,
    onSelectBlock: (Int) -> Unit,
    onSelectSector: (Int) -> Unit,
    onApplyBytes: (ByteArray, IntRange, String) -> Unit
) {
    val identity = remember(bytes) { DumpInspector.mifareIdentity(bytes) }
    val uidLength = identity?.uid?.size ?: 4
    val currentUid = DumpInspector.hexCompact(bytes, 0, uidLength)
    var uidInput by remember(bytes) { mutableStateOf(currentUid) }
    var sakInput by remember(bytes) { mutableStateOf(summary.sakHex) }
    var atqaInput by remember(bytes) { mutableStateOf(summary.atqaHex.replace(" ", "")) }
    val previewUidBytes = DumpInspector.parseHexBytes(uidInput, uidLength)
    val previewBcc = previewUidBytes?.takeIf { uidLength == 4 }
        ?.let { "%02X".format(DumpInspector.computeBcc(it).toInt() and 0xFF) }
    val uidChanged = !uidInput.replace(" ", "").equals(currentUid, ignoreCase = true) ||
        !sakInput.equals(summary.sakHex, ignoreCase = true) ||
        !atqaInput.equals(summary.atqaHex.replace(" ", ""), ignoreCase = true)

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (uidLength == 4) "Block 0 UID & Auto-BCC" else "Block 0 7-byte UID",
                style = typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            if (identity == null) {
                Text(
                    "Block 0 follows neither the 4-byte nor the 7-byte layout. Edit it as a raw block below.",
                    style = typography.bodySmall,
                    color = colorScheme.onSurfaceVariant
                )
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = uidInput,
                        onValueChange = { uidInput = it.uppercase().take(uidLength * 3 - 1) },
                        label = { Text("$uidLength-byte UID") },
                        singleLine = true,
                        modifier = Modifier.weight(2f),
                        textStyle = typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                    )
                    OutlinedTextField(
                        value = sakInput,
                        onValueChange = { sakInput = it.uppercase().take(2) },
                        label = { Text("SAK") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        textStyle = typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                    )
                    OutlinedTextField(
                        value = atqaInput,
                        onValueChange = { atqaInput = it.uppercase().take(5) },
                        label = { Text("ATQA") },
                        singleLine = true,
                        modifier = Modifier.weight(1.2f),
                        textStyle = typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                    )
                }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        when {
                            previewUidBytes == null -> "Enter ${uidLength * 2} hex chars"
                            previewBcc != null -> "Auto BCC: $previewBcc"
                            else -> "No BCC is stored for 7-byte UIDs"
                        },
                        fontFamily = FontFamily.Monospace,
                        style = typography.labelMedium,
                        color = if (previewUidBytes != null) colorScheme.primary else colorScheme.error
                    )
                    FilledTonalButton(
                        onClick = {
                            val updated = if (uidLength == 4) {
                                DumpInspector.withUpdatedUid4(bytes, uidInput, sakInput, atqaInput)
                            } else {
                                DumpInspector.withUpdatedUid7(bytes, uidInput, sakInput, atqaInput)
                            }
                            if (updated != null) {
                                onApplyBytes(updated, 0 until if (uidLength == 4) 8 else 10, "Updated Block 0 UID -> ${uidInput.uppercase()}")
                            }
                        },
                        enabled = previewUidBytes != null && uidChanged
                    ) { Text("Apply UID") }
                }
            }
        }
    }

    Spacer(Modifier.height(10.dp))

    val safeSec = selectedSector.coerceIn(0, summary.sectors.lastIndex)
    val sector = summary.sectors[safeSec]
    var keyAInput by remember(safeSec, bytes) { mutableStateOf(sector.keyA) }
    var accInput by remember(safeSec, bytes) { mutableStateOf(sector.accessBytes.replace(" ", "")) }
    var userInput by remember(safeSec, bytes) { mutableStateOf(sector.userByte) }
    var keyBInput by remember(safeSec, bytes) { mutableStateOf(sector.keyB) }
    val accBytes = DumpInspector.parseHexBytes(accInput, 3)
    val accValid = accBytes != null && DumpInspector.isAccessBitsValid(
        accBytes[0].toInt() and 0xFF,
        accBytes[1].toInt() and 0xFF,
        accBytes[2].toInt() and 0xFF
    )
    val trailerWarnings = if (accValid) MifareAccess.writeWarnings(ByteArray(6) + accBytes!! + ByteArray(7)) else emptyList()
    var trailerAcknowledged by remember(safeSec, accInput) { mutableStateOf(false) }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Sector Trailer Editor (Sector $safeSec)",
                    Modifier.weight(1f),
                    style = typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                TextButton(
                    onClick = { if (safeSec > 0) onSelectSector(safeSec - 1) },
                    enabled = safeSec > 0,
                    contentPadding = PaddingValues(horizontal = 6.dp)
                ) { Text("Prev") }
                TextButton(
                    onClick = { if (safeSec < summary.sectors.lastIndex) onSelectSector(safeSec + 1) },
                    enabled = safeSec < summary.sectors.lastIndex,
                    contentPadding = PaddingValues(horizontal = 6.dp)
                ) { Text("Next") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = keyAInput,
                    onValueChange = { keyAInput = it.uppercase().take(17) },
                    label = { Text("Key A (12 hex)") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    textStyle = typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                )
                OutlinedTextField(
                    value = keyBInput,
                    onValueChange = { keyBInput = it.uppercase().take(17) },
                    label = { Text("Key B (12 hex)") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    textStyle = typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = accInput,
                    onValueChange = { accInput = it.uppercase().take(8) },
                    label = { Text("Access Bits (6 hex)") },
                    isError = !accValid,
                    singleLine = true,
                    modifier = Modifier.weight(2f),
                    textStyle = typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                )
                OutlinedTextField(
                    value = userInput,
                    onValueChange = { userInput = it.uppercase().take(2) },
                    label = { Text("GPB") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    textStyle = typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                )
            }
            Text("Access-bit presets:", style = typography.labelSmall, color = colorScheme.onSurfaceVariant)
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                AccessBitsPreset.entries.forEach { preset ->
                    FilterChip(
                        selected = accInput.replace(" ", "").equals(preset.hex3, ignoreCase = true),
                        onClick = { accInput = preset.hex3 },
                        label = { Text("${preset.label} (${preset.hex3})", fontSize = 11.sp) }
                    )
                }
            }
            IrreversibleNotice(trailerWarnings, trailerAcknowledged) { trailerAcknowledged = it }
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    if (accValid) "Access complement check OK" else "Invalid access bits — blocked to prevent bricking!",
                    style = typography.labelSmall,
                    color = if (accValid) colorScheme.primary else colorScheme.error,
                    modifier = Modifier.weight(1f)
                )
                FilledTonalButton(
                    onClick = {
                        val updated = DumpInspector.withUpdatedSectorTrailer(
                            bytes, safeSec, keyAInput, accInput, userInput, keyBInput
                        )
                        if (updated != null) {
                            val start = sector.trailerBlock * 16
                            onApplyBytes(updated, start until start + 16, "Updated Sector $safeSec trailer (Block ${sector.trailerBlock})")
                        }
                    },
                    enabled = accValid && (trailerWarnings.isEmpty() || trailerAcknowledged) &&
                        DumpInspector.parseHexBytes(keyAInput, 6) != null &&
                        DumpInspector.parseHexBytes(keyBInput, 6) != null &&
                        DumpInspector.parseHexBytes(userInput, 1) != null
                ) { Text("Apply Trailer") }
            }
        }
    }

    Spacer(Modifier.height(10.dp))

    val totalBlocks = bytes.size / 16
    val safeBlk = selectedBlock.coerceIn(0, totalBlocks - 1)
    var blkHex by remember(safeBlk, bytes) {
        mutableStateOf(DumpInspector.hexCompact(bytes, safeBlk * 16, 16))
    }
    val parsedBlk = DumpInspector.parseHexBytes(blkHex, 16)
    val isTrailer = if (safeBlk < 128) safeBlk % 4 == 3 else safeBlk % 16 == 15
    val badAccess = isTrailer && parsedBlk != null && !MifareAccess.hasValidComplement(parsedBlk)
    val validBlk = parsedBlk != null && !badAccess
    val blockWarnings = when {
        parsedBlk == null || badAccess -> emptyList()
        isTrailer -> MifareAccess.writeWarnings(parsedBlk)
        safeBlk == 0 && DumpInspector.mifareIdentity(parsedBlk) == null ->
            listOf("The BCC does not match the UID. Writing this block 0 can leave a magic card unreadable.")
        else -> emptyList()
    }
    var blockAcknowledged by remember(safeBlk, blkHex) { mutableStateOf(false) }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Block $safeBlk of ${totalBlocks - 1} (16 bytes)",
                    Modifier.weight(1f),
                    style = typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                TextButton(
                    onClick = { if (safeBlk > 0) onSelectBlock(safeBlk - 1) },
                    enabled = safeBlk > 0,
                    contentPadding = PaddingValues(horizontal = 6.dp)
                ) { Text("Prev") }
                TextButton(
                    onClick = { if (safeBlk < totalBlocks - 1) onSelectBlock(safeBlk + 1) },
                    enabled = safeBlk < totalBlocks - 1,
                    contentPadding = PaddingValues(horizontal = 6.dp)
                ) { Text("Next") }
            }
            OutlinedTextField(
                value = blkHex,
                onValueChange = { blkHex = it.uppercase().take(47) },
                label = { Text("32 hex chars (16 bytes)") },
                isError = !validBlk,
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                textStyle = typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
            )
            if (badAccess) {
                Text(
                    "Block $safeBlk is a sector trailer with invalid access bits (bytes 6–8) — blocked to prevent bricking.",
                    style = typography.labelSmall,
                    color = colorScheme.error
                )
            }
            IrreversibleNotice(blockWarnings, blockAcknowledged) { blockAcknowledged = it }
            FilledTonalButton(
                onClick = {
                    val updated = DumpInspector.withUpdatedBlock(bytes, safeBlk, blkHex)
                    if (updated != null) {
                        onApplyBytes(updated, safeBlk * 16 until safeBlk * 16 + 16, "Updated Block $safeBlk")
                    }
                },
                enabled = validBlk && (blockWarnings.isEmpty() || blockAcknowledged),
                modifier = Modifier.align(Alignment.End)
            ) { Text("Apply Block $safeBlk") }
        }
    }
}

/** Lists consequences a card can never undo and asks for them to be accepted before applying. */
@Composable
private fun IrreversibleNotice(warnings: List<String>, accepted: Boolean, onAccept: (Boolean) -> Unit) {
    if (warnings.isEmpty()) return
    warnings.forEach { Text(it, style = typography.labelSmall, color = colorScheme.error) }
    CheckRow("I understand", accepted, onAccept)
}

@Composable
private fun SimplePageEditor(
    title: String,
    itemLabel: String,
    count: Int,
    selectedIndex: Int,
    onSelectIndex: (Int) -> Unit,
    currentHex: (Int) -> String,
    onApplyHex: (Int, String) -> Boolean
) {
    var hexInput by remember(selectedIndex, currentHex(selectedIndex)) {
        mutableStateOf(currentHex(selectedIndex))
    }
    val valid = DumpInspector.parseHexBytes(hexInput, 4) != null

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "$title ($itemLabel $selectedIndex/${count - 1})",
                    Modifier.weight(1f),
                    style = typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                TextButton(
                    onClick = { if (selectedIndex > 0) onSelectIndex(selectedIndex - 1) },
                    enabled = selectedIndex > 0,
                    contentPadding = PaddingValues(horizontal = 6.dp)
                ) { Text("Prev") }
                TextButton(
                    onClick = { if (selectedIndex < count - 1) onSelectIndex(selectedIndex + 1) },
                    enabled = selectedIndex < count - 1,
                    contentPadding = PaddingValues(horizontal = 6.dp)
                ) { Text("Next") }
            }
            OutlinedTextField(
                value = hexInput,
                onValueChange = { hexInput = it.uppercase().take(11) },
                label = { Text("8 hex chars (4 bytes)") },
                isError = !valid,
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                textStyle = typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
            )
            FilledTonalButton(
                onClick = { onApplyHex(selectedIndex, hexInput) },
                enabled = valid,
                modifier = Modifier.align(Alignment.End)
            ) { Text("Apply $itemLabel $selectedIndex") }
        }
    }
}
