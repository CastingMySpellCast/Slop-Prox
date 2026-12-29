package dev.proxmark.pocket.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.AppScope
import dev.proxmark.pocket.Page
import dev.proxmark.pocket.R
import dev.proxmark.pocket.Report
import dev.proxmark.pocket.TestKind
import dev.proxmark.pocket.ui.*

/** One diagnostic before, during and after a run. Also shows saved reports from History. */
@Composable
fun CheckScreen(app: AppScope, kind: TestKind) {
    val model = app.model
    val report = model.result
    Body {
        if (model.demo || report?.demo == true) DemoNotice(Modifier.padding(bottom = 8.dp))
        if (report != null) {
            Reading(report)
            if (report.kind == TestKind.FIRMWARE) FirmwareNext(app)
        } else {
            Text(kind.summary, style = typography.headlineSmall)
            Text(kind.hint, Modifier.padding(top = 8.dp, bottom = 24.dp), style = typography.bodyLarge,
                color = colorScheme.onSurfaceVariant)
            if (model.busy) Progress(model.progress ?: "Checking connection…")
            else Status(model.signal, if (model.connected) model.deviceName else "Connect a reader to continue")
        }
        if (model.test == null) return@Body
        Spacer(Modifier.height(24.dp))
        when {
            model.busy -> Action(if (model.connecting || model.demo) "Cancel" else "Cancel and disconnect",
                quiet = true, onClick = model::cancel)
            !model.connected -> ConnectActions(app)
            else -> {
                if (report != null && kind == TestKind.ANTENNA) Banner(kind.hint, Modifier.padding(bottom = 16.dp))
                Action(if (report == null) kind.action else "Run again", onClick = model::runCheck)
            }
        }
    }
}

/** Version numbers alone do not say whether to act, so say what does and where. */
@Composable
private fun FirmwareNext(app: AppScope) {
    val warning = app.model.firmwareWarning
    Spacer(Modifier.height(Space.section))
    if (warning != null) Banner(warning.message, Modifier.padding(bottom = Space.gap), icon = R.drawable.ic_warning)
    else Note(
        "Pocket warns you when a connected reader's firmware does not match the app. " +
            "The matching firmware can be flashed from the Firmware page.",
        Modifier.padding(bottom = Space.gap)
    )
    Action("Open Firmware page", quiet = true) { app.model.navigate(Page.FIRMWARE) }
}

@Composable
private fun Reading(report: Report) {
    Text(report.summary, style = typography.headlineMedium)
    Note(report.device + " · " + report.date(), Modifier.padding(top = 4.dp))
    Chart(report)
    if (report.lowVoltage) Banner(
        "Voltage is low. Remove cards and metal, check that the antenna is firmly seated, then test again.",
        Modifier.padding(top = 16.dp), icon = R.drawable.ic_warning)
    Spacer(Modifier.height(24.dp))
    SelectionContainer {
        Column {
            report.lines.forEach { (label, value) -> Fact(label, value, block = label == "Build") }
        }
    }
}

/** The chart for each kind of report, if it has one. */
@Composable
private fun Chart(report: Report) {
    val samples = report.samples
    when (report.kind) {
        TestKind.LINK -> {
            SectionTitle("Reply time in ms")
            if (samples.isEmpty()) Note("No samples") else BarChart(samples, Modifier.padding(top = 6.dp))
        }
        TestKind.ANTENNA -> if (samples.size == 256) {
            SectionTitle("LF sweep")
            // Plot the measured samples against frequency, not the linear divider index.
            LineChart((255 downTo 19).map { Offset(12000f / (it + 1), samples[it].toFloat()) },
                "47 kHz", "600 kHz", "LF antenna response from 47 to 600 kHz")
        }
        TestKind.FIRMWARE -> Unit
    }
}
