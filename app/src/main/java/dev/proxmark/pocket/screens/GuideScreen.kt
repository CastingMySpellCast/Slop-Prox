package dev.proxmark.pocket.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.AppScope
import dev.proxmark.pocket.TestKind
import dev.proxmark.pocket.ui.*

private val steps = listOf(
    "Power up" to "Charge the battery, then switch on both power and Bluetooth on the adapter.",
    "Pair in Android" to "Open Bluetooth settings and select PM3_RDV4.0. Use the PIN from your adapter’s manual if asked. The blue light can keep blinking after pairing.",
    "Connect in Pocket" to "Return to Device, tap Connect device and allow Nearby devices if prompted. Select your paired reader. Pocket checks for a reply before showing Connected."
)

@Composable
fun GuideScreen(app: AppScope) = Body {
    Text("Pair a Blue Shark", Modifier.padding(bottom = 4.dp), style = typography.headlineSmall)
    steps.forEachIndexed { index, (title, body) ->
        if (index > 0) HorizontalDivider(Modifier.padding(start = 28.dp), color = colorScheme.outlineVariant)
        Row(Modifier.fillMaxWidth().padding(vertical = Space.row)) {
            Text((index + 1).toString(), Modifier.width(28.dp), style = typography.titleMedium,
                color = colorScheme.primary, fontWeight = FontWeight.SemiBold)
            Column {
                Text(title, style = typography.titleMedium)
                Note(body, Modifier.padding(top = 4.dp))
            }
        }
    }
    Spacer(Modifier.height(Space.gap))
    Action("Bluetooth settings", quiet = true, onClick = app.openBluetooth)
}

@Composable
fun CommandsHelp() = Body {
    TestKind.entries.forEach { kind -> Fact(kind.command, kind.summary) }
    HorizontalDivider(Modifier.padding(bottom = 16.dp), color = colorScheme.outlineVariant)
    Note("In Commands, choose Ping, Tune or Version. Tap Run to send the request directly from this phone. Move cards and metal away before Tune. Copy saves the displayed text to your clipboard. Clear empties the output without deleting History.")
}

@Composable
fun ConnectionHelp() = Body {
    Note("Close other clients and unplug any paired USB Bluetooth dongle. Hold the reader near the phone. A solid blue light means the serial link is open. If the connection check still fails, confirm the reader has Bluetooth-enabled RRG firmware with NG support.")
}
