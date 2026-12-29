package dev.proxmark.pocket

import dev.proxmark.pocket.ui.CheckRow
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.tools.ActionInput
import dev.proxmark.pocket.tools.DumpKind
import dev.proxmark.pocket.tools.VaultAction
import dev.proxmark.pocket.tools.VaultActions
import dev.proxmark.pocket.tools.VaultFile
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Connects a reader, or null when there is one. Buttons that need one offer this instead. */
internal val LocalConnectReader = compositionLocalOf<(() -> Unit)?> { null }

private fun needsReader(action: VaultAction) = action.writesCard || action.id in setOf("sim", "eload", "dump", "clone")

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
    val connect = LocalConnectReader.current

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
        VaultActions.blockedReason(vault)?.let {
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
                                VaultActions.needsConfirmation(vault, action) ||
                                    connect != null && needsReader(action) -> open = action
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
                VaultActions.blockedReason(vault)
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
        val command = runCatching { withContext(Dispatchers.IO) { VaultActions.prepare(vault, action, values) } }
        val line = command.getOrNull()
        if (line == null) {
            onMessage("Could not prepare ${action.label}: ${command.exceptionOrNull()?.message ?: "invalid input"}")
        } else {
            onRun(line)
        }
    }
}

@Composable
private fun VaultActionDialog(
    vault: VaultFile,
    action: VaultAction,
    onDismiss: () -> Unit,
    onConfirm: (Map<String, String>) -> Unit
) {
    var values by remember(action) { mutableStateOf(action.defaults) }
    val warnings = remember(vault, action) { VaultActions.warnings(vault, action) }
    var acknowledged by remember(action) { mutableStateOf(false) }
    // A preview names helper files without writing them; they are created on confirm.
    val preview = remember(action, values) {
        action.build(values) { name, _ -> File(vault.file.absoluteFile.parentFile, name) }
    }
    val risk = action.risk(values)
    val connect = LocalConnectReader.current?.takeIf { needsReader(action) }
    // ticking "Write anyway" covers the risks shown then, not ones an option adds later
    var agreedRisk by remember(action) { mutableStateOf<String?>(null) }
    val needsAcknowledgement = action.writesCard && (warnings.isNotEmpty() || risk != null)

    fun set(id: String, value: String?) {
        values = if (value.isNullOrEmpty()) values - id else values + (id to value)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (action.writesCard) "${action.label}?" else action.label) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (action.writesCard) {
                    Text(
                        "This overwrites whichever card is on the antenna. To keep the original, take it off " +
                            "and put the card you want to write there.",
                        style = typography.bodySmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (connect != null) {
                    Text("No reader is connected.", style = typography.bodySmall, color = colorScheme.error)
                }
                action.note?.let { Text(it, style = typography.bodySmall) }
                action.inputs.forEach { input ->
                    ActionInputField(input, values[input.id]) { set(input.id, it) }
                }
                (warnings + listOfNotNull(risk)).forEach {
                    Text(it, style = typography.bodySmall, color = colorScheme.error)
                }
                Text(
                    preview ?: missing(action, values),
                    style = typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = if (preview == null) colorScheme.error else colorScheme.onSurfaceVariant
                )
                if (needsAcknowledgement) {
                    CheckRow(
                        "Write anyway", acknowledged && agreedRisk == risk,
                        { acknowledged = it; agreedRisk = risk }, Modifier.fillMaxWidth()
                    )
                }
            }
        },
        confirmButton = {
            if (connect != null) {
                TextButton(onClick = connect) { Text("Connect") }
            } else TextButton(
                onClick = { onConfirm(values) },
                enabled = preview != null && (!needsAcknowledgement || acknowledged && agreedRisk == risk)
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

/** Why there is no command yet. */
private fun missing(action: VaultAction, values: Map<String, String>): String {
    val badHex = action.inputs.filterIsInstance<ActionInput.Hex>().firstOrNull { input ->
        val typed = values[input.id]?.replace(" ", "").orEmpty()
        typed.isNotEmpty() && (typed.length / 2 !in input.byteLengths || typed.length % 2 != 0 ||
            typed.any { it.digitToIntOrNull(16) == null })
    }
    if (badHex != null) {
        return "${badHex.label}: enter ${badHex.byteLengths.sorted().joinToString(" or ") { "${it * 2}" }} hex characters."
    }
    return action.problem(values) ?: "Complete the fields above."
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
        is ActionInput.Toggle -> CheckRow(input.label, value != null, { onChange(if (it) "on" else null) },
            Modifier.fillMaxWidth())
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
