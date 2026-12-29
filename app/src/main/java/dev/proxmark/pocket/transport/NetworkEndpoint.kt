package dev.proxmark.pocket.transport

/** The network links the client opens itself with `hw connect -p`. */
enum class NetworkProtocol(val label: String, val shortLabel: String, val scheme: String, val defaultPort: Int) {
    TCP("TCP", "TCP", "tcp:", 18888),
    UDP("UDP", "UDP", "udp:", 18888),
    WEBSOCKET("WebSocket", "WS", "ws://", 80)
}

/**
 * A reader on the network, in the forms the desktop client takes: `tcp:host:port`,
 * `udp:host:port` and `ws://host[:port][/path]`, each with an optional
 * `,bind=address:port` for the local end. IPv6 addresses are bracketed.
 */
data class NetworkEndpoint(
    val protocol: NetworkProtocol,
    val host: String,
    val port: Int = protocol.defaultPort,
    val path: String = "",
    val bind: String = ""
) {
    private val address: String get() = "${bracketed(host)}:$port"

    val portSpec: String
        get() = protocol.scheme + address + path + if (bind.isEmpty()) "" else ",bind=$bind"

    /** How the app names the link; plain TCP is just `host:port`. */
    val label: String
        get() = if (protocol == NetworkProtocol.TCP) address else protocol.scheme + address + path

    companion object {
        private const val INVALID_PORT = "The port must be a number from 1 to 65535."
        private val NAME = Regex("[A-Za-z0-9_]([A-Za-z0-9_.-]{0,252})")
        private val IPV6 = Regex("[0-9A-Fa-f:.]+(%[A-Za-z0-9_.-]+)?")
        // the client splits lines at ';', takes quotes apart and reads ",bind=" from the end
        private val PATH = Regex("/[^\\s\"';,]*")

        private fun bracketed(host: String) = if (':' in host) "[$host]" else host

        /**
         * The endpoint the user typed. The host field also takes `host:port` and a
         * whole port spec. Throws [IllegalArgumentException] with a message to show.
         */
        fun parse(
            protocol: NetworkProtocol,
            host: String,
            port: String = "",
            path: String = "",
            bind: String = ""
        ): NetworkEndpoint {
            var typed = host.trim()
            val named = NetworkProtocol.entries.firstOrNull { typed.startsWith(it.scheme, ignoreCase = true) }
            if (named != null) return parseSpec(named, typed, protocol, port, path, bind)
            var route = path.trim()
            if (protocol == NetworkProtocol.WEBSOCKET && '/' in typed) {
                if (route.isEmpty()) route = typed.substring(typed.indexOf('/'))
                typed = typed.substringBefore('/')
            }
            val (name, typedPort) = splitPort(typed)
            require(name.isNotEmpty()) { "Enter a host name or IP address." }
            require(isHost(name)) { "\"$name\" is not a host name or IP address." }
            val portText = typedPort ?: port.trim()
            val number = if (portText.isEmpty()) protocol.defaultPort else portNumber(portText)
            if (protocol != NetworkProtocol.WEBSOCKET) {
                route = ""
            } else if (route.isNotEmpty()) {
                if (!route.startsWith("/")) route = "/$route"
                require(PATH.matches(route)) { "The path cannot contain spaces, quotes, commas or semicolons." }
            }
            return NetworkEndpoint(protocol, name, number, route, parseBind(bind.trim()))
        }

        // a whole port spec in the host field: what it says goes, the other fields fill what it leaves out
        private fun parseSpec(
            named: NetworkProtocol, spec: String, chosen: NetworkProtocol, port: String, path: String, bind: String
        ): NetworkEndpoint {
            val invalid = "\"$spec\" is not a valid network port."
            val text = spec.substring(named.scheme.length)
            val rest = text.substringBefore(",bind=")
            // a second scheme would send this round again
            require(NetworkProtocol.entries.none { rest.startsWith(it.scheme, ignoreCase = true) }) { invalid }
            // the default the field was filled with belongs to the other protocol
            val fieldPort = port.takeUnless { named != chosen && it.trim() == chosen.defaultPort.toString() }.orEmpty()
            return parse(
                named, rest, fieldPort, if ('/' in rest) "" else path, text.substringAfter(",bind=", "").ifEmpty { bind }
            )
        }

        /** Reads a port spec, or returns null when it is not a usable network one. */
        fun fromPortSpec(spec: String): NetworkEndpoint? {
            val text = spec.trim().trim('"', '\'')
            val protocol = NetworkProtocol.entries.firstOrNull { text.startsWith(it.scheme, ignoreCase = true) }
                ?: return null
            var rest = text.substring(protocol.scheme.length)
            val bind = rest.substringAfter(",bind=", "")
            rest = rest.substringBefore(",bind=")
            var path = ""
            if (protocol == NetworkProtocol.WEBSOCKET && '/' in rest) {
                path = rest.substring(rest.indexOf('/'))
                rest = rest.substringBefore('/')
            }
            // a second scheme would send parse() back here
            if (NetworkProtocol.entries.any { rest.startsWith(it.scheme, ignoreCase = true) }) return null
            return runCatching { parse(protocol, rest, "", path, bind) }.getOrNull()
        }

        /** A remembered connection: a port spec, or the bare host older versions stored for TCP. */
        fun fromSaved(address: String, port: Int): NetworkEndpoint? =
            fromPortSpec(address) ?: runCatching { parse(NetworkProtocol.TCP, address, port.toString()) }.getOrNull()

        // "[v6]:port", "name:port" or a host alone, which may be a bare IPv6 address
        private fun splitPort(text: String): Pair<String, String?> {
            if (text.startsWith("[")) {
                val end = text.indexOf(']')
                require(end > 0) { "\"$text\" is missing its closing bracket." }
                val rest = text.substring(end + 1)
                require(rest.isEmpty() || rest.startsWith(":")) { "\"$text\" is not a host name or IP address." }
                return text.substring(1, end) to rest.removePrefix(":").ifEmpty { null }
            }
            if (text.count { it == ':' } != 1) return text to null
            return text.substringBefore(':') to text.substringAfter(':').ifEmpty { null }
        }

        private fun isHost(name: String) = if (':' in name) IPV6.matches(name) else NAME.matches(name)

        private fun portNumber(text: String): Int {
            val number = text.toIntOrNull()
            require(number != null && number in 1..65535) { INVALID_PORT }
            return number
        }

        // the local end may give only an address or only a port
        private fun parseBind(text: String): String {
            if (text.isEmpty()) return ""
            val (name, port) = splitPort(text)
            require(name.isEmpty() || isHost(name)) { "\"$name\" is not a local address." }
            require(name.isNotEmpty() || port != null) { "Enter the local end as address:port." }
            return bracketed(name) + if (port == null) "" else ":${portNumber(port)}"
        }
    }
}
