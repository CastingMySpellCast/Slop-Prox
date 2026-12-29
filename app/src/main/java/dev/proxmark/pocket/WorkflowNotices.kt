package dev.proxmark.pocket

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.tools.TagFrequency
import dev.proxmark.pocket.tools.NextStepAction
import dev.proxmark.pocket.tools.TagWorkflowEngine
import dev.proxmark.pocket.tools.VerifyOutcome
import dev.proxmark.pocket.tools.VerifyResult
import dev.proxmark.pocket.tools.WorkflowContext
import dev.proxmark.pocket.ui.Confirm
import dev.proxmark.pocket.ui.Corner
import java.io.File
import kotlinx.coroutines.delay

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
    val written = workflow.expected
    if (written != null && workflow.verify == null) {
        Notice("Written, but not checked yet. The reader can report success when nothing reached the card, " +
            "so check the copy before you rely on it.", problem = false)
    }
    workflow.verify?.let {
        // only a T5577 copy is offered again from the T5577 check
        val t5577 = workflow.expected?.let { tag -> tag.frequency != TagFrequency.HF_13_56 && tag.cloneTarget == "T5577" }
        val again = if (it.outcome == VerifyOutcome.NOTHING_READ && t5577 == true) {
            " If it still reads nothing, it may not have been written: tap T5577 to write it again."
        } else ""
        Notice(verifyText(it) + again, problem = it.outcome != VerifyOutcome.MATCH)
    }
    workflow.detectedTag?.let(TagWorkflowEngine::cannotBeCopied)?.let { Notice(it, problem = false) }
}

private fun verifyText(result: VerifyResult) = when (result.outcome) {
    VerifyOutcome.MATCH -> "Copy checked: it reads the same as ${result.wrote}. " +
        "Make sure the card on the antenna was the copy, not the original."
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
    // a firmware write cannot be disconnected, so say that instead of asking
    if (model.flashing) {
        // a backup or a reboot runs the same way but writes nothing
        val oneShot = model.controller.firmware.oneShot
        Confirm(
            if (oneShot) "The reader is busy" else "Firmware is being written",
            if (oneShot) "Stop the job on the Firmware page, or wait for it to finish."
            else "Disconnecting now could leave the reader unable to start. Wait until it has finished.",
            confirm = "OK", dismiss = null, onDismiss = dismiss, onConfirm = dismiss
        )
        return
    }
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

/**
 * True a moment after Stop was tapped. Force Reset takes Stop's place and drops the connection,
 * so it must not answer the second tap of someone who tapped Stop twice.
 */
@Composable
internal fun forceResetArmed(cancelRequested: Boolean): Boolean {
    var armed by remember { mutableStateOf(false) }
    LaunchedEffect(cancelRequested) {
        armed = false
        if (cancelRequested) {
            delay(FORCE_RESET_DELAY_MS)
            armed = true
        }
    }
    return armed && cancelRequested
}

private const val FORCE_RESET_DELAY_MS = 2_000L

/** The step to confirm, kept across a rotation by its id and command: it is dropped if no longer offered. */
@Composable
internal fun rememberPendingStep(steps: List<NextStepAction>): MutableState<NextStepAction?> {
    val key = rememberSaveable { mutableStateOf<String?>(null) }
    fun keyOf(step: NextStepAction) = "${step.id}\n${step.command}"
    return remember(steps, key) {
        object : MutableState<NextStepAction?> {
            override var value: NextStepAction?
                get() = steps.firstOrNull { keyOf(it) == key.value }
                set(step) { key.value = step?.let(::keyOf) }
            override fun component1() = value
            override fun component2(): (NextStepAction?) -> Unit = { value = it }
        }
    }
}

/** Where a saved trace went, under the plot it was saved from. */
internal fun savedTraceNotice(file: File?, demo: Boolean = false): String = when {
    file != null -> "Saved to Dumps and keys: ${file.name}"
    demo -> "The demo saves nothing."
    else -> "Could not save the trace."
}
