package dev.proxmark.pocket.terminal

import android.content.SharedPreferences
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

data class TerminalMacro(
    val id: String,
    val label: String,
    val command: String
)

/**
 * Persists user-saved terminal command macros/favorites in SharedPreferences.
 */
class TerminalMacroStore(private val prefs: SharedPreferences) {
    fun load(): List<TerminalMacro> = runCatching {
        val raw = prefs.getString(KEY, null) ?: return defaultMacros()
        val arr = JSONArray(raw)
        List(arr.length()) { arr.optJSONObject(it) }.filterNotNull().map { o ->
            TerminalMacro(
                id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                label = o.optString("label"),
                command = o.optString("command")
            )
        }.filter { it.label.isNotBlank() && it.command.isNotBlank() }
    }.getOrDefault(defaultMacros())

    fun save(macros: List<TerminalMacro>) {
        val arr = JSONArray()
        macros.take(LIMIT).forEach { m ->
            arr.put(
                JSONObject()
                    .put("id", m.id)
                    .put("label", m.label)
                    .put("command", m.command)
            )
        }
        prefs.edit().putString(KEY, arr.toString()).apply()
    }

    companion object {
        private const val KEY = "terminal_macros_v1"
        const val LIMIT = 40

        fun defaultMacros(): List<TerminalMacro> = listOf(
            TerminalMacro("macro-auto", "Auto Scan", "auto"),
            TerminalMacro("macro-mfc", "Autopwn 1K", "hf mf autopwn --1k -f mfc_default_keys"),
            TerminalMacro("macro-trace", "14A Trace", "trace list -t 14a"),
            TerminalMacro("macro-tune", "Antenna Tune", "hw tune")
        )
    }
}
