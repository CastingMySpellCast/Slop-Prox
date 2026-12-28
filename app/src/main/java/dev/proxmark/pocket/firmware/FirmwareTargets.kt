package dev.proxmark.pocket.firmware

import dev.proxmark.pocket.LastConnection
import dev.proxmark.pocket.Peer
import dev.proxmark.pocket.transport.TransportKind

/** One way to reach a reader for a flash, reboot or backup. */
data class TargetChoice(
    val key: String,
    val label: String,
    val detail: String,
    /** Null for a host and port the user types. */
    val target: FirmwareTarget?,
    /** Bluetooth or the network, which the client only flashes a Proxmark5 over. */
    val wireless: Boolean = false
)

/** A reader plugged in by USB. */
data class UsbChoice(val deviceId: Int, val name: String, val vidPid: String, val target: FirmwareTarget)

object FirmwareTargets {
    const val CURRENT = "current"
    const val TYPED = "tcp"
    private val READER_NAME = Regex("pm3|pm5|proxmark|rdv|bwm|blue ?shark", RegexOption.IGNORE_CASE)

    /**
     * The ways to offer, the reader in use (or an automatic choice) first.
     * [connected] describes the connected reader, or is null without one.
     */
    fun list(
        connected: String?,
        activeUsbId: Int?,
        usb: List<UsbChoice>,
        last: LastConnection?,
        paired: List<Peer>,
        connectedAddress: String?
    ): List<TargetChoice> = buildList {
        add(
            if (connected != null) TargetChoice(CURRENT, "Connected reader", connected, FirmwareTarget.Current)
            else TargetChoice(CURRENT, "Automatic", "The reader on USB, also in its bootloader", FirmwareTarget.Current)
        )
        usb.filter { it.deviceId != activeUsbId }.forEach {
            add(TargetChoice("usb:${it.deviceId}", "USB: ${it.name}", it.vidPid, it.target))
        }
        val previous = last.takeIf { connected == null }
        when (previous?.kind) {
            TransportKind.BLUETOOTH_CLASSIC -> add(
                TargetChoice(
                    "last", "Bluetooth: ${previous.label}", "Last connection",
                    FirmwareTarget.Bluetooth(Peer(previous.label, previous.address)), wireless = true
                )
            )
            TransportKind.BLE -> add(
                TargetChoice(
                    "last", "Bluetooth LE: ${previous.label}", "Last connection",
                    FirmwareTarget.Ble(previous.address, previous.label), wireless = true
                )
            )
            TransportKind.WIFI_TCP -> add(
                TargetChoice(
                    "last", "Wi-Fi: ${previous.address}:${previous.port}", "Last connection",
                    FirmwareTarget.Tcp(previous.address, previous.port), wireless = true
                )
            )
            else -> {}
        }
        paired.filter {
            READER_NAME.containsMatchIn(it.name) && it.address != connectedAddress && it.address != previous?.address
        }.forEach {
            add(TargetChoice("bt:${it.address}", "Bluetooth: ${it.name}", "Paired device", FirmwareTarget.Bluetooth(it), true))
        }
        add(TargetChoice(TYPED, "Wi-Fi / TCP", "Proxmark5 wireless module or a serial bridge", null, wireless = true))
    }

    /** Whether a job through [choice] goes over Bluetooth or the network. */
    fun isWireless(choice: TargetChoice, usbInUse: Boolean, transport: TransportKind): Boolean =
        choice.wireless || (choice.key == CURRENT && currentIsWireless(usbInUse, transport))

    /** The same for [CURRENT], the reader in use. */
    fun currentIsWireless(usbInUse: Boolean, transport: TransportKind): Boolean =
        !usbInUse && transport in listOf(TransportKind.BLUETOOTH_CLASSIC, TransportKind.BLE, TransportKind.WIFI_TCP)
}
