package dev.proxmark.pocket.screens

import android.content.pm.PackageManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.AppScope
import dev.proxmark.pocket.ConfirmDisconnect
import dev.proxmark.pocket.ConfirmWriteDialog
import dev.proxmark.pocket.GuidedWorkflowSection
import dev.proxmark.pocket.Page
import dev.proxmark.pocket.PendingWrite
import dev.proxmark.pocket.PickerTab
import dev.proxmark.pocket.rememberPendingStep
import dev.proxmark.pocket.nfc.PhoneNfcTask
import dev.proxmark.pocket.ui.*

/** The connection, then the guided scan card, where each result decides what is offered next. */
@Composable
fun HomeScreen(app: AppScope) {
    val model = app.model
    val steps = remember(model.workflow, model.connected) { model.workflow.nextSteps(model.connected) }
    var pendingStep by rememberPendingStep(steps)
    Body {
        if (model.showModel) ViewerLauncher({ app.open(Page.VIEWER) }, enabled = model.canOpen(Page.VIEWER), hide = {
            model.showModelOnHome(false)
            app.notify("3D model moved to Settings", "Undo") { model.showModelOnHome(true) }
        })
        Connection(app)
        Spacer(Modifier.height(Space.section))
        GuidedWorkflowSection(
            model = model,
            connect = app.connect,
            onRunStep = { step ->
                // a phone write is confirmed by the Phone NFC sheet before it arms the reader
                if (step.isDestructive && step.phoneNfcKind == null) pendingStep = step
                else model.executeGuidedStep(step, switchToTerminal = false)
            },
            onEditStep = { command ->
                model.terminalInput = command
                app.open(Page.COMMANDS)
            },
            // The connect buttons are right above.
            showConnectHint = false
        )
    }
    pendingStep?.let { step ->
        ConfirmWriteDialog(
            PendingWrite(step.title, step.command, step.placementPrompt, switchToTerminal = false, guidedStep = step),
            model
        ) { pendingStep = null }
    }
}

@Composable
private fun Connection(app: AppScope) {
    val model = app.model
    var disconnecting by remember { mutableStateOf(false) }
    if (disconnecting) ConfirmDisconnect(model) { disconnecting = false }
    Text(if (model.connected) model.deviceName else "Proxmark Reader",
        Modifier.padding(bottom = 4.dp).semantics { heading() }, style = typography.headlineSmall,
        maxLines = 2, overflow = TextOverflow.Ellipsis)
    val listening = model.listening
    if (listening != null) Status(Signal.Busy, "Waiting for a reader…", detail = "Port ${listening.port}")
    else when (model.signal) {
        Signal.Demo -> Status(Signal.Demo, "Demo mode", detail = "Sample data")
        Signal.Busy -> Status(Signal.Busy, "Connecting…", detail = "Waiting for a reply")
        Signal.On -> Status(Signal.On, "Connected",
            detail = listOfNotNull(model.linkLabel, model.latency?.let { "$it ms" }).joinToString(" · "))
        Signal.Off -> Status(Signal.Off, "Disconnected")
    }
    if (model.signal == Signal.Off) Note("RDV4 · PM3 Easy · Proxmark5 · ${model.clientVersion}")
    Spacer(Modifier.height(16.dp))
    if (listening != null) Action("Cancel waiting", quiet = true, onClick = model::cancelListen)
    else when (model.signal) {
        Signal.Demo -> Action("Exit demo", quiet = true, onClick = model::disconnect)
        Signal.Busy -> Action("Cancel", quiet = true, onClick = model::cancel)
        Signal.On -> Row(Modifier.height(IntrinsicSize.Min), Arrangement.spacedBy(Space.gap)) {
            Action("Reader bench", Modifier.weight(1f).fillMaxHeight(), quiet = true,
                enabled = model.canOpen(Page.READER)) { app.open(Page.READER) }
            Action("Disconnect", Modifier.weight(1f).fillMaxHeight(), quiet = true) {
                if (model.busy || model.flashing) disconnecting = true else model.disconnect()
            }
        }
        Signal.Off -> Disconnected(app)
    }
}

/** Every way to get a reader on the line, then what the phone can do on its own. */
@Composable
private fun Disconnected(app: AppScope) {
    val model = app.model
    ConnectActions(app)
    model.lastConnection?.let { last ->
        Spacer(Modifier.height(Space.gap))
        Action("Reconnect ${last.label}", quiet = true, enabled = !model.busy) {
            model.reconnectLast(app.requestBluetoothPermission)
        }
    }
    FlowRow(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
        // A reader can't be connected while an offline command runs.
        TextButton(onClick = { app.connectTab(PickerTab.CLASSIC) }, enabled = !model.busy) { Text("Blue Shark") }
        TextButton(onClick = { app.connectTab(PickerTab.USB) }, enabled = !model.busy) { Text("USB OTG") }
        TextButton(onClick = { app.connectTab(PickerTab.BLE) }, enabled = !model.busy) { Text("BLE") }
        TextButton(onClick = { app.connectTab(PickerTab.TCP) }, enabled = !model.busy) { Text("Wi-Fi") }
    }
    val context = LocalContext.current
    val hasNfc = remember(context) { context.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC) }
    Text("Phone NFC Standalone", style = typography.titleMedium)
    Note("Uses this phone's NFC, no Proxmark needed. Reading never changes a card.")
    FlowRow(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
        TextButton(onClick = { model.activePhoneNfcTask = PhoneNfcTask.Identify }, enabled = hasNfc) {
            Text("Identify a card")
        }
        TextButton(onClick = { model.activePhoneNfcTask = PhoneNfcTask.DumpMifareClassic(null) }, enabled = hasNfc) {
            Text("Read MIFARE Classic")
        }
        TextButton(onClick = { model.activePhoneNfcTask = PhoneNfcTask.DumpNtagUltralight(null) }, enabled = hasNfc) {
            Text("Read NTAG")
        }
        TextButton(onClick = model::openPhoneNfcSuite) { Text("Write or emulate a tag") }
        TextButton(onClick = model::openPhoneNfcSuite) { Text("All NFC tools") }
    }
    if (!hasNfc) Note("This phone has no NFC, so it cannot read cards itself. Connect a Proxmark instead.")
}
