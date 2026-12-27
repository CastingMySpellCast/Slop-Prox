package dev.proxmark.pocket

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import dev.proxmark.pocket.screens.*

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
 * Every page in the app. Adding an entry here is all it takes to register one: the shell in
 * PocketApp.kt supplies the menus, top bar, Back, scrolling and wide layout. A page with children
 * and no content of its own is a menu.
 *
 * @param title name in menus
 * @param summary one line beneath the title when a page lists it
 * @param heading title in the top bar
 * @param scrolls false gives the content the whole area, for pages that scroll themselves
 * @param debug true leaves the page out of release builds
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
    val actions: @Composable (AppScope) -> Unit = {},
    val content: @Composable ColumnScope.(AppScope) -> Unit = {}
) {
    DEVICE("Device", R.drawable.ic_developer_board, Place.Menu, heading = "Proxmark Pocket",
        content = { DeviceScreen(it) }),
    COMMANDS("Commands", R.drawable.ic_commands, Place.Menu, content = { CommandsScreen(it) }),
    HISTORY("History", R.drawable.ic_history, Place.Menu, actions = { HistoryActions(it) },
        content = { HistoryScreen(it) }),

    GUIDE("Guide", R.drawable.ic_help_outline, Place.OptionalMenu, "Pairing steps and help",
        content = { GuideScreen(it) }),
    HELP_COMMANDS("Hardware commands", R.drawable.ic_commands, Place.Under(GUIDE, "Help"), "What Ping, Tune and Version do",
        content = { CommandsHelp() }),
    HELP_CONNECTION("Connection problems", R.drawable.ic_bluetooth_disabled, Place.Under(GUIDE, "Help"),
        "If the reader won’t respond", content = { ConnectionHelp() }),

    SETTINGS("Settings", R.drawable.ic_settings, Place.Linked, content = { SettingsScreen(it) }),
    VIEWER("3D model", R.drawable.ic_view3d, Place.Under(SETTINGS), "Explore the reader and its parts",
        heading = "Proxmark3 RDV4", scrolls = false, content = { ViewerScreen() }),
    KIT("UI kit", R.drawable.ic_grid_view, Place.Under(SETTINGS), "Components, colors and icons", debug = true,
        content = { KitScreen() });

    companion object {
        /** The bottom of the back stack. */
        val start = DEVICE
        val available = entries.filter { BuildConfig.DEBUG || !it.debug }
    }
}

/** What a page can reach. Put new app-wide callbacks here, not in every composable's parameters. */
class AppScope(
    val model: PocketModel,
    /** Asks for permission if needed, then shows the paired devices. */
    val connect: () -> Unit,
    val openBluetooth: () -> Unit,
    val openPermissions: () -> Unit,
    val share: (Report) -> Unit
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
