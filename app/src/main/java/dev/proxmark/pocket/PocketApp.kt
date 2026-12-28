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
    var reference by rememberSaveable { mutableStateOf<String?>(null) }
    when (reference) {
        "docs" -> {
            OverlayPage("Documentation", { reference = null }) { dev.proxmark.pocket.screens.DocumentationPage() }
            return
        }
        "passport" -> {
            OverlayPage("Passport", { reference = null }) { dev.proxmark.pocket.screens.PassportPage(model) }
            return
        }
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
                CappedTextScale {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .heightIn(min = 64.dp)
                        .padding(start = if (model.detail || model.page == Page.GUIDE) 8.dp else 18.dp, end = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (model.detail || model.page == Page.GUIDE) {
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
                        if (model.page != Page.DEVICE && model.page != Page.GUIDE) {
                            val dot = when {
                                model.connected -> extras.statusConnected
                                model.connecting -> colorScheme.primary
                                else -> colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                            }
                            val badgeLabel = when {
                                model.connected -> model.transport.shortLabel
                                model.connecting -> "…"
                                else -> "Phone NFC"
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
                        if (model.page != Page.GUIDE) {
                            IconButton(onClick = { model.navigate(Page.GUIDE) }) { Symbol(R.drawable.ic_help_outline, "Guide") }
                        }
                        IconButton(onClick = { settings = true }) { Symbol(R.drawable.ic_settings, "Settings") }
                    }
                }
                }
            },
            bottomBar = {
                if (!model.detail) {
                    CappedTextScale {
                        NavigationBar(containerColor = colorScheme.surfaceContainerLow, tonalElevation = 0.dp) {
                            Page.bottomNav.forEach { destination ->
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
                                .padding(horizontal = 16.dp)
                                .padding(top = 4.dp)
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
                                .padding(horizontal = 16.dp)
                                .padding(top = 4.dp, bottom = 22.dp)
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
                                else -> {
                                    ReferenceLinks({ reference = "docs" }, { reference = "passport" })
                                    Guide(bluetooth)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (settings) Appearance(model) { settings = false }
    model.activePhoneNfcTask?.let { task ->
        dev.proxmark.pocket.nfc.PhoneNfcTaskSheet(
            task = task,
            model = model,
            onDismiss = { model.activePhoneNfcTask = null },
            onOpenSavedFile = { saved -> model.openVaultFile(saved) }
        )
    }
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
                    if (model.activeCommandLabel != null) "Sends a stop signal (Ctrl+C) to the running Iceman command."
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
    val extras = LocalPocketExtras.current
    if (model.connected) {
        ProxmarkLiveDeck(model = model, explore3d = explore)
    } else {
        // Tight, clean Proxmark Connect Card (zero Demo clutter)
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = colorScheme.primaryContainer,
            border = BorderStroke(1.dp, colorScheme.primary.copy(alpha = 0.25f))
        ) {
            Column(
                Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(shape = CircleShape, color = colorScheme.surface.copy(alpha = 0.8f)) {
                        Row(
                            Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val dot = if (model.connecting) colorScheme.primary else colorScheme.onSurfaceVariant
                            Box(Modifier.size(7.dp).background(dot, CircleShape))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (model.connecting) "Connecting…" else "Disconnected",
                                style = typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = colorScheme.onSurface
                            )
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    if (model.connecting) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    } else {
                        FilledTonalButton(
                            onClick = explore,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            shape = CircleShape
                        ) {
                            Symbol(R.drawable.ic_view3d, "Explore in 3D", modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("3D", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }

                Column {
                    Text(
                        "Proxmark Reader",
                        style = typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = colorScheme.onPrimaryContainer
                    )
                    Text(
                        "RDV4 · PM3 Easy · Proxmark5  ·  ${model.clientVersion}",
                        style = typography.bodySmall,
                        color = colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                    )
                }

                if (model.connecting) {
                    Action("Cancel", R.drawable.ic_close, onClick = model::disconnect)
                } else {
                    Action("Connect device", R.drawable.ic_bluetooth, onClick = connect)
                    model.lastConnection?.let { last ->
                        OutlinedButton(
                            onClick = { model.reconnectLast(requestBluetoothPermission) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            val lastIcon = when (last.kind) {
                                TransportKind.USB_OTG -> R.drawable.ic_usb
                                TransportKind.WIFI_TCP -> R.drawable.ic_wifi
                                else -> R.drawable.ic_bluetooth
                            }
                            Symbol(lastIcon, modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Reconnect ${last.label}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        FilledTonalButton(
                            onClick = { connectTab(PickerTab.USB) },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
                        ) {
                            Symbol(R.drawable.ic_usb, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("USB OTG", fontSize = 12.sp, maxLines = 1)
                        }
                        FilledTonalButton(
                            onClick = { connectTab(PickerTab.BLE) },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
                        ) {
                            Symbol(R.drawable.ic_bluetooth, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("BLE", fontSize = 12.sp, maxLines = 1)
                        }
                        FilledTonalButton(
                            onClick = { connectTab(PickerTab.TCP) },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
                        ) {
                            Symbol(R.drawable.ic_wifi, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Wi-Fi", fontSize = 12.sp, maxLines = 1)
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // Native Phone NFC Standalone Card (full HF capability with zero Proxmark connected)
        Surface(
            Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            color = colorScheme.surfaceContainerLowest,
            border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = extras.cardBorderAlpha))
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Symbol(R.drawable.ic_sensors, tint = colorScheme.primary, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Phone NFC Standalone", style = typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            "Read, dump, clone Gen2/NTAG, write NDEF & emulate HCE",
                            style = typography.bodySmall,
                            color = colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(
                        onClick = model::openPhoneNfcSuite,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) { Text("All →", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FilledTonalButton(
                        onClick = { model.activePhoneNfcTask = dev.proxmark.pocket.nfc.PhoneNfcTask.Identify },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
                    ) { Text("Scan ID", fontSize = 12.sp, maxLines = 1) }
                    FilledTonalButton(
                        onClick = { model.activePhoneNfcTask = dev.proxmark.pocket.nfc.PhoneNfcTask.DumpMifareClassic(null) },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
                    ) { Text("Dump MFC", fontSize = 12.sp, maxLines = 1) }
                    FilledTonalButton(
                        onClick = { model.activePhoneNfcTask = dev.proxmark.pocket.nfc.PhoneNfcTask.DumpNtagUltralight(null) },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
                    ) { Text("Dump NTAG", fontSize = 12.sp, maxLines = 1) }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            QuickTile(
                title = "Auto Scan",
                subtitle = "Guided flow",
                icon = R.drawable.ic_sensors,
                modifier = Modifier.weight(1f),
                onClick = { model.startGuidedScan("auto") }
            )
            QuickTile(
                title = "Vault",
                subtitle = "Dumps · Keys",
                icon = R.drawable.ic_folder,
                modifier = Modifier.weight(1f),
                onClick = {
                    model.navigate(Page.TOOLS)
                    model.toolCategory = dev.proxmark.pocket.tools.ToolCategory.VAULT
                }
            )
            QuickTile(
                title = "Console",
                subtitle = "pm3> CLI",
                icon = R.drawable.ic_commands,
                modifier = Modifier.weight(1f),
                onClick = { model.navigate(Page.COMMANDS) }
            )
        }
    }

    Text(
        "Diagnostics",
        Modifier.padding(start = 4.dp, top = 16.dp, bottom = 8.dp),
        style = typography.titleMedium,
        fontWeight = FontWeight.SemiBold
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
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    BadgeIcon(kind)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(kind.title, style = typography.titleSmall, fontWeight = FontWeight.SemiBold)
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
        shape = RoundedCornerShape(18.dp),
        color = colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = extras.cardBorderAlpha)),
        modifier = modifier
    ) {
        Column(
            Modifier.padding(horizontal = 10.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Symbol(icon, tint = colorScheme.primary, modifier = Modifier.size(21.dp))
            Spacer(Modifier.height(5.dp))
            Text(title, style = typography.labelLarge, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(subtitle, style = typography.labelSmall, color = colorScheme.onSurfaceVariant, maxLines = 1)
        }
    }
}

fun groupShape(index: Int, count: Int): RoundedCornerShape {
    val start = if (index == 0) 18.dp else 5.dp
    val end = if (index == count - 1) 18.dp else 5.dp
    return RoundedCornerShape(start, start, end, end)
}

@Composable
fun Action(label: String, icon: Int, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        shape = RoundedCornerShape(14.dp)
    ) {
        Symbol(icon, modifier = Modifier.size(19.dp))
        Spacer(Modifier.width(8.dp))
        Text(label, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, textAlign = TextAlign.Center)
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
    Box(Modifier.size(38.dp).background(base, CircleShape), contentAlignment = Alignment.Center) {
        Symbol(kind.icon, tint = foreground, modifier = Modifier.size(20.dp))
    }
}
