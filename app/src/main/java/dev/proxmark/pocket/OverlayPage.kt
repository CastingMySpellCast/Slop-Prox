package dev.proxmark.pocket

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.ui.TopBar

/**
 * Shows a page body full screen until the framework shell of docs/UI.md, which
 * does this itself, replaces the shell here. Delete it then.
 */
@Composable
internal fun OverlayPage(title: String, onClose: () -> Unit, content: @Composable () -> Unit) {
    val back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    // registered before the content, so the page's own handler comes first
    BackHandler { onClose() }
    Surface(Modifier.fillMaxSize(), color = colorScheme.surface) {
        Column(Modifier.safeDrawingPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
            TopBar(title, back = { back?.onBackPressed() })
            Box(Modifier.widthIn(max = 560.dp).fillMaxSize()) { content() }
        }
    }
}
