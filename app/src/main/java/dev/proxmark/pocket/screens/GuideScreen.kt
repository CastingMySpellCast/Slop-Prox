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
    "Pair in Android" to "Open Bluetooth settings and select PM3_RDV4.0. If asked for a pairing code, a Blue Shark’s is 1234. The blue light can keep blinking after pairing.",
    "Connect in Pocket" to "Return to Home, tap Blue Shark and allow Nearby devices if prompted. Select your paired reader. Pocket runs the full RRG/Iceman handshake before showing Connected."
)

/** The other ways to plug a reader in, and what to do with it then. */
private val connecting = listOf(
    "USB cable" to "For an RDV4, PM3 Easy or Proxmark5. Plug it into the phone with a data cable or OTG adapter, tap Connect device on Home, choose USB OTG and allow access when Android asks.",
    "Bluetooth LE (Proxmark5)" to "For a Proxmark5 with its wireless module. No pairing is needed: tap BLE on Home, allow the scan and choose your reader.",
    "Wi-Fi" to "Join the reader’s network or put both on the same one, tap Wi-Fi on Home, enter its address and port, then Connect.",
    "After connecting" to "Lay a card on the reader and tap Scan Tag (Auto) on Home. Pocket then offers only the steps that fit that card; run the first one. To copy it, use a blank of the right kind: a T5577 for most 125 kHz tags, a Gen2 / CUID or Gen1A magic card for MIFARE Classic, a writable NTAG for NTAG and Ultralight. Pocket tells you which when it can, and you can check the copy afterwards. Only copy cards you are allowed to."
)

private val topics = listOf(
    "Phone NFC and card emulation" to "Tools → Phone NFC (or Field Mode while disconnected) uses your phone’s 13.56 MHz NFC radio on its own: dictionary-dump MIFARE Classic cards and clone them onto Gen2/CUID blanks, dump and write NTAG213/215/216 pages, write URL, text and Wi-Fi NDEF tags, probe DESFire and EMV cards, dump ISO 15693 tags, run raw ISO-DEP APDUs, and emulate a Type 4 NDEF tag with Android HCE.",
    "Reader bench and Field Mode" to "A Proxmark3 RDV4, PM3 Easy or Proxmark5 on USB OTG, Blue Shark, BLE or Wi-Fi gives you Tools → Reader bench: LF 125 kHz and HF 13.56 MHz antenna meters, board details, and one-tap LF/T5577, MIFARE autopwn and hardnested, RF sniff and oscilloscope. Tap Field in the top bar for a one-handed cockpit.",
    "Dumps, diff and conversion" to "Cards → Dumps and keys inspects, edits, compares, converts and writes MIFARE Classic, NTAG/Ultralight and T5577 dumps in .bin/.mfd, .eml, Iceman .json, Flipper Zero .nfc/.rfid and MCT .mct formats, or writes them straight from the inspector with Phone NFC.",
    "Scope, trace timeline and terminal" to "Run lf read, data load or hw tune to see real waveforms with pinch-to-zoom, A/B cursors and decoded bits. Look through captures in the trace timeline, or use Terminal for the full Iceman command line with colors, flag autocomplete, find in scrollback, font zoom, macro chips and Ctrl+C."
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
    connecting.forEach { (title, body) ->
        SectionTitle(title)
        Note(body)
    }
    topics.forEach { (title, body) ->
        SectionTitle(title)
        Note(body)
    }
}

@Composable
fun CommandsHelp() = Body {
    TestKind.entries.forEach { kind -> Fact(kind.command, kind.summary) }
    HorizontalDivider(Modifier.padding(bottom = 16.dp), color = colorScheme.outlineVariant)
    Note("Each test is on Tools under Diagnostics, and Terminal has them as structured hardware checks. Move cards and metal away before Tune. Results are saved under Cards → History, where you can share them.")
}

@Composable
fun ConnectionHelp() = Body {
    Note("Close other Proxmark clients and check cables or adapter power. On Bluetooth Classic, a solid blue light means the serial link is open. For USB OTG, some phones limit OTG power and work best with a powered hub or a short USB-C cable. When flashing firmware over USB OTG, approve the bootloader USB permission dialog if Android asks after the reboot. If the connection check still fails, confirm the reader runs RRG/Iceman firmware.")
    SectionTitle("After an interrupted update")
    Note("A reader that no longer starts after a firmware update stopped halfway can usually be flashed again. Unplug it, hold its button while you plug it in with a USB cable, and keep holding while you open Tools → Firmware and flash it again, until that has finished.")
    Note("Not if the app says writing the start-up code (bootrom) did not finish. Then leave the reader plugged in, keep off its button, and tap Repair start-up code on the Firmware page.")
}
