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
import dev.proxmark.pocket.transport.TransportKind
import dev.proxmark.pocket.transport.UsbReaderDevice

@Composable
fun Symbol(id: Int, description: String? = null, modifier: Modifier = Modifier, tint: Color = LocalContentColor.current) {
    Icon(painterResource(id), description, modifier.size(24.dp), tint)
}

@Composable
fun PocketApp(
    model: PocketModel,
    connect: () -> Unit,
    connectTab: (PickerTab) -> Unit = { connect() },
    bluetooth: () -> Unit,
    permissions: () -> Unit,
    requestBluetoothPermission: () -> Unit = permissions,
    requestBleScanPermission: () -> Unit = permissions,
    connectUsb: (UsbReaderDevice) -> Unit = model::connectUsb,
    pickImportFile: () -> Unit = {},
    pickFirmwareFiles: (unlockBootloader: Boolean, force: Boolean) -> Unit = { _, _ -> },
    share: (Report) -> Unit,
    shareText: (String) -> Unit = {},
    shareFile: (java.io.File) -> Unit = { file -> shareText(file.name) }
) {
    var viewing by rememberSaveable { mutableStateOf(false) }
    if (viewing) {
        ViewerScreen { viewing = false }
        return
    }
    var settings by rememberSaveable { mutableStateOf(false) }
    var clearing by remember(model.demo, model.page) { mutableStateOf(false) }
    var stopping by remember(model.progress != null) { mutableStateOf(false) }
    val extras = LocalPocketExtras.current

    if (model.fieldMode && !model.detail) {
        BackHandler(true) {
            if (model.progress != null) stopping = true
            else model.setFieldMode(false)
        }
        FieldModeScreen(
            model = model,
            connect = connect,
            requestBluetoothPermission = requestBluetoothPermission,
            onOpenSettings = { settings = true },
            onExitFieldMode = { model.setFieldMode(false) }
        )
    } else {
        val back = {
            when {
                model.progress != null -> stopping = true
                model.detail -> model.navigate(model.page)
                else -> model.navigate(Page.DEVICE)
            }
        }
        BackHandler(model.detail || model.page != Page.DEVICE) { back() }
        val detailKind = model.test ?: model.result?.kind
        Scaffold(
            topBar = {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .heightIn(min = 64.dp)
                        .padding(start = if (model.detail) 8.dp else 18.dp, end = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (model.detail) {
                        IconButton(onClick = back) { Symbol(R.drawable.ic_arrow_back, "Back") }
                    } else if (model.page == Page.DEVICE) {
                        Image(painterResource(R.drawable.pocket), null, Modifier.size(34.dp).clip(RoundedCornerShape(11.dp)))
                        Spacer(Modifier.width(10.dp))
                    }
                    val title = detailKind?.title ?: when (model.page) {
                        Page.DEVICE -> "Proxmark Pocket"
                        else -> model.page.title
                    }
                    Text(
                        title,
                        Modifier.weight(1f),
                        fontSize = 21.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = (-.55).sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (model.detail) {
                        model.result?.let { report ->
                            IconButton(onClick = { share(report) }) { Symbol(R.drawable.ic_share, "Share report") }
                        }
                    } else {
                        if (model.page != Page.DEVICE) {
                            val dot = when {
                                model.hardwareConnected -> extras.statusConnected
                                model.demo || model.connecting -> colorScheme.primary
                                else -> colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                            }
                            val badgeLabel = when {
                                model.hardwareConnected -> model.transport.shortLabel
                                model.demo -> "Demo"
                                model.connecting -> "…"
                                else -> "Offline"
                            }
                            Surface(
                                onClick = { if (!model.connected) connect() },
                                shape = CircleShape,
                                color = colorScheme.surfaceContainerLowest,
                                border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = extras.cardBorderAlpha))
                            ) {
                                Row(
                                    Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(Modifier.size(7.dp).background(dot, CircleShape))
                                    Spacer(Modifier.width(5.dp))
                                    Text(badgeLabel, style = typography.labelSmall, fontWeight = FontWeight.SemiBold)
                                }
                            }
                            Spacer(Modifier.width(6.dp))
                        }
                        if (model.page == Page.HISTORY && model.visibleHistory.isNotEmpty()) {
                            IconButton(onClick = { clearing = true }) { Symbol(R.drawable.ic_delete_outline, "Clear history") }
                        }
                        Surface(
                            onClick = { model.setFieldMode(true) },
                            shape = CircleShape,
                            color = colorScheme.primaryContainer,
                            border = BorderStroke(1.dp, colorScheme.primary.copy(alpha = 0.35f))
                        ) {
                            Text(
                                "Field",
                                Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                                style = typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = colorScheme.onPrimaryContainer
                            )
                        }
                        IconButton(onClick = { settings = true }) { Symbol(R.drawable.ic_settings, "Settings") }
                    }
                }
            },
            bottomBar = {
                if (!model.detail) {
                    NavigationBar(containerColor = colorScheme.surfaceContainerLow, tonalElevation = 0.dp) {
                        Page.entries.forEach { destination ->
                            NavigationBarItem(
                                selected = model.page == destination,
                                enabled = model.progress == null || destination == Page.COMMANDS,
                                onClick = { model.navigate(destination) },
                                icon = { Symbol(destination.icon) },
                                label = { Text(destination.title, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            )
                        }
                    }
                }
            }
        ) { padding ->
            Box(
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .imePadding(),
                contentAlignment = Alignment.TopCenter
            ) {
                key(model.page, detailKind) {
                    if (detailKind == null && (model.page == Page.TOOLS || model.page == Page.COMMANDS)) {
                        Column(
                            Modifier
                                .widthIn(max = 560.dp)
                                .fillMaxSize()
                                .padding(horizontal = 18.dp)
                                .padding(top = 6.dp)
                        ) {
                            if (model.page == Page.TOOLS) {
                                ToolsScreen(
                                    model = model,
                                    connect = connect,
                                    pickImportFile = pickImportFile,
                                    pickFirmwareFiles = pickFirmwareFiles,
                                    shareFile = shareFile
                                )
                            } else {
                                Commands(model, connect, shareText)
                            }
                        }
                    } else {
                        Column(
                            Modifier
                                .widthIn(max = 560.dp)
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 18.dp)
                                .padding(top = 6.dp, bottom = 26.dp)
                        ) {
                            when {
                                detailKind != null -> CheckScreen(model, detailKind, connect)
                                model.page == Page.DEVICE -> Device(
                                    model = model,
                                    connect = connect,
                                    connectTab = connectTab,
                                    requestBluetoothPermission = requestBluetoothPermission,
                                    explore = { viewing = true }
                                )
                                model.page == Page.HISTORY -> HistoryScreen(model)
                                else -> Guide(bluetooth)
                            }
                        }
                    }
                }
            }
        }
    }
    if (settings) Appearance(model) { settings = false }
    if (model.picker != Picker.NONE) {
        DevicePicker(
            model = model,
            bluetooth = bluetooth,
            permissions = permissions,
            requestBluetoothPermission = requestBluetoothPermission,
            requestBleScanPermission = requestBleScanPermission,
            connectUsb = connectUsb
        )
    }
    if (stopping && model.progress != null) {
        AlertDialog(
            onDismissRequest = { stopping = false },
            title = { Text("Stop the command?") },
            text = {
                Text(
                    if (model.demo) "Your previous demo reports will stay available."
                    else if (model.activeCommandLabel != null) "Sends a stop signal (Ctrl+C) to the running Iceman command."
                    else "Stopping closes the connection. A measurement in progress may finish on the reader."
                )
            },
            dismissButton = { TextButton(onClick = { stopping = false }) { Text("Keep running") } },
            confirmButton = {
                TextButton(onClick = {
                    stopping = false
                    model.cancel()
                }) { Text("Stop", color = colorScheme.error) }
            }
        )
    }
    if (clearing && model.page == Page.HISTORY) {
        AlertDialog(
            onDismissRequest = { clearing = false },
            title = { Text("Clear history?") },
            text = { Text("This permanently removes the reports shown here.") },
            dismissButton = { TextButton(onClick = { clearing = false }) { Text("Cancel") } },
            confirmButton = {
                TextButton(onClick = {
                    model.clearHistory()
                    clearing = false
                }) { Text("Clear", color = colorScheme.error) }
            }
        )
    }
    model.error?.let { message ->
        AlertDialog(
            onDismissRequest = { model.error = null },
            title = { Text("Connection ended") },
            text = { Text(message) },
            dismissButton = { TextButton(onClick = { model.error = null }) { Text("Close") } },
            confirmButton = {
                TextButton(onClick = {
                    model.error = null
                    model.setFieldMode(false)
                    model.navigate(Page.GUIDE)
                }) { Text("Pairing guide") }
            }
        )
    }
}

