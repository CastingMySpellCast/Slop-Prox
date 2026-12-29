package dev.proxmark.pocket

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.tools.VerifyOutcome
import dev.proxmark.pocket.tools.VerifyResult
import dev.proxmark.pocket.tools.WorkflowContext
import dev.proxmark.pocket.ui.Confirm
import dev.proxmark.pocket.ui.Corner

/** What the last scan or check found that the card and its steps do not say by themselves. */
@Composable
internal fun WorkflowNotices(workflow: WorkflowContext) {
    if (workflow.scanMissed) {
        Notice("No card found. Place it flat on the antenna and scan again.", problem = true)
    }
    workflow.otherCardUid?.let { uid ->
        Notice(
            "The antenna read another card (UID $uid), not the one that was shown. Its dump is saved " +
                "under Dumps and keys. Scan this card to go on with it.",
            problem = true
        )
    }
    workflow.verify?.let { Notice(verifyText(it), problem = it.outcome != VerifyOutcome.MATCH) }
}

private fun verifyText(result: VerifyResult) = when (result.outcome) {
    VerifyOutcome.MATCH -> "Copy checked: it reads the same as ${result.wrote}."
    VerifyOutcome.MISMATCH -> "The copy does not match. Written: ${result.wrote}. Read back: ${result.read}. " +
        "Write it again, or try another blank."
    VerifyOutcome.NOTHING_READ -> "Nothing was read from the copy. Place it flat and check it again."
}

@Composable
private fun Notice(text: String, problem: Boolean) {
    Surface(
        Modifier.fillMaxWidth().padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
        shape = Corner.panel,
        color = if (problem) colorScheme.errorContainer else colorScheme.primaryContainer,
        contentColor = if (problem) colorScheme.onErrorContainer else colorScheme.onPrimaryContainer
    ) {
        Text(text, Modifier.padding(horizontal = 14.dp, vertical = 10.dp), style = typography.bodyMedium)
    }
}

/** Asked before the reader is let go: a command in the middle of a write would be cut off. */
@Composable
internal fun ConfirmDisconnect(model: PocketModel, dismiss: () -> Unit) {
    Confirm(
        "Disconnect the reader?",
        if (model.busy) "A command is still running. Disconnecting cuts it off, and a card being written may be left half done."
        else "The Proxmark is disconnected. Nothing saved on this phone is lost.",
        confirm = "Disconnect", dismiss = "Stay connected", danger = model.busy, onDismiss = dismiss
    ) {
        dismiss()
        model.disconnect()
    }
}
