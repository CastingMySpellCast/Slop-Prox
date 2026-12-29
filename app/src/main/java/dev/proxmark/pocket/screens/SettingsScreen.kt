package dev.proxmark.pocket.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.AboutEntry
import dev.proxmark.pocket.AppScope
import dev.proxmark.pocket.Page
import dev.proxmark.pocket.Place
import dev.proxmark.pocket.PocketModel
import dev.proxmark.pocket.Theme
import dev.proxmark.pocket.ThemeStyle
import dev.proxmark.pocket.terminal.CommandHistory
import dev.proxmark.pocket.ui.*
import dev.proxmark.pocket.versionLabel

/** The shell lists optional pages and those placed under Settings after this. */
@Composable
fun SettingsScreen(app: AppScope) {
    val model = app.model
    Body {
        Text("Interface mode", Modifier.padding(bottom = 8.dp), style = typography.titleMedium)
        Choice(listOf(false, true), model.fieldMode, { if (it) "Field Mode" else "Full Suite" }, Modifier.fillMaxWidth(),
            select = model::setFieldMode)
        Note(if (model.fieldMode) "One-handed cockpit with large scan buttons, the card in focus and its next actions."
            else "All pages. Field Mode is one tap away in the top bar.", Modifier.padding(top = 6.dp))
        SectionTitle("Appearance")
        Choice(Theme.entries, model.theme, Theme::name, Modifier.fillMaxWidth(), select = model::appearance)
        if (model.themeStyle.forcesDark || model.themeStyle.forcesLight) {
            Note(if (model.themeStyle.forcesDark) "${model.themeStyle.label} always uses true dark surfaces."
                else "${model.themeStyle.label} always uses high-contrast light surfaces.", Modifier.padding(top = 6.dp))
        }
        SectionTitle("Theme")
        Themes(model)
        SectionTitle("Embedded Iceman engine")
        Note("Engine: ${model.clientVersion}\nBundled resources: ${model.luaScripts.size} Lua scripts, " +
            "${model.cmdScripts.size} command scripts, key dictionaries and ATR/AID tables.\n" +
            "Workspace: ~/.proxmark3 (private app storage).")
    }
    SectionTitle("Privacy", Modifier.padding(horizontal = Space.edge))
    SwitchRow("Incognito mode", "The Proxmark client keeps no history, preferences or log files, and typed " +
        "commands are not saved", model.startOptions.incognito) {
        model.applyStartOptions(model.startOptions.copy(incognito = it))
    }
    Body {
        SectionTitle("Data on this phone")
        Note("The last 40 diagnostic reports and ${CommandHistory.LIMIT} typed commands stay on this device. " +
            "Commands can contain keys and passwords. Dumps, traces, logs and imported files stay in private " +
            "storage under Cards → Dumps and keys. Clear reports in Cards → History.")
        var clearing by rememberSaveable { mutableStateOf(false) }
        Action("Clear command history", Modifier.fillMaxWidth().padding(top = Space.row), quiet = true,
            enabled = !model.busy) { clearing = true }
        if (clearing) Confirm("Clear command history?", "Every saved command is deleted. If the Proxmark client " +
            "has its own copy, it restarts and a connected reader reconnects. Dumps, keys and log files are kept.",
            "Clear history", "Cancel", danger = true, onDismiss = { clearing = false }) {
            clearing = false
            model.clearCommandHistory()
            app.notify("Command history cleared")
        }
        Spacer(Modifier.height(12.dp))
        Text("Proxmark Pocket $versionLabel · GPLv3", style = typography.bodySmall,
            color = colorScheme.onSurfaceVariant)
        AboutEntry()
    }
    SectionTitle("Show or hide", Modifier.padding(horizontal = Space.edge))
    Page.available.filter { it.place == Place.OptionalMenu }.forEach { page ->
        SwitchRow("${page.title} in quick menu", "You can always open it from here", page in model.menu,
            page.icon) { model.showInMenu(page, it) }
    }
    SwitchRow("3D model on Home", "Hides itself after your first connection", model.showModel,
        Page.VIEWER.icon, model::showModelOnHome)
}

/** The palettes from PocketThemes.kt, two to a row, each with its colors. */
@Composable
private fun Themes(model: PocketModel) {
    val columns = if (cramped()) 1 else 2
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ThemeStyle.entries.chunked(columns).forEach { row ->
            Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { style ->
                    val chosen = model.themeStyle == style
                    Surface(
                        Modifier.weight(1f).fillMaxHeight().clip(Corner.control)
                            .selectable(chosen, role = Role.RadioButton) { model.setThemeStyle(style) },
                        shape = Corner.control,
                        color = if (chosen) colorScheme.primaryContainer else colorScheme.surface,
                        border = BorderStroke(if (chosen) 2.dp else 1.dp,
                            if (chosen) colorScheme.primary else colorScheme.outlineVariant)
                    ) {
                        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(24.dp).background(style.swatchBackground, CircleShape)
                                .border(1.dp, colorScheme.outline, CircleShape), contentAlignment = Alignment.Center) {
                                Box(Modifier.size(12.dp).background(style.swatchPrimary, CircleShape))
                            }
                            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                Text(style.label, style = typography.labelLarge, maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                                Text(style.subtitle, style = typography.labelMedium, maxLines = 2,
                                    color = colorScheme.onSurfaceVariant, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                if (row.size < columns) Spacer(Modifier.weight(1f))
            }
        }
    }
}
