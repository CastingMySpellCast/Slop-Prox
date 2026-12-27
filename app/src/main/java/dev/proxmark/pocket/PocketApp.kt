package dev.proxmark.pocket

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.screens.CheckScreen
import dev.proxmark.pocket.screens.DevicePicker
import dev.proxmark.pocket.ui.*

/** The shell around every page. Pages are registered in Pages.kt and shouldn't need changes here. */
@Composable
fun PocketApp(app: AppScope) {
    val model = app.model
    val page = model.page
    // A diagnostic or saved report covers the page it was opened from.
    val check = model.test ?: model.result?.kind
    val nested = model.detail || page !in model.menu
    val wide = LocalConfiguration.current.screenWidthDp >= 600
    var stopping by remember(model.progress != null) { mutableStateOf(false) }
    val back = { if (model.progress != null) stopping = true else model.back() }
    BackHandler(nested || page != Page.start) { back() }

    Surface(color = colorScheme.surface) {
        Row {
            if (wide && !nested) SideMenu(model)
            Scaffold(
                Modifier.weight(1f).then(if (wide && !nested)
                    Modifier.consumeWindowInsets(WindowInsets.safeDrawing.only(WindowInsetsSides.Start)) else Modifier),
                contentWindowInsets = WindowInsets.safeDrawing,
                snackbarHost = { Notices(model) },
                topBar = {
                    TopBar(check?.title ?: page.heading, Modifier.windowInsetsPadding(
                        WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
                        back = if (nested) back else null) {
                        if (model.detail) {
                            model.result?.let { report ->
                                IconButton(onClick = { app.share(report) }) { Symbol(R.drawable.ic_share, "Share report") }
                            }
                        } else {
                            page.actions(app)
                            if (!nested) IconButton(onClick = { app.open(Page.SETTINGS) }, enabled = model.progress == null) {
                                Symbol(R.drawable.ic_settings, "Settings")
                            }
                        }
                    }
                },
                bottomBar = { if (!wide && !nested) BottomMenu(model) }
            ) { padding ->
                Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
                    key(page, check) {
                        val entrance = entrance()
                        if (check != null || page.scrolls) {
                            Column(entrance.widthIn(max = 560.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                                .padding(top = 4.dp, bottom = Space.section)) {
                                if (check != null) CheckScreen(app, check) else {
                                    page.content(this, app)
                                    Links(app, page)
                                }
                            }
                        } else Column(entrance.fillMaxSize()) { page.content(this, app) }
                    }
                }
            }
        }
    }
    if (model.picker != Picker.NONE) DevicePicker(app)
    if (stopping && model.progress != null) {
        Confirm("Stop the command?", if (model.demo) "Your previous demo reports will stay available."
            else "Stopping closes the Bluetooth connection. A measurement in progress may finish on the reader.",
            confirm = "Stop", dismiss = "Keep running", danger = true, onDismiss = { stopping = false }) {
            stopping = false
            model.cancel()
        }
    }
    model.error?.let { message ->
        Confirm("Connection ended", message, confirm = "Pairing guide", dismiss = "Close",
            onDismiss = { model.error = null }) {
            model.error = null
            app.open(Page.GUIDE)
        }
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
        RowList(pages) { page -> ListRow(page.icon, page.title, page.summary) { app.open(page) } }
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
                enabled = model.progress == null,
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
                    enabled = model.progress == null,
                    onClick = { model.navigate(page) },
                    icon = { Symbol(page.icon) },
                    label = { Text(page.title) }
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
