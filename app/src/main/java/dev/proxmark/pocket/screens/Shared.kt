package dev.proxmark.pocket.screens

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.proxmark.pocket.AppScope
import dev.proxmark.pocket.PocketModel
import dev.proxmark.pocket.ui.Action
import dev.proxmark.pocket.ui.Signal
import dev.proxmark.pocket.ui.Tag

// Pieces used by several screens that know about the model. Anything that doesn't belongs in ui/.

val PocketModel.signal get() = when {
    demo -> Signal.Demo
    connecting -> Signal.Busy
    connected -> Signal.On
    else -> Signal.Off
}

@Composable
fun ConnectActions(app: AppScope) {
    Action("Connect device", onClick = app.connect)
}

/** Required wherever sample readings are shown. */
@Composable
fun DemoNotice(modifier: Modifier = Modifier) {
    Tag("Demo mode · Sample data", modifier)
}
