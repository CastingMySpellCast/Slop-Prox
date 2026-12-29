package dev.proxmark.pocket.terminal

import android.content.SharedPreferences
import org.json.JSONArray

/**
 * The command lines typed at the console, newest first, kept across restarts, with
 * the up and down of the desktop client that returns to what was being typed.
 */
class CommandHistory(
    private val prefs: SharedPreferences,
    /** False for an incognito client, which neither reads nor keeps history. */
    private val keeps: () -> Boolean = { true }
) {
    var entries: List<String> = load()
        private set
    private var shown = -1
    private var draft = ""

    fun record(line: String) {
        val command = line.trim()
        if (command.isEmpty()) return
        entries = (listOf(command) + entries.filterNot { it == command }).take(LIMIT)
        shown = -1
        if (keeps()) prefs.edit().putString(KEY, JSONArray(entries).toString()).apply()
    }

    /** Deletes every saved line, also in an incognito client that was showing none. */
    fun clear() {
        entries = emptyList()
        shown = -1
        draft = ""
        prefs.edit().remove(KEY).apply()
    }

    /** Reads the saved lines again, as after incognito mode was switched on or off. */
    fun reload() {
        entries = load()
        shown = -1
        draft = ""
    }

    /** The entry before the one in [current]. */
    fun older(current: String): String {
        if (entries.isEmpty()) return current
        // an edited line is what the user is typing now
        if (entries.getOrNull(shown) != current) {
            shown = -1
            draft = current
        }
        shown = (shown + 1).coerceAtMost(entries.lastIndex)
        return entries[shown]
    }

    /** The entry after the one in [current], at last the line that was being typed. */
    fun newer(current: String): String {
        if (entries.getOrNull(shown) != current) return current
        shown--
        return entries.getOrNull(shown) ?: draft
    }

    /** Entries containing [query], for a searchable list. */
    fun matching(query: String, limit: Int = 50): List<String> =
        entries.asSequence().filter { it.contains(query.trim(), ignoreCase = true) }.take(limit).toList()

    private fun load(): List<String> = if (!keeps()) emptyList() else runCatching {
        val saved = JSONArray(prefs.getString(KEY, "[]"))
        List(saved.length()) { saved.getString(it) }.take(LIMIT)
    }.getOrDefault(emptyList())

    companion object {
        /** As many as the desktop client keeps. */
        const val LIMIT = 1000
        private const val KEY = "cmd_history"
    }
}
