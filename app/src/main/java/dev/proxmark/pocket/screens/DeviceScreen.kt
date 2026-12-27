package dev.proxmark.pocket.screens

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.AppScope
import dev.proxmark.pocket.Page
import dev.proxmark.pocket.TestKind
import dev.proxmark.pocket.ui.*

@Composable
fun DeviceScreen(app: AppScope) {
    val model = app.model
    Body {
        if (model.showModel) ViewerLauncher({ app.open(Page.VIEWER) }, hide = {
            model.showModelOnDevice(false)
            app.notify("3D model moved to Settings", "Undo") { model.showModelOnDevice(true) }
        })
        Text(model.deviceName, Modifier.padding(bottom = 4.dp), style = typography.headlineSmall,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        when (model.signal) {
            Signal.Demo -> Status(Signal.Demo, "Demo mode", detail = "Sample data")
            Signal.Busy -> Status(Signal.Busy, "Connecting…", detail = "Waiting for a reply")
            Signal.On -> Status(Signal.On, "Connected", detail = "${model.latency} ms")
            Signal.Off -> Status(Signal.Off, "Disconnected")
        }
        Spacer(Modifier.height(20.dp))
        when (model.signal) {
            Signal.Demo -> Action("Exit demo", quiet = true, onClick = model::disconnect)
            Signal.Busy -> Action("Cancel", quiet = true, onClick = model::disconnect)
            Signal.On -> Action("Disconnect", quiet = true, onClick = model::disconnect)
            Signal.Off -> ConnectActions(app)
        }
    }
    SectionTitle("Diagnostics", Modifier.padding(horizontal = Space.edge))
    RowList(TestKind.entries) { kind ->
        ListRow(kind.icon, kind.title, kind.summary) { model.select(kind) }
    }
}
