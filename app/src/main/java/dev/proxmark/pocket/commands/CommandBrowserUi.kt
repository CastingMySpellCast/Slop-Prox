package dev.proxmark.pocket.commands

import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.proxmark.pocket.FileStaging
import dev.proxmark.pocket.NO_FILE_PICKER
import dev.proxmark.pocket.Page
import dev.proxmark.pocket.PocketModel
import dev.proxmark.pocket.R
import dev.proxmark.pocket.Symbol
import dev.proxmark.pocket.launchOr
import dev.proxmark.pocket.nativebridge.Pm3Resources
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Every command of the client, with a form for its options. */
@Composable
fun CommandBrowserDialog(model: PocketModel, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = colorScheme.surface) {
            CommandBrowser(model, model.commandBrowser, onDismiss)
        }
    }
}

@Composable
internal fun CommandBrowser(model: PocketModel, state: CommandBrowserState, onClose: () -> Unit) {
    LaunchedEffect(Unit) { state.load(model.session) }
    DisposableEffect(Unit) { onDispose { state.invalidateDevice() } }
    LaunchedEffect(model.connected, model.isPm5, model.demo, model.busy) {
        if (!model.busy) state.refreshDevice(model.session, model.connected, model.isPm5, model.demo)
    }
    BackHandler(state.canGoBack) { state.back() }

    val catalog = state.catalog
    val selected = state.selected
    Column(
        Modifier
            .fillMaxSize()
            .imePadding()
            .padding(horizontal = 14.dp)
            .testTag("command_browser")
    ) {
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (state.canGoBack) {
                IconButton(onClick = state::back) { Symbol(R.drawable.ic_arrow_back, "Back") }
            }
            Column(Modifier.weight(1f).padding(start = 4.dp)) {
                Text(
                    selected ?: state.path.ifEmpty { "All commands" },
                    style = typography.titleLarge,
                    fontFamily = if (selected != null) FontFamily.Monospace else null,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (selected == null && catalog != null) {
                    val count = (catalog.node(state.path) ?: catalog.root).size
                    Text("$count commands", style = typography.bodySmall, color = colorScheme.onSurfaceVariant)
                }
            }
            IconButton(onClick = onClose) { Symbol(R.drawable.ic_close, "Close command browser") }
        }
        when {
            state.loadError != null -> Text(state.loadError.orEmpty(), color = colorScheme.error)
            catalog == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            selected != null -> CommandDetail(model, state, selected, onClose)
            else -> CommandList(model, state, catalog)
        }
    }
}

@Composable
private fun ColumnScope.CommandList(model: PocketModel, state: CommandBrowserState, catalog: CommandCatalog) {
    OutlinedTextField(
        value = state.query,
        onValueChange = { state.query = it },
        modifier = Modifier.fillMaxWidth().testTag("command_search"),
        singleLine = true,
        shape = RoundedCornerShape(20.dp),
        placeholder = { Text("Search all commands…") },
        keyboardOptions = plainKeyboard,
        trailingIcon = {
            if (state.query.isNotEmpty()) {
                IconButton(onClick = { state.query = "" }) { Symbol(R.drawable.ic_close, "Clear search") }
            }
        }
    )
    val query = state.query.trim()
    val results = remember(query, catalog) { catalog.search(query) }
    val node = catalog.node(state.path) ?: catalog.root
    val listState = state.listState
    LaunchedEffect(state.path, query) {
        val shown = "${state.path}|$query"
        if (shown != state.listShown) {
            state.listShown = shown
            listState.scrollToItem(0)
        }
    }
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxWidth().weight(1f).testTag("command_list"),
        contentPadding = PaddingValues(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (query.isNotEmpty()) {
            if (results.isEmpty()) item { Text("No command matches \"$query\".") }
            items(results, key = { it.name }) { CommandRow(state, it, it.name, model.connected) }
        } else {
            // a word such as "hf search" can be a command and a category at once
            node.command?.let { own ->
                item(key = "own") { CommandRow(state, own, own.name, model.connected) }
            }
            items(node.children, key = { it.path }) { child ->
                val command = child.command
                if (child.isCategory || command == null) {
                    CategoryRow(child, child.title) { state.path = child.path }
                } else {
                    CommandRow(state, command, child.word, model.connected)
                }
            }
        }
    }
}

@Composable
private fun CategoryRow(node: CommandNode, description: String?, onOpen: () -> Unit) {
    Surface(
        Modifier.fillMaxWidth().clickable(onClick = onOpen),
        shape = RoundedCornerShape(14.dp),
        color = colorScheme.secondaryContainer
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(node.word, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                Text(
                    listOfNotNull(description?.takeIf { it.isNotEmpty() }, "${node.size} commands").joinToString(" · "),
                    style = typography.bodySmall,
                    color = colorScheme.onSecondaryContainer
                )
            }
            Symbol(R.drawable.ic_chevron_right)
        }
    }
}

