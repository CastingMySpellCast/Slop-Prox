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
        get() = when (mismatch) {
            FirmwareMismatch.PROTOCOL ->
                "The firmware on $label is from another Proxmark3 version, so the app cannot talk to it. " +
                    "Flash the matching firmware."
            FirmwareMismatch.SOURCE ->
                "The firmware on $label does not match this app. Flash the matching firmware, " +
                    "or some commands may not work right."
        }
}
