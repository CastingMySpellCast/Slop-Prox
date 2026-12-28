package dev.proxmark.pocket.screens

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
import dev.proxmark.pocket.ConfirmWriteDialog
import dev.proxmark.pocket.GuidedWorkflowSection
import dev.proxmark.pocket.Page
import dev.proxmark.pocket.PendingWrite
import dev.proxmark.pocket.PickerTab
import dev.proxmark.pocket.nfc.PhoneNfcTask
import dev.proxmark.pocket.ui.*

/** The connection, then the guided scan card, where each result decides what is offered next. */
@Composable
fun HomeScreen(app: AppScope) {
    val model = app.model
    var pendingWrite by remember { mutableStateOf<PendingWrite?>(null) }
    Body {
        if (model.showModel) ViewerLauncher({ app.open(Page.VIEWER) }, hide = {
            model.showModelOnHome(false)
            app.notify("3D model moved to Settings", "Undo") { model.showModelOnHome(true) }
        })
        Connection(app)
        Spacer(Modifier.height(Space.section))
        GuidedWorkflowSection(
            model = model,
            connect = app.connect,
            onRunStep = { step ->
                if (step.isDestructive && step.phoneNfcKind == null) {
                    pendingWrite = PendingWrite(
                        title = step.title,
                        command = step.command,
                        placementPrompt = step.placementPrompt,
                        switchToTerminal = false,
                        guidedStep = step
                    )
                } else {
                    model.executeGuidedStep(step, switchToTerminal = false)
                }
            },
            onEditStep = { command ->
                model.terminalInput = command
                app.open(Page.COMMANDS)
            },
            // The connect buttons are right above.
            showConnectHint = false
        )
    }
    pendingWrite?.let { pending -> ConfirmWriteDialog(pending, model) { pendingWrite = null } }
}

@Composable
private fun Connection(app: AppScope) {
    val model = app.model
    Text(if (model.connected) model.deviceName else "Proxmark Reader",
        Modifier.padding(bottom = 4.dp).semantics { heading() }, style = typography.headlineSmall,
        maxLines = 2, overflow = TextOverflow.Ellipsis)
    when (model.signal) {
        Signal.Demo -> Status(Signal.Demo, "Demo mode", detail = "Sample data")
        Signal.Busy -> Status(Signal.Busy, "Connecting…", detail = "Waiting for a reply")
        Signal.On -> Status(Signal.On, "Connected",
            detail = listOfNotNull(model.transport.shortLabel, model.latency?.let { "$it ms" }).joinToString(" · "))
        Signal.Off -> Status(Signal.Off, "Disconnected", detail = model.clientVersion)
    }
    Spacer(Modifier.height(16.dp))
    when (model.signal) {
        Signal.Demo -> Action("Exit demo", quiet = true, onClick = model::disconnect)
        Signal.Busy -> Action("Cancel", quiet = true, onClick = model::disconnect)
        Signal.On -> Row(Modifier.height(IntrinsicSize.Min), Arrangement.spacedBy(Space.gap)) {
            Action("Reader bench", Modifier.weight(1f).fillMaxHeight(), quiet = true) { app.open(Page.READER) }
            Action("Disconnect", Modifier.weight(1f).fillMaxHeight(), quiet = true, onClick = model::disconnect)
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
        Action("Reconnect ${last.label}", quiet = true) { model.reconnectLast(app.requestBluetoothPermission) }
    }
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
        TextButton(onClick = { app.connectTab(PickerTab.USB) }) { Text("USB OTG") }
        TextButton(onClick = { app.connectTab(PickerTab.BLE) }) { Text("BLE") }
        TextButton(onClick = { app.connectTab(PickerTab.TCP) }) { Text("Wi-Fi") }
    }
    Spacer(Modifier.height(Space.gap))
    Text("Phone NFC Standalone", style = typography.titleMedium)
    Note("Read, dump, clone Gen2/NTAG, write NDEF and emulate without a reader.")
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
        TextButton(onClick = { model.activePhoneNfcTask = PhoneNfcTask.Identify }) { Text("Scan ID") }
        TextButton(onClick = { model.activePhoneNfcTask = PhoneNfcTask.DumpMifareClassic(null) }) { Text("Dump MFC") }
        TextButton(onClick = { model.activePhoneNfcTask = PhoneNfcTask.DumpNtagUltralight(null) }) { Text("Dump NTAG") }
        TextButton(onClick = model::openPhoneNfcSuite) { Text("All") }
    }
}
