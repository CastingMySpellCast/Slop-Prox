package dev.proxmark.pocket

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.transport.NetworkEndpoint
import dev.proxmark.pocket.transport.NetworkProtocol
import dev.proxmark.pocket.ui.Action
import dev.proxmark.pocket.ui.Fact
import dev.proxmark.pocket.ui.Note
import dev.proxmark.pocket.ui.Progress
import dev.proxmark.pocket.ui.Space

private val NetworkProtocol.description: String
    get() = when (this) {
        NetworkProtocol.TCP -> "Connect to a Proxmark5 BWM Wi-Fi server or a TCP serial bridge (tcp:host:port)."
        NetworkProtocol.UDP ->
            "Connect to a UDP serial bridge (udp:host:port). A lost UDP link only shows when a command gets no answer."
        NetworkProtocol.WEBSOCKET -> "Connect to a reader served over WebSocket (ws://host:port/path)."
    }

/** The fields for every network link the client can open itself. */
@Composable
internal fun NetworkPickerFields(model: PocketModel) {
    model.listening?.let {
        Listening(model, it)
        return
    }
    val protocol = model.networkProtocol
    var showLocalEnd by remember { mutableStateOf(model.networkBind.isNotEmpty()) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        NetworkProtocol.entries.forEach { choice ->
            FilterChip(
                selected = protocol == choice,
                onClick = { model.selectProtocol(choice) },
                label = { Text(choice.label) }
            )
        }
    }
    Text(
        protocol.description,
        Modifier.padding(top = 6.dp, bottom = 14.dp),
        style = typography.bodyMedium,
        color = colorScheme.onSurfaceVariant
    )
    if (protocol == NetworkProtocol.TCP) Note(
        "Proxmark5 wireless module: connect by USB once and run pm5 bwm wifi on --ssid <network> --pwd <password> " +
            "in Terminal. Put quotes around a name or password with spaces, as in --ssid \"My Home\". " +
            "The reader joins your network, and pm5 bwm wifi status shows its address.",
        Modifier.padding(bottom = 10.dp)
    )
    AddressField(model.tcpHost, "Host or IP address", "192.168.1.50") { model.tcpHost = it }
    Spacer(Modifier.height(10.dp))
    AddressField(model.tcpPort, "${protocol.label} port", protocol.defaultPort.toString(), KeyboardType.Number) {
        model.tcpPort = it.filter(Char::isDigit)
    }
    if (protocol == NetworkProtocol.WEBSOCKET) {
        Spacer(Modifier.height(10.dp))
        AddressField(model.networkPath, "Path (optional)", "/") { model.networkPath = it }
    }
    if (showLocalEnd) {
        Spacer(Modifier.height(10.dp))
        AddressField(model.networkBind, "Local address:port (optional)", ":18889") { model.networkBind = it }
    } else {
        TextButton(onClick = { showLocalEnd = true }) { Text("Choose the local address or port") }
    }

    val parsed = runCatching {
        NetworkEndpoint.parse(protocol, model.tcpHost, model.tcpPort, model.networkPath, model.networkBind)
    }
    Text(
        parsed.fold({ "Will connect to ${it.portSpec}" }, { it.message.orEmpty() }),
        Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 12.dp),
        style = typography.bodySmall,
        color = if (parsed.isSuccess) colorScheme.onSurfaceVariant else colorScheme.error
    )
    Action("Connect over ${protocol.label}", R.drawable.ic_wifi) { model.connectNetwork() }

    Spacer(Modifier.height(Space.section))
    Text("Or let the reader connect to this phone", style = typography.titleMedium)
    Text(
        "For a reader or bridge that is set up to call out over TCP.",
        Modifier.padding(top = 6.dp, bottom = 10.dp),
        style = typography.bodyMedium,
        color = colorScheme.onSurfaceVariant
    )
    AddressField(model.listenPort, "Port on this phone", "18888", KeyboardType.Number) {
        model.listenPort = it.filter(Char::isDigit)
    }
    Spacer(Modifier.height(10.dp))
    Action("Wait for the reader", quiet = true) { model.listenForReader() }
}

/** The client is waiting: where the reader has to connect to, and the way to give up. */
@Composable
private fun Listening(model: PocketModel, state: ListenState) {
    Progress("Waiting for the reader on port ${state.port}…")
    if (state.addresses.isEmpty()) {
        Note("This phone has no network address. Join the reader's Wi-Fi or switch on the hotspot.")
    } else {
        Note("Set the reader to connect to one of these:")
        state.addresses.forEach { Fact(it.kind.label, it.portSpec(state.port)) }
    }
    Spacer(Modifier.height(10.dp))
    Action("Stop waiting", quiet = true) { model.cancelListen() }
}

@Composable
private fun AddressField(
    value: String,
    label: String,
    placeholder: String,
    keyboard: KeyboardType = KeyboardType.Uri,
    onChange: (String) -> Unit
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        placeholder = { Text(placeholder, fontFamily = FontFamily.Monospace) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth(),
        textStyle = typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
    )
}
