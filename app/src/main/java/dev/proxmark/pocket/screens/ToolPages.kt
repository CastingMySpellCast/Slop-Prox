package dev.proxmark.pocket.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.AppScope
import dev.proxmark.pocket.Commands
import dev.proxmark.pocket.FirmwareFlashCard
import dev.proxmark.pocket.Page
import dev.proxmark.pocket.ProxmarkLiveDeck
import dev.proxmark.pocket.R
import dev.proxmark.pocket.TestKind
import dev.proxmark.pocket.ToolsScreen
import dev.proxmark.pocket.catalogCategories
import dev.proxmark.pocket.nfc.PhoneNfcSuiteSection
import dev.proxmark.pocket.tools.ToolCategory
import dev.proxmark.pocket.ui.*

// The Tools tab, the pages under it, and the frames around the larger screens.

private val ToolCategory.icon get() = when (this) {
    ToolCategory.HF -> R.drawable.ic_contactless
    ToolCategory.LF -> R.drawable.ic_sensors
    ToolCategory.SCRIPTS -> R.drawable.ic_description
    else -> R.drawable.ic_developer_board
}

private val ToolCategory.summary get() = when (this) {
    ToolCategory.HF -> "MIFARE, NTAG, DESFire, iCLASS and other 13.56 MHz cards"
    ToolCategory.LF -> "EM410x, HID, T55xx and other 125/134 kHz tags"
    ToolCategory.SCRIPTS -> "Traces, NFC data, calculators, Lua and command scripts"
    else -> "Reader diagnostics, flash memory, smartcard and firmware"
}

/** Everything that isn't a card task: the whole command catalog, diagnostics, the reader and the phone. */
@Composable
fun ToolsHomeScreen(app: AppScope) {
    val model = app.model
    ListRow(R.drawable.ic_search, "Search commands", "Every tool and script, by name or command") {
        model.openCatalog(ToolCategory.HF)
    }
    SectionTitle("Commands", Modifier.padding(horizontal = Space.edge))
    RowList(catalogCategories) { category ->
        ListRow(category.icon, category.title, category.summary) { model.openCatalog(category) }
    }
    SectionTitle("Diagnostics", Modifier.padding(horizontal = Space.edge))
    RowList(TestKind.entries) { kind ->
        ListRow(kind.icon, kind.title, kind.summary) { model.select(kind) }
    }
}

/** The command catalog: search, category chips and every tool. */
@Composable
fun ColumnScope.CatalogScreen(app: AppScope) = Framed {
    ToolsScreen(app.model, app.connect, app.pickImportFile, app.pickFirmwareFiles, app.shareFile)
}

/** Dumps, keys, key dictionaries and traces, with the inspector, editor and compare. */
@Composable
fun ColumnScope.VaultScreen(app: AppScope) = Framed {
    ToolsScreen(app.model, app.connect, app.pickImportFile, app.pickFirmwareFiles, app.shareFile,
        categories = listOf(ToolCategory.VAULT))
}

@Composable
fun ColumnScope.TerminalScreen(app: AppScope) = Framed {
    // On a wide, short screen, or with several cards open above it, the console keeps a usable height.
    // Tall screens can scroll a little further for a console that shows more than a line of output.
    val tall = LocalConfiguration.current.screenHeightDp >= 600
    FillOrScroll(min = if (tall) 230.dp else 160.dp) {
        Commands(app.model, app.connect, app.shareText, console = Modifier.layoutId(Fill))
    }
}

/** Marks the part of [FillOrScroll] that takes the height the others leave. */
private object Fill

/** Stacks a screen's parts. The [Fill] part gets what is left of the window, at least [min], and the rest scrolls. */
@Composable
private fun FillOrScroll(min: Dp, content: @Composable () -> Unit) = BoxWithConstraints(Modifier.fillMaxSize()) {
    val window = constraints.maxHeight
    Layout(content, Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) { parts, constraints ->
        val width = constraints.maxWidth
        val loose = Constraints(maxWidth = width, maxHeight = window)
        val sized = parts.map { if (it.layoutId == Fill) null else it.measure(loose) }
        val rest = maxOf(window - sized.sumOf { it?.height ?: 0 }, min.roundToPx())
        val placed = parts.mapIndexed { index, part -> sized[index] ?: part.measure(Constraints.fixed(width, rest)) }
        layout(width, placed.sumOf { it.height }) {
            var y = 0
            placed.forEach {
                it.placeRelative(0, y)
                y += it.height
            }
        }
    }
}

/** Screens that scroll themselves get the same width and margins as the others. */
@Composable
private fun ColumnScope.Framed(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.align(Alignment.CenterHorizontally).widthIn(max = 560.dp).fillMaxSize()
        .padding(horizontal = 16.dp).padding(top = 4.dp), content = content)
}

/** The connected reader's live deck: details, antenna meters and RF shortcuts. */
@Composable
fun ReaderScreen(app: AppScope) {
    val model = app.model
    Body {
        if (model.connected) ProxmarkLiveDeck(model, explore3d = { app.open(Page.VIEWER) })
        else {
            Note("Connect a Proxmark to see its antenna meters, board details and RF shortcuts.",
                Modifier.padding(bottom = Space.gap))
            ConnectActions(app)
        }
    }
}

@Composable
fun FirmwarePage(app: AppScope) {
    var unlockBootloader by remember { mutableStateOf(false) }
    var forceFlash by remember { mutableStateOf(false) }
    Body {
        Note("Write bootloader and firmware images to the reader over USB or Wi-Fi. " +
            "Keep it powered until flashing finishes.", Modifier.padding(bottom = Space.gap))
        FirmwareFlashCard(
            model = app.model,
            unlockBootloader = unlockBootloader,
            onUnlockChanged = { unlockBootloader = it },
            forceFlash = forceFlash,
            onForceChanged = { forceFlash = it },
            onPickAndFlash = { app.pickFirmwareFiles(unlockBootloader, forceFlash) }
        )
    }
}

@Composable
fun PhoneNfcScreen(app: AppScope) = Body {
    PhoneNfcSuiteSection(app.model) { task -> app.model.activePhoneNfcTask = task }
}
