package dev.proxmark.pocket.screens

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
    Commands(app.model, app.connect, app.shareText)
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