@Composable
private fun CommandRow(state: CommandBrowserState, doc: CommandDoc, title: String, connected: Boolean) {
    val availability = state.availability(doc.name, connected)
    Surface(
        Modifier.fillMaxWidth().clickable { state.selected = doc.name },
        shape = RoundedCornerShape(14.dp),
        color = colorScheme.surfaceContainerLow
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title,
                    Modifier.weight(1f),
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    color = if (availability == Availability.AVAILABLE) colorScheme.onSurface else colorScheme.outline
                )
                AvailabilityLabel(availability, doc.offline)
            }
            if (doc.description.isNotEmpty()) {
                Text(
                    doc.description,
                    style = typography.bodySmall,
                    color = colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun AvailabilityLabel(availability: Availability, offline: Boolean) {
    val (text, color) = when {
        availability == Availability.NEEDS_READER -> "needs reader" to colorScheme.outline
        availability == Availability.UNSUPPORTED -> "not on this reader" to colorScheme.error
        offline -> "offline" to colorScheme.tertiary
        else -> return
    }
    Text(text, style = typography.labelSmall, color = color)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColumnScope.CommandDetail(
    model: PocketModel,
    state: CommandBrowserState,
    name: String,
    onClose: () -> Unit
) {
    val doc = state.doc(name) ?: return
    LaunchedEffect(name, model.busy, model.demo) {
        if (!model.busy) state.loadHelp(model.session, name, model.demo)
    }
    val form = remember(doc) { CommandFormParser.parse(doc) }
    val values = state.values(form)
    val scripts = LocalContext.current
    val built = state.line(form).let { line ->
        if (name != "script run" || !line.runnable) line else line.copy(
            line = CommandFiles.withScriptPath(line.line, Pm3Resources.pm3Dir(scripts), Pm3Resources.shareDir(scripts))
        )
    }
    val context = LocalContext.current
    var confirm by remember(name) { mutableStateOf<String?>(null) }
    // by key, so that turning the phone or a trip to the system's file chooser keeps the picker
    val picking = form.options.firstOrNull { "$name ${it.key}" == state.pickingFor }
        ?.let { option -> CommandFiles.inputKind(name, option)?.let { option to it } }
    var exampleToLoad by remember(name) { mutableStateOf<String?>(null) }
    val availability = state.availability(name, model.connected)

    fun loadIntoTerminal(line: String) {
        onClose()
        model.terminalInput = line
        model.navigate(Page.COMMANDS)
    }

    fun run(line: String) {
        onClose()
        model.runTerminalCommand(line, switchToTerminal = true)
    }

    val grouped = form.groups.flatMap { it.keys }.toSet()
    LazyColumn(
        Modifier.fillMaxWidth().weight(1f).testTag("command_form"),
        contentPadding = PaddingValues(bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item(key = "about") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (doc.description.isNotEmpty()) Text(doc.description, style = typography.bodyMedium)
                Text(
                    when (availability) {
                        Availability.NEEDS_READER -> "Needs a connected Proxmark."
                        Availability.UNSUPPORTED -> "The connected reader does not support this command."
                        Availability.AVAILABLE -> if (doc.offline) "Works offline." else "Available on this reader."
                    },
                    style = typography.labelMedium,
                    color = if (availability == Availability.AVAILABLE) colorScheme.tertiary else colorScheme.error
                )
            }
        }
        items(form.groups, key = { "group:${it.title}" }) { group ->
            Column {
                Text(group.title, style = typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    group.keys.forEach { key ->
                        val option = form.options.first { it.key == key }
                        val chosen = !values[key].isNullOrEmpty()
                        FilterChip(
                            selected = chosen,
                            onClick = { state.choose(form, group, key.takeUnless { chosen }) },
                            label = { Text(option.flags.joinToString(" ") + if (option.isDefaultFlag) " (default)" else "") }
                        )
                    }
                }
            }
        }
        items(form.options.filter { it.key !in grouped }) { option ->
            val kind = CommandFiles.inputKind(name, option)
            OptionField(
                command = name,
                option = option,
                entered = values[option.key].orEmpty(),
                onChange = { state.setValue(form, option.key, it) },
                onPickFile = kind?.let { { state.pickingFor = "$name ${option.key}" } }
            )
        }
        if (form.options.isEmpty()) {
            item { Text("This command takes no options.", style = typography.bodySmall) }
        } else {
            item(key = "reset") { TextButton(onClick = { state.reset(form) }) { Text("Reset form") } }
        }
        if (doc.notes.isNotEmpty()) {
            item(key = "notes") {
                Column {
                    Text("Examples and notes", style = typography.titleSmall)
                    state.notes(name).forEach { note ->
                        Text(
                            listOf(note.text, note.comment).filter { it.isNotEmpty() }.joinToString(" -> "),
                            Modifier
                                .fillMaxWidth()
                                .then(
                                    if (note.runnable) Modifier.clickable {
                                        if (CommandRisk.lineNeedsConfirmation(note.text)) exampleToLoad = note.text
                                        else loadIntoTerminal(note.text)
                                    } else Modifier
                                )
                                .padding(vertical = 3.dp),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            color = if (note.runnable) colorScheme.primary else colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
        if (doc.usage.isNotEmpty()) {
            item(key = "usage") {
                Column {
                    Text("Usage", style = typography.titleSmall)
                    SelectionContainer {
                        Text(doc.usage, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                    }
                }
            }
        }
    }

    Surface(
        Modifier.fillMaxWidth().padding(bottom = 8.dp),
        shape = RoundedCornerShape(16.dp),
        color = colorScheme.surfaceContainerHigh
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            SelectionContainer {
                Text(
                    built.line,
                    Modifier.fillMaxWidth().heightIn(max = 96.dp).horizontalScroll(rememberScrollState())
                        .testTag("command_line"),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp
                )
            }
            built.errors.forEach { Text(it, style = typography.bodySmall, color = colorScheme.error) }
            built.warnings.forEach { Text(it, style = typography.bodySmall, color = colorScheme.tertiary) }
            CommandStop.of(name, built.line).hint?.let { Text(it, style = typography.bodySmall) }
            if (model.busy) {
                Text("A command is running; stop it first.", style = typography.bodySmall, color = colorScheme.error)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = {
                    context.getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText("Proxmark3 command", built.line))
                }) { Text("Copy") }
                TextButton(onClick = { loadIntoTerminal(built.line) }) { Text("Edit in terminal") }
                Spacer(Modifier.weight(1f))
                if (availability == Availability.NEEDS_READER) {
                    Button(onClick = { onClose(); model.showDevices(null) }) { Text("Connect reader") }
                } else {
                    Button(
                        onClick = {
                            if (CommandRisk.needsConfirmation(name, built.line)) confirm = built.line else run(built.line)
                        },
                        enabled = built.runnable && !model.busy
                    ) { Text("Run") }
                }
            }
        }
    }

    confirm?.let { line ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("Run $name?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("This can change a tag, the reader or its firmware.")
                    Text(line, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = { confirm = null; run(line) }) { Text("Run", color = colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } }
        )
    }
    exampleToLoad?.let { line ->
        AlertDialog(
            onDismissRequest = { exampleToLoad = null },
            title = { Text("This example writes") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Sent as it is, it can change a tag, the reader or its firmware. Check the values first.")
                    Text(line, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = { exampleToLoad = null; loadIntoTerminal(line) }) { Text("Put in terminal") }
            },
            dismissButton = { TextButton(onClick = { exampleToLoad = null }) { Text("Cancel") } }
        )
    }
    picking?.let { (option, kind) ->
        FilePickerDialog(
            model = model,
            kind = kind,
            onPick = { file ->
                val current = values[option.key].orEmpty()
                val value = if (option.repeatable && current.any { it.isNotBlank() }) {
                    current.filter { it.isNotBlank() } + file
                } else {
                    listOf(file)
                }
                state.setValue(form, option.key, value)
                state.pickingFor = null
            },
            onDismiss = { state.pickingFor = null }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OptionField(
    command: String,
    option: CommandOption,
    entered: List<String>,
    onChange: (List<String>) -> Unit,
    onPickFile: (() -> Unit)?
) {
    when (option.kind) {
        OptionKind.NOTE -> Text(option.help, style = typography.labelMedium, color = colorScheme.onSurfaceVariant)
        OptionKind.FLAG -> Row(
            Modifier
                .fillMaxWidth()
                .toggleable(value = entered.isNotEmpty(), role = Role.Switch) { on ->
                    onChange(if (on) listOf("on") else emptyList())
                },
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(option.label, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
                Text(option.help, style = typography.bodySmall, color = colorScheme.onSurfaceVariant)
            }
            Switch(checked = entered.isNotEmpty(), onCheckedChange = null)
        }
        else -> Column(Modifier.fillMaxWidth()) {
            Text(
                option.label + if (option.required) "  (required)" else "",
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold
            )
            val hint = listOfNotNull(
                option.help.takeIf { it.isNotEmpty() },
                option.default?.let { "Default: $it" },
                option.range?.let { "${it.first} to ${it.last}" },
                when {
                    command == "script run" && option.position > 0 -> "Passed to the script as typed."
                    option.kind == OptionKind.POSITIONAL && option.repeatable -> "Separate several values with spaces."
                    else -> null
                }
            ).joinToString("\n")
            if (hint.isNotEmpty()) {
                Text(hint, style = typography.bodySmall, color = colorScheme.onSurfaceVariant)
            }
            val choices = option.choices
            if (choices.isNotEmpty() && !option.repeatable) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    choices.forEach { choice ->
                        val chosen = entered.firstOrNull() == choice
                        FilterChip(
                            selected = chosen,
                            onClick = { onChange(if (chosen) emptyList() else listOf(choice)) },
                            label = { Text(choice) }
                        )
                    }
                }
            } else {
                // repeated positionals share one field, repeated options get one each
                val several = option.repeatable && option.kind == OptionKind.VALUE
                val fields = if (several) entered.ifEmpty { listOf("") } else listOf(entered.firstOrNull().orEmpty())
                fields.forEachIndexed { index, text ->
                    OutlinedTextField(
                        value = text,
                        onValueChange = { new -> onChange(fields.toMutableList().also { it[index] = new }) },
                        modifier = Modifier.fillMaxWidth().testTag("option:${option.key}"),
                        singleLine = true,
                        textStyle = typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                        placeholder = { Text(option.placeholder) },
                        keyboardOptions = if (option.type == ValueType.NUMBER && option.range?.first != 0L) {
                            plainKeyboard.copy(keyboardType = KeyboardType.Number)
                        } else {
                            plainKeyboard
                        },
                        trailingIcon = onPickFile?.let {
                            { IconButton(onClick = it) { Symbol(R.drawable.ic_folder, "Choose a file") } }
                        }
                    )
                }
                if (several) {
                    TextButton(onClick = { onChange(fields + "") }) { Text("Add another ${option.flag}") }
                }
            }
        }
    }
}

@Composable
internal fun FilePickerDialog(
    model: PocketModel,
    kind: FileKind,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val userDir = remember { Pm3Resources.pm3Dir(context) }
    var everything by rememberSaveable { mutableStateOf(false) }
    var filter by rememberSaveable { mutableStateOf("") }
    var failure by remember { mutableStateOf<String?>(null) }
    val files by produceState(emptyList<FileChoice>(), kind, everything) {
        value = withContext(Dispatchers.IO) {
            CommandFiles.list(userDir, Pm3Resources.shareDir(context), kind, everything)
        }
    }
    val importer = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val imported = withContext(Dispatchers.IO) {
                val name = FileStaging.sanitizeFileName(displayName(context, uri), "imported.bin")
                runCatching {
                    FileStaging.readBoundedBytes(context.contentResolver.openInputStream(uri), FileStaging.MAX_IMPORT_BYTES)
                }.getOrNull()?.let { name to it }
            }
            // left set by a Key Dictionaries import that was cancelled, it would rename this one
            model.importingKeys = false
            val file = imported?.let { model.importWorkspaceFile(it.first, it.second) }
            if (file == null) failure = "Could not import the file (unreadable or larger than 16 MiB)."
            else onPick(CommandFiles.argumentFor(userDir, file))
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(kind.title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(
                    value = filter,
                    onValueChange = { filter = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text("Filter") },
                    keyboardOptions = plainKeyboard
                )
                failure?.let { Text(it, color = colorScheme.error, style = typography.bodySmall) }
                val shown = files.filter { it.label.contains(filter.trim(), ignoreCase = true) }
                if (shown.isEmpty()) Text("No files. Import one from the phone.", style = typography.bodySmall)
                // the button below keeps its place in a short window
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 320.dp)) {
                    items(shown) { choice ->
                        Column(Modifier.fillMaxWidth().clickable { onPick(choice.argument) }.padding(vertical = 8.dp)) {
                            Text(File(choice.label).name, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                            Text(
                                if (choice.bundled) "Bundled with Iceman" else choice.label,
                                style = typography.labelSmall,
                                color = colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
                if (kind.extensions.isNotEmpty() && kind != FileKind.SCRIPT) {
                    TextButton(onClick = { everything = !everything }) {
                        Text(if (everything) "Only ${kind.title.lowercase()}" else "Show all my files")
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { importer.launchOr(arrayOf("*/*")) { failure = NO_FILE_PICKER } }) { Text("Import…") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

private fun displayName(context: android.content.Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    } ?: uri.lastPathSegment?.substringAfterLast('/')
}.getOrNull()

private val plainKeyboard = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false)
