package dev.proxmark.pocket.screens

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import dev.proxmark.pocket.AppScope
import dev.proxmark.pocket.PocketModel
import dev.proxmark.pocket.R
import dev.proxmark.pocket.transport.TransportKind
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

/** The icon of the link a reader is connected over. */
val TransportKind.icon get() = when (this) {
    TransportKind.USB_OTG -> R.drawable.ic_usb
    TransportKind.WIFI_TCP -> R.drawable.ic_wifi
    TransportKind.BLUETOOTH_CLASSIC, TransportKind.BLE -> R.drawable.ic_bluetooth_connected
    // The demo reader has no cable or radio to show.
    TransportKind.DEMO, TransportKind.OFFLINE -> R.drawable.ic_link
}

/** A narrow phone or large text, where two things side by side get squeezed. */
@Composable
fun cramped() = LocalConfiguration.current.screenWidthDp < 360 * LocalDensity.current.fontScale.coerceAtMost(1.3f)

@Composable
fun ConnectActions(app: AppScope) {
    Action("Connect device", enabled = !app.model.busy, onClick = app.connect)
}

/** Required wherever sample readings are shown. */
@Composable
fun DemoNotice(modifier: Modifier = Modifier) {
    Tag("Demo mode · Sample data", modifier)
}
