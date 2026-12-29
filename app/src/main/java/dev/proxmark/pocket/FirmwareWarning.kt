package dev.proxmark.pocket

import dev.proxmark.pocket.nativebridge.FirmwareMismatch
import dev.proxmark.pocket.transport.NetworkEndpoint
import dev.proxmark.pocket.transport.TransportKind

/**
 * The reader's firmware does not match this app's client. Kept also after a
 * connect that failed because of it, to say which reader it was.
 */
data class FirmwareWarning(
    val mismatch: FirmwareMismatch,
    val transport: TransportKind,
    val label: String,
    val endpoint: NetworkEndpoint? = null
) {
    val message: String
        get() = problem + cable

    // a reader that cannot be talked to is never flashed wirelessly, and a Proxmark3 never is
    private val cable: String
        get() = when {
            transport !in listOf(TransportKind.BLUETOOTH_CLASSIC, TransportKind.BLE, TransportKind.WIFI_TCP) -> ""
            mismatch == FirmwareMismatch.PROTOCOL ->
                " This needs a USB cable: plug the reader into the phone, then flash it on the Firmware page."
            else -> " Only a Proxmark5 with its wireless module can be flashed this way; " +
                "other readers need a USB cable."
        }

    private val problem: String
        get() = when (mismatch) {
            FirmwareMismatch.PROTOCOL ->
                "The firmware on $label is from another Proxmark3 version, so the app cannot talk to it. " +
                    "Flash the matching firmware."
            FirmwareMismatch.SOURCE ->
                "The firmware on $label does not match this app. Flash the matching firmware, " +
                    "or some commands may not work right."
        }
}
