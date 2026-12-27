package dev.proxmark.pocket.screens

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.IconButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.AppScope
import dev.proxmark.pocket.Page
import dev.proxmark.pocket.R
import dev.proxmark.pocket.ui.*

@Composable
fun HistoryScreen(app: AppScope) {
    val model = app.model
    if (model.demo) DemoNotice(Modifier.padding(start = Space.edge, bottom = 6.dp))
    if (model.visibleHistory.isEmpty()) {
        EmptyState("No reports yet", "Run a diagnostic to save your first report.", "Go to device") { app.open(Page.DEVICE) }
    } else RowList(model.visibleHistory) { report ->
        ListRow(report.kind.icon, report.kind.title, report.summary, report.device + " · " + report.date()) {
            model.view(report)
        }
    }
}

@Composable
fun HistoryActions(app: AppScope) {
    if (app.model.visibleHistory.isEmpty()) return
    var clearing by remember { mutableStateOf(false) }
    IconButton(onClick = { clearing = true }) { Symbol(R.drawable.ic_delete_outline, "Clear history") }
    if (clearing) Confirm("Clear history?", "This permanently removes the reports shown here.",
        confirm = "Clear", dismiss = "Cancel", danger = true, onDismiss = { clearing = false }) {
        clearing = false
        app.model.clearHistory()
    }
}
