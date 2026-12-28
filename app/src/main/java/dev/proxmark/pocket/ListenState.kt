package dev.proxmark.pocket

import dev.proxmark.pocket.transport.LocalAddress

/** The client is waiting for a reader to connect to this phone. */
data class ListenState(
    val port: Int,
    /** What the reader can connect to, the most likely first; empty without a network. */
    val addresses: List<LocalAddress>
)
