package dev.proxmark.pocket

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.tools.ScriptEntry
import dev.proxmark.pocket.tools.ScriptKind
import dev.proxmark.pocket.tools.ScriptLibrary
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val SCRIPT_WARNING =
    "A script can do anything the reader can, including writing to, wiping or flashing what is on it. " +
        "Run it only if you know what it does; View Source shows its code."

/** Scripts are source code; nothing bundled or hand-written comes close to this. Caps the import
 *  read so a mis-tapped multi-gigabyte file can't be pulled fully into memory. */
private const val MAX_SCRIPT_IMPORT_BYTES = 2L * 1024L * 1024L // 2 MiB

/**
 * Replaces the old `ScriptRunSheet` (see ToolsDialogs.kt) for the one call site in ToolsScreen.kt.
 * "Run -h" is offered only where the script says it handles `-h`. The client runs a `.cmd` file
 * whatever its arguments are, and some Lua and Python scripts have no help option, so for those
 * `-h` would simply run them. Every kind gets a source viewer that runs nothing.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ScriptActionSheet(
    model: PocketModel,
    scriptName: String,
    onDismiss: () -> Unit,
    /** [helpOnly] is set for "Run -h" of a script known to only print its help then. */
    onRun: (args: String, helpOnly: Boolean) -> Unit
) {
    val context = LocalContext.current
    val kind = remember(scriptName) { ScriptLibrary.kindForFileName(scriptName) }
    val entry = remember(scriptName, model.luaScripts, model.cmdScripts, model.pyScripts) {
        kind?.let { ScriptLibrary.resolve(context, it, scriptName) }
    }
    val hasHelp = remember(entry) {
        entry != null && Pm3Resources.scriptHasHelp(scriptName, ScriptLibrary.readSource(entry))
    }
    var showSource by rememberSaveable(scriptName) { mutableStateOf(false) }
    var args by rememberSaveable(scriptName) { mutableStateOf("") }
    var confirmDelete by remember(scriptName) { mutableStateOf(false) }
    // a sheet brought back after the app was away, for a script that has gone since
    if (entry == null) {
        Gone(model, scriptName, onDismiss)
        return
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
                Text(scriptName, Modifier.weight(1f), fontFamily = FontFamily.Monospace, style = typography.titleLarge)
                Text(
                    if (entry?.isUserScript == true) "Imported" else "Bundled",
                    style = typography.labelSmall,
                    color = if (entry?.isUserScript == true) colorScheme.secondary else colorScheme.onSurfaceVariant
                )
            }
            val about = remember(entry) {
                ScriptLibrary.description(entry.kind, runCatching { ScriptLibrary.readSource(entry) }.getOrDefault(""))
            }
            if (about.isNotEmpty()) Text(about, style = typography.bodyMedium)
            if (showSource) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Color(0xFF1A1614),
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp)
                ) {
                    Text(
                        remember(entry) { entry?.let { runCatching { ScriptLibrary.readSource(it) }.getOrNull() } }
                            ?: "Source not found.",
                        Modifier
                            .padding(10.dp)
                            .verticalScroll(rememberScrollState()),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = Color(0xFFBFBFBF)
                    )
                }
            } else {
                Text(
                    when {
                        kind?.supportsHelpArgument != true ->
                            "Cmd scripts run every command in the file and take no arguments. View the source first."
                        hasHelp -> "Pass optional script arguments below, or view its source first."
                        else -> "This script has no help option, so passing -h would run it. View its source first."
                    },
                    style = typography.bodySmall,
                    color = colorScheme.onSurfaceVariant
                )
                if (kind?.supportsHelpArgument == true) OutlinedTextField(
                    value = args,
                    onValueChange = { args = it },
                    label = { Text("Arguments (optional)") },
                    placeholder = { if (hasHelp) Text("-h", fontFamily = FontFamily.Monospace) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = { showSource = !showSource }, modifier = Modifier.weight(1f)) {
                    Text(if (showSource) "Hide Source" else "View Source")
                }
                if (!showSource) {
                    if (hasHelp) {
                        OutlinedButton(onClick = { onRun("-h", true) }, modifier = Modifier.weight(1f)) { Text("Run -h") }
                    }
                    Button(onClick = { onRun(args.trim(), false) }, modifier = Modifier.weight(1f)) { Text("Run") }
                }
            }
            if (entry?.isUserScript == true) {
                TextButton(
                    onClick = { confirmDelete = true },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.textButtonColors(contentColor = colorScheme.error)
                ) {
                    Symbol(R.drawable.ic_delete_outline, tint = colorScheme.error)
                    Spacer(Modifier.width(6.dp))
                    Text("Delete Imported Script")
                }
            }
        }
    }

    if (confirmDelete) {
        val toDelete = entry
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete $scriptName?") },
            text = { Text("This removes only your imported copy. Bundled scripts can't be deleted.") },
            confirmButton = {
                TextButton(onClick = {
                    if (toDelete != null) ScriptLibrary.deleteUserScript(context, toDelete)
                    model.refreshResourcesState(force = true)
                    confirmDelete = false
                    onDismiss()
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } }
        )
    }
}

