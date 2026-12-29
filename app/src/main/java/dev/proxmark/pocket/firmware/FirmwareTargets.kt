package dev.proxmark.pocket.firmware

import dev.proxmark.pocket.LastConnection
import dev.proxmark.pocket.Peer
import dev.proxmark.pocket.transport.NetworkEndpoint
import dev.proxmark.pocket.transport.NetworkProtocol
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
            TransportKind.WIFI_TCP -> tcpAddress(previous.address, previous.port)?.let {
                add(TargetChoice("last", "Wi-Fi: ${it.host}:${it.port}", "Last connection", it, wireless = true))
            }
            else -> {}
        }
        paired.filter {
            READER_NAME.containsMatchIn(it.name) && it.address != connectedAddress && it.address != previous?.address
        }.forEach {
            add(TargetChoice("bt:${it.address}", "Bluetooth: ${it.name}", "Paired device", FirmwareTarget.Bluetooth(it), true))
        }
        add(TargetChoice(TYPED, "Wi-Fi / TCP", "Proxmark5 wireless module or a serial bridge", null, wireless = true))
    }

    /**
     * The saved address of a network reader is its whole port spec. Null for one
     * firmware jobs cannot use: UDP, WebSocket, or a reader that connected to the phone.
     */
    private fun tcpAddress(saved: String, port: Int): FirmwareTarget.Tcp? {
        if (saved.startsWith("listen:", ignoreCase = true)) return null
        val endpoint = NetworkEndpoint.fromPortSpec(saved) ?: return FirmwareTarget.Tcp(saved, port)
        return if (endpoint.protocol == NetworkProtocol.TCP) FirmwareTarget.Tcp(endpoint.host, endpoint.port) else null
    }

    /** Whether a job through [choice] goes over Bluetooth or the network. */
    fun isWireless(choice: TargetChoice, usbInUse: Boolean, transport: TransportKind): Boolean =
        choice.wireless || (choice.key == CURRENT && currentIsWireless(usbInUse, transport))

    /** The same for [CURRENT], the reader in use. */
    fun currentIsWireless(usbInUse: Boolean, transport: TransportKind): Boolean =
        !usbInUse && transport in listOf(TransportKind.BLUETOOTH_CLASSIC, TransportKind.BLE, TransportKind.WIFI_TCP)
}

/**
 * [target] as a job should keep it. A Proxmark5 flashed or rebooted over the air is no
 * longer connected afterwards, so "the reader in use" would not find it again: its address
 * is kept instead. Other readers stay [FirmwareTarget.Current], which refuses them before
 * they are told to restart.
 */
fun pinned(
    target: FirmwareTarget,
    isPm5: Boolean,
    usbInUse: Boolean,
    transport: TransportKind,
    address: String?,
    name: String,
    port: Int
): FirmwareTarget {
    if (target != FirmwareTarget.Current || !isPm5 || address == null) return target
    if (!FirmwareTargets.currentIsWireless(usbInUse, transport)) return target
    return when (transport) {
        TransportKind.BLUETOOTH_CLASSIC -> FirmwareTarget.Bluetooth(Peer(name, address))
        TransportKind.BLE -> FirmwareTarget.Ble(address, name)
        else -> FirmwareTarget.Tcp(address, port)
    }
}
