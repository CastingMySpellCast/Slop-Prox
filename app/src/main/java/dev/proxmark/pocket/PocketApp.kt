package dev.proxmark.pocket

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.nativebridge.FirmwareMismatch
import dev.proxmark.pocket.transport.TransportKind
import dev.proxmark.pocket.plot.PlotWindows
import dev.proxmark.pocket.screens.CheckScreen
import dev.proxmark.pocket.screens.cramped
import dev.proxmark.pocket.screens.icon
import dev.proxmark.pocket.screens.signal
import dev.proxmark.pocket.ui.*

/** The shell around every page. Pages are registered in Pages.kt and shouldn't need changes here. */
@Composable
fun PocketApp(app: AppScope) {
    val model = app.model
    val page = model.page
    // above every early return, so that a page keeps its place while something covers it
    val pageStates = rememberSaveableStateHolder()
    // Back and the quick menu return to where a page was left. Any other page starts at its top again.
    val kept = model.openPages + model.menu
    LaunchedEffect(kept) { (Page.entries - kept.toSet()).forEach { pageStates.removeState(it.name) } }
    val connectReader = app.connect.takeIf { !model.connected && !model.demo }
    // firmware/standalone options: a full-screen overlay until it gets its own Page route
    if (model.firmwareScreen) {
        FirmwareScreen(model, app.shareFile) { model.firmwareScreen = false }
        return
    }
    var stopping by remember(model.progress != null) { mutableStateOf(false) }
    // Back asks before leaving a running command: a diagnostic, the terminal, or a page that can't be opened
    // meanwhile (the command was started there). From a page that was only visited it just goes back.
    // Stop does nothing while firmware is being written, so it is not offered then
    val askStop = {
        val firmware = model.controller.firmware
        if (model.flashing && !firmware.oneShot && !firmware.waitingForEnter) {
            model.actionFailed("Firmware is being written. Wait for it to finish.")
        } else stopping = true
    }
    val back = {
        val runsHere = model.test != null || !model.detail && (page == Page.COMMANDS || !page.whileBusy)
        if (model.progress != null && runsHere) askStop() else model.back()
    }

    CompositionLocalProvider(LocalConnectReader provides connectReader) {
        // Field Mode's one-handed cockpit stands in for the pages, but not for a diagnostic, Settings or the guide.
        if (model.fieldMode && !model.detail && !page.besideCockpit) {
            BackHandler {
                if (model.progress != null) askStop() else model.setFieldMode(false)
            }
            Box {
                FieldModeScreen(
                    model = model,
                    connect = app.connect,
                    requestBluetoothPermission = app.requestBluetoothPermission,
                    onOpenSettings = { app.open(Page.SETTINGS) },
                    onExitFieldMode = { model.setFieldMode(false) }
                )
                Box(Modifier.align(Alignment.BottomCenter).navigationBarsPadding()) { Notices(model) }
            }
        } else Shell(app, pageStates, back)
    PlotWindows(model)
    }
    model.phoneNfcSheet?.let { sheet ->
        dev.proxmark.pocket.nfc.PhoneNfcTaskSheet(
            sheet = sheet,
            model = model,
            onDismiss = { model.activePhoneNfcTask = null },
            onOpenSavedFile = { saved -> model.openVaultFile(saved) }
        )
    }
    // a reader that was waited for has arrived
    LaunchedEffect(model.hardwareConnected) { if (model.hardwareConnected) model.dismissPicker() }
    if (model.picker != Picker.NONE) {
        DevicePicker(
            model = model,
            bluetooth = app.openBluetooth,
            permissions = app.openPermissions,
            requestBluetoothPermission = app.requestBluetoothPermission,
            requestBleScanPermission = app.requestBleScanPermission,
            connectUsb = app.connectUsb
        )
    }
    if (model.showCommandBrowser) {
        dev.proxmark.pocket.commands.CommandBrowserDialog(model) { model.showCommandBrowser = false }
    }
    if (stopping && model.progress != null) {
        // already told to stop: only a force reset is left
        if (model.cancelRequested) {
            Confirm("Still stopping", "Force Reset ends the command by closing the connection to the reader.",
                confirm = "Force Reset", dismiss = "Keep waiting", danger = true, onDismiss = { stopping = false }) {
                stopping = false
                model.forceDisconnect()
            }
        } else Confirm("Stop the command?",
            if (model.activeCommandLabel != null) "Asks the running command to stop. Some only end with the button on the reader."
            else "Stopping closes the connection. A measurement in progress may finish on the reader.",
            confirm = "Stop", dismiss = "Keep running", danger = true, onDismiss = { stopping = false }) {
            stopping = false
            model.cancel()
        }
    }
    model.quickFlash?.let { plan ->
        val reader = if (model.connected) "${model.deviceName} · ${model.linkLabel}" else "the reader on USB"
        Confirm(
            plan.title,
            (listOf("Images: ${plan.images.joinToString(", ")}\nThrough: $reader") + plan.warnings +
                "Keep the reader connected and the app open until it finishes.").joinToString("\n\n"),
            confirm = "Flash", dismiss = "Cancel", danger = true, onDismiss = model::dropQuickFlash,
            onConfirm = model::confirmQuickFlash
        )
    }
    if (model.controller.unfinishedBootrom && !model.busy) {
        // the write may have worked, with only the question about which reader it was left open
        val asked = model.controller.bootromQuestion != null
        Confirm(
            if (asked) "One question about your reader" else "Do not unplug the reader",
            if (asked) "The start-up code (bootrom) was written, but the app still has to know which reader " +
                "that was. Open Firmware to answer."
            else "Writing its bootrom, the start-up code, did not finish. Keep it plugged in and do not press its " +
                "button. Open Firmware and flash the bootrom again.",
            confirm = "Open Firmware", dismiss = "Later", danger = true,
            onDismiss = model.controller::dismissUnfinishedBootrom
        ) {
            model.controller.dismissUnfinishedBootrom()
            model.firmwareScreen = true
        }
    }
    val warning = model.firmwareWarning?.takeIf { !model.busy }
    if (warning != null) {
        // a refused reader also sets the error, which this dialog stands in for
        val close = {
            if (warning.mismatch == FirmwareMismatch.PROTOCOL) model.error = null
            model.dismissFirmwareWarning()
        }
        Confirm("Update the firmware", warning.message, confirm = "Open Firmware", dismiss = "Later", onDismiss = close) {
            close()
            model.setFieldMode(false)
            // straight to the firmware that comes with the app, not the page that asks for files
            model.firmwareScreen = true
        }
    } else model.error?.let { message ->
        val close = { model.error = null }
        // a refused flash, for one, is reported with the reader still there
        val unlinked = message == model.unlinkedError
        val title = when {
            model.connected -> "Not done"
            message == model.connectError -> "Couldn’t connect"
            unlinked -> "Not done"
            else -> "Connection ended"
        }
        if (model.connected || unlinked) {
            Confirm(title, message, confirm = "Close", dismiss = null, onDismiss = close, onConfirm = close)
        } else {
            val failedConnect = message == model.connectError
            val attempt = model.failedAttempt.takeIf { failedConnect }
            // the guide covers a paired Bluetooth reader, and cannot be opened over a host tool that runs on
            val kind = if (failedConnect) attempt?.kind else model.lastConnection?.kind
            val guide = model.canOpen(Page.GUIDE) && (kind == null || kind == TransportKind.BLUETOOTH_CLASSIC)
            val again: (() -> Unit)? = when {
                failedConnect -> attempt?.retry
                model.busy || model.lastConnection == null -> null
                else -> { { model.reconnectLast(app.requestBluetoothPermission) } }
            }
            val firmware = attempt?.firmwareHelp == true
            val openGuide = {
                close()
                model.setFieldMode(false)
                app.open(Page.GUIDE)
            }
            val confirm = when {
                again != null -> if (failedConnect) "Try again" else "Reconnect"
                guide -> "Pairing guide"
                else -> "Close"
            }
            Confirm(
                title,
                when {
                    firmware -> "$message\n\nAn interrupted update or very old firmware can leave a reader " +
                        "unable to answer. Open Firmware to flash it."
                    attempt?.byAddress == true -> "$message\n\nIf the reader makes its own Wi-Fi network, turn " +
                        "mobile data off, or choose to stay on that Wi-Fi when Android asks."
                    else -> message
                },
                confirm = confirm,
                dismiss = "Close".takeIf { confirm != "Close" },
                other = when {
                    firmware -> "Open Firmware"
                    again != null && guide -> "Pairing guide"
                    else -> null
                },
                onOther = {
                    if (!firmware) openGuide() else {
                        close()
                        model.setFieldMode(false)
                        model.firmwareScreen = true
                    }
                },
                onDismiss = close
            ) {
                when {
                    again != null -> {
                        close()
                        again()
                    }
                    guide -> openGuide()
                    else -> close()
                }
            }
        }
    }
}

