package dev.proxmark.pocket.settings

import org.json.JSONException
import org.json.JSONObject

/** `prefs set emoji`; [option] is the flag, which is also how the client saves it. */
enum class EmojiStyle(val option: String) { ALIAS("alias"), EMOJI("emoji"), ALTTEXT("alttext"), NONE("none") }

/** `prefs set barmode`, shown by `lf tune` and `hf tune`. Only [BAR] prints no numbers. */
enum class BarMode(val option: String, val saved: String) {
    BAR("bar", "bar"),
    MIXED("mix", "mixed"),
    VALUE("val", "value")
}

/** `prefs set client.debug`, and `-d` with [number]. */
enum class ClientDebugLevel(val option: String, val number: Int) { OFF("off", 0), SIMPLE("simple", 1), FULL("full", 2) }

/** The client's preferences as `prefs show --json` reports them. */
data class ClientPreferences(
    val emoji: EmojiStyle = EmojiStyle.ALTTEXT,
    val hints: Boolean = true,
    val color: Boolean = true,
    val dense: Boolean = false,
    val plotSliders: Boolean = true,
    val barMode: BarMode = BarMode.VALUE,
    val clientDebug: ClientDebugLevel = ClientDebugLevel.OFF,
    /** Waited before every command. */
    val commandDelayMs: Int = 0,
    /** 0 keeps the client's own timeouts. */
    val commandTimeoutMs: Long = 0,
    /** The reader turns its HF field off after this long, 0 never. */
    val hfFieldTimeoutSec: Long = 0,
    val savePath: String = "",
    val dumpPath: String = "",
    val tracePath: String = "",
    val mqttServer: String = "",
    val mqttPort: String = "",
    val mqttTopic: String = ""
) {
    companion object {
        /** Finds the JSON in the output of `prefs show --json`, or null when there is none. */
        fun parse(output: String): ClientPreferences? {
            val lines = ClientMessages.plain(output).lines()
            val start = lines.indexOfFirst { it.trim() == "{" }
            if (start < 0) return null
            val length = lines.drop(start).indexOfFirst { it.trimEnd() == "}" }
            if (length < 0) return null
            val json = try {
                JSONObject(lines.subList(start, start + length + 1).joinToString("\n"))
            } catch (_: JSONException) {
                return null
            }
            if (json.optString("FileType") != "settings") return null
            val defaults = ClientPreferences()
            return ClientPreferences(
                emoji = EmojiStyle.entries.firstOrNull { it.option == json.optString("show.emoji") } ?: defaults.emoji,
                hints = json.optBoolean("show.hints", defaults.hints),
                color = json.optBoolean("os.supports.colors", defaults.color),
                dense = json.optBoolean("output.dense", defaults.dense),
                plotSliders = json.optBoolean("window.overlay.sliders", defaults.plotSliders),
                barMode = BarMode.entries.firstOrNull { it.saved == json.optString("show.bar.mode") } ?: defaults.barMode,
                clientDebug = ClientDebugLevel.entries.firstOrNull { it.option == json.optString("client.debug.level") }
                    ?: defaults.clientDebug,
                commandDelayMs = json.optInt("client.exe.delay", defaults.commandDelayMs),
                commandTimeoutMs = json.optLong("client.timeout", defaults.commandTimeoutMs),
                hfFieldTimeoutSec = json.optLong("hf.field.timeout_sec", defaults.hfFieldTimeoutSec),
                savePath = json.optString("file.default.savepath"),
                dumpPath = json.optString("file.default.dumppath"),
                tracePath = json.optString("file.default.tracepath"),
                mqttServer = json.optString("mqtt.server"),
                mqttPort = json.optString("mqtt.port"),
                mqttTopic = json.optString("mqtt.topic")
            )
        }
    }
}

/** What the client printed about a command: errors ("[!!]", "[-]") and warnings ("[!]"). */
data class ClientMessages(val errors: List<String>, val warnings: List<String>) {
    companion object {
        private val ANSI = Regex("\u001B\\[[0-9;]*[A-Za-z]|\r")

        fun plain(output: String): String = ANSI.replace(output, "")

        fun of(output: String): ClientMessages {
            val lines = plain(output).lineSequence().map { it.trim() }.toList()
            fun tagged(vararg tags: String) = lines
                .filter { line -> tags.any { line.startsWith(it) } }
                .map { it.substringAfter(']').trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            return ClientMessages(tagged("[!!]", "[-]"), tagged("[!]"))
        }
    }
}
