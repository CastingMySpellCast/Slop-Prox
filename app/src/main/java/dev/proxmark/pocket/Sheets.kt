package dev.proxmark.pocket

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DevicePicker(model: PocketModel, bluetooth: () -> Unit, permissions: () -> Unit) {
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
    ModalBottomSheet(onDismissRequest = model::dismissPicker,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.padding(horizontal = 20.dp).verticalScroll(rememberScrollState()).padding(bottom = 26.dp)) {
            Text(title, style = typography.headlineSmall)
            Text(description, Modifier.padding(top = 8.dp, bottom = 18.dp),
                style = typography.bodyMedium, color = colorScheme.onSurfaceVariant)
            if (model.picker == Picker.PAIRED) {
                model.paired.forEachIndexed { i, peer ->
                    Surface(onClick = { model.connect(peer) }, color = colorScheme.surfaceContainerLowest,
                        shape = groupShape(i, model.paired.size)) {
                        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Symbol(R.drawable.ic_bluetooth, tint = colorScheme.primary)
                            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                Text(peer.name, style = typography.titleMedium)
                                Text("Address ending in " + peer.address.takeLast(5), style = typography.bodySmall)
                            }
                            Symbol(R.drawable.ic_chevron_right)
                        }
                    }
                    Spacer(Modifier.height(3.dp))
                }
                Spacer(Modifier.height(12.dp))
            }
            when (model.picker) {
                Picker.UNAVAILABLE -> Action("Try demo", R.drawable.ic_play_arrow, model::startDemo)
                Picker.PERMISSION -> Action("App settings", R.drawable.ic_settings, permissions)
                else -> Action("Bluetooth settings", R.drawable.ic_bluetooth, bluetooth)
            }
            if (model.picker == Picker.PAIRED || model.picker == Picker.OFF) {
                TextButton(onClick = model::showDevices, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                    Symbol(R.drawable.ic_refresh, modifier = Modifier.size(18.dp))
                    Text(" Refresh")
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Appearance(model: PocketModel, dismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = dismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.padding(horizontal = 22.dp).verticalScroll(rememberScrollState()).padding(bottom = 30.dp)) {
            Text("Settings", style = typography.headlineSmall)
            Text("Appearance", Modifier.padding(top = 24.dp, bottom = 8.dp), style = typography.titleMedium)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                Theme.entries.forEachIndexed { i, mode ->
                    SegmentedButton(selected = model.theme == mode, onClick = { model.appearance(mode) },
                        shape = SegmentedButtonDefaults.itemShape(i, Theme.entries.size)) {
                        Text(mode.name)
                    }
                }
            }
            Text("Data on this phone", Modifier.padding(top = 24.dp, bottom = 6.dp), style = typography.titleMedium)
            Text("The last 40 reports stay on this device. Clear them in History. Demo results disappear when you exit the demo.",
                style = typography.bodyMedium, color = colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(22.dp))
            Text("Proxmark Pocket  ·  " + BuildConfig.VERSION_NAME, style = typography.labelMedium, color = colorScheme.primary)
        }
    }
}

@Composable
fun Guide(bluetooth: () -> Unit) {
    Text("Pair a Blue Shark", Modifier.padding(start = 4.dp, bottom = 12.dp), style = typography.headlineSmall)
    val steps = listOf(
        "Power up" to "Charge the battery, then switch on both power and Bluetooth on the adapter.",
        "Pair in Android" to "Open Bluetooth settings and select PM3_RDV4.0. Use the PIN from your adapter’s manual if asked. The blue light can keep blinking after pairing.",
        "Connect in Pocket" to "Return to Device, tap Connect device and allow Nearby devices if prompted. Select your paired reader. Pocket checks for a reply before showing Connected."
    )
    steps.forEachIndexed { index, (title, body) ->
        Surface(color = colorScheme.surfaceContainerLowest, shape = groupShape(index, steps.size)) {
            Row(Modifier.fillMaxWidth().padding(17.dp)) {
                Box(Modifier.size(32.dp).background(colorScheme.primaryContainer, CircleShape),
                    contentAlignment = Alignment.Center) {
                    Text((index + 1).toString(), color = colorScheme.primary, fontWeight = FontWeight.Bold)
                }
                Column(Modifier.padding(start = 14.dp)) {
                    Text(title, style = typography.titleMedium)
                    Text(body, Modifier.padding(top = 4.dp), style = typography.bodyMedium, color = colorScheme.onSurfaceVariant)
                }
            }
        }
        Spacer(Modifier.height(3.dp))
    }
    Spacer(Modifier.height(14.dp))
    Action("Bluetooth settings", R.drawable.ic_bluetooth, bluetooth)
    Text("Run hardware commands", Modifier.padding(top = 24.dp, bottom = 6.dp), style = typography.titleMedium)
    Text("In Commands, choose Ping, Tune or Version. Tap Run to send the request directly from this phone. Move cards and metal away before Tune. Copy saves the displayed text to your clipboard. Clear empties the output without deleting History.",
        style = typography.bodyMedium, color = colorScheme.onSurfaceVariant)
    Text("If the reader won’t respond", Modifier.padding(top = 26.dp, bottom = 6.dp), style = typography.titleMedium)
    Text("Close other clients and unplug any paired USB Bluetooth dongle. Hold the reader near the phone. A solid blue light means the serial link is open. If the connection check still fails, confirm the reader has Bluetooth-enabled RRG firmware with NG support.",
        style = typography.bodyMedium, color = colorScheme.onSurfaceVariant)
}
