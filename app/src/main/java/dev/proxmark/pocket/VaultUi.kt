package dev.proxmark.pocket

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
import dev.proxmark.pocket.tools.KeyDictionaryStore
import dev.proxmark.pocket.tools.KeyDictionarySummary
import java.io.File

private enum class VaultTab(val label: String) {
    FILES("Workspace Files"),
    DICTS("Key Dictionaries")
}

@Composable
internal fun VaultSection(
    model: PocketModel,
    pickImportFile: () -> Unit
) {
    var vaultTab by remember { mutableStateOf(VaultTab.FILES) }
    var editingDict by remember { mutableStateOf<KeyDictionarySummary?>(null) }
    var creatingDict by remember { mutableStateOf(false) }

    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
        VaultTab.entries.forEachIndexed { idx, tab ->
            SegmentedButton(
                selected = vaultTab == tab,
                onClick = {
                    vaultTab = tab
                    model.refreshResourcesState()
                },
                shape = SegmentedButtonDefaults.itemShape(idx, VaultTab.entries.size),
                icon = {}
            ) {
                Text(tab.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }

    if (vaultTab == VaultTab.FILES) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (model.workspacePath.isNotEmpty()) {
                IconButton(onClick = model::navigateWorkspaceUp) {
                    Symbol(R.drawable.ic_arrow_back, "Up folder")
                }
            }
            Text(
                "~/.proxmark3/" + model.workspacePath,
                Modifier.weight(1f),
                fontFamily = FontFamily.Monospace,
                style = typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            FilledTonalButton(onClick = pickImportFile) {
                Text("Import")
            }
        }

        val entries = model.workspaceEntries
        if (entries.isEmpty()) {
            EmptyToolsCard(
                "Folder is empty",
                "Saved tag dumps (.bin/.json/.eml), traces (.trace), keys, and imported files appear here."
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                entries.forEachIndexed { idx, entry ->
                    Surface(
                        onClick = { model.previewWorkspaceEntry(entry) },
                        shape = groupShape(idx, entries.size),
                        color = colorScheme.surfaceContainerLowest
                    ) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 13.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Symbol(
                                if (entry.isDirectory) R.drawable.ic_folder else R.drawable.ic_memory,
                                tint = if (entry.isDirectory) colorScheme.primary else colorScheme.onSurfaceVariant
                            )
                            Column(
                                Modifier
                                    .weight(1f)
                                    .padding(horizontal = 12.dp)
                            ) {
                                Text(
                                    entry.name,
                                    fontFamily = FontFamily.Monospace,
                                    style = typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    if (entry.isDirectory) "Directory" else formatBytes(entry.sizeBytes),
                                    style = typography.bodySmall,
                                    color = colorScheme.onSurfaceVariant
                                )
                            }
                            Symbol(R.drawable.ic_chevron_right, tint = colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    } else {
        // Key Dictionary Manager (.dic files inside ~/.proxmark3/dictionaries/)
        val dicts = model.keyDictionarySummaries
        Row(
            Modifier
                .fillMaxWidth()
                .padding(bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "${dicts.size} Key Dictionaries (.dic)",
                    style = typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    "Manage MIFARE (12 hex), T5577 (8 hex), iCLASS (16 hex), or AES-128 (32 hex) keylists.",
                    style = typography.bodySmall,
                    color = colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.width(8.dp))
            FilledTonalButton(onClick = { creatingDict = true }) {
                Text("New .dic")
            }
        }

        if (dicts.isEmpty()) {
            EmptyToolsCard(
                "No dictionaries yet",
                "Tap New .dic to create a custom key dictionary, or wait for bundled Iceman dictionaries to unpack."
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                dicts.forEachIndexed { idx, dict ->
                    Surface(
                        onClick = { editingDict = dict },
                        shape = groupShape(idx, dicts.size),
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
                                    "${dict.name}.dic",
                                    fontFamily = FontFamily.Monospace,
                                    style = typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    "${dict.keyCount} keys" + if (dict.sampleKeys.isNotEmpty()) {
                                        "  ·  ${dict.sampleKeys.take(2).joinToString(", ")}"
                                    } else "",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    color = colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Symbol(R.drawable.ic_chevron_right, tint = colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }

    if (creatingDict) {
        CreateDictionarySheet(
            onDismiss = { creatingDict = false },
            onCreate = { name, initialKeys ->
                val created = model.createKeyDictionary(name, initialKeys)
                creatingDict = false
                if (created != null) {
                    editingDict = model.keyDictionarySummaries.firstOrNull { it.file.absolutePath == created.absolutePath }
                }
            }
        )
    }

    editingDict?.let { dict ->
        KeyDictionaryEditorSheet(
            summary = dict,
            onDismiss = { editingDict = null },
            onAddKeys = { rawKeys ->
                val result = model.addKeysToDictionary(dict.file, rawKeys)
                editingDict = model.keyDictionarySummaries.firstOrNull { it.file.absolutePath == dict.file.absolutePath }
                result
            },
            onRemoveKey = { key ->
                model.removeKeyFromDictionary(dict.file, key)
                editingDict = model.keyDictionarySummaries.firstOrNull { it.file.absolutePath == dict.file.absolutePath }
            },
            onUseWithAutopwn = {
                editingDict = null
                model.runTerminalCommand("hf mf autopwn -f ${dict.name}", switchToTerminal = true)
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CreateDictionarySheet(
    onDismiss: () -> Unit,
    onCreate: (name: String, initialKeys: String) -> Unit
) {
    var name by remember { mutableStateOf("custom_keys") }
    var keys by remember { mutableStateOf("FFFFFFFFFFFF\nA0A1A2A3A4A5\nD3F7D3F7D3F7") }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Create Key Dictionary", style = typography.headlineSmall)
            Text(
                "Saved under ~/.proxmark3/dictionaries/ so `hf mf autopwn -f <name>` and `lf t55xx chk -f <name>` find it automatically.",
                style = typography.bodySmall,
                color = colorScheme.onSurfaceVariant
            )
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Dictionary name (.dic)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                textStyle = typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
            )
            OutlinedTextField(
                value = keys,
                onValueChange = { keys = it },
                label = { Text("Initial hex keys (one per line)") },
                minLines = 3,
                maxLines = 6,
                modifier = Modifier.fillMaxWidth(),
                textStyle = typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(onClick = onDismiss, modifier = Modifier.weight(1f)) { Text("Cancel") }
                Button(
                    onClick = { onCreate(name, keys) },
                    enabled = name.isNotBlank(),
                    modifier = Modifier.weight(1f)
                ) { Text("Create") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun KeyDictionaryEditorSheet(
    summary: KeyDictionarySummary,
    onDismiss: () -> Unit,
    onAddKeys: (String) -> Pair<Int, List<String>>,
    onRemoveKey: (String) -> Unit,
    onUseWithAutopwn: () -> Unit
) {
    var addInput by remember(summary.file.absolutePath) { mutableStateOf("") }
    var filter by remember(summary.file.absolutePath) { mutableStateOf("") }
    var feedback by remember(summary.file.absolutePath) { mutableStateOf<String?>(null) }
    var reloadNonce by remember(summary.file.absolutePath) { mutableIntStateOf(0) }

    val parsed = remember(summary.file.absolutePath, summary.keyCount, reloadNonce) {
        KeyDictionaryStore.read(summary.file)
    }
    val visibleKeys = remember(parsed.keys, filter) {
        val q = filter.trim().uppercase()
        if (q.isEmpty()) parsed.keys else parsed.keys.filter { it.contains(q) }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "${summary.name}.dic",
                        fontFamily = FontFamily.Monospace,
                        style = typography.titleLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        "${parsed.keys.size} valid keys",
                        style = typography.labelMedium,
                        color = colorScheme.onSurfaceVariant
                    )
                }
                FilledTonalButton(onClick = onUseWithAutopwn) {
                    Text("Autopwn", fontSize = 12.sp)
                }
            }

            OutlinedTextField(
                value = addInput,
                onValueChange = { addInput = it.uppercase() },
                label = { Text("Add hex key(s) — 8, 12, 16, or 32 hex chars") },
                placeholder = { Text("A0A1A2A3A4A5 (comma or newline separated)", fontFamily = FontFamily.Monospace) },
                minLines = 1,
                maxLines = 3,
                modifier = Modifier.fillMaxWidth(),
                textStyle = typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
            )
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    feedback ?: "Duplicates are skipped automatically.",
                    Modifier.weight(1f),
                    style = typography.labelSmall,
                    color = colorScheme.onSurfaceVariant
                )
                Button(
                    onClick = {
                        val (added, rejected) = onAddKeys(addInput)
                        reloadNonce++
                        addInput = ""
                        feedback = buildString {
                            append("Added $added key(s).")
                            if (rejected.isNotEmpty()) append(" Skipped invalid: ${rejected.take(3).joinToString()}")
                        }
                    },
                    enabled = addInput.isNotBlank()
                ) { Text("Add Keys") }
            }

            if (parsed.keys.size > 12) {
                OutlinedTextField(
                    value = filter,
                    onValueChange = { filter = it },
                    label = { Text("Filter keys…") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                )
            }

            Surface(
                shape = RoundedCornerShape(14.dp),
                color = colorScheme.surfaceContainerLow,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 100.dp, max = 260.dp)
            ) {
                Column(
                    Modifier
                        .padding(10.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (visibleKeys.isEmpty()) {
                        Text(
                            "No keys match.",
                            style = typography.bodySmall,
                            color = colorScheme.onSurfaceVariant
                        )
                    } else {
                        visibleKeys.take(200).forEach { key ->
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    key,
                                    Modifier.weight(1f),
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp
                                )
                                IconButton(
                                    onClick = {
                                        onRemoveKey(key)
                                        reloadNonce++
                                    },
                                    modifier = Modifier.size(30.dp)
                                ) {
                                    Symbol(
                                        R.drawable.ic_delete_outline,
                                        "Remove key $key",
                                        modifier = Modifier.size(16.dp),
                                        tint = colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                        if (visibleKeys.size > 200) {
                            Text(
                                "… showing first 200 of ${visibleKeys.size} keys (filter above to narrow)",
                                style = typography.labelSmall,
                                color = colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            OutlinedButton(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth()
            ) { Text("Done") }
        }
    }
}
