package dev.proxmark.pocket.nativebridge

import dev.proxmark.pocket.settings.ClientMessages

/** How the client says that the reader's firmware is not the one it was built with. */
enum class FirmwareMismatch {
    /** Built from other sources: the reader works, but commands may misbehave. */
    SOURCE,
    /** Another protocol version: the client refuses to connect. */
    PROTOCOL;

    companion object {
        /** Reads connect, `hw version` or `hw status` output. */
        fun inspect(output: String): FirmwareMismatch? {
            val plain = ClientMessages.plain(output)
            return when {
                "Capabilities structure version sent by Proxmark3 is not the one expected" in plain ||
                    "Please flash the Proxmark3 with a version matching the client" in plain -> PROTOCOL
                "ARM firmware does not match the source" in plain -> SOURCE
                else -> null
            }
        }
    }
}
