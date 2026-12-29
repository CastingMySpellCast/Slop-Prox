package dev.proxmark.pocket

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.proxmark.pocket.tools.CardVault
import dev.proxmark.pocket.tools.NextStepAction
import dev.proxmark.pocket.tools.VaultActions

/** A command that writes, erases or can damage a tag, waiting for the person to agree to it. */
internal data class PendingWrite(
    val title: String,
    val command: String,
    val placementPrompt: String? = null,
    val switchToTerminal: Boolean = true,
    val guidedStep: NextStepAction? = null,
    /** Said instead of "writes or erases", for a risk of another kind. */
    val warning: String? = guidedStep?.warning
)

/** Says where the card goes and shows the exact command. Nothing runs until "Run". */
@Composable
internal fun ConfirmWriteDialog(
    pending: PendingWrite,
    model: PocketModel,
    /** After "Run", for a sheet that stays open behind the question until then. */
    confirmed: () -> Unit = {},
    dismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Confirm ${pending.title}?") },
        text = {
            // a long warning or command has to be readable to its end on a small phone
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!pending.placementPrompt.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = colorScheme.primaryContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(10.dp)) {
                            Text(
                                "Card & Antenna Placement",
                                style = typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = colorScheme.onPrimaryContainer
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                pending.placementPrompt,
                                style = typography.bodySmall,
                                color = colorScheme.onPrimaryContainer
                            )
                        }
                    }
                }
                pending.guidedStep?.let { consequence(it, model.workflow.detectedTag?.uidOrId) }?.let { Text(it, style = typography.bodyMedium) }
                val gaps = remember(pending.command) {
                    pending.guidedStep?.let { dumpWarnings(it, model) }.orEmpty()
                }
                gaps.forEach { Text(it, style = typography.bodyMedium, color = colorScheme.error) }
                Text(
                    pending.warning ?: "This command writes or erases tag/device memory:",
                    style = typography.bodySmall,
                    color = if (pending.warning != null) colorScheme.error else colorScheme.onSurfaceVariant
                )
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = Color(0xFF1A1614),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        pending.command,
                        Modifier.padding(10.dp),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFF69DB7C)
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = dismiss) { Text("Cancel") }
        },
        confirmButton = {
            TextButton(onClick = {
                dismiss()
                confirmed()
                val guided = pending.guidedStep
                if (guided != null) {
                    model.executeGuidedStep(guided, switchToTerminal = pending.switchToTerminal)
                } else {
                    model.runTerminalCommand(pending.command, switchToTerminal = pending.switchToTerminal)
                }
            }) { Text("Run", color = colorScheme.error) }
        }
    )
}

/** In plain words what a card write costs, above the command that does it. */
private fun consequence(step: NextStepAction, uid: String?): String? = when {
    // trying passwords writes nothing on purpose: its warning says what it risks
    !step.isDestructive || step.id == "t55_chk_pwd" || step.id == "mf_step1_autopwn" -> null
    "wipe" in step.id -> "Everything on the card on the antenna is erased. This cannot be undone."
    step.swapsCard -> "Whatever card is on the antenna is overwritten, and this cannot be undone. " +
        "Take the original${uid?.let { " (UID $it)" }.orEmpty()} away first, so that only the blank is there."
    else -> "What the card on the antenna${uid?.let { " (UID $it)" }.orEmpty()} holds is overwritten. " +
        "This cannot be undone."
}

/** What the vault would say about the dump [step] writes: unread parts, or a block 0 that can brick. */
private fun dumpWarnings(step: NextStepAction, model: PocketModel): List<String> {
    if (!step.isDestructive) return emptyList()
    val match = Regex("""\s-f\s+(?:"([^"]+)"|(\S+))""").find(step.command) ?: return emptyList()
    val file = model.vaultPath(match.groupValues[1].ifEmpty { match.groupValues[2] })
    if (!file.isFile) return emptyList()
    val words = step.command.split(' ')
    return runCatching {
        val vault = CardVault(file.absoluteFile.parentFile!!).open(file).vaultFile
        VaultActions.forFile(vault).firstOrNull { it.writesCard && it.id in words }
            ?.let { action -> VaultActions.warnings(vault, action).filter { it != action.caution } }
    }.getOrNull().orEmpty()
}
