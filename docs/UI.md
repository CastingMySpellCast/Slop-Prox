# UI reference

How the app's interface is put together and how to add to it. Read this before changing anything a person can see. The rules marked **tested** fail the build when broken.

<img src="ui-kit.png" width="100%" alt="The UI kit page: every component, text style, color and icon with its name in code">

The same page is in the app: **Settings → UI kit** in debug builds. Pick from it before making something new.

## Pages

The app is organised around what a person wants to do with a card, not around commands.

| Page | Listed | Holds |
| --- | --- | --- |
| Home | Quick menu | The connection and the ways to connect, phone NFC shortcuts, and the guided scan card, where each result decides what is offered next |
| Cards | Quick menu | The saved tag wallet. Under it: **Dumps and keys** (files, key dictionaries, inspector, editor, compare) and **History** |
| Tools | Quick menu | **Search commands** and the command categories, which open **Commands and scripts**; the diagnostics. Under it: **Reader bench**, **Firmware**, **Passport**, **Phone NFC** |
| Terminal | Quick menu | The console, macros, traces, the scope and the plotters |
| Guide | Quick menu until switched off | Pairing steps, with **Hardware commands**, **Connection problems** and **Documentation** under it |
| Settings | The gear in the top bar | Interface mode, appearance, palette, engine and data notes, incognito mode, clearing typed commands, **Client settings**, the switches for Guide and the 3D model, About and licenses. Under it: **3D model** (also the card on Home) |

**Field** in the top bar of those pages replaces them with Field Mode, a one-screen cockpit. Settings, the Guide and the pages under them open over the cockpit, with Back to return to it. Debug builds add **UI kit** under Settings.

While a command runs, only Terminal, Settings, Dumps and keys and Phone NFC can be opened, and the rest is disabled. Back from the last three goes back. Back from the terminal, a diagnostic or the page the command was started on asks whether to stop it, or, once it has been told to stop, whether to force a reset.

## Where things are

Kotlin paths are under `app/src/main/java/dev/proxmark/pocket/`.

| Path | Holds | Rule |
| --- | --- | --- |
| `Pages.kt` | Every page and where it's listed | Add pages here |
| `PocketApp.kt` | The shell: top bar, menus, Back, scrolling, wide layout, dialogs, notices | New pages shouldn't need changes here |
| `screens/` | One file per page. `ToolPages.kt` has the Tools tab, the pages under it and the frames around the larger screens | Built from `ui/`, no colors, sizes or radii of its own |
| `screens/Shared.kt` | Pieces used by several screens that read the model | |
| `ToolsScreen.kt`, `VaultUi.kt`, `Commands.kt`, `GuidedWorkflowUi.kt`, `ProxmarkLiveDeck.kt`, `FieldModeScreen.kt`, `nfc/PhoneNfcUi.kt` | The larger screens, which pages wrap | They predate `ui/` and style themselves. Move them onto it when you change them |
| `ui/Theme.kt` | The default colors, text styles, `Space`, `Corner` | The only place these are defined |
| `PocketThemes.kt` | The other palettes a person can pick in Settings | |
| `ui/Components.kt`, `ui/Charts.kt` | The parts | Plain values in, callbacks out. Never import `PocketModel` |
| `ui/Icons.kt` | List of every icon | **Tested**: matches `res/drawable/ic_*` |
| `PocketModel.kt` | State and actions, including the back stack | Screens call it and never touch `Radio` |
| `app/src/main/assets/viewer/` | The 3D viewer, a web page | Its colors repeat the theme. **Tested** |

## Add a page

1. Add an entry to `Page` in `Pages.kt`:

   ```kotlin
   NOTES("Notes", R.drawable.ic_description, Place.Under(HISTORY), "Things to remember about a reader",
       content = { NotesScreen(it) }),
   ```

2. Write `screens/NotesScreen.kt`:

   ```kotlin
   package dev.proxmark.pocket.screens

   import androidx.compose.runtime.Composable
   import dev.proxmark.pocket.AppScope
   import dev.proxmark.pocket.Page
   import dev.proxmark.pocket.ui.*

   @Composable
   fun NotesScreen(app: AppScope) {
       EmptyState("No notes yet", "Notes about your readers appear here.", "Go to history") { app.open(Page.HISTORY) }
   }
   ```

That's all. The row on History, the top bar, Back, scrolling, both themes and the wide layout come with it, and the tests open it at three screen sizes.

### Choosing a place

| `place` | Result | Use for |
| --- | --- | --- |
| `Place.Menu` | Always in the quick menu | The three or four pages people use most |
| `Place.OptionalMenu` | In the quick menu until switched off. Always listed in Settings, which adds the switch | Useful to some people, or only at first |
| `Place.Under(PARENT, "Group")` | A row at the end of `PARENT`, under the heading `Group` | Everything else |
| `Place.Linked` | Listed nowhere | Pages opened by a button, through `app.open(Page.X)` |

The quick menu holds at most five pages (**tested**), so growth happens under pages, not in the bar. For a new area with several pages, add one page with no `content` and place the others under it. It becomes a menu:

```kotlin
TOOLS("Tools", R.drawable.ic_build, Place.Menu),
CLOCK("Clock check", R.drawable.ic_timer, Place.Under(TOOLS, "Timing"), "Compare reader and phone time", content = { ClockScreen(it) }),
```

Entries must come after the page they're placed under. Other options: `heading` for a longer top bar title, `actions` for top bar buttons (see `HistoryActions`), `scrolls = false` when the page scrolls itself, `whileBusy = true` if it may be opened while a command runs (only if it doesn't need the reader, since Back then leaves it without asking), `debug = true` to leave it out of release builds.

