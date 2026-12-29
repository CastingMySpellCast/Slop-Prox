package dev.proxmark.pocket.screens

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.IconButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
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
        EmptyState("No reports yet", "Run a diagnostic to save your first report.", "Go to Tools") { app.open(Page.TOOLS) }
    } else RowList(model.visibleHistory) { report ->
        ListRow(report.kind.icon, report.kind.title, report.summary, report.device + " · " + report.date()) {
            model.view(report)
        }
    }
}

@Composable
fun HistoryActions(app: AppScope) {
    if (!app.model.canClearHistory) return
    // Which list was asked about, the sample one or the saved one. Android can bring the app back without
    // demo mode, and a yes meant for the samples must not then clear the saved reports.
    var clearingDemo by rememberSaveable { mutableStateOf<Boolean?>(null) }
    IconButton(onClick = { clearingDemo = app.model.demo }) { Symbol(R.drawable.ic_delete_outline, "Clear history") }
    // the warning names what is kept: entries this version can't read
    if (clearingDemo == app.model.demo) Confirm("Clear history?", app.model.clearHistoryWarning(),
        confirm = "Clear", dismiss = "Cancel", danger = true, onDismiss = { clearingDemo = null }) {
        clearingDemo = null
        app.model.clearHistory()
    }
}
