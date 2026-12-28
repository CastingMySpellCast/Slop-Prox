package dev.proxmark.pocket.nativebridge

import android.content.Context
import java.io.File

/**
 * iCopy-X readers need the client built for them: its flasher and a few commands
 * differ. Whether to use it is [Pm3SessionManager.iCopyX], kept with the engine's
 * other settings, not here.
 */
object ClientVariant {
    const val ICOPYX_LIBRARY = "libpm3icopyx.so"

    fun icopyxBundled(context: Context): Boolean =
        context.applicationInfo.nativeLibraryDir?.let { File(it, ICOPYX_LIBRARY).isFile } == true
}