A button that leads to a page, or starts a command, is disabled when that can't happen: `enabled = model.canOpen(Page.X)` or `enabled = !model.busy`.

## Add a diagnostic

A diagnostic appears on Tools, in the Terminal's structured hardware checks and in History from one `TestKind`.

1. `Report.kt`: add a `TestKind` entry, and a function in `Report.Companion` that turns the reading into a `Report`.
2. Build. The compiler points at each `when` that needs a branch: `runCheck` in `PocketModel.kt` (include sample data for demo mode) and `Chart` in `screens/CheckScreen.kt`. Return `Unit` where there's nothing to show.

Never rename or remove a `TestKind` entry. Saved history refers to them by name, and one unknown name discards all of it.

## Add a setting

Add a control to `screens/SettingsScreen.kt`, under a `SectionTitle`. Keep the value in `PocketModel` and save it to `prefs` the way `showModel` does. Pages placed under Settings list themselves.

## Rearrange the app

| To change | Edit |
| --- | --- |
| Order of the menus | The order of entries in `Page` |
| Where a page is, or whether people can hide it | Its `place` |
| The first screen | `Page.start`. It has to be a `Place.Menu` page |
| Names and icons in menus | `title`, `icon` and `summary` |
| Remove a page | Delete its entry and its file. The compiler lists anything that linked to it |
| Colors, text and shape everywhere | `ui/Theme.kt`. Copy surface and accent changes to the top of `viewer.css` |
| How every button, row or switch looks | Its function in `ui/Components.kt` |
| Launch screen and app icon | `res/values/colors.xml`, `res/values-night/colors.xml` and `res/drawable/pocket.xml` |

`UiTest` doesn't assume a layout, so it should pass after any of these. `PocketTest` follows people through the current screens and needs updating when those steps change.

## Features with their own state

`PocketModel` is for the reader connection, diagnostics and app-wide choices. Give anything else its own `ViewModel` beside its screen and get it with `viewModel<NotesModel>()`, so features can be added and removed without touching each other.

## Parts

| Need | Use |
| --- | --- |
| Screen margins | `Body { }`. Leave `ListRow` and `SwitchRow` outside it, since they fill the width themselves |
| Heading, optionally with buttons beside it | `SectionTitle(text) { }` |
| Main button. One per screen | `Action(label) { }` |
| Any other button | `Action(label, quiet = true) { }`, or `TextButton` for small ones |
| Rows that open something | `RowList(items) { ListRow(icon, title, detail, meta) { } }` |
| On or off | `SwitchRow(title, detail, checked, icon) { }` |
| A box to tick in a dialog or form | `CheckRow(label, checked, onChange)` |
| One of a few | `Choice(options, selected, label, columns = 3) { }`. Past six it becomes a `Select` |
| One of many | `Select(options, selected, label) { }` |
| Text input | `Field(value, label, icon = …, error = …) { }` |
| A code copied from a document | `CodeField(value, label, digits = …) { }` |
| Command output, dumps and code | `Output(text)` |
| A labelled reading | `Fact(label, value)`, with `block = true` for long text |
| Explanation | `Note(text)` |
| Warning before an action | `Banner(text)` |
| Short label | `Tag(text)`. Sample readings always need `DemoNotice()` |
| Connection state | `Status(model.signal, text, detail = …)` |
| Set apart from the page | `Panel { }` |
| Working | `Progress(text)` |
| Nothing here yet | `EmptyState(title, text, action) { }` |
| Charts | `BarChart(values)` up to about ten, `LineChart(points, start, end, description)` for curves |
| Short task over the page | `Sheet(title, dismiss) { }` |
| Before losing something | `Confirm(…, danger = true)` |
| After doing something reversible | `app.notify("Removed", "Undo") { }` |
| Icon | `Symbol(R.drawable.ic_…, description)` |
| Buttons side by side that may not fit | `FlowRow` with `maxItemsInEachRow = if (cramped()) 1 else 2` |

If nothing fits, add the part to `ui/`, then show it in `screens/KitScreen.kt` and add a row here. Don't build one-off versions inside a screen.

## Style

- **Color.** Neutral surfaces with one accent. `primary` marks actions and measurements only, never decoration. `tertiary` means connected and `error` means loss or failure. Never rely on color alone: `Status` always has words.
- **Text.** Use `MaterialTheme.typography`. The kit shows what each style is for. Letter spacing and weights are set there.
- **Space and shape.** Use `Space.edge`, `section`, `row` and `gap`, and `Corner.panel`, `control` and `chip`.
- **Containers.** Lists sit on the page with thin dividers. `Panel` is for artwork and output. Don't put cards inside cards.
- **Writing.** Sentence case, short, no exclamation marks. A button says what it does: "Clear history", not "OK". An error says what happened and what to do next.

## Expected of every screen

- Works at 320 dp wide with 130% text, sideways, and in both themes. The tests take these pictures, so look at them.
- Touch targets are at least 48 dp. Parts from `ui/` already are.
- Text contrast is at least 4.5:1. **Tested** for theme colors.
- Icons that act alone have a description. Decorative ones pass none.
- State that should survive rotation is in the model or `rememberSaveable`.
- Decoration steps aside. The 3D model greets people on Home, hides after their first connection, and stays available in Settings.

## Check your work

```sh
./gradlew testDebugUnitTest -Pscreens=build/screens
```

This runs every test and saves a picture of each page to `build/screens`: `page-<name>-light.png` and `-dark.png`, with `-small` and `-wide` versions, plus `ui-kit.png` and the sheets. New pages are included automatically. The 3D viewer comes out blank here because these tests have no browser. Use `art/viewer/test_viewer.py` for it. After a visible change, copy the new versions over the matching pictures in `docs/`.

Interface text is written in the code and only in English. Move it to `strings.xml` before adding a language.
