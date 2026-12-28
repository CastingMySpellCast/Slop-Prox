package dev.proxmark.pocket

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.tools.ActionInput
import dev.proxmark.pocket.tools.DumpInspector
import dev.proxmark.pocket.tools.DumpKind
import dev.proxmark.pocket.tools.MifareAccess
import dev.proxmark.pocket.tools.SafeFiles
import dev.proxmark.pocket.tools.VaultAction
import dev.proxmark.pocket.tools.VaultActions
import dev.proxmark.pocket.tools.VaultFile
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val BUSY_MESSAGE = "The client is still running a command. Wait for it to finish or stop it first."

/** The client commands that apply to a vault file, with a dialog for their parameters. */
@Composable
internal fun VaultActionsBar(
    vault: VaultFile,
    busy: Boolean,
    onRun: (String) -> Unit,
    onMessage: (String) -> Unit
) {
    val kind = vault.identity.kind
    val actions = remember(vault) { VaultActions.forFile(vault) }
    var open by remember(vault.file.absolutePath) { mutableStateOf<VaultAction?>(null) }
    val scope = rememberCoroutineScope()

    fun run(action: VaultAction, values: Map<String, String>) =
        scope.runAction(vault, action, values, onRun, onMessage)

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (kind != DumpKind.UNKNOWN) {
            Text(
                "${kind.label} · identified by ${vault.identity.source.label}",
                style = typography.labelSmall,
                color = colorScheme.onSurfaceVariant
            )
        }
        VaultActions.unsendableReason(vault.file, kind)?.let {
            Text(it, style = typography.labelSmall, color = colorScheme.error)
        }
        if (actions.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                actions.forEach { action ->
                    AssistChip(
                        onClick = {
                            when {
                                busy -> onMessage(BUSY_MESSAGE)
                                // Anything that writes, takes options or loads a dump with gaps is confirmed first.
                                action.writesCard || action.inputs.isNotEmpty() || loadsUnknown(vault, action) ->
                                    open = action
                                else -> run(action, action.defaults)
                            }
                        },
                        label = { Text(action.label) }
                    )
                }
            }
        }
    }

    open?.let { action ->
        VaultActionDialog(
            vault = vault,
            action = action,
            onDismiss = { open = null },
            onConfirm = { values ->
                open = null
                if (busy) onMessage(BUSY_MESSAGE) else run(action, values)
            }
        )
    }
}

/** Opens the confirmation for one action of [vault], or says why it is not offered. */
@Composable
internal fun VaultActionPrompt(
    vault: VaultFile,
    actionId: String,
    busy: Boolean,
    /** Must outlive the dialog, which closes before the command has been prepared. */
    scope: CoroutineScope,
    onRun: (String) -> Unit,
    onDismiss: () -> Unit,
    onMessage: (String) -> Unit
) {
    val action = remember(vault, actionId) { VaultActions.forFile(vault).firstOrNull { it.id == actionId } }
    if (action == null) {
        LaunchedEffect(vault, actionId) {
            onMessage(
                VaultActions.unsendableReason(vault.file, vault.identity.kind)
                    ?: "The client has no command for this on a ${vault.identity.kind.label} dump of this size."
            )
            onDismiss()
        }
        return
    }
    VaultActionDialog(
        vault = vault,
        action = action,
        onDismiss = onDismiss,
        onConfirm = { values ->
            if (busy) onMessage(BUSY_MESSAGE) else scope.runAction(vault, action, values, onRun, onMessage)
            onDismiss()
        }
    )
}

/** Writes any helper file the command needs off the main thread, then runs it. */
private fun CoroutineScope.runAction(
    vault: VaultFile,
    action: VaultAction,
    values: Map<String, String>,
    onRun: (String) -> Unit,
    onMessage: (String) -> Unit
) {
    launch {
        val directory = vault.file.absoluteFile.parentFile!!
        val command = runCatching {
            withContext(Dispatchers.IO) {
                action.build(values) { name, bytes -> SafeFiles.writeNew(directory, name, bytes) }
            }
        }
        val line = command.getOrNull()
        if (line == null) {
            onMessage("Could not prepare ${action.label}: ${command.exceptionOrNull()?.message ?: "invalid input"}")
        } else {
            onRun(line)
        }
    }
}

private fun loadsUnknown(vault: VaultFile, action: VaultAction): Boolean =
    vault.unknown.isNotEmpty() && action.id !in setOf("view", "paxton", "decode")