@Composable
private fun Shell(app: AppScope, pageStates: SaveableStateHolder, back: () -> Unit) {
    val model = app.model
    val page = model.page
    // A diagnostic or saved report covers the page it was opened from.
    val check = model.test ?: model.result?.kind
    // In Field Mode the pages here are open over the cockpit, so they only lead back to it.
    val nested = model.detail || model.fieldMode || page !in model.menu
    val wide = LocalConfiguration.current.screenWidthDp >= 600
    val cramped = cramped()
    // On the start page too while a command runs, where Back would otherwise leave the app without asking.
    BackHandler(nested || page != Page.start || model.progress != null) { back() }
    // The top bar's arrow goes the same way as the system gesture, so a page that has its own
    // steps to retrace (an open document, a passport) handles them first.
    val dispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    val arrow: () -> Unit = { dispatcher?.onBackPressed() ?: back() }

    Surface(color = colorScheme.surface) {
        Row {
            if (wide && !nested) SideMenu(model)
            Scaffold(
                Modifier.weight(1f).then(if (wide && !nested)
                    Modifier.consumeWindowInsets(WindowInsets.safeDrawing.only(WindowInsetsSides.Start)) else Modifier),
                contentWindowInsets = WindowInsets.safeDrawing,
                snackbarHost = { Notices(model) },
                topBar = {
                    CappedTextScale { Column {
                        TopBar(check?.title ?: page.heading, Modifier.windowInsetsPadding(
                            WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
                            back = if (nested) arrow else null) {
                            if (model.detail) {
                                model.result?.let { report ->
                                    IconButton(onClick = { app.share(report) }) { Symbol(R.drawable.ic_share, "Share report") }
                                }
                            } else {
                                if (page.status) ConnectionChip(app, cramped)
                                if (model.connected && model.firmwareReminder != null) {
                                    IconButton(onClick = model::showFirmwareReminder) {
                                        Symbol(R.drawable.ic_warning, "Firmware does not match the app")
                                    }
                                }
                                if (!nested) TextButton(onClick = { model.setFieldMode(true) }) { Text("Field") }
                                page.actions(app)
                                if (!nested) IconButton(onClick = { app.open(Page.SETTINGS) }) {
                                    Symbol(R.drawable.ic_settings, "Settings")
                                }
                            }
                        }
                        // On every page: it stays in view however far the page is scrolled.
                        dev.proxmark.pocket.nfc.HceActiveBanner()
                    } }
                },
                bottomBar = { if (!wide && !nested) BottomMenu(model) }
            ) { padding ->
                Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(),
                    contentAlignment = Alignment.TopCenter) {
                    key(page, check) {
                        val entrance = entrance()
                        val scrolling = entrance.widthIn(max = 560.dp).fillMaxWidth()
                        if (check != null) {
                            Column(scrolling.verticalScroll(rememberScrollState()).padding(top = 4.dp, bottom = Space.section)) {
                                CheckScreen(app, check)
                            }
                        } else pageStates.SaveableStateProvider(page.name) {
                            if (page.scrolls) {
                                Column(scrolling.verticalScroll(rememberScrollState())
                                    .padding(top = 4.dp, bottom = Space.section)) {
                                    page.content(this, app)
                                    Links(app, page)
                                }
                            } else Column(entrance.fillMaxSize()) { page.content(this, app) }
                        }
                    }
                }
            }
        }
    }
}