@Composable
private fun Device(
    model: PocketModel,
    connect: () -> Unit,
    connectTab: (PickerTab) -> Unit,
    requestBluetoothPermission: () -> Unit,
    explore: () -> Unit
) {
    val status = when {
        model.demo -> "Demo mode"
        model.connecting -> "Connecting…"
        model.hardwareConnected -> "Connected"
        else -> "Disconnected"
    }
    val description = when {
        model.demo -> "Sample data  ·  No Bluetooth"
        model.connecting -> "Waiting for the reader to reply"
        model.hardwareConnected -> "${model.transport.label}  ·  ${model.latency ?: 0} ms"
        else -> "RDV4 · PM3 Easy · Proxmark5  ·  ${model.clientVersion}"
    }
    Surface(shape = RoundedCornerShape(32.dp), color = colorScheme.primaryContainer) {
        Column(
            Modifier
                .padding(horizontal = 16.dp)
                .padding(top = 8.dp, bottom = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = CircleShape, color = colorScheme.surface.copy(alpha = .78f)) {
                    Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        val dot = when {
                            model.demo || model.connecting -> colorScheme.primary
                            model.hardwareConnected -> Color(0xFF369568)
                            else -> colorScheme.onSurfaceVariant
                        }
                        Box(Modifier.size(7.dp).background(dot, CircleShape))
                        Spacer(Modifier.width(7.dp))
                        Text(status, style = typography.labelMedium, color = colorScheme.onSurface)
                    }
                }
                Spacer(Modifier.weight(1f))
                if (!model.connected && !model.connecting) {
                    TextButton(onClick = model::startDemo, contentPadding = PaddingValues(horizontal = 5.dp)) {
                        Symbol(R.drawable.ic_play_arrow, modifier = Modifier.size(18.dp))
                        Text("Try demo", fontWeight = FontWeight.SemiBold)
                    }
                } else if (model.connecting) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                } else {
                    val connectedIcon = when (model.transport) {
                        TransportKind.USB_OTG -> R.drawable.ic_usb
                        TransportKind.WIFI_TCP -> R.drawable.ic_wifi
                        else -> R.drawable.ic_bluetooth_connected
                    }
                    Symbol(connectedIcon, tint = colorScheme.primary)
                }
            }
            ViewerLauncher(explore)
            Text(
                model.deviceName,
                style = typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = (-.6).sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
            Text(
                description,
                style = typography.bodyMedium,
                textAlign = TextAlign.Center,
                color = colorScheme.onPrimaryContainer.copy(alpha = .77f)
            )
            Spacer(Modifier.height(17.dp))
            if (model.connected || model.connecting) {
                Action(
                    when {
                        model.demo -> "Exit demo"
                        model.connecting -> "Cancel"
                        else -> "Disconnect"
                    },
                    if (model.demo || model.connecting) R.drawable.ic_close else R.drawable.ic_bluetooth_disabled,
                    onClick = model::disconnect
                )
            } else {
                Action("Connect device", R.drawable.ic_bluetooth, onClick = connect)
                model.lastConnection?.let { last ->
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = { model.reconnectLast(requestBluetoothPermission) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        val lastIcon = when (last.kind) {
                            TransportKind.USB_OTG -> R.drawable.ic_usb
                            TransportKind.WIFI_TCP -> R.drawable.ic_wifi
                            else -> R.drawable.ic_bluetooth
                        }
                        Symbol(lastIcon, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Reconnect ${last.label}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilledTonalButton(
                        onClick = { connectTab(PickerTab.USB) },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                    ) {
                        Symbol(R.drawable.ic_usb, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("USB OTG", maxLines = 1)
                    }
                    FilledTonalButton(
                        onClick = { connectTab(PickerTab.BLE) },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                    ) {
                        Symbol(R.drawable.ic_bluetooth, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("BLE", maxLines = 1)
                    }
                    FilledTonalButton(
                        onClick = { connectTab(PickerTab.TCP) },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                    ) {
                        Symbol(R.drawable.ic_wifi, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Wi-Fi", maxLines = 1)
                    }
                }
            }
        }
    }

    Text(
        "Quick Suite",
        Modifier.padding(start = 5.dp, top = 22.dp, bottom = 10.dp),
        style = typography.titleLarge,
        fontWeight = FontWeight.Medium,
        letterSpacing = (-.45).sp
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        QuickTile(
            title = "Auto Scan",
            subtitle = "Guided flow",
            icon = R.drawable.ic_sensors,
            modifier = Modifier.weight(1f),
            onClick = { model.startGuidedScan("auto") }
        )
        QuickTile(
            title = "All Tools",
            subtitle = "HF · LF · Lua",
            icon = R.drawable.ic_tools,
            modifier = Modifier.weight(1f),
            onClick = { model.navigate(Page.TOOLS) }
        )
        QuickTile(
            title = "Console",
            subtitle = "pm3> CLI",
            icon = R.drawable.ic_commands,
            modifier = Modifier.weight(1f),
            onClick = { model.navigate(Page.COMMANDS) }
        )
    }

    val extras = LocalPocketExtras.current
    Text(
        "Diagnostics",
        Modifier.padding(start = 5.dp, top = 22.dp, bottom = 12.dp),
        style = typography.titleLarge,
        fontWeight = FontWeight.Medium,
        letterSpacing = (-.45).sp
    )
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        TestKind.entries.forEachIndexed { i, kind ->
            Surface(
                onClick = { model.select(kind) },
                shape = groupShape(i, TestKind.entries.size),
                color = colorScheme.surfaceContainerLowest,
                border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = extras.cardBorderAlpha))
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 15.dp, vertical = 15.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    BadgeIcon(kind)
                    Column(Modifier.weight(1f).padding(horizontal = 13.dp)) {
                        Text(kind.title, style = typography.titleMedium, letterSpacing = (-.2).sp)
                        Text(kind.summary, style = typography.bodySmall, color = colorScheme.onSurfaceVariant)
                    }
                    Symbol(R.drawable.ic_chevron_right, tint = colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun QuickTile(
    title: String,
    subtitle: String,
    icon: Int,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val extras = LocalPocketExtras.current
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(22.dp),
        color = colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = extras.cardBorderAlpha)),
        modifier = modifier
    ) {
        Column(
            Modifier.padding(horizontal = 12.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Symbol(icon, tint = colorScheme.primary)
            Spacer(Modifier.height(6.dp))
            Text(title, style = typography.labelLarge, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(subtitle, style = typography.labelSmall, color = colorScheme.onSurfaceVariant, maxLines = 1)
        }
    }
}

fun groupShape(index: Int, count: Int): RoundedCornerShape {
    val start = if (index == 0) 24.dp else 5.dp
    val end = if (index == count - 1) 24.dp else 5.dp
    return RoundedCornerShape(start, start, end, end)
}

@Composable
fun Action(label: String, icon: Int, onClick: () -> Unit) {
    Button(onClick, Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
        Symbol(icon, modifier = Modifier.size(21.dp))
        Spacer(Modifier.width(8.dp))
        Text(label, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, textAlign = TextAlign.Center)
    }
}

@Composable
fun BadgeIcon(kind: TestKind) {
    val isDark = LocalPocketExtras.current.isDark
    val (base, foreground) = if (isDark) {
        when (kind) {
            TestKind.LINK -> Color(0xFF143127) to Color(0xFF6EE7B7)
            TestKind.ANTENNA -> Color(0xFF3A2310) to Color(0xFFFDBA74)
            TestKind.FIRMWARE -> Color(0xFF261E3C) to Color(0xFFC4B5FD)
        }
    } else {
        when (kind) {
            TestKind.LINK -> Color(0xFFDCEDE5) to Color(0xFF245E4B)
            TestKind.ANTENNA -> Color(0xFFFFE6CD) to Color(0xFF963C02)
            TestKind.FIRMWARE -> Color(0xFFE8E3FA) to Color(0xFF564483)
        }
    }
    Box(Modifier.size(44.dp).background(base, CircleShape), contentAlignment = Alignment.Center) {
        Symbol(kind.icon, tint = foreground)
    }
}
