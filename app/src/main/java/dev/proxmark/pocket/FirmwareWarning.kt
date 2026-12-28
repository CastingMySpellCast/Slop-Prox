package dev.proxmark.pocket

import android.hardware.usb.UsbDevice
import dev.proxmark.pocket.nativebridge.FirmwareMismatch
import dev.proxmark.pocket.transport.BleDeviceInfo
import dev.proxmark.pocket.transport.HardwareLink
import dev.proxmark.pocket.transport.NetworkEndpoint
import dev.proxmark.pocket.transport.TransportKind

/**
 * The reader's firmware does not match this app's client. Everything needed to
 * flash it over the link it was found on is kept here, also after a connect
 * that failed because of it.
 */
data class FirmwareWarning(
    val mismatch: FirmwareMismatch,
    val transport: TransportKind,
    val label: String,
    val usbDevice: UsbDevice? = null,
    val peer: Peer? = null,
    val bleDevice: BleDeviceInfo? = null,
    val endpoint: NetworkEndpoint? = null,
    /** Opens the Bluetooth or BLE link again. */
    internal val reopenLink: (() -> HardwareLink)? = null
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
