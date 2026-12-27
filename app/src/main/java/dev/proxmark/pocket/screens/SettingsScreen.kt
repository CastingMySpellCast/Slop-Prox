package dev.proxmark.pocket.screens

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.AppScope
import dev.proxmark.pocket.BuildConfig
import dev.proxmark.pocket.Page
import dev.proxmark.pocket.Place
import dev.proxmark.pocket.Theme
import dev.proxmark.pocket.ui.*

/** The shell lists optional pages and those placed under Settings after this. */
@Composable
fun SettingsScreen(app: AppScope) {
    val model = app.model
    Body {
        Text("Appearance", Modifier.padding(bottom = 8.dp), style = typography.titleMedium)
        Choice(Theme.entries, model.theme, Theme::name, Modifier.fillMaxWidth(), select = model::appearance)
        SectionTitle("Data on this phone")
        Note("The last 40 reports stay on this device. Clear them in History. Demo results disappear when you exit the demo.")
        Text("Proxmark Pocket " + BuildConfig.VERSION_NAME, Modifier.padding(top = 8.dp),
            style = typography.bodySmall, color = colorScheme.onSurfaceVariant)
    }
    SectionTitle("Show or hide", Modifier.padding(horizontal = Space.edge))
    Page.available.filter { it.place == Place.OptionalMenu }.forEach { page ->
        SwitchRow("${page.title} in quick menu", "You can always open it from here", page in model.menu,
            page.icon) { model.showInMenu(page, it) }
    }
    SwitchRow("3D model on Device", "Hides itself after your first connection", model.showModel,
        Page.VIEWER.icon, model::showModelOnDevice)
}