/** What the confirmation has to say about this particular file. */
internal fun actionWarnings(vault: VaultFile, action: VaultAction): List<String> {
    val warnings = ArrayList<String>()
    val bytes = vault.cardBytes
    if (loadsUnknown(vault, action)) {
        val width = if (vault.identity.kind == DumpKind.MIFARE_CLASSIC) 16 else 4
        val rows = vault.unknown.map { it / width }.distinct().sorted()
        val listed = rows.take(12).joinToString() + if (rows.size > 12) " and ${rows.size - 12} more" else ""
        warnings += "${vault.unknown.size} bytes of this file were never read (${if (width == 16) "blocks" else "pages"} " +
            "$listed). The client loads them as 00 or stops at the gap."
    }
    if (action.writesCard && vault.identity.isGuess) {
        warnings += "Only the file size suggests this is a ${vault.identity.kind.label} dump."
    }
    if (action.id == "restore" && vault.identity.kind == DumpKind.MIFARE_CLASSIC && bytes != null) {
        val summary = DumpInspector.inspectBytes(bytes) ?: return warnings
        val trailers = summary.sectors.map { it.index to bytes.copyOfRange(it.trailerBlock * 16, it.trailerBlock * 16 + 16) }
        val invalid = trailers.filterNot { MifareAccess.hasValidComplement(it.second) }.map { it.first }
        val readOnly = trailers.filter { MifareAccess.hasValidComplement(it.second) && MifareAccess.isStrictReadOnly(it.second) }
            .map { it.first }
        if (invalid.isNotEmpty()) {
            warnings += "Sectors ${invalid.joinToString()} have invalid access bits; the client writes factory defaults instead."
        }
        if (readOnly.isNotEmpty()) {
            warnings += "Sectors ${readOnly.joinToString()} have read-only access conditions. Their trailers are skipped; " +
                "--force writes them and locks the card for good."
        }
    }
    return warnings
}

@Composable
private fun VaultActionDialog(
    vault: VaultFile,
    action: VaultAction,
    onDismiss: () -> Unit,
    onConfirm: (Map<String, String>) -> Unit
) {
    var values by remember(action) { mutableStateOf(action.defaults) }
    val warnings = remember(vault, action) { actionWarnings(vault, action) }
    var acknowledged by remember(action) { mutableStateOf(false) }
    // A preview names helper files without writing them; they are created on confirm.
    val preview = remember(action, values) {
        action.build(values) { name, _ -> File(vault.file.absoluteFile.parentFile, name) }
    }
    val needsAcknowledgement = action.writesCard && warnings.isNotEmpty()

    fun set(id: String, value: String?) {
        values = if (value.isNullOrEmpty()) values - id else values + (id to value)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (action.writesCard) "${action.label}?" else action.label) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                action.note?.let { Text(it, style = typography.bodySmall) }
                action.inputs.forEach { input ->
                    ActionInputField(input, values[input.id]) { set(input.id, it) }
                }
                warnings.forEach { Text(it, style = typography.bodySmall, color = colorScheme.error) }
                Text(
                    preview ?: "Complete the fields above.",
                    style = typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = if (preview == null) colorScheme.error else colorScheme.onSurfaceVariant
                )
                if (needsAcknowledgement) {
                    Row(
                        Modifier.fillMaxWidth().clickable { acknowledged = !acknowledged },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(checked = acknowledged, onCheckedChange = { acknowledged = it })
                        Text("Write anyway", style = typography.bodyMedium)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(values) },
                enabled = preview != null && (!needsAcknowledgement || acknowledged)
            ) {
                Text(
                    if (action.writesCard) "Write to card" else "Run",
                    color = if (action.writesCard) colorScheme.error else colorScheme.primary
                )
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun ActionInputField(input: ActionInput, value: String?, onChange: (String?) -> Unit) {
    when (input) {
        is ActionInput.Choice -> Column {
            Text(input.label, style = typography.labelMedium)
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                input.options.forEach { (option, label) ->
                    FilterChip(
                        selected = (value ?: "") == option,
                        onClick = { onChange(option) },
                        label = { Text(label) }
                    )
                }
            }
        }
        is ActionInput.Toggle -> Row(
            Modifier.fillMaxWidth().clickable { onChange(if (value == null) "on" else null) },
            verticalAlignment = Alignment.CenterVertically
        ) {
            Checkbox(checked = value != null, onCheckedChange = { onChange(if (it) "on" else null) })
            Text(input.label, style = typography.bodySmall)
        }
        is ActionInput.Hex -> OutlinedTextField(
            value = value.orEmpty(),
            onValueChange = { onChange(it.take(47)) },
            label = { Text(input.label) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        is ActionInput.Number -> OutlinedTextField(
            value = value.orEmpty(),
            onValueChange = { text -> onChange(text.filter { it.isDigit() }.take(4)) },
            label = { Text(input.label) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
    }
}
