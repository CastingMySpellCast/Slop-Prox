package dev.proxmark.pocket

import androidx.compose.ui.platform.LocalContext
import android.text.format.DateUtils
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.proxmark.pocket.ui.Confirm
import dev.proxmark.pocket.tools.KeyDictionaryStore
import dev.proxmark.pocket.tools.KeyDictionarySummary
import dev.proxmark.pocket.tools.ParsedDictionary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class VaultTab(val label: String) {
    FILES("Workspace Files"),
    DICTS("Key Dictionaries")
}

internal fun LazyListScope.vaultSectionItems(
    model: PocketModel,
    vaultTab: VaultTab,
    onSelectTab: (VaultTab) -> Unit,
    pickImportFile: () -> Unit,
    onCreateDict: () -> Unit,
    onEditDict: (KeyDictionarySummary) -> Unit
) {
    model.vaultNotice?.let { notice ->
        item(key = "vault_notice", contentType = "vault_notice") {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = colorScheme.secondaryContainer,
                modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp)
            ) {
                Row(Modifier.padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        notice,
                        Modifier.weight(1f).padding(vertical = 8.dp),
                        style = typography.bodySmall,
                        color = colorScheme.onSecondaryContainer
                    )
                    TextButton(onClick = { model.vaultNotice = null }) { Text("OK") }
                }
            }
        }
    }

    item(key = "vault_tabs", contentType = "vault_tabs") {
        // capped, or "Dictionaries" breaks mid-word in half of a narrow phone
        CappedTextScale(1.3f) {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
            VaultTab.entries.forEachIndexed { idx, tab ->
                SegmentedButton(
                    selected = vaultTab == tab,
                    onClick = { onSelectTab(tab) },
                    shape = SegmentedButtonDefaults.itemShape(idx, VaultTab.entries.size),
                    icon = {}
                ) {
                    Text(tab.label, textAlign = TextAlign.Center)
                }
            }
        }
        }
    }

    if (vaultTab == VaultTab.FILES) {
        item(key = "vault_files_bar", contentType = "vault_bar") {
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
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
                FilledTonalButton(onClick = { model.importingKeys = false; pickImportFile() }) {
                    Text("Import")
                }
            }
        }

        val entries = model.workspaceEntries
        if (entries.isEmpty()) {
            item(key = "vault_files_empty", contentType = "empty") {
                EmptyToolsCard(
                    "Folder is empty",
                    "Saved tag dumps (.bin/.json/.eml), traces (.trace), keys, and imported files appear here."
                )
            }
        } else {
            itemsIndexed(
                items = entries,
                key = { _, e -> "wf_${e.relativePath}" },
                contentType = { _, _ -> "vault_file" }
            ) { idx, entry ->
                Surface(
                    onClick = { model.previewWorkspaceEntry(entry) },
                    shape = groupShape(idx, entries.size),
                    color = colorScheme.surfaceContainerLowest,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 3.dp)
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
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
                                if (entry.isDirectory) "Directory" else formatBytes(entry.sizeBytes) + " · " +
                                    DateUtils.formatDateTime(
                                        LocalContext.current, entry.lastModified,
                                        DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH
                                    ),
                                style = typography.bodySmall,
                                color = colorScheme.onSurfaceVariant
                            )
                        }
                        Symbol(R.drawable.ic_chevron_right, tint = colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    } else {
        val dicts = model.keyDictionarySummaries
        item(key = "vault_dicts_bar", contentType = "vault_bar") {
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
                        "Manage MIFARE (12 hex), T5577 (8 hex), iCLASS (16 hex), AES-128 (32 hex) or 3DES (48 hex) keylists.",
                        style = typography.bodySmall,
                        color = colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.width(8.dp))
                Column(horizontalAlignment = Alignment.End) {
                    FilledTonalButton(onClick = onCreateDict) {
                        Text("New .dic")
                    }
                    OutlinedButton(onClick = { model.importingKeys = true; pickImportFile() }) {
                        Text("Import")
                    }
                }
            }
        }

        if (dicts.isEmpty()) {
            item(key = "vault_dicts_empty", contentType = "empty") {
                EmptyToolsCard(
                    "No dictionaries yet",
                    "Tap New .dic to create a custom key dictionary, or wait for bundled Iceman dictionaries to unpack."
                )
            }
        } else {
            itemsIndexed(
                items = dicts,
                key = { _, d -> "dic_${d.file.absolutePath}" },
                contentType = { _, _ -> "vault_dict" }
            ) { idx, dict ->
                Surface(
                    onClick = { onEditDict(dict) },
                    shape = groupShape(idx, dicts.size),
                    color = colorScheme.surfaceContainerLowest,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 3.dp)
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CreateDictionarySheet(
    onDismiss: () -> Unit,
    existingNames: Set<String> = emptySet(),
    onCreate: (name: String, initialKeys: String) -> Unit
) {
    var name by rememberSaveable {
        mutableStateOf(
            generateSequence(1) { it + 1 }
                .map { if (it == 1) "custom_keys" else "custom_keys_$it" }
                .first { it !in existingNames }
        )
    }
    val fileName = KeyDictionaryStore.sanitizeDictionaryName(name)
    val unusable = name.isNotBlank() && fileName.isEmpty()
    val taken = fileName in existingNames
    var keys by rememberSaveable { mutableStateOf("FFFFFFFFFFFF\nA0A1A2A3A4A5\nD3F7D3F7D3F7") }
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
                isError = taken || unusable,
                supportingText = if (taken) {
                    { Text("A dictionary with this name exists. Open it to add keys.") }
                } else if (unusable) {
                    { Text("Use letters A-Z or digits in the name.") }
                } else null,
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
                    enabled = fileName.isNotEmpty() && !taken,
                    modifier = Modifier.weight(1f)
                ) { Text("Create") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun KeyDictionaryEditorSheet(
    summary: KeyDictionarySummary,
    onDismiss: () -> Unit,
    onAddKeys: (String, (Pair<Int, List<String>>?) -> Unit) -> Unit,
    onRemoveKey: (String, () -> Unit) -> Unit,
    onUseWithAutopwn: () -> Unit,
    onRename: (String) -> Unit = {},
    onDelete: () -> Unit = {}
) {
    var renaming by remember(summary.file.absolutePath) { mutableStateOf(false) }
    var deleting by remember(summary.file.absolutePath) { mutableStateOf(false) }
    if (renaming) RenameDialog(summary.file.name, onDismiss = { renaming = false }) {
        renaming = false
        onRename(it)
    }
    if (deleting) Confirm(
        "Delete ${summary.file.name}?", "The dictionary is removed from this phone. This cannot be undone.",
        confirm = "Delete", dismiss = "Keep", danger = true, onDismiss = { deleting = false }
    ) {
        deleting = false
        onDelete()
    }
    var addInput by rememberSaveable(summary.file.absolutePath) { mutableStateOf("") }
    var filter by remember(summary.file.absolutePath) { mutableStateOf("") }
    var feedback by remember(summary.file.absolutePath) { mutableStateOf<String?>(null) }
    var reloadNonce by remember(summary.file.absolutePath) { mutableIntStateOf(0) }
    var removing by remember(summary.file.absolutePath) { mutableStateOf<String?>(null) }

    // Parse `.dic` file asynchronously on Dispatchers.IO so huge dictionaries never stutter the sheet open.
    val parsed by produceState(
        initialValue = ParsedDictionary(emptyList(), emptyList()),
        summary.file.absolutePath,
        reloadNonce
    ) {
        value = withContext(Dispatchers.IO) { KeyDictionaryStore.read(summary.file) }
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
                .fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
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
                // autopwn takes MIFARE Classic keys only
                if (parsed.keys.any { it.length == 12 }) {
                    val connect = LocalConnectReader.current
                    FilledTonalButton(onClick = connect ?: onUseWithAutopwn) {
                        Text(if (connect != null) "Connect" else "Autopwn card", fontSize = 12.sp)
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { renaming = true }) { Text("Rename") }
                TextButton(onClick = { deleting = true }) { Text("Delete", color = colorScheme.error) }
            }

            if (parsed.keys.any { it.length == 12 }) {
                Text(
                    "Autopwn card reads the MIFARE Classic card on the antenna, trying these keys first.",
                    style = typography.labelSmall,
                    color = colorScheme.onSurfaceVariant
                )
            }

            OutlinedTextField(
                value = addInput,
                onValueChange = { addInput = it.uppercase() },
                label = { Text("Add hex key(s) — 8 to 48 hex chars") },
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
                        val typed = addInput
                        onAddKeys(typed) { result ->
                            reloadNonce++
                            // what could not be saved stays in the field
                            feedback = if (result == null) "Could not save to ${summary.file.name}." else {
                                val (added, rejected) = result
                                if (addInput == typed) addInput = ""
                                "Added $added key(s)." +
                                    if (rejected.isEmpty()) "" else " Skipped invalid: ${rejected.take(3).joinToString()}"
                            }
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
                if (visibleKeys.isEmpty()) {
                    Box(Modifier.padding(14.dp)) {
                        Text(
                            "No keys match.",
                            style = typography.bodySmall,
                            color = colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    LazyColumn(
                        contentPadding = PaddingValues(10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        items(visibleKeys, key = { it }) { key ->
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
                                    onClick = { removing = key }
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
                    }
                }
            }

            OutlinedButton(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth()
            ) { Text("Done") }
            removing?.let { key ->
                Confirm(
                    "Remove this key?",
                    "$key is taken out of ${summary.name}.dic.",
                    confirm = "Remove", dismiss = "Keep", onDismiss = { removing = null }
                ) {
                    removing = null
                    onRemoveKey(key) { reloadNonce++ }
                }
            }
        }
    }
}
