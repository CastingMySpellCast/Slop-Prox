package dev.proxmark.pocket.screens

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.AppScope
import dev.proxmark.pocket.Picker
import dev.proxmark.pocket.R
import dev.proxmark.pocket.ui.*

@Composable
fun DevicePicker(app: AppScope) {
    val model = app.model
    val title = when (model.picker) {
        Picker.PERMISSION -> "Allow Nearby devices"
        Picker.OFF -> "Bluetooth is off"
        Picker.UNAVAILABLE -> "Bluetooth unavailable"
        else -> "Paired devices"
    }
    val description = when (model.picker) {
        Picker.PERMISSION -> "Enable Nearby devices under Permissions to see paired readers. Pocket doesn’t use location."
        Picker.OFF -> "Turn on Bluetooth, then pair your Proxmark3 in Android settings."
        Picker.UNAVAILABLE -> "This phone doesn’t have a Bluetooth adapter. You can still explore with sample data."
        else -> if (model.paired.isEmpty()) "No paired Bluetooth Classic devices. Pair your reader in Android settings first."
            else "Choose your reader. Blue Shark usually appears as PM3_RDV4.0."
    }
    Sheet(title, model::dismissPicker) {
        Body { Note(description, Modifier.padding(top = 6.dp, bottom = 12.dp)) }
        if (model.picker == Picker.PAIRED) RowList(model.paired) { peer ->
            ListRow(R.drawable.ic_bluetooth, peer.name, "Address ending in " + peer.address.takeLast(5)) { model.connect(peer) }
        }
        Body(Modifier.padding(top = 12.dp)) {
            when (model.picker) {
                Picker.UNAVAILABLE -> Action("Try demo", onClick = model::startDemo)
                Picker.PERMISSION -> Action("App settings", onClick = app.openPermissions)
                else -> Action("Bluetooth settings", quiet = model.paired.isNotEmpty(), onClick = app.openBluetooth)
            }
            if (model.picker == Picker.PAIRED || model.picker == Picker.OFF) {
                TextButton(onClick = model::showDevices, Modifier.padding(top = 4.dp).align(Alignment.CenterHorizontally)) {
                    Text("Refresh")
                }
            }
        }
    }
}
