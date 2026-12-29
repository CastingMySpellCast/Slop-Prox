package dev.proxmark.pocket

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import dev.proxmark.pocket.screens.*
import dev.proxmark.pocket.transport.UsbReaderDevice
import java.io.File

/** Where people find a page. The shell builds every menu from this. */
sealed interface Place {
    /** Always in the quick menu. Keep these to the three or four pages used most. */
    data object Menu : Place

    /** In the quick menu until it's switched off in Settings, which always lists it. */
    data object OptionalMenu : Place

    /** A row at the end of [parent], beneath the heading [group]. Nest as deep as needed. */
    data class Under(val parent: Page, val group: String = "More") : Place

    /** Not listed. Something has to call `app.open(page)`. */
    data object Linked : Place
}

/**
 * Every page in the app, organised by task. Adding an entry here is all it takes to register one:
 * the shell in PocketApp.kt supplies the menus, top bar, Back, scrolling and wide layout. A page
 * with children and no content of its own is a menu.
 *
 * @param title name in menus
 * @param summary one line beneath the title when a page lists it
 * @param heading title in the top bar
 * @param scrolls false gives the content the whole area, for pages that scroll themselves
 * @param debug true leaves the page out of release builds
 * @param status true shows the reader connection in the top bar
 * @param whileBusy true lets the page be opened while a command runs. Keep it to the terminal, where the
 *   command is followed, and pages that work without the reader. Back leaves those without asking
 * @param actions extra icon buttons in the top bar
 */
enum class Page(
    val title: String,
    val icon: Int,
    val place: Place,
    val summary: String = "",
    val heading: String = title,
    val scrolls: Boolean = true,
    val debug: Boolean = false,
    val status: Boolean = true,
    val whileBusy: Boolean = false,
    val actions: @Composable (AppScope) -> Unit = {},
    val content: @Composable ColumnScope.(AppScope) -> Unit = {}
) {
    // The quick menu.
    HOME("Home", R.drawable.ic_home, Place.Menu, heading = "Proxmark Pocket", status = false,
        content = { HomeScreen(it) }),
    CARDS("Cards", R.drawable.ic_badge, Place.Menu, content = { CardsScreen(it) }),
    TOOLS("Tools", R.drawable.ic_build, Place.Menu, content = { ToolsHomeScreen(it) }),
    COMMANDS("Terminal", R.drawable.ic_commands, Place.Menu, scrolls = false, whileBusy = true,
        content = { TerminalScreen(it) }),
    GUIDE("Guide", R.drawable.ic_help_outline, Place.OptionalMenu, "Pairing steps and help", status = false,
        content = { GuideScreen(it) }),

    // Cards: what has been read and kept on this phone.
    VAULT("Dumps and keys", R.drawable.ic_folder, Place.Under(CARDS, "Saved on this phone"),
        "Open, edit, compare and write dumps and key files", scrolls = false, whileBusy = true,
        content = { VaultScreen(it) }),
    HISTORY("History", R.drawable.ic_history, Place.Under(CARDS, "Saved on this phone"),
        "Connection, antenna and firmware reports", actions = { HistoryActions(it) },
        content = { HistoryScreen(it) }),

    // Tools: everything else. The catalog is opened by the rows on Tools.
    CATALOG("Commands and scripts", R.drawable.ic_search, Place.Linked, scrolls = false,
        content = { CatalogScreen(it) }),
    READER("Reader bench", R.drawable.ic_developer_board, Place.Under(TOOLS, "Reader"),
        "Antenna meters, RF shortcuts and reader details", status = false,
        content = { ReaderScreen(it) }),
    FIRMWARE("Firmware", R.drawable.ic_memory, Place.Under(TOOLS, "Reader"), "Flash bootloader and firmware images",
        content = { FirmwarePage(it) }),
    PASSPORT("Passport", R.drawable.ic_badge, Place.Under(TOOLS, "Reader"), "Read an e-passport chip and check its signature",
        scrolls = false, content = { PassportPage(it.model) }),
    PHONE_NFC("Phone NFC", R.drawable.ic_nfc, Place.Under(TOOLS, "This phone"),
        "Read, clone and emulate tags without a Proxmark", whileBusy = true, content = { PhoneNfcScreen(it) }),

    HELP_COMMANDS("Hardware commands", R.drawable.ic_commands, Place.Under(GUIDE, "Help"), "What Ping, Tune and Version do",
        status = false, content = { CommandsHelp() }),
    HELP_CONNECTION("Connection problems", R.drawable.ic_bluetooth_disabled, Place.Under(GUIDE, "Help"),
        "If the reader won’t respond", status = false, content = { ConnectionHelp() }),
    DOCS("Documentation", R.drawable.ic_description, Place.Under(GUIDE, "Reference"), "The Iceman guides, offline",
        scrolls = false, status = false, whileBusy = true, content = { DocumentationPage() }),

    SETTINGS("Settings", R.drawable.ic_settings, Place.Linked, status = false, whileBusy = true,
        content = { SettingsScreen(it) }),
    VIEWER("3D model", R.drawable.ic_view3d, Place.Under(SETTINGS), "Explore the reader and its parts",
        heading = "Proxmark3 RDV4", scrolls = false, status = false, content = { ViewerScreen() }),
    CLIENT("Client settings", R.drawable.ic_tune, Place.Under(SETTINGS),
        "Speed, debug messages and the Proxmark client's own preferences", status = false,
        content = { ClientScreen(it) }),
    KIT("UI kit", R.drawable.ic_grid_view, Place.Under(SETTINGS), "Components, colors and icons", debug = true,
        status = false, content = { KitScreen() });

    /** Settings, the guide and what they list. Field Mode shows these as they are, over its cockpit. */
    val besideCockpit: Boolean
        get() = this == SETTINGS || this == GUIDE || (place as? Place.Under)?.parent?.besideCockpit == true

    companion object {
        /** The bottom of the back stack. */
        val start = HOME
        val available = entries.filter { BuildConfig.DEBUG || !it.debug }
    }
}

/** What a page can reach. Put new app-wide callbacks here, not in every composable's parameters. */
class AppScope(
    val model: PocketModel,
    /** Shows the connection picker on the transport that is most likely wanted. */
    val connect: () -> Unit,
    /** Shows the connection picker on one transport. */
    val connectTab: (PickerTab) -> Unit,
    val openBluetooth: () -> Unit,
    val openPermissions: () -> Unit,
    val requestBluetoothPermission: () -> Unit,
    val requestBleScanPermission: () -> Unit,
    /** Asks for USB permission if needed, then connects. */
    val connectUsb: (UsbReaderDevice) -> Unit,
    val pickImportFile: () -> Unit,
    val pickFirmwareFiles: (unlockBootloader: Boolean, force: Boolean) -> Unit,
    val share: (Report) -> Unit,
    val shareText: (String) -> Unit,
    val shareFile: (File) -> Unit
) {
    fun open(page: Page) = model.navigate(page)

    /** A brief message at the bottom of the screen, optionally with a button such as Undo. */
    fun notify(text: String, action: String? = null, onAction: () -> Unit = {}) {
        model.notice = Notice(text, action, onAction)
    }

    /** Pages listed at the end of [parent]. */
    fun children(parent: Page) = Page.available.filter {
        (it.place as? Place.Under)?.parent == parent || (parent == Page.SETTINGS && it.place == Place.OptionalMenu)
    }
}

class Notice(val text: String, val action: String?, val onAction: () -> Unit)
