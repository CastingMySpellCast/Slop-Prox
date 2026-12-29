package dev.proxmark.pocket

import android.os.Build
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.transport.UsbAdapters
import dev.proxmark.pocket.transport.UsbReaderDevice
import dev.proxmark.pocket.ui.Select

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DevicePicker(
    model: PocketModel,
    bluetooth: () -> Unit,
    permissions: () -> Unit,
    requestBluetoothPermission: () -> Unit = permissions,
    requestBleScanPermission: () -> Unit,
    connectUsb: (UsbReaderDevice) -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = model::dismissPicker,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            Modifier
                .padding(horizontal = 20.dp)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 26.dp)
        ) {
            Text("Connect Proxmark", style = typography.headlineSmall)
            Spacer(Modifier.height(12.dp))

            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                PickerTab.entries.forEach { tab ->
                    FilterChip(
                        selected = model.pickerTab == tab,
                        onClick = { model.selectPickerTab(tab) },
                        label = { Text(tab.label) }
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            when (model.pickerTab) {
                PickerTab.CLASSIC -> ClassicPickerBody(model, bluetooth, permissions, requestBluetoothPermission)
                PickerTab.USB -> UsbPickerBody(model, connectUsb)
                PickerTab.BLE -> BlePickerBody(model, bluetooth, permissions, requestBleScanPermission)
                PickerTab.TCP -> TcpPickerBody(model)
            }
        }
    }
}

