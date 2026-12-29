package dev.proxmark.pocket

import android.os.Bundle
import dev.proxmark.pocket.ui.CheckRow
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.TextButton
import androidx.compose.material3.AlertDialog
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
import dev.proxmark.pocket.tools.DumpGaps
import dev.proxmark.pocket.tools.DumpInterop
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
    /** What has been typed into a field and not applied yet, by field, so that moving on does not drop it. */
    val drafts = mutableStateMapOf<String, String>()

    fun text(field: String, shown: String): String = drafts[field] ?: shown

    fun type(field: String, value: String, shown: String) {
        if (value == shown) drafts.remove(field) else drafts[field] = value
    }

    fun applied(vararg fields: String) = fields.forEach { drafts.remove(it) }

    /** What has not been saved, small enough to travel with the screen's saved state. Null when there is nothing. */
    fun save(): Bundle? {
        val kept = document?.takeIf { dirty }
        if (kept == null && drafts.isEmpty()) return null
        return Bundle().apply {
            putStringArrayList("fields", ArrayList(drafts.keys))
            putStringArrayList("values", ArrayList(drafts.values))
            if (kept != null) {
                putString("name", kept.sourceName)
                putString("kind", kept.kind.name)
                putByteArray("bytes", kept.bytes)
                putByteArray("header", kept.mfuHeader)
                // only to keep fields the editor does not show; too long a one would not fit
                putString("json", kept.json?.takeIf { it.length <= 100_000 })
                putIntArray("unknown", kept.unknown.toIntArray())
            }
        }
    }

    fun restore(state: Bundle) {
        val fields = state.getStringArrayList("fields").orEmpty()
        val values = state.getStringArrayList("values").orEmpty()
        fields.zip(values).forEach { (field, value) -> drafts[field] = value }
        val bytes = state.getByteArray("bytes") ?: return
        val kind = DumpKind.entries.firstOrNull { it.name == state.getString("kind") } ?: return
        document = DumpDocument(
            state.getString("name").orEmpty(), kind, bytes, state.getByteArray("header"), state.getString("json"),
            state.getIntArray("unknown")?.toSet().orEmpty()
        )
        dirty = true
    }

    /** Names the parts holding typed changes, or null when there are none. */
    fun pending(): String? = drafts.keys.map { field ->
        val part = field.substringBefore(':')
        val index = field.substringAfter(':', "").substringBefore(':')
        when (part) {
            "uid" -> "the UID"
            "t" -> "the sector $index trailer"
            "b" -> "block $index"
            else -> "page $index"
        }
    }.distinct().sorted().takeIf { it.isNotEmpty() }?.joinToString()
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
    onRename: (String) -> Unit = {},
    onSaveModifiedDump: (suggestedName: String, bytes: ByteArray, cloneCommand: String?) -> File?,
    onSyncKeysToDictionary: (File) -> Int,
    onWriteViaPhoneNfc: (
        name: String, bytes: ByteArray, structured: StructuredDump, unknown: Set<Int>, mfuHeader: ByteArray?
    ) -> Unit = { _, _, _, _, _ -> },
    busy: Boolean = false,
    onOpenCopy: (File) -> Unit = {},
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
    // read when asked, not once per composition: see the sheet's onDismissRequest
    fun unsavedNow() = edits.dirty || edits.drafts.isNotEmpty()
    val unsaved = unsavedNow()
    // what to do once the user has agreed to leave typed but unapplied values out
    var withoutDrafts by remember(entry.file.absolutePath) { mutableStateOf<(() -> Unit)?>(null) }
    fun leavingDraftsOut(action: () -> Unit) {
        if (edits.drafts.isEmpty()) action() else withoutDrafts = action
    }
    // a command closes the sheet
    val runFromSheet: (String) -> Unit = { command -> leavingDraftsOut { onRunCommand(command) } }
    var savedCopy by remember(entry.file.absolutePath) { mutableStateOf<File?>(null) }
    // The file on disk stays as it was, saved copy or not: whatever names it does not get the edits.
    val edited = editedDocument != null
    var confirmDiscard by remember(entry.file.absolutePath) { mutableStateOf(false) }
    var confirmUnsavedWrite by remember(entry.file.absolutePath) { mutableStateOf(false) }
    val document = editedDocument ?: loaded?.second
    val workingBytes = document?.bytes ?: initialBytes

    val structured: StructuredDump? = remember(document, initialStructured) {
        document?.let { DumpInspector.inspectAs(it.bytes, it.kind) } ?: initialStructured
    }
    // what is shown: values resting on bytes never read say ??
    val shown = remember(structured, document) {
        structured?.let { DumpInspector.masked(it, document?.unknown.orEmpty()) }
    }

    var confirmDelete by remember(entry.file.absolutePath) { mutableStateOf(false) }
    var renaming by remember(entry.file.absolutePath) { mutableStateOf(false) }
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
        if (saved != null) {
            dirty = false
            savedCopy = saved
            // BIN and EML cannot say what was not read, and a JSON keeps only the list of it
            if (source.kind == DumpKind.MIFARE_CLASSIC && source.unknown.isNotEmpty()) DumpGaps.mark(saved, source.unknown)
        }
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

    var editFocus by remember(entry.file.absolutePath) { mutableStateOf("") }

    // Diff target state
    var diffTarget by remember(entry.file.absolutePath, otherDumps) {
        mutableStateOf(otherDumps.firstOrNull())
    }
    var diffOnlyChanged by remember { mutableStateOf(true) }
    // the file compared with, and the result, null when it holds no card the app can read
    val compared by produceState<Pair<File, DumpDiffResult?>?>(null, workingBytes, document, diffTarget, structured) {
        val base = workingBytes
        val targetFile = diffTarget
        if (base == null || targetFile == null) {
            value = null
        } else {
            value = targetFile to withContext(Dispatchers.IO) {
                val other = DumpInspector.readDump(targetFile) ?: return@withContext null
                val rowW = if (structured is StructuredDump.Ntag || structured is StructuredDump.T55xx) 4 else 16
                DumpDiff.diff(
                    entry.name, base, targetFile.name, other.bytes, rowW,
                    document?.unknown.orEmpty(), other.unknown
                )
            }
        }
    }

    val canSyncKeys = remember(entry.file.absolutePath, structured) {
        structured is StructuredDump.Mifare ||
            entry.name.contains("key", ignoreCase = true) && ext in setOf("bin", "dic")
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    fun close() {
        if (unsavedNow()) confirmDiscard = true else onDismiss()
    }

    ModalBottomSheet(
        onDismissRequest = {
            // a swipe, Back or a tap outside has hidden the sheet by now: bring it back to ask.
            // Android 13+ Back calls the handler the sheet was created with, before anything was typed
            if (unsavedNow()) scope.launch { sheetState.show() }
            close()
        },
        sheetState = sheetState
    ) {
        val scroll = rememberScrollState()
        // the editor opened from a tapped block starts at the top, not where Inspect was left
        LaunchedEffect(activeTab) { scroll.scrollTo(0) }
        Column(
            Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .padding(horizontal = 18.dp)
                .verticalScroll(scroll)
                .padding(bottom = 12.dp)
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
            var confirmScript by remember { mutableStateOf(false) }
            if (confirmScript) {
                AlertDialog(
                    onDismissRequest = { confirmScript = false },
                    title = { Text("Run ${entry.name}?") },
                    text = {
                        Text("A script can do anything the reader can, including writing to or wiping what is " +
                            "on it. Run it only if you know what it does.")
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            confirmScript = false
                            runFromSheet("script run $scriptRunPath")
                        }) { Text("Run script") }
                    },
                    dismissButton = { TextButton(onClick = { confirmScript = false }) { Text("Cancel") } }
                )
            }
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
                            val none = DumpInterop.extractKeysFromFile(entry.file).isEmpty()
                            val added = if (none) 0 else onSyncKeysToDictionary(entry.file)
                            statusMessage = when {
                                none -> "No keys were found in ${entry.name}."
                                added < 0 -> "The keys could not be written to custom_keys.dic."
                                added == 0 -> "All keys from ${entry.name} are already in custom_keys.dic."
                                else -> "Added $added new key(s) to custom_keys.dic."
                            }
                        },
                        label = { Text("Save keys to my list") }
                    )
                }
                val vaultFile = loaded?.first
                val kind = vaultFile?.takeIf { VaultActions.blockedReason(it) == null }?.identity?.kind
                val viewable = !edited && nameable && ext in listOf("bin", "eml", "json", "mfd")
                if (viewable && kind == DumpKind.MIFARE_CLASSIC) {
                    AssistChip(
                        onClick = { runFromSheet("hf mf view -f $safePath") },
                        label = { Text("hf mf view") }
                    )
                }
                if (viewable && kind in setOf(DumpKind.MIFARE_CLASSIC, DumpKind.MIFARE_ULTRALIGHT, DumpKind.NDEF)) {
                    AssistChip(
                        onClick = { runFromSheet("nfc decode -f $safePath") },
                        label = { Text("nfc decode") }
                    )
                }
                if (!edited && nameable && ext == "trace") {
                    AssistChip(
                        onClick = { runFromSheet("trace load -f $safePath") },
                        label = { Text("trace load") }
                    )
                }
                if (!edited && nameable && (ext == "lua" || ext == "cmd") && scriptRunPath.none { it.isWhitespace() }) {
                    AssistChip(
                        onClick = { confirmScript = true },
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
                VaultActionsBar(vault, busy, runFromSheet) { statusMessage = it }
            }

            document?.unknownRows?.takeIf { it.isNotEmpty() }?.let { rows ->
                Text(
                    "${document.unknown.size} bytes were never read and show as ?? " +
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
                                leavingDraftsOut {
                                    if (document.hidesUnknown(fmt) || document.cutsSectors(fmt)) pendingExport = fmt else saveAs(fmt, document)
                                }
                            },
                            label = { Text(fmt.label, fontSize = 11.sp) }
                        )
                    }
                    if (structured is StructuredDump.Mifare || structured is StructuredDump.Ntag) {
                        AssistChip(
                            onClick = {
                                // writing closes this sheet, and the edits with it
                                leavingDraftsOut {
                                    if (dirty || loaded?.first?.identity?.isGuess == true) confirmUnsavedWrite = true
                                    else onWriteViaPhoneNfc(entry.name, document.bytes, structured, document.unknown, document.mfuHeader)
                                }
                            },
                            label = { Text("Write via Phone NFC", fontSize = 11.sp) }
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            when (activeTab) {
                InspectorTab.INSPECT -> {
                    when (val dump = shown) {
                        is StructuredDump.Mifare -> MifareInspectView(
                            summary = dump.summary,
                            onEditBlock = { blk ->
                                selectedEditBlock = blk
                                editFocus = "block"
                                activeTab = InspectorTab.EDIT
                            },
                            onEditSector = { sec ->
                                selectedEditSector = sec
                                editFocus = "trailer"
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
                        fun apply(next: ByteArray, typed: Set<Int>, message: String) {
                            editedDocument = editable.typed(next, typed)
                            dirty = true
                            statusMessage = message
                        }
                        fun applyPage(index: Int, field: DumpDocument.Field, label: String) {
                            val next = editable.bytes.copyOf().also { field.into(it, index * 4) }
                            apply(next, field.typed, "$label $index applied")
                            edits.applied("p:$index")
                        }
                        when (val dump = shown) {
                            is StructuredDump.Mifare -> MifareDumpEditor(
                                document = editable,
                                summary = dump.summary,
                                edits = edits,
                                focus = editFocus,
                                selectedBlock = selectedEditBlock,
                                selectedSector = selectedEditSector,
                                onSelectBlock = { selectedEditBlock = it },
                                onSelectSector = { selectedEditSector = it },
                                onApplyBytes = ::apply
                            )
                            is StructuredDump.Ntag -> SimplePageEditor(
                                title = "Edit NTAG / Ultralight 4-byte Page",
                                itemLabel = "Page",
                                count = dump.summary.pageCount,
                                selectedIndex = selectedEditBlock.coerceIn(0, dump.summary.pageCount - 1),
                                onSelectIndex = { selectedEditBlock = it },
                                document = editable,
                                edits = edits,
                                onApply = { index, field -> applyPage(index, field, "Page") }
                            )
                            is StructuredDump.T55xx -> SimplePageEditor(
                                title = "Edit T5577 32-bit Block (4 bytes)",
                                itemLabel = "Block",
                                count = dump.summary.blocks.size,
                                selectedIndex = selectedEditBlock.coerceIn(0, dump.summary.blocks.lastIndex),
                                onSelectIndex = { selectedEditBlock = it },
                                document = editable,
                                edits = edits,
                                onApply = { index, field -> applyPage(index, field, "T5577 block") }
                            )
                            else -> RawHexBox(rawContent)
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
                        diff = compared?.takeIf { it.first == diffTarget }?.second,
                        unreadable = compared?.takeIf { it.first == diffTarget && it.second == null }?.first?.name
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
                TextButton(onClick = { leavingDraftsOut { renaming = true } }, enabled = !edited) { Text("Rename") }
                Spacer(Modifier.weight(1f))
                OutlinedButton(onClick = onShare, enabled = !edited) { Text("Export file") }
                Button(onClick = ::close) { Text("Close") }
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(bottom = 16.dp)) {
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

            edits.pending()?.let {
                Text(
                    "Typed but not applied: $it. Tap its Apply button to keep it.",
                    style = typography.labelSmall,
                    color = colorScheme.error
                )
            }
            savedCopy?.takeIf { !unsaved }?.let { copy ->
                TextButton(onClick = { onOpenCopy(copy) }) { Text("Open the copy") }
            }

            if (dirty && document != null) {
                Spacer(Modifier.height(8.dp))
                val format = document.sourceFormat
                val suggestedName = "${entry.file.nameWithoutExtension}_edited.${format.extension}"
                val cloneAction = when (structured) {
                    // there is no Gen1A blank of the 18 sector EV1 size
                    is StructuredDump.Mifare -> "cload".takeIf { document.bytes.size != 1152 }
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
                            "Unsaved edits. The original stays as it is.",
                            style = typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = colorScheme.onPrimaryContainer
                        )
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    leavingDraftsOut {
                                        if (document.hidesUnknown(format) || document.cutsSectors(format)) pendingExport = format else saveAs(format, document)
                                    }
                                },
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) { Text("Save Copy", fontSize = 12.sp) }
                            if (cloneAction != null) {
                                OutlinedButton(
                                    onClick = {
                                        leavingDraftsOut { saveAs(format, document)?.let { saved ->
                                            val identity = DumpType.identify(saved)
                                                .copy(kind = document.kind)
                                            val written = CardVault(saved.absoluteFile.parentFile!!).open(saved)
                                                .vaultFile.copy(identity = identity)
                                            pendingClone = written to cloneAction
                                        } }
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
        }
    }

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("Discard your edits?") },
            text = {
                Text(
                    "They have not been saved. ${entry.name} stays as it was." +
                        (edits.pending()?.let { " Typed but not applied: $it." } ?: "")
                )
            },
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
        val kind = document.kind.label
        Confirm(
            if (dirty) "Write without saving?" else "Write this file to a card?",
            listOfNotNull(
                "The phone writes your edited bytes, but no copy of them is kept. Save a copy first to keep them."
                    .takeIf { dirty },
                "Only the file size suggests this is a $kind dump. Writing something else damages the card's data."
                    .takeIf { loaded?.first?.identity?.isGuess == true }
            ).joinToString("\n\n"),
            confirm = "Write", dismiss = if (dirty) "Keep editing" else "Cancel",
            onDismiss = { confirmUnsavedWrite = false }
        ) {
            confirmUnsavedWrite = false
            onWriteViaPhoneNfc(entry.name, document.bytes, structured, document.unknown, document.mfuHeader)
        }
    }

    withoutDrafts?.let { action ->
        Confirm(
            "Leave out what you typed?",
            "Typed but not applied: ${edits.pending()}. Only applied changes are saved or written.",
            confirm = "Continue without it", dismiss = "Go back", onDismiss = { withoutDrafts = null }
        ) {
            withoutDrafts = null
            action()
        }
    }

    if (renaming) RenameDialog(entry.name, onDismiss = { renaming = false }) {
        renaming = false
        onRename(it)
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete ${entry.name}?") },
            text = {
                Text(
                    if (entry.isDirectory) "The folder and everything in it is removed. This cannot be undone."
                    else "The file is removed from this phone, and Tag Wallet entries that use it forget it. This " +
                        "cannot be undone."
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
            title = { Text(if (source.cutsSectors(format)) "Leave out two sectors?" else "Save with unread bytes?") },
            text = {
                Text(
                    listOfNotNull(
                        ("Flipper has no 1K EV1 card type. The file is saved as a 1K card, without sectors 16 " +
                            "and 17.").takeIf { source.cutsSectors(format) },
                        ("${source.unknown.size} bytes were never read. ${format.label} cannot mark them, so they " +
                            "are written as 00 (unread MIFARE keys as FFFFFFFFFFFF) in a file named ...-partial. " +
                            "Iceman .json and MCT .mct keep them marked.").takeIf { source.hidesUnknown(format) }
                    ).joinToString("\n\n")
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
    document: DumpDocument,
    /** Shows `??` for what was never read. */
    summary: MifareDumpSummary,
    edits: InspectorEdits,
    /** "block" or "trailer" when one of them was tapped in Inspect: it then comes first. */
    focus: String,
    selectedBlock: Int,
    selectedSector: Int,
    onSelectBlock: (Int) -> Unit,
    onSelectSector: (Int) -> Unit,
    onApplyBytes: (ByteArray, Set<Int>, String) -> Unit
) {
    val bytes = document.bytes
    val order = when (focus) {
        "block" -> listOf("block", "uid", "trailer")
        "trailer" -> listOf("trailer", "uid", "block")
        else -> listOf("uid", "trailer", "block")
    }
    order.forEachIndexed { position, part ->
        if (position > 0) Spacer(Modifier.height(10.dp))
        key(part) {
            when (part) {
                "uid" -> UidEditor(document, summary, edits, onApplyBytes)
                "trailer" -> TrailerEditor(document, summary, edits, selectedSector, onSelectSector, onApplyBytes)
                else -> BlockEditor(document, edits, bytes.size / 16, selectedBlock, onSelectBlock, onApplyBytes)
            }
        }
    }
}

@Composable
private fun EditorCard(content: @Composable ColumnScope.() -> Unit) = Surface(
    shape = RoundedCornerShape(16.dp),
    color = colorScheme.surfaceContainerLow,
    modifier = Modifier.fillMaxWidth()
) {
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
}

@Composable
private fun HexField(label: String, value: String, onValueChange: (String) -> Unit, modifier: Modifier, isError: Boolean = false) =
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        isError = isError,
        singleLine = true,
        modifier = modifier,
        textStyle = typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
    )

@Composable
private fun UidEditor(
    document: DumpDocument,
    summary: MifareDumpSummary,
    edits: InspectorEdits,
    onApplyBytes: (ByteArray, Set<Int>, String) -> Unit
) {
    val bytes = document.bytes
    val identity = remember(bytes) { DumpInspector.mifareIdentity(bytes) }
    val uidLength = identity?.uid?.size ?: 4
    val currentUid = summary.uidHex.replace(" ", "")
    val currentAtqa = summary.atqaHex.replace(" ", "")
    val uid = edits.text("uid:uid", currentUid)
    val sak = edits.text("uid:sak", summary.sakHex)
    val atqa = edits.text("uid:atqa", currentAtqa)
    val uidBytes = DumpInspector.parseHexBytes(uid, uidLength)
    val sakByte = DumpInspector.parseHexBytes(sak, 1)
    val atqaBytes = DumpInspector.parseHexBytes(atqa, 2)
    val problem = when {
        uidBytes == null -> "Enter ${uidLength * 2} hex characters for the UID."
        sakByte == null -> "The SAK is 2 hex characters, for example 08."
        atqaBytes == null -> "The ATQA is 4 hex characters."
        uidLength == 7 && (atqaBytes[0].toInt() and 0xC0 != 0x40 || atqaBytes[1].toInt() != 0) ->
            "A 7-byte card stores its ATQA low byte first, for example 4400."
        else -> null
    }
    val wrongBcc = summary.bccValid == false
    val changed = uid != currentUid || sak != summary.sakHex || atqa != currentAtqa
    val warnings = if (changed && problem == null) {
        DumpInspector.identityWarnings(uidBytes!!, sakByte!![0].toInt() and 0xFF)
    } else emptyList()
    var accepted by remember(uid, sak) { mutableStateOf(false) }

    EditorCard {
        Text(
            if (uidLength == 4) "Block 0 UID & Auto-BCC" else "Block 0 7-byte UID",
            style = typography.titleSmall,
            fontWeight = FontWeight.SemiBold
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HexField("$uidLength-byte UID", uid, { edits.type("uid:uid", it.uppercase().take(uidLength * 3 - 1), currentUid) }, Modifier.weight(2f))
            HexField("SAK", sak, { edits.type("uid:sak", it.uppercase().take(2), summary.sakHex) }, Modifier.weight(1f))
            HexField("ATQA", atqa, { edits.type("uid:atqa", it.uppercase().take(5), currentAtqa) }, Modifier.weight(1.2f))
        }
        if (wrongBcc) {
            Text(
                "The check byte (BCC) of block 0 is wrong. Apply UID writes the right one.",
                style = typography.labelSmall,
                color = colorScheme.error
            )
        }
        IrreversibleNotice(warnings, accepted) { accepted = it }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                problem ?: if (uidLength == 4) "Auto BCC: %02X".format(DumpInspector.computeBcc(uidBytes!!).toInt() and 0xFF)
                else "No BCC is stored for 7-byte UIDs",
                Modifier.weight(1f),
                fontFamily = FontFamily.Monospace,
                style = typography.labelMedium,
                color = if (problem == null) colorScheme.primary else colorScheme.error
            )
            FilledTonalButton(
                onClick = {
                    val updated = if (uidLength == 4) {
                        DumpInspector.withUpdatedUid4(bytes, uid, sak, atqa)
                    } else {
                        DumpInspector.withUpdatedUid7(bytes, uid, sak, atqa)
                    }
                    if (updated != null) {
                        val set = (0 until if (uidLength == 4) 8 else 10).toSet()
                        onApplyBytes(updated, set, "Updated Block 0 UID -> ${uid.uppercase()}")
                        edits.applied("uid:uid", "uid:sak", "uid:atqa", "b:0")
                    }
                },
                enabled = problem == null && (changed || wrongBcc) && (warnings.isEmpty() || accepted)
            ) { Text("Apply UID") }
        }
    }
}

@Composable
private fun TrailerEditor(
    document: DumpDocument,
    summary: MifareDumpSummary,
    edits: InspectorEdits,
    selectedSector: Int,
    onSelectSector: (Int) -> Unit,
    onApplyBytes: (ByteArray, Set<Int>, String) -> Unit
) {
    val bytes = document.bytes
    val safeSec = selectedSector.coerceIn(0, summary.sectors.lastIndex)
    val sector = summary.sectors[safeSec]
    val start = sector.trailerBlock * 16
    val currentAcc = sector.accessBytes.replace(" ", "")
    val keyA = edits.text("t:$safeSec:a", sector.keyA)
    val acc = edits.text("t:$safeSec:acc", currentAcc)
    val user = edits.text("t:$safeSec:gpb", sector.userByte)
    val keyB = edits.text("t:$safeSec:b", sector.keyB)

    val keyAField = document.field(start, 6, keyA)
    val accField = document.field(start + 6, 3, acc)
    val userField = document.field(start + 9, 1, user)
    val keyBField = document.field(start + 10, 6, keyB)
    // access bytes left unread are not checked: they are not being set
    val accUnread = accField != null && accField.typed.isEmpty()
    val accValid = accField != null && (
        accUnread || DumpInspector.isAccessBitsValid(
            accField.bytes[0].toInt() and 0xFF,
            accField.bytes[1].toInt() and 0xFF,
            accField.bytes[2].toInt() and 0xFF
        )
        )
    val trailerWarnings = if (accValid && !accUnread) {
        MifareAccess.writeWarnings(ByteArray(6) + accField!!.bytes + ByteArray(7))
    } else emptyList()
    var trailerAcknowledged by remember(safeSec, acc) { mutableStateOf(false) }

    EditorCard {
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
            HexField("Key A (12 hex)", keyA, { edits.type("t:$safeSec:a", it.uppercase().take(17), sector.keyA) }, Modifier.weight(1f))
            HexField("Key B (12 hex)", keyB, { edits.type("t:$safeSec:b", it.uppercase().take(17), sector.keyB) }, Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HexField("Access Bits (6 hex)", acc, { edits.type("t:$safeSec:acc", it.uppercase().take(8), currentAcc) }, Modifier.weight(2f), isError = !accValid)
            HexField("GPB", user, { edits.type("t:$safeSec:gpb", it.uppercase().take(2), sector.userByte) }, Modifier.weight(1f))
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
                    selected = acc.replace(" ", "").equals(preset.hex3, ignoreCase = true),
                    onClick = { edits.type("t:$safeSec:acc", preset.hex3, currentAcc) },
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
                when {
                    !accValid -> "Invalid access bits — blocked to prevent bricking!"
                    accUnread -> "Access bits were not read and stay ?? unless you type them."
                    else -> "Access complement check OK"
                },
                style = typography.labelSmall,
                color = if (accValid) colorScheme.primary else colorScheme.error,
                modifier = Modifier.weight(1f)
            )
            FilledTonalButton(
                onClick = {
                    val updated = bytes.copyOf()
                    keyAField!!.into(updated, start)
                    accField!!.into(updated, start + 6)
                    userField!!.into(updated, start + 9)
                    keyBField!!.into(updated, start + 10)
                    // only what differs from what was shown counts as set: a key left alone may be unread
                    val typed = listOf(keyAField, accField, userField, keyBField).flatMapTo(HashSet()) { it.typed }
                    onApplyBytes(updated, typed, "Updated Sector $safeSec trailer (Block ${sector.trailerBlock})")
                    edits.applied("t:$safeSec:a", "t:$safeSec:acc", "t:$safeSec:gpb", "t:$safeSec:b", "b:${sector.trailerBlock}")
                },
                enabled = accValid && (trailerWarnings.isEmpty() || trailerAcknowledged) &&
                    keyAField != null && keyBField != null && userField != null
            ) { Text("Apply Trailer") }
        }
    }
}

@Composable
private fun BlockEditor(
    document: DumpDocument,
    edits: InspectorEdits,
    totalBlocks: Int,
    selectedBlock: Int,
    onSelectBlock: (Int) -> Unit,
    onApplyBytes: (ByteArray, Set<Int>, String) -> Unit
) {
    val bytes = document.bytes
    val safeBlk = selectedBlock.coerceIn(0, totalBlocks - 1)
    val current = shownHex(document, safeBlk * 16, 16)
    val text = edits.text("b:$safeBlk", current)
    val field = document.field(safeBlk * 16, 16, text)
    val isTrailer = if (safeBlk < 128) safeBlk % 4 == 3 else safeBlk % 16 == 15
    // what the field says about bytes 0..9, unless it leaves some of them unread
    fun says(range: IntRange) = field != null && range.all {
        safeBlk * 16 + it in field.typed || safeBlk * 16 + it !in document.unknown
    }
    val badAccess = isTrailer && says(6..8) && !MifareAccess.hasValidComplement(field!!.bytes)
    val validBlk = field != null && !badAccess
    val blockWarnings = when {
        field == null || badAccess -> emptyList()
        isTrailer -> if (says(6..8)) MifareAccess.writeWarnings(field.bytes) else emptyList()
        safeBlk == 0 && text != current && says(0..9) -> {
            val identity = DumpInspector.mifareIdentity(field.bytes)
            if (identity == null) listOf("The BCC does not match the UID. Writing this block 0 can leave a magic card unreadable.")
            else DumpInspector.identityWarnings(identity.uid, identity.sak)
        }
        else -> emptyList()
    }
    var blockAcknowledged by remember(safeBlk, text) { mutableStateOf(false) }

    EditorCard {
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
        HexField("32 hex chars (16 bytes)", text, { edits.type("b:$safeBlk", it.uppercase().take(47), current) }, Modifier.fillMaxWidth(), isError = !validBlk)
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
                val updated = bytes.copyOf().also { field!!.into(it, safeBlk * 16) }
                onApplyBytes(updated, field!!.typed, "Updated Block $safeBlk")
                edits.applied("b:$safeBlk")
            },
            enabled = validBlk && (blockWarnings.isEmpty() || blockAcknowledged),
            modifier = Modifier.align(Alignment.End)
        ) { Text("Apply Block $safeBlk") }
    }
}

/** [length] bytes at [offset] as the fields show them. */
private fun shownHex(document: DumpDocument, offset: Int, length: Int): String =
    (offset until offset + length).joinToString("") {
        if (it in document.unknown) "??" else DumpInspector.hexCompact(document.bytes, it, 1)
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
    document: DumpDocument,
    edits: InspectorEdits,
    onApply: (Int, DumpDocument.Field) -> Unit
) {
    val current = shownHex(document, selectedIndex * 4, 4)
    val text = edits.text("p:$selectedIndex", current)
    val field = document.field(selectedIndex * 4, 4, text)

    EditorCard {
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
        HexField("8 hex chars (4 bytes)", text, { edits.type("p:$selectedIndex", it.uppercase().take(11), current) }, Modifier.fillMaxWidth(), isError = field == null)
        FilledTonalButton(
            onClick = { field?.let { onApply(selectedIndex, it) } },
            enabled = field != null,
            modifier = Modifier.align(Alignment.End)
        ) { Text("Apply $itemLabel $selectedIndex") }
    }
}

@Composable
internal fun RenameDialog(current: String, onDismiss: () -> Unit, onRename: (String) -> Unit) {
    var name by remember(current) { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename $current") },
        text = {
            OutlinedTextField(name, { name = it }, label = { Text("New name") }, singleLine = true)
        },
        confirmButton = {
            TextButton(onClick = { onRename(name.trim()) }, enabled = name.isNotBlank() && name.trim() != current) {
                Text("Rename")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
