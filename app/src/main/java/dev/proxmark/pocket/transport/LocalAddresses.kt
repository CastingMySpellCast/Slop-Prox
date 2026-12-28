package dev.proxmark.pocket.transport

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/** Where an address of this phone is reachable from, by its interface name. */
enum class LocalAddressKind(val label: String, private val names: Regex?) {
    WIFI("Wi-Fi", Regex("s?wlan\\d+")),
    HOTSPOT("Hotspot", Regex("(ap|softap)\\d+")),
    USB("USB tethering", Regex("(rndis|usb|ncm)\\d+")),
    ETHERNET("Ethernet", Regex("eth\\d+")),
    BLUETOOTH("Bluetooth tethering", Regex("(bt-pan|bnep\\d+)")),
    OTHER("Network", null),
    VPN("VPN", Regex("(tun|ppp|tap)\\d+")),
    MOBILE("Mobile data", Regex("(v4-)?(rmnet|ccmni|pdp).*"));

    companion object {
        fun of(interfaceName: String): LocalAddressKind =
            entries.firstOrNull { it.names?.matches(interfaceName) == true } ?: OTHER
    }
}

/** An IPv4 address of this phone that a reader can connect to. */
data class LocalAddress(val interfaceName: String, val host: String, val kind: LocalAddressKind) {
    /** What the reader has to connect to, as `tcp:host:port`. */
    fun portSpec(port: Int): String = NetworkEndpoint(NetworkProtocol.TCP, host, port).portSpec
}

object LocalAddresses {
    /** The phone's addresses, the most likely one for a reader first. */
    fun current(): List<LocalAddress> = runCatching {
        select(
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { face -> face.inetAddresses.toList().map { face.name to it } }
        )
    }.getOrDefault(emptyList())

    // the app listens on 0.0.0.0, so only IPv4 addresses work
    fun select(found: List<Pair<String, InetAddress>>): List<LocalAddress> = found
        .filter { (_, address) ->
            address is Inet4Address && !address.isLoopbackAddress && !address.isLinkLocalAddress &&
                !address.isAnyLocalAddress && !address.isMulticastAddress
        }
        .mapNotNull { (name, address) -> address.hostAddress?.let { LocalAddress(name, it, LocalAddressKind.of(name)) } }
        .distinct()
        .sortedWith(compareBy({ it.kind.ordinal }, { it.interfaceName }, { it.host }))
}