@Composable
private fun ColumnScope.ClassicPickerBody(
    model: PocketModel,
    bluetooth: () -> Unit,
    permissions: () -> Unit,
    requestBluetoothPermission: () -> Unit
) {
    val title = when (model.picker) {
        Picker.PERMISSION -> "Allow Nearby devices"
        Picker.OFF -> "Bluetooth is off"
        Picker.UNAVAILABLE -> "Bluetooth unavailable"
        else -> "Paired devices"
    }
    val description = when (model.picker) {
        Picker.PERMISSION -> "Grant Nearby devices permission to list paired Bluetooth Classic readers (USB OTG and Wi-Fi TCP work without Bluetooth permission)."
        Picker.OFF -> "Turn on Bluetooth, then pair your Proxmark3 in Android settings."
        Picker.UNAVAILABLE -> "This phone doesn’t have a Bluetooth adapter. Switch to USB OTG or Wi-Fi TCP above, or use Phone NFC / Offline Engine."
        else -> if (model.paired.isEmpty()) "No paired Bluetooth Classic devices. Pair your reader in Android settings first."
        else "Choose your reader. Blue Shark usually appears as PM3_RDV4.0."
    }
    val pairing = model.picker == Picker.OFF || model.picker == Picker.PAIRED
    Text(title, style = typography.titleMedium, fontWeight = FontWeight.SemiBold)
    Text(
        description,
        Modifier.padding(top = 6.dp, bottom = 14.dp),
        style = typography.bodyMedium,
        color = colorScheme.onSurfaceVariant
    )
    if (pairing) Text(
        "If Android asks for a pairing code, a Blue Shark’s is 1234.",
        Modifier.padding(bottom = 14.dp),
        style = typography.bodyMedium,
        color = colorScheme.onSurfaceVariant
    )
    if (model.picker == Picker.PAIRED) {
        model.paired.forEachIndexed { i, peer ->
            Surface(
                onClick = { model.connect(peer) },
                color = colorScheme.surfaceContainerLowest,
                shape = groupShape(i, model.paired.size)
            ) {
                Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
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
        Spacer(Modifier.height(10.dp))
    }
    when (model.picker) {
        Picker.UNAVAILABLE -> Action("Use USB OTG", R.drawable.ic_usb) { model.selectPickerTab(PickerTab.USB) }
        Picker.PERMISSION -> {
            Action("Grant Bluetooth permission", R.drawable.ic_bluetooth, requestBluetoothPermission)
            Spacer(Modifier.height(8.dp))
            TextButton(
                onClick = permissions,
                modifier = Modifier.align(Alignment.CenterHorizontally)
            ) { Text("Open App settings") }
        }
        else -> Action("Bluetooth settings", R.drawable.ic_bluetooth, bluetooth)
    }
    if (model.picker == Picker.PAIRED || model.picker == Picker.OFF) {
        TextButton(
            onClick = { model.showDevices(PickerTab.CLASSIC) },
            modifier = Modifier.align(Alignment.CenterHorizontally)
        ) {
            Symbol(R.drawable.ic_refresh, modifier = Modifier.size(18.dp))
            Text(" Refresh")
        }
    }
}

@Composable
private fun ColumnScope.UsbPickerBody(
    model: PocketModel,
    connectUsb: (UsbReaderDevice) -> Unit
) {
    Text("USB OTG Serial Readers", style = typography.titleMedium, fontWeight = FontWeight.SemiBold)
    Text(
        "Connect a Proxmark3 RDV4, PM3 Easy, Generic, or Proxmark5 with a USB-C / OTG cable, or reach its UART " +
            "through a CP210x, FTDI, CH34x or PL2303 serial adapter. Works without root.",
        Modifier.padding(top = 6.dp, bottom = 16.dp),
        style = typography.bodyMedium,
        color = colorScheme.onSurfaceVariant
    )
    val devices = model.usbDevices
    if (devices.isEmpty()) {
        Surface(
            Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            color = colorScheme.surfaceContainerLowest
        ) {
            Text(
                usbHelp(model.usbHostSupported, model.unknownUsbDevices),
                Modifier.padding(16.dp),
                style = typography.bodyMedium,
                color = colorScheme.onSurfaceVariant
            )
        }
    } else {
        devices.forEachIndexed { i, reader ->
            Surface(
                onClick = { connectUsb(reader) },
                color = colorScheme.surfaceContainerLowest,
                shape = groupShape(i, devices.size)
            ) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Symbol(R.drawable.ic_usb, tint = colorScheme.primary)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(reader.name, style = typography.titleMedium)
                        Text(
                            "USB ${reader.vidPid}  ·  ${reader.description}",
                            style = typography.bodySmall,
                            color = colorScheme.onSurfaceVariant
                        )
                    }
                    Symbol(R.drawable.ic_chevron_right)
                }
            }
            Spacer(Modifier.height(3.dp))
        }
    }
    if (devices.any { it.adapter != null }) {
        Text("Serial adapter baud rate", Modifier.padding(top = 12.dp), style = typography.titleSmall)
        // a list with the choice in plain sight: in a row of chips the chosen one was off the screen
        Select(
            UsbAdapters.BAUD_RATES, model.adapterBaud,
            { if (it == UsbAdapters.DEFAULT_BAUD) "$it (standard)" else it.toString() },
            Modifier.padding(top = 6.dp), select = model::selectAdapterBaud
        )
    }
    Spacer(Modifier.height(10.dp))
    TextButton(
        onClick = model::refreshUsbDevices,
        modifier = Modifier.align(Alignment.CenterHorizontally)
    ) {
        Symbol(R.drawable.ic_refresh, modifier = Modifier.size(18.dp))
        Text(" Refresh USB")
    }
}

