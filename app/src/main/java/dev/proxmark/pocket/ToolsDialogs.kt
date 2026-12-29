package dev.proxmark.pocket

import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextAlign
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.tools.DumpInspector
import dev.proxmark.pocket.tools.DumpType
import dev.proxmark.pocket.tools.DumpKind
import dev.proxmark.pocket.tools.ParamFileKind
import dev.proxmark.pocket.tools.ProxTool
import java.util.Locale

/**
 * Reusable Tools modal sheets and cards extracted from [ToolsScreen]:
 * - [FirmwareFlashCard]
 * - [ToolParamDialog]
 * - [EmptyToolsCard]
 *
 * Script argument/run sheets live in ScriptsUi.kt's `ScriptActionSheet` instead, not here.
 */
@Composable
internal fun FirmwareFlashCard(
    model: PocketModel,
    unlockBootloader: Boolean,
    onUnlockChanged: (Boolean) -> Unit,
    forceFlash: Boolean,
    onForceChanged: (Boolean) -> Unit,
    onPickAndFlash: () -> Unit
) {
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = colorScheme.primaryContainer
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Symbol(R.drawable.ic_flash, tint = colorScheme.primary)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text("Firmware Flasher", style = typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Install the firmware that comes with this app.",
                        style = typography.bodySmall,
                        color = colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Button(onClick = { model.firmwareScreen = true }, modifier = Modifier.fillMaxWidth()) {
                Symbol(R.drawable.ic_flash, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Update or change firmware", textAlign = TextAlign.Center)
            }
            Text(
                "For your own builds:",
                Modifier.padding(top = 12.dp),
                style = typography.labelLarge
            )
            // Each box stays with its label; the second pair moves down when there isn't room.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CheckRow("Allow replacing the start-up code", unlockBootloader, onUnlockChanged)
                CheckRow("Flash even if versions differ", forceFlash, onForceChanged)
            }
            OutlinedButton(onClick = onPickAndFlash, enabled = !model.busy, modifier = Modifier.fillMaxWidth()) {
                Text("Choose firmware files and flash", textAlign = TextAlign.Center)
            }
            Text(
                ".elf files · Unlock bootloader (-b) · Force (--force)",
                style = typography.labelSmall,
                color = colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ToolParamDialog(
    tool: ProxTool,
    model: PocketModel,
    onDismiss: () -> Unit,
    onLoadInTerminal: (String) -> Unit,
    onRun: (String) -> Unit,
    connect: () -> Unit
) {
    val workflow = model.workflow
    // Keyed on the tool alone: a dump saved by a command still running must not empty the sheet.
    var values by rememberSaveable(tool.id) {
        val defaults = tool.params.associate { param ->
            val initial = when {
                param.defaultValue.isNotBlank() -> param.defaultValue
                // an optional file next to a field for pasted data would have both sent
                param.fileKind == ParamFileKind.DUMP && param.required ->
                    workflow.lastDumpFile?.takeIf { fitsTool(tool, model, it) }.orEmpty()
                param.fileKind == ParamFileKind.KEY -> workflow.lastKeyFile.orEmpty()
                param.fileKind == ParamFileKind.TRACE -> model.savedTraces.firstOrNull().orEmpty()
                param.id == "buffer" && model.traceFromFile -> "true"
                else -> ""
            }
            param.id to initial
        }
        mutableStateOf(followDump(tool, model, defaults))
    }
    val built = tool.buildCommand(values)
    val problems = tool.problems(values) + listOfNotNull(wrongDump(tool, model, values))
    val needsReader = tool.requiresDevice && !model.connected

    /** A picked or typed dump brings its card size and its key file with it. */
    fun set(id: String, value: String) {
        val next = values + (id to value)
        val isDump = tool.params.any { it.id == id && it.fileKind == ParamFileKind.DUMP }
        values = if (isDump) followDump(tool, model, next) else next
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            Modifier
                .padding(horizontal = 20.dp)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 28.dp)
        ) {
            Text(tool.title, style = typography.headlineSmall)
            Text(
                tool.summary,
                Modifier.padding(top = 6.dp),
                style = typography.bodySmall,
                color = colorScheme.onSurfaceVariant
            )
            if (!tool.placementHint.isNullOrBlank()) {
                Spacer(Modifier.height(10.dp))
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        "Placement: ${tool.placementHint}",
                        Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        style = typography.bodySmall,
                        color = colorScheme.onSecondaryContainer
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Color(0xFF1A1614),
                modifier = Modifier.fillMaxWidth()
            ) {
                // no line means a value cannot be written on it; say which
                Column(Modifier.padding(10.dp)) {
                    if (built.isNotEmpty()) {
                        Text(built, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = Color(0xFF69DB7C))
                    }
                    if (problems.isNotEmpty()) {
                        Text(problems.joinToString("\n"), fontSize = 12.sp, color = Color(0xFFFF8787))
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            tool.params.forEach { param ->
                when {
                    param.isFlagOnly -> {
                        CheckRow("${param.label} (${param.flag})", values[param.id] == "true", {
                            set(param.id, if (it) "true" else "false")
                        }, Modifier.fillMaxWidth())
                    }
                    param.choices.isNotEmpty() -> {
                        Text(param.label, style = typography.labelLarge, modifier = Modifier.padding(top = 6.dp))
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            param.choices.forEach { choice ->
                                FilterChip(
                                    selected = values[param.id] == choice,
                                    onClick = { set(param.id, choice) },
                                    label = { Text(param.choiceLabels[choice] ?: choice.ifBlank { "Auto" }, fontFamily = FontFamily.Monospace) }
                                )
                            }
                        }
                    }
                    else -> {
                        OutlinedTextField(
                            value = values[param.id].orEmpty(),
                            onValueChange = { set(param.id, it) },
                            label = {
                                Text(if (param.required) "${param.label} *" else param.label)
                            },
                            placeholder = {
                                if (param.placeholder.isNotEmpty()) {
                                    Text(param.placeholder, fontFamily = FontFamily.Monospace)
                                }
                            },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            textStyle = typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
                        )
                        if (param.fileKind != ParamFileKind.NONE) {
                            val fileChoices = remember(
                                param.fileKind,
                                model.savedDumps,
                                model.savedKeys,
                                model.savedTraces,
                                model.dictionaries,
                                workflow.lastDumpFile,
                                workflow.lastKeyFile
                            ) {
                                model.filesForParam(param.fileKind)
                                    .filter { param.fileKind != ParamFileKind.DUMP || fitsTool(tool, model, it) }
                                    // every dictionary: the user's own come after the bundled ones
                                    .take(if (param.fileKind == ParamFileKind.DICTIONARY) Int.MAX_VALUE else 12)
                            }
                            if (fileChoices.isNotEmpty()) {
                                val pickCaption = when (param.fileKind) {
                                    ParamFileKind.DICTIONARY -> "Tap to pick dictionary:"
                                    ParamFileKind.DUMP -> "Tap to pick saved dump:"
                                    ParamFileKind.KEY -> "Tap to pick key file:"
                                    ParamFileKind.TRACE -> "Tap to pick saved trace:"
                                    ParamFileKind.NR_MAC -> "Tap to pick the nr/mac file:"
                                    ParamFileKind.NONE -> ""
                                }
                                Text(
                                    pickCaption,
                                    Modifier.padding(top = 2.dp),
                                    style = typography.labelSmall,
                                    color = colorScheme.onSurfaceVariant
                                )
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState())
                                        .padding(bottom = 4.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    fileChoices.forEach { fileItem ->
                                        val displayLabel = fileItem.substringAfterLast('/')
                                        FilterChip(
                                            selected = values[param.id] == fileItem,
                                            onClick = { set(param.id, fileItem) },
                                            label = {
                                                Text(
                                                    displayLabel,
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 11.sp,
                                                    maxLines = 1
                                                )
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (model.busy) {
                Text("A command is running; stop it first.", style = typography.bodySmall, color = colorScheme.error)
            }
            Spacer(Modifier.height(14.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = { onLoadInTerminal(built) },
                    enabled = built.isNotEmpty(),
                    modifier = Modifier.weight(1f)
                ) { Text("Edit in Terminal") }
                if (needsReader) {
                    Button(onClick = connect, modifier = Modifier.weight(1f)) { Text("Connect reader") }
                } else {
                    Button(
                        onClick = { onRun(built) },
                        // refused while busy, and the sheet would take what was typed with it
                        enabled = problems.isEmpty() && built.isNotEmpty() && !model.busy,
                        modifier = Modifier.weight(1f)
                    ) { Text("Run") }
                }
            }
        }
    }
}

/** The client writes another family's dump as if it fitted, block 0 included. */
private fun wrongDump(tool: ProxTool, model: PocketModel, values: Map<String, String>): String? {
    val name = tool.params.firstOrNull { it.fileKind == ParamFileKind.DUMP }
        ?.let { values[it.id] }?.trim().orEmpty()
    if (name.isEmpty() || fitsTool(tool, model, name)) return null
    val wanted = if (tool.id.startsWith("hf_mfu_")) DumpKind.MIFARE_ULTRALIGHT else DumpKind.MIFARE_CLASSIC
    val found = DumpType.identify(model.vaultPath(name)).kind
    return "${name.substringAfterLast('/')} is a ${found.label} dump, not ${wanted.label}"
}

/** Whether [name] can be what [tool] works on; a file that cannot be identified is left to the user. */
private fun fitsTool(tool: ProxTool, model: PocketModel, name: String): Boolean {
    val wanted = when {
        tool.id.startsWith("hf_mf_") -> DumpKind.MIFARE_CLASSIC
        tool.id.startsWith("hf_mfu_") -> DumpKind.MIFARE_ULTRALIGHT
        else -> return true
    }
    val file = model.vaultPath(name)
    if (!file.isFile) return true
    val kind = DumpType.identify(file).kind
    return kind == wanted || kind == DumpKind.UNKNOWN
}

private val mifareSizeFlags = mapOf(320 to "--mini", 1024 to "--1k", 2048 to "--2k", 4096 to "--4k")
private val clientCardFile = Regex("""^hf-mf-([0-9A-Fa-f]+)-""")

private fun followDump(tool: ProxTool, model: PocketModel, values: Map<String, String>): Map<String, String> {
    val dump = tool.params.firstOrNull { it.fileKind == ParamFileKind.DUMP }
        ?.let { values[it.id] }?.trim().orEmpty()
    if (dump.isEmpty() || !tool.id.startsWith("hf_mf_")) return values
    var next = values
    if (tool.params.any { it.id == "size" }) {
        val file = model.vaultPath(dump)
        val flag = if (file.isFile) DumpInspector.readDumpBytes(file)?.let { mifareSizeFlags[it.size] } else null
        if (flag != null) next = next + ("size" to flag)
    }
    val uid = clientCardFile.find(dump.substringAfterLast('/'))?.groupValues?.get(1)
    // a renamed or imported dump has its card number only inside, in block 0
    val block0 = model.vaultPath(dump).takeIf { uid == null && it.isFile }
        ?.let { DumpInspector.readDumpBytes(it) }?.joinToString("") { "%02X".format(it) }
    if (uid == null && block0 == null) return next
    fun own(other: String?) = other != null &&
        if (uid != null) uid.equals(other, ignoreCase = true) else block0!!.startsWith(other, ignoreCase = true)
    tool.params.filter { it.fileKind == ParamFileKind.KEY }.forEach { param ->
        fun uidOf(name: String) = clientCardFile.find(name.substringAfterLast('/'))?.groupValues?.get(1)
        val current = next[param.id].orEmpty()
        if (own(uidOf(current))) return@forEach
        val own = model.filesForParam(ParamFileKind.KEY).firstOrNull { own(uidOf(it)) }
        // another card's key file must not stay; one the user named themselves may
        if (own != null) next = next + (param.id to own)
        else if (uidOf(current) != null) next = next + (param.id to "")
    }
    return next
}

// ScriptRunSheet used to live here. It always offered a "Script -h" button with no exception for
// .cmd scripts, which cmdscript.c's CMD branch runs unconditionally — there is no such thing as
// "help" for a .cmd without really running it. ScriptsUi.kt's ScriptActionSheet replaced it
// (ToolsScreen.kt's only script-sheet call site) with one that knows the difference; this one was
// removed outright rather than left as unused dead code that something could get rewired to.

@Composable
internal fun EmptyToolsCard(title: String, subtitle: String) {
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = colorScheme.surfaceContainerLowest
    ) {
        Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, style = typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            Text(subtitle, style = typography.bodySmall, color = colorScheme.onSurfaceVariant)
        }
    }
}

internal fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.1f KiB".format(Locale.US, bytes / 1024.0)
    else -> "%.2f MiB".format(Locale.US, bytes / (1024.0 * 1024.0))
}
