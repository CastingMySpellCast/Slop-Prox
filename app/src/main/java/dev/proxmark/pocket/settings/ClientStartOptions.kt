package dev.proxmark.pocket.settings

import android.content.Context
import java.io.File

/**
 * The desktop client's start options: `--incognito`, `--ncpu`, `-d`, and the
 * PM3_ASSUME_PM5 build choice. A change takes effect when the client starts again.
 */
data class ClientStartOptions(
    /** No history, preferences file or log files. */
    val incognito: Boolean = false,
    /** Threads for key recovery and other heavy work, 0 lets the client use every core. */
    val cpuThreads: Int = 0,
    /** Null follows the `client.debug` preference. */
    val debugLevel: ClientDebugLevel? = null,
    /** With no reader connected, behave like a client built for the Proxmark5. */
    val assumePm5: Boolean = false
) {
    /** `--ncpu` is left out when it asks for every core: the client exits when asked for more. */
    fun arguments(onlineCpus: Int = onlineCpus()): List<String> = buildList {
        if (incognito) add("--incognito")
        if (cpuThreads in 1 until onlineCpus) {
            add("--ncpu")
            add(cpuThreads.toString())
        }
        debugLevel?.let {
            add("-d")
            add(it.number.toString())
        }
    }

    fun environment(): Map<String, String> = if (assumePm5) mapOf("PM3_ASSUME_PM5" to "1") else emptyMap()

    companion object {
        /** Cores that are running, which is how the client counts them. */
        fun onlineCpus(list: File = File("/sys/devices/system/cpu/online")): Int =
            runCatching { countCpus(list.readText()) }.getOrNull()?.takeIf { it > 0 }
                ?: Runtime.getRuntime().availableProcessors()

        // the kernel writes ranges such as "0-3,6"
        private fun countCpus(list: String): Int = list.trim().split(',').sumOf { range ->
            range.substringAfter('-').toInt() - range.substringBefore('-').toInt() + 1
        }
    }
}

/** Keeps [ClientStartOptions] with the app's settings. */
class ClientStartOptionsStore(context: Context) {
    private val prefs = context.getSharedPreferences("pm3_client", Context.MODE_PRIVATE)

    fun load() = ClientStartOptions(
        incognito = prefs.getBoolean("incognito", false),
        cpuThreads = prefs.getInt("ncpu", 0).coerceAtLeast(0),
        debugLevel = ClientDebugLevel.entries.firstOrNull { it.option == prefs.getString("debug", null) },
        assumePm5 = prefs.getBoolean("assume_pm5", false)
    )

    fun save(options: ClientStartOptions) {
        prefs.edit()
            .putBoolean("incognito", options.incognito)
            .putInt("ncpu", options.cpuThreads)
            .putString("debug", options.debugLevel?.option)
            .putBoolean("assume_pm5", options.assumePm5)
            .apply()
    }
}
