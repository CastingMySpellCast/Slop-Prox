package dev.proxmark.pocket

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** The ways into the documentation and the passport viewer. */
@Composable
internal fun ReferenceLinks(documentation: () -> Unit, passport: () -> Unit) {
    Column(Modifier.padding(bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Reference and viewers", Modifier.padding(start = 4.dp), style = typography.titleMedium)
        Action("Documentation", R.drawable.ic_folder, documentation)
        Action("Passport viewer", R.drawable.ic_sensors, passport)
    }
}
