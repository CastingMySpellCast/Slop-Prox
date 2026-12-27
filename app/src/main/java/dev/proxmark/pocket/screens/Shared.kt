package dev.proxmark.pocket.screens

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.proxmark.pocket.AppScope
import dev.proxmark.pocket.PocketModel
import dev.proxmark.pocket.ui.Action
import dev.proxmark.pocket.ui.Signal
import dev.proxmark.pocket.ui.Space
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
    // Both buttons keep the same height when large text wraps one of them.
    Row(Modifier.height(IntrinsicSize.Min), Arrangement.spacedBy(Space.gap)) {
        Action("Connect device", Modifier.weight(1f).fillMaxHeight(), onClick = app.connect)
        Action("Try demo", Modifier.fillMaxHeight(), quiet = true, onClick = app.model::startDemo)
    }
}

/** Required wherever sample readings are shown. */
@Composable
fun DemoNotice(modifier: Modifier = Modifier) {
    Tag("Demo mode · Sample data", modifier)
}