/** The reader link, on pages that use it. Tapping it connects. An icon where words would squeeze the title. */
@Composable
private fun ConnectionChip(app: AppScope, cramped: Boolean) {
    val model = app.model
    var disconnecting by remember { mutableStateOf(false) }
    if (disconnecting) ConfirmDisconnect(model) { disconnecting = false }
    val connect = {
        if (!model.connected) app.connect()
        else disconnecting = true
    }
    val waiting = model.listening != null
    val label = when {
        model.demo -> model.transport.shortLabel
        model.connected -> model.linkLabel
        waiting -> "Waiting"
        model.connecting -> "Connecting"
        else -> "Connect"
    }
    // Nothing can be connected while an offline command runs.
    val usable = model.connected || waiting || !model.busy
    val dimmed = Modifier.alpha(if (usable) 1f else .5f)
    if (cramped) IconButton(onClick = connect, modifier = dimmed, enabled = usable) {
        Symbol(if (model.connected) model.transport.icon else R.drawable.ic_link,
            label, tint = if (model.connected) colorScheme.tertiary else colorScheme.onSurfaceVariant)
    } else Surface(onClick = connect, modifier = dimmed, enabled = usable, shape = Corner.chip,
        color = colorScheme.surfaceContainer) {
        Status(model.signal, label, Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
    }
}

/** New pages ease in. Compose skips this when animations are turned off in Android settings. */
@Composable
private fun entrance(): Modifier {
    val shown = remember { Animatable(0f) }
    LaunchedEffect(Unit) { shown.animateTo(1f, tween(180)) }
    return Modifier.graphicsLayer {
        alpha = shown.value
        translationY = (1f - shown.value) * 8.dp.toPx()
    }
}

/** Rows for the pages placed under this one. */
@Composable
private fun Links(app: AppScope, parent: Page) {
    app.children(parent).groupBy { (it.place as? Place.Under)?.group ?: "More" }.forEach { (group, pages) ->
        SectionTitle(group, Modifier.padding(horizontal = Space.edge))
        RowList(pages) { page ->
            ListRow(page.icon, page.title, page.summary, enabled = app.model.canOpen(page)) { app.open(page) }
        }
    }
}

@Composable
private fun BottomMenu(model: PocketModel) = Column {
    HorizontalDivider(color = colorScheme.outlineVariant)
    // Labels stop growing at 1.2x so the longest still fits a narrow phone.
    val scale = LocalDensity.current.fontScale
    val labelSize = typography.labelMedium.fontSize * (minOf(scale, 1.2f) / scale)
    NavigationBar(containerColor = colorScheme.surface, tonalElevation = 0.dp) {
        model.menu.forEach { page ->
            NavigationBarItem(
                selected = model.page == page,
                enabled = model.canOpen(page),
                onClick = { model.navigate(page) },
                icon = { Symbol(page.icon) },
                label = { Text(page.title, fontSize = labelSize, softWrap = false) }
            )
        }
    }
}

/** Replaces the bottom menu on tablets, unfolded phones and most phones held sideways. */
@Composable
private fun SideMenu(model: PocketModel) = Row {
    NavigationRail(containerColor = colorScheme.surface,
        windowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical + WindowInsetsSides.Start)) {
        Column(Modifier.fillMaxHeight().verticalScroll(rememberScrollState()), Arrangement.spacedBy(4.dp)) {
            model.menu.forEach { page ->
                NavigationRailItem(
                    selected = model.page == page,
                    enabled = model.canOpen(page),
                    onClick = { model.navigate(page) },
                    icon = { Symbol(page.icon) },
                    // the rail is narrow: "Terminal" outgrows it past 1.3x text
                    label = { CappedTextScale { Text(page.title, softWrap = false) } }
                )
            }
        }
    }
    VerticalDivider(color = colorScheme.outlineVariant)
}

@Composable
private fun Notices(model: PocketModel) {
    val host = remember { SnackbarHostState() }
    model.notice?.let { notice ->
        LaunchedEffect(notice) {
            val result = host.showSnackbar(notice.text, notice.action, duration = SnackbarDuration.Long)
            if (result == SnackbarResult.ActionPerformed) notice.onAction()
            if (model.notice === notice) model.notice = null
        }
    }
    SnackbarHost(host) { Snackbar(it, shape = Corner.control) }
}
