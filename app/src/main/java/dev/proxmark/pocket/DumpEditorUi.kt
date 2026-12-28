package dev.proxmark.pocket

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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.proxmark.pocket.nativebridge.WorkspaceEntry
import dev.proxmark.pocket.tools.AccessBitsPreset
import dev.proxmark.pocket.tools.DumpDiff
import dev.proxmark.pocket.tools.DumpDiffResult
import dev.proxmark.pocket.tools.DumpExportFormat
import dev.proxmark.pocket.tools.DumpInspector
import dev.proxmark.pocket.tools.DumpInterop
import dev.proxmark.pocket.tools.MifareDumpSummary
import dev.proxmark.pocket.tools.StructuredDump
import java.io.File

private enum class InspectorTab(val label: String) {
    INSPECT("Inspect"),
    EDIT("Edit"),
    DIFF("Diff"),
    RAW("Raw")
}

@OptIn(ExperimentalMaterial3Api::class)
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
    onSaveModifiedDump: (suggestedName: String, bytes: ByteArray, cloneCommand: String?) -> String?,
    onSyncKeysToDictionary: (File) -> Int,
    onWriteViaPhoneNfc: (name: String, bytes: ByteArray, structured: StructuredDump) -> Unit = { _, _, _ -> },
    onRunCommand: (String) -> Unit
) {
    val ext = entry.file.extension.lowercase()
    var workingBytes by remember(entry.file.absolutePath, initialBytes?.size) {
        mutableStateOf(initialBytes?.copyOf())
    }
    var dirty by remember(entry.file.absolutePath) { mutableStateOf(false) }
    var statusMessage by remember(entry.file.absolutePath) { mutableStateOf<String?>(null) }

    val structured: StructuredDump? = remember(workingBytes, initialStructured) {
        workingBytes?.let { DumpInspector.inspectAnyBytes(it) } ?: initialStructured
    }

    val canEdit = workingBytes != null && structured != null && structured !is StructuredDump.FlipperRfid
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

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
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
                IconButton(onClick = onDismiss) {
                    Symbol(R.drawable.ic_close, "Close inspector")
                }
            }

            Spacer(Modifier.height(8.dp))

            // Mode chips + upstream CLI & key sync actions
            val safePath = entry.file.absolutePath.let {
                if (it.any { ch -> ch.isWhitespace() } && !it.startsWith("\"")) "\"$it\"" else it
            }
            val safeName = entry.name.let {
                if (it.any { ch -> ch.isWhitespace() } && !it.startsWith("\"")) "\"$it\"" else it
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
                if (canSyncKeys) {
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
                if (ext in listOf("bin", "eml", "json", "mfd")) {
                    AssistChip(
                        onClick = { onRunCommand("hf mf view -f $safePath") },
                        label = { Text("hf mf view") }
                    )
                    AssistChip(
                        onClick = { onRunCommand("nfc decode -f $safePath") },
                        label = { Text("nfc decode") }
                    )
                }
                if (ext == "trace") {
                    AssistChip(
                        onClick = { onRunCommand("trace load -f $safePath") },
                        label = { Text("trace load") }
                    )
                }
                if (ext == "lua" || ext == "cmd") {
                    AssistChip(
                        onClick = { onRunCommand("script run $safeName") },
                        label = { Text("script run") }
                    )
                }
            }

            // Cross-format Export / Convert chips (Iceman JSON, Flipper .nfc, MCT .mct, .bin, .eml)
            val currentBytes = workingBytes
            if (currentBytes != null && structured != null && structured !is StructuredDump.FlipperRfid) {
                Spacer(Modifier.height(6.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text("Save as:", style = typography.labelSmall, color = colorScheme.onSurfaceVariant)
                    val formats = remember(structured) {
                        when (structured) {
                            is StructuredDump.Mifare -> listOf(
                                DumpExportFormat.BIN,
                                DumpExportFormat.ICEMAN_JSON,
                                DumpExportFormat.FLIPPER_NFC,
                                DumpExportFormat.MCT,
                                DumpExportFormat.EML
                            )
                            is StructuredDump.Ntag -> listOf(
                                DumpExportFormat.BIN,
                                DumpExportFormat.ICEMAN_JSON,
                                DumpExportFormat.FLIPPER_NFC,
                                DumpExportFormat.EML
                            )
                            is StructuredDump.T55xx -> listOf(
                                DumpExportFormat.BIN,
                                DumpExportFormat.ICEMAN_JSON
                            )
                            is StructuredDump.FlipperRfid -> emptyList()
                        }
                    }
                    formats.forEach { fmt ->
                        AssistChip(
                            onClick = {
                                val exported = DumpInterop.exportBytes(currentBytes, fmt)
                                if (exported != null) {
                                    val stem = entry.file.nameWithoutExtension
                                    val outName = if (dirty) "${stem}_edited.${fmt.extension}" else "$stem.${fmt.extension}"
                                    val saved = onSaveModifiedDump(outName, exported, null)
                                    dirty = dirty && saved == null
                                    statusMessage = if (saved != null) "Saved $saved to Vault." else "Could not save $outName."
                                }
                            },
                            label = { Text(fmt.label, fontSize = 11.sp) }
                        )
                    }
                    if (structured is StructuredDump.Mifare || structured is StructuredDump.Ntag) {
                        AssistChip(
                            onClick = { onWriteViaPhoneNfc(entry.name, currentBytes, structured) },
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

            if (dirty && workingBytes != null) {
                Spacer(Modifier.height(8.dp))
                val outExt = if (ext == "eml") "eml" else "bin"
                val suggestedName = "${entry.file.nameWithoutExtension}_edited.$outExt"
                val cloneCmdTemplate: String? = when (structured) {
                    is StructuredDump.Mifare -> {
                        val size = when (structured.totalBytes) {
                            320 -> "--mini "
                            2048 -> "--2k "
                            4096 -> "--4k "
                            else -> ""
                        }
                        "hf mf cload $size-f $suggestedName"
                    }
                    is StructuredDump.Ntag -> "hf mfu restore -f $suggestedName"
                    is StructuredDump.T55xx -> "lf t55xx restore -f $suggestedName"
                    else -> null
                }
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = colorScheme.primaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(10.dp)) {
                        Text(
                            "Unsaved dump edits — save as $suggestedName in Vault",
                            style = typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = colorScheme.onPrimaryContainer
                        )
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    val payload = if (outExt == "eml") {
                                        DumpInspector.toEmlString(
                                            workingBytes!!,
                                            if (structured is StructuredDump.Mifare) 16 else 4
                                        ).toByteArray(Charsets.UTF_8)
                                    } else {
                                        workingBytes!!
                                    }
                                    val saved = onSaveModifiedDump(suggestedName, payload, null)
                                    dirty = saved == null
                                    statusMessage = if (saved != null) "Saved $saved to Vault." else "Could not save $suggestedName."
                                },
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) { Text("Save Copy", fontSize = 12.sp) }
                            if (cloneCmdTemplate != null) {
                                OutlinedButton(
                                    onClick = {
                                        val payload = if (outExt == "eml") {
                                            DumpInspector.toEmlString(
                                                workingBytes!!,
                                                if (structured is StructuredDump.Mifare) 16 else 4
                                            ).toByteArray(Charsets.UTF_8)
                                        } else {
                                            workingBytes!!
                                        }
                                        onSaveModifiedDump(suggestedName, payload, cloneCmdTemplate)
                                    },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                ) { Text("Save & Clone", fontSize = 12.sp) }
                            }
                        }
                    }
                }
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
                    val bytes = workingBytes
                    if (bytes == null || structured == null) {
                        RawHexBox(rawContent)
                    } else {
                        when (structured) {
                            is StructuredDump.Mifare -> MifareDumpEditor(
                                bytes = bytes,
                                summary = structured.summary,
                                selectedBlock = selectedEditBlock,
                                selectedSector = selectedEditSector,
                                onSelectBlock = { selectedEditBlock = it },
                                onSelectSector = { selectedEditSector = it },
                                onApplyBytes = { next, msg ->
                                    workingBytes = next
                                    dirty = true
                                    statusMessage = msg
                                }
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
                                        workingBytes = updated
                                        dirty = true
                                        statusMessage = "Updated Page $idx -> ${hex.uppercase()}"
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
                                        workingBytes = updated
                                        dirty = true
                                        statusMessage = "Updated T5577 Block $idx -> ${hex.uppercase()}"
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
                    val liveRaw = if (dirty && workingBytes != null) {
                        DumpInspector.toEmlString(workingBytes!!, 16)
                    } else rawContent
                    RawHexBox(liveRaw)
                }
            }

            Spacer(Modifier.height(14.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TextButton(onClick = onDelete) {
                    Text("Delete", color = colorScheme.error)
                }
                Spacer(Modifier.weight(1f))
                OutlinedButton(onClick = onShare) { Text("Export file") }
                Button(onClick = onDismiss) { Text("Close") }
            }
        }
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
    onApplyBytes: (ByteArray, String) -> Unit
) {
    var uidInput by remember(bytes) { mutableStateOf(DumpInspector.hexCompact(bytes, 0, 4)) }
    var sakInput by remember(bytes) { mutableStateOf(summary.sakHex) }
    var atqaInput by remember(bytes) { mutableStateOf(summary.atqaHex.replace(" ", "")) }
    val previewUidBytes = DumpInspector.parseHexBytes(uidInput, 4)
    val previewBcc = previewUidBytes?.let { "%02X".format(DumpInspector.computeBcc(it).toInt() and 0xFF) }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Block 0 UID & Auto-BCC", style = typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = uidInput,
                    onValueChange = { uidInput = it.uppercase().take(11) },
                    label = { Text("4-byte UID") },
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
                    onValueChange = { atqaInput = it.uppercase().take(4) },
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
                    if (previewBcc != null) "Auto BCC: $previewBcc" else "Enter 8 hex chars for 4-byte UID",
                    fontFamily = FontFamily.Monospace,
                    style = typography.labelMedium,
                    color = if (previewBcc != null) colorScheme.primary else colorScheme.error
                )
                FilledTonalButton(
                    onClick = {
                        val updated = DumpInspector.withUpdatedUid4(bytes, uidInput, sakInput, atqaInput)
                        if (updated != null) {
                            onApplyBytes(updated, "Updated Block 0 UID -> ${uidInput.uppercase()} (BCC $previewBcc)")
                        }
                    },
                    enabled = previewUidBytes != null
                ) { Text("Apply UID") }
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
                    onValueChange = { keyAInput = it.uppercase().take(12) },
                    label = { Text("Key A (12 hex)") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    textStyle = typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                )
                OutlinedTextField(
                    value = keyBInput,
                    onValueChange = { keyBInput = it.uppercase().take(12) },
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
                            onApplyBytes(updated, "Updated Sector $safeSec trailer (Block ${sector.trailerBlock})")
                        }
                    },
                    enabled = accValid &&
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
    val validBlk = DumpInspector.parseHexBytes(blkHex, 16) != null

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
            FilledTonalButton(
                onClick = {
                    val updated = DumpInspector.withUpdatedBlock(bytes, safeBlk, blkHex)
                    if (updated != null) {
                        onApplyBytes(updated, "Updated Block $safeBlk")
                    }
                },
                enabled = validBlk,
                modifier = Modifier.align(Alignment.End)
            ) { Text("Apply Block $safeBlk") }
        }
    }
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