/** "Import script" button: picks a `.lua`/`.py`/`.cmd` file and copies it into the matching
 *  user script folder, sanitizing its name so `script run` can always reach it (no whitespace —
 *  the client's parser splits a script name on the first space it finds). */
@Composable
internal fun ImportScriptButton(model: PocketModel, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var importError by remember { mutableStateOf<String?>(null) }
    var importNotice by remember { mutableStateOf<String?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val name = queryDisplayName(context, uri) ?: uri.lastPathSegment.orEmpty()
        if (ScriptLibrary.kindForFileName(name) == null) {
            importError = "Pick a .lua, .py or .cmd file."
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            val bytes = withContext(Dispatchers.IO) { readBoundedBytes(context, uri, MAX_SCRIPT_IMPORT_BYTES) }
            if (bytes == null) {
                importError = "Couldn't read $name (scripts must be under ${MAX_SCRIPT_IMPORT_BYTES / (1024 * 1024)} MB)."
                return@launch
            }
            val saved = ScriptLibrary.importIntoUserDir(context, name, bytes)
            importError = if (saved == null) "Couldn't import $name." else null
            importNotice = saved?.let {
                if (it.relativePath == name) "${it.relativePath} is in the ${it.kind.label} list."
                else "$name was saved as ${it.relativePath}: spaces and other characters are not allowed, " +
                    "and an existing script is not overwritten."
            }
            model.refreshResourcesState(force = true)
        }
    }
    TextButton(
        onClick = { launcher.launchOr(arrayOf("*/*")) { importError = NO_FILE_PICKER } },
        modifier = modifier
    ) { Text("Import Script") }
    importNotice?.let { message ->
        AlertDialog(
            onDismissRequest = { importNotice = null },
            title = { Text("Script imported") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { importNotice = null }) { Text("OK") } }
        )
    }
    importError?.let { message ->
        AlertDialog(
            onDismissRequest = { importError = null },
            title = { Text("Import failed") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { importError = null }) { Text("OK") } }
        )
    }
}

/** Reads at most [maxBytes] from [uri], returning null (rather than a silently truncated script)
 *  if the file is bigger than that. Blocking I/O: always call this off the main thread. */
private fun readBoundedBytes(context: android.content.Context, uri: android.net.Uri, maxBytes: Long): ByteArray? = runCatching {
    context.contentResolver.openInputStream(uri)?.use { input ->
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(chunk)
            if (n <= 0) break
            total += n
            if (total > maxBytes) return@runCatching null
            out.write(chunk, 0, n)
        }
        out.toByteArray()
    }
}.getOrNull()

private fun queryDisplayName(context: android.content.Context, uri: android.net.Uri): String? =
    runCatching {
        context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
        }
    }.getOrNull()