@Composable
private fun ColumnScope.BlePickerBody(
    model: PocketModel,
    bluetooth: () -> Unit,
    permissions: () -> Unit,
    requestBleScanPermission: () -> Unit
) {
    Text("Bluetooth LE (Proxmark5 BWM)", style = typography.titleMedium, fontWeight = FontWeight.SemiBold)
    Text(
        "Scan for Proxmark5 BWM or BLE UART adapters nearby. " +
            // before Android 12 a BLE scan counts as locating the phone, and finds nothing with Location off
            if (Build.VERSION.SDK_INT >= 31) "No location access is needed."
            else "This Android version only allows it with the Location permission and Location switched on.",
        Modifier.padding(top = 6.dp, bottom = 14.dp),
        style = typography.bodyMedium,
        color = colorScheme.onSurfaceVariant
    )
    if (!model.bleScanPermitted()) {
        Action("Allow Bluetooth scan", R.drawable.ic_bluetooth, requestBleScanPermission)
        // after two refusals Android no longer asks, and the button above does nothing
        TextButton(onClick = permissions, modifier = Modifier.align(Alignment.CenterHorizontally)) {
            Text("App permissions")
        }
        return
    }
    if (model.bluetoothOff) {
        Text("Bluetooth is off", style = typography.titleSmall)
        Text(
            "Turn it on, and the search for readers starts by itself.",
            Modifier.padding(top = 4.dp, bottom = 12.dp),
            style = typography.bodyMedium,
            color = colorScheme.onSurfaceVariant
        )
        Action("Bluetooth settings", R.drawable.ic_bluetooth, bluetooth)
        return
    }
    if (model.bleScanning) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 12.dp)) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(10.dp))
            Text("Scanning for BLE readers…", style = typography.bodySmall, color = colorScheme.onSurfaceVariant)
        }
    }
    if (model.bleDevices.isEmpty()) {
        Surface(
            Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            color = colorScheme.surfaceContainerLowest
        ) {
            Text(
                model.bleError
                    ?: "No BLE readers discovered yet. Wake your Proxmark5 BWM and make sure Bluetooth is enabled.",
                Modifier.padding(16.dp),
                style = typography.bodyMedium,
                color = if (model.bleError != null) colorScheme.error else colorScheme.onSurfaceVariant
            )
        }
    } else {
        model.bleDevices.forEachIndexed { i, dev ->
            Surface(
                onClick = { model.connectBle(dev) },
                color = colorScheme.surfaceContainerLowest,
                shape = groupShape(i, model.bleDevices.size)
            ) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Symbol(R.drawable.ic_bluetooth, tint = colorScheme.primary)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(dev.name, style = typography.titleMedium)
                        Text("${dev.address.takeLast(8)}  ·  ${dev.rssi} dBm", style = typography.bodySmall)
                    }
                    Symbol(R.drawable.ic_chevron_right)
                }
            }
            Spacer(Modifier.height(3.dp))
        }
    }
    Spacer(Modifier.height(10.dp))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
        TextButton(onClick = model::startBleScanning) {
            Symbol(R.drawable.ic_refresh, modifier = Modifier.size(18.dp))
            Text(" Rescan")
        }
        TextButton(onClick = bluetooth) { Text("Bluetooth settings") }
    }
}

@Composable
private fun ColumnScope.TcpPickerBody(model: PocketModel) {
    Text("Wi-Fi / TCP Endpoint", style = typography.titleMedium, fontWeight = FontWeight.SemiBold)
    Spacer(Modifier.height(8.dp))
    NetworkPickerFields(model)
}

/** What to try when no reader shows up, told by what Android itself can see. */
private fun usbHelp(host: Boolean, unknown: List<String>): String = if (!host) {
    "This phone cannot act as a USB host (OTG), so it cannot use a reader over USB. Use Bluetooth or Wi-Fi."
} else buildString {
    append(
        if (unknown.isEmpty()) "No reader found. Android sees no USB device at all. Check:"
        else "No reader found. Android sees a USB device (${unknown.joinToString()}) that is not a reader " +
            "or serial adapter this app knows. Check:"
    )
    append("\n• The cable carries data. Many are charge-only, so try another one.")
    append("\n• It is plugged in through USB-C or an OTG adapter, and the reader’s lights come on.")
    append("\n• Some phones need OTG switched on in Android settings (search for “OTG”).")
    append("\nThen tap Refresh USB. If Android asks to allow access, tap OK.")
}
