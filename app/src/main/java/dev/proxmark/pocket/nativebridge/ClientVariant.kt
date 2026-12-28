package dev.proxmark.pocket.nativebridge

import android.content.Context
import java.io.File

/**
 * iCopy-X readers need the client built for them: its flasher and a few commands
 * differ. The choice is kept with the app's other settings.
 */
object ClientVariant {
    /** Names for [Pm3Launcher.startTool] that pick a client whatever the setting says. */
    const val STANDARD_TOOL = "proxmark3-rdv4"
    const val ICOPYX_TOOL = "proxmark3-icopyx"
    const val ICOPYX_LIBRARY = "libpm3icopyx.so"
    private const val KEY = "pm3_client_icopyx"

    private fun prefs(context: Context) = context.getSharedPreferences("pocket", Context.MODE_PRIVATE)

    fun icopyxBundled(context: Context): Boolean =
        context.applicationInfo.nativeLibraryDir?.let { File(it, ICOPYX_LIBRARY).isFile } == true

    fun isIcopyx(context: Context): Boolean = prefs(context).getBoolean(KEY, false)

    fun setIcopyx(context: Context, icopyx: Boolean) {
        prefs(context).edit().putBoolean(KEY, icopyx).apply()
    }
}
