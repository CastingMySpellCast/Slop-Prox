package dev.proxmark.pocket.settings

/**
 * One `prefs set` call. [command] refuses what the client would misread: it splits
 * a line at every ';', even inside quotes, and a quote of either kind ends a
 * quoted value.
 */
sealed interface PreferenceChange {
    /** @throws IllegalArgumentException with a message to show */
    fun command(): String

    data class Emoji(val style: EmojiStyle) : PreferenceChange {
        override fun command() = "prefs set emoji --${style.option}"
    }

    data class Hints(val on: Boolean) : PreferenceChange {
        override fun command() = "prefs set hints --${if (on) "on" else "off"}"
    }

    data class Color(val on: Boolean) : PreferenceChange {
        override fun command() = "prefs set color --${if (on) "ansi" else "off"}"
    }

    data class Output(val dense: Boolean) : PreferenceChange {
        override fun command() = "prefs set output --${if (dense) "dense" else "normal"}"
    }

    data class PlotSliders(val on: Boolean) : PreferenceChange {
        override fun command() = "prefs set plotsliders --${if (on) "on" else "off"}"
    }

    data class Bar(val mode: BarMode) : PreferenceChange {
        override fun command() = "prefs set barmode --${mode.option}"
    }

    data class ClientDebug(val level: ClientDebugLevel) : PreferenceChange {
        override fun command() = "prefs set client.debug --${level.option}"
    }

    data class CommandDelay(val ms: Int) : PreferenceChange {
        override fun command(): String {
            // the client keeps it in 16 bits
            require(ms in 0..MAX_DELAY_MS) { "The delay must be from 0 to $MAX_DELAY_MS ms." }
            return "prefs set client.delay --ms $ms"
        }
    }

    data class CommandTimeout(val ms: Long) : PreferenceChange {
        override fun command(): String {
            require(ms in 0..Int.MAX_VALUE) { "The timeout must be 0 or more milliseconds." }
            return "prefs set client.timeout -m $ms"
        }
    }

    data class HfFieldTimeout(val seconds: Long) : PreferenceChange {
        override fun command(): String {
            // a negative value only shows the setting
            require(seconds in 0..Int.MAX_VALUE) { "The timeout must be 0 (never) or more seconds." }
            return "prefs set hf.field.timeout_sec -s $seconds"
        }
    }

    /** Null leaves a path as it is. [create] makes a missing last folder. */
    data class SavePaths(
        val default: String? = null,
        val dump: String? = null,
        val trace: String? = null,
        val create: Boolean = false
    ) : PreferenceChange {
        override fun command(): String {
            val paths = listOf("--def" to default, "--dump" to dump, "--trace" to trace)
                .mapNotNull { (flag, value) -> value?.let { flag to it } }
            require(paths.isNotEmpty()) { "Enter at least one folder." }
            return buildString {
                append("prefs set savepaths")
                if (create) append(" -c")
                for ((flag, value) in paths) {
                    require(value.startsWith("/")) { "Use a full folder path, starting with \"/\"." }
                    append(' ').append(flag).append(' ').append(quoted(value, "A folder path", MAX_PATH_BYTES))
                }
            }
        }
    }

    /** Null or empty leaves a value as it is, the client cannot clear them. */
    data class Mqtt(val server: String? = null, val port: String? = null, val topic: String? = null) : PreferenceChange {
        override fun command(): String {
            val server = server?.trim().orEmpty()
            val port = port?.trim().orEmpty()
            val topic = topic.orEmpty()
            require(server.isNotEmpty() || port.isNotEmpty() || topic.isNotEmpty()) {
                "Enter a server, port or topic."
            }
            return buildString {
                append("prefs set mqtt")
                if (server.isNotEmpty()) {
                    require(server.none { it.isWhitespace() }) { "The server name cannot contain spaces." }
                    append(" -s ").append(quoted(server, "The server name", MQTT_SERVER_BYTES))
                }
                if (port.isNotEmpty()) {
                    val number = port.toIntOrNull()
                    require(number != null && number in 1..65535) { "The port must be a number from 1 to 65535." }
                    append(" -p ").append(number)
                }
                if (topic.isNotEmpty()) {
                    append(" -t ").append(quoted(topic, "The topic", MQTT_TOPIC_BYTES))
                }
            }
        }
    }

    companion object {
        const val MAX_DELAY_MS = 65_535
        /** The client keeps these in buffers of 128 and 10 bytes. */
        const val MQTT_SERVER_BYTES = 127
        const val MQTT_TOPIC_BYTES = 9
        private const val MAX_PATH_BYTES = 990

        private fun quoted(value: String, name: String, maxBytes: Int): String {
            require(value.isNotBlank()) { "$name cannot be empty." }
            require(value.none { it == ';' || it == '"' || it == '\'' || it.isISOControl() }) {
                "$name cannot contain semicolons, quotes or line breaks."
            }
            require(value.toByteArray(Charsets.UTF_8).size <= maxBytes) {
                "$name can be at most $maxBytes bytes."
            }
            return "\"$value\""
        }
    }
}
