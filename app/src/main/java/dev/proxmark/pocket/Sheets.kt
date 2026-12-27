package dev.proxmark.pocket

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.transport.UsbReaderDevice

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
                PickerTab.BLE -> BlePickerBody(model, bluetooth, requestBleScanPermission)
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
        Picker.UNAVAILABLE -> "This phone doesn’t have a Bluetooth adapter. You can still use USB OTG, Wi-Fi TCP, Offline Engine, or Demo."
        else -> if (model.paired.isEmpty()) "No paired Bluetooth Classic devices. Pair your reader in Android settings first."
        else "Choose your reader. Blue Shark usually appears as PM3_RDV4.0."
    }
    Text(title, style = typography.titleMedium, fontWeight = FontWeight.SemiBold)
    Text(
        description,
        Modifier.padding(top = 6.dp, bottom = 16.dp),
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
        "Connect a Proxmark3 RDV4, PM3 Easy, Generic, or Proxmark5 with a USB-C / OTG cable. Works without root.",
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
                "No USB serial reader detected. Plug in your Proxmark and tap Refresh.",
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
                            "USB ${reader.vidPid}" + if (reader.isKnownProxmark) "  ·  Proxmark" else "  ·  CDC-ACM",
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
    requestBleScanPermission: () -> Unit
) {
    Text("Bluetooth LE (Proxmark5 BWM)", style = typography.titleMedium, fontWeight = FontWeight.SemiBold)
    Text(
        "Scan for Proxmark5 BWM or BLE UART adapters nearby. Android 12+ scans without location access.",
        Modifier.padding(top = 6.dp, bottom = 14.dp),
        style = typography.bodyMedium,
        color = colorScheme.onSurfaceVariant
    )
    if (!model.bleScanPermitted()) {
        Action("Allow Bluetooth scan", R.drawable.ic_bluetooth, requestBleScanPermission)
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
                "No BLE readers discovered yet. Wake your Proxmark5 BWM and make sure Bluetooth is enabled.",
                Modifier.padding(16.dp),
                style = typography.bodyMedium,
                color = colorScheme.onSurfaceVariant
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
    Text(
        "Connect directly to a Proxmark5 BWM Wi-Fi server or a local TCP-UART bridge (`tcp:host:port`).",
        Modifier.padding(top = 6.dp, bottom = 14.dp),
        style = typography.bodyMedium,
        color = colorScheme.onSurfaceVariant
    )
    OutlinedTextField(
        value = model.tcpHost,
        onValueChange = { model.tcpHost = it },
        label = { Text("Host or IP address") },
        placeholder = { Text("192.168.4.1", fontFamily = FontFamily.Monospace) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
        textStyle = typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
    )
    Spacer(Modifier.height(10.dp))
    OutlinedTextField(
        value = model.tcpPort,
        onValueChange = { model.tcpPort = it.filter { ch -> ch.isDigit() } },
        label = { Text("TCP port") },
        placeholder = { Text("18888", fontFamily = FontFamily.Monospace) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
        textStyle = typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
    )
    Spacer(Modifier.height(16.dp))
    Action("Connect over TCP", R.drawable.ic_wifi) {
        model.connectTcp(model.tcpHost, model.tcpPort)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Appearance(model: PocketModel, dismiss: () -> Unit) {
    val extras = LocalPocketExtras.current
    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            Modifier
                .padding(horizontal = 22.dp)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 30.dp)
        ) {
            Text("Settings", style = typography.headlineSmall, fontWeight = FontWeight.SemiBold)

            // Workspace Layout: Full Suite vs Focused 1-Hand Field Mode
            Text("Interface Mode", Modifier.padding(top = 20.dp, bottom = 8.dp), style = typography.titleMedium)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SegmentedButton(
                    selected = !model.fieldMode,
                    onClick = { model.setFieldMode(false) },
                    shape = SegmentedButtonDefaults.itemShape(0, 2)
                ) { Text("Full Suite") }
                SegmentedButton(
                    selected = model.fieldMode,
                    onClick = { model.setFieldMode(true) },
                    shape = SegmentedButtonDefaults.itemShape(1, 2)
                ) { Text("Field Mode") }
            }
            Text(
                if (model.fieldMode) {
                    "Focused 1-hand cockpit: oversized Scan / Phone NFC thumb dock, live UID focus card, and instant Next Actions."
                } else {
                    "Complete 5-tab suite with Tools catalog, Vault Dump Editor, Oscilloscope, Trace Timeline, and 3D viewer."
                },
                Modifier.padding(top = 6.dp),
                style = typography.bodySmall,
                color = colorScheme.onSurfaceVariant
            )

            // Brightness (System / Light / Dark)
            Text("Appearance", Modifier.padding(top = 20.dp, bottom = 8.dp), style = typography.titleMedium)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                Theme.entries.forEachIndexed { i, mode ->
                    SegmentedButton(
                        selected = model.theme == mode,
                        onClick = { model.appearance(mode) },
                        shape = SegmentedButtonDefaults.itemShape(i, Theme.entries.size)
                    ) {
                        Text(mode.name)
                    }
                }
            }
            if (model.themeStyle.forcesDark || model.themeStyle.forcesLight) {
                Text(
                    if (model.themeStyle.forcesDark) "${model.themeStyle.label} always uses true dark surfaces."
                    else "${model.themeStyle.label} always uses high-contrast light surfaces.",
                    Modifier.padding(top = 6.dp),
                    style = typography.bodySmall,
                    color = colorScheme.onSurfaceVariant
                )
            }

            // Simple Theme Palette Swatches (2-column grid)
            Text("Theme", Modifier.padding(top = 20.dp, bottom = 8.dp), style = typography.titleMedium)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ThemeStyle.entries.chunked(2).forEach { rowItems ->
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        rowItems.forEach { style ->
                            val selected = model.themeStyle == style
                            Surface(
                                onClick = { model.setThemeStyle(style) },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(16.dp),
                                color = if (selected) colorScheme.primaryContainer else colorScheme.surfaceContainerLowest,
                                border = BorderStroke(
                                    width = if (selected) 2.dp else 1.dp,
                                    color = if (selected) colorScheme.primary
                                    else colorScheme.outlineVariant.copy(alpha = extras.cardBorderAlpha)
                                )
                            ) {
                                Row(
                                    Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        Modifier
                                            .size(26.dp)
                                            .background(style.swatchBackground, CircleShape)
                                            .border(1.5.dp, colorScheme.outlineVariant, CircleShape),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Box(
                                            Modifier
                                                .size(12.dp)
                                                .background(style.swatchPrimary, CircleShape)
                                        )
                                    }
                                    Spacer(Modifier.width(10.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            style.label,
                                            style = typography.labelLarge,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (selected) colorScheme.onPrimaryContainer else colorScheme.onSurface,
                                            maxLines = 1
                                        )
                                        Text(
                                            style.subtitle,
                                            style = typography.labelSmall,
                                            color = if (selected) colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                                            else colorScheme.onSurfaceVariant,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Text("Embedded Iceman Engine", Modifier.padding(top = 22.dp, bottom = 6.dp), style = typography.titleMedium)
            Text(
                "Engine: ${model.clientVersion}\n" +
                    "Bundled resources: ${model.luaScripts.size} Lua scripts, ${model.cmdScripts.size} cmd scripts, full key dictionaries & ATR/AID tables.\n" +
                    "Workspace path: ~/.proxmark3 (app-private storage).",
                style = typography.bodyMedium,
                color = colorScheme.onSurfaceVariant
            )
            Text("Data on this phone", Modifier.padding(top = 18.dp, bottom = 6.dp), style = typography.titleMedium)
            Text(
                "The last 40 diagnostic reports and 100 terminal history entries stay on this device. Dumps, traces and imported files stay in private storage under Tools → Vault. Clear reports in History.",
                style = typography.bodyMedium,
                color = colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(20.dp))
            Text(
                "Proxmark Pocket  ·  ${BuildConfig.VERSION_NAME}  ·  GPLv3",
                style = typography.labelMedium,
                color = colorScheme.primary
            )
        }
    }
}

@Composable
fun Guide(bluetooth: () -> Unit) {
    Text("Pair a Blue Shark", Modifier.padding(start = 4.dp, bottom = 12.dp), style = typography.headlineSmall)
    val steps = listOf(
        "Power up" to "Charge the battery, then switch on both power and Bluetooth on the adapter.",
        "Pair in Android" to "Open Bluetooth settings and select PM3_RDV4.0. Use the PIN from your adapter’s manual if asked. The blue light can keep blinking after pairing.",
        "Connect in Pocket" to "Return to Device, tap Connect device and allow Nearby devices if prompted. Select your paired reader. Pocket runs the full RRG/Iceman handshake before showing Connected."
    )
    steps.forEachIndexed { index, (title, body) ->
        Surface(color = colorScheme.surfaceContainerLowest, shape = groupShape(index, steps.size)) {
            Row(Modifier.fillMaxWidth().padding(17.dp)) {
                Box(
                    Modifier.size(32.dp).background(colorScheme.primaryContainer, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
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

    Text("USB OTG, BLE & Wi-Fi TCP", Modifier.padding(top = 24.dp, bottom = 6.dp), style = typography.titleMedium)
    Text(
        "Tap Connect device to switch between Bluetooth Classic (RDV4 Blue Shark), USB OTG Serial (RDV4, PM3 Easy, Generic, Proxmark5 over USB-C/OTG cable), Bluetooth LE (Proxmark5 BWM), and Wi-Fi TCP (`tcp:host:port`). Plugging in a Proxmark over USB OTG triggers automatic device detection, and active RF/flash jobs stay alive in a background foreground service even across screen rotation.",
        style = typography.bodyMedium,
        color = colorScheme.onSurfaceVariant
    )

    Text("Guided Flow, Tag Wallet & Phone NFC", Modifier.padding(top = 24.dp, bottom = 6.dp), style = typography.titleMedium)
    Text(
        "Start in Tools → Guided and tap Scan Tag (Auto) — or tap Phone NFC to identify ISO 14443-A / MIFARE / NTAG / NDEF tags right against the back of your phone even with no Proxmark connected. Save favorite cards in the persistent Tag Wallet for 1-tap reload into clone/emulate steps, and tap Sync keys → .dic to append newly recovered MIFARE keys straight to custom_keys.dic.",
        style = typography.bodyMedium,
        color = colorScheme.onSurfaceVariant
    )

    Text("Dump Editor, Diff & Cross-Format Vault", Modifier.padding(top = 24.dp, bottom = 6.dp), style = typography.titleMedium)
    Text(
        "Open Tools → Vault to inspect, edit, diff, and export MIFARE Classic, NTAG/Ultralight, and T5577 dumps. Supports binary .bin/.mfd, .eml, upstream RRG/Iceman .json, Flipper Zero .nfc & .rfid (with 1-tap T5577 clone/sim), and MIFARE Classic Tool .mct files. Manage custom .dic key dictionaries and export any file via Android’s Share sheet.",
        style = typography.bodyMedium,
        color = colorScheme.onSurfaceVariant
    )

    Text("Live RF Oscilloscope, Trace Timeline & Terminal", Modifier.padding(top = 24.dp, bottom = 6.dp), style = typography.titleMedium)
    Text(
        "Run `lf read`, `data load`, or `hw tune` to inspect real `g_GraphBuffer` waveforms with pinch-to-zoom, A/B measurement cursors (Δ samples / μs / estimated bitrate), and the decoded `g_DemodBuffer` logic strip. Dissect HF/LF protocol frames in the visual Trace Timeline, or open Terminal for full RRG/Iceman CLI access with ANSI colors, flag autocomplete, find-in-scrollback, font zoom, custom macro chips, and soft Ctrl+C.",
        style = typography.bodyMedium,
        color = colorScheme.onSurfaceVariant
    )

    Text("If the reader won’t respond", Modifier.padding(top = 24.dp, bottom = 6.dp), style = typography.titleMedium)
    Text(
        "Close other Proxmark clients and check cables or adapter power. On Bluetooth Classic, a solid blue light means the serial link is open. For USB OTG, some phones limit OTG power and work best with a powered hub or short USB-C cable. When flashing firmware over USB OTG, approve the bootloader USB permission dialog if Android prompts after the device reboots.",
        style = typography.bodyMedium,
        color = colorScheme.onSurfaceVariant
    )
}
