package dev.proxmark.pocket.tools

import android.content.Context
import dev.proxmark.pocket.nativebridge.Pm3Resources
import java.io.File

/** Which client command opens a bundled sample trace: upstream's own `.trace`/`.pm3` convention
 *  (documented in the share directory's `traces/README.md`). */
enum class SampleTraceKind { PROTOCOL, ANALOG }

data class SampleTrace(
    val relativePath: String,
    val file: File,
    val kind: SampleTraceKind
)

/**
 * The read-only sample captures bundled in the share directory's `traces/` folder (LF/HF/sniffed
 * examples across subfolders like EMV/cotag/desfire/iclass/ictel), browsable and loadable without
 * a connected reader. Distinct from [Pm3Resources.listTraces], which lists the user's own saved
 * `.trace` files in the workspace.
 */
object SampleTraceLibrary {
    fun list(context: Context): List<SampleTrace> {
        val root = File(Pm3Resources.shareDir(context), "traces")
        if (!root.isDirectory) return emptyList()
        return root.walkTopDown()
            .filter { it.isFile }
            .mapNotNull { f ->
                val kind = when (f.extension.lowercase()) {
                    "trace" -> SampleTraceKind.PROTOCOL
                    "pm3" -> SampleTraceKind.ANALOG
                    else -> null
                }
                if (kind == null) null else SampleTrace(f.relativeTo(root).path.replace('\\', '/'), f, kind)
            }
            .sortedBy { it.relativePath.lowercase() }
            .toList()
    }

    /** `trace load` for a protocol capture, `data load` for a raw analog signal file — the two
     *  loaders upstream's own traces/README.md documents for `.trace` and `.pm3` respectively.
     *  Quotes the path when it has whitespace: cliparser's `-f` honors a quoted argument (unlike
     *  `script run`'s name token), though no bundled sample trace name actually needs it. */
    fun loadCommand(trace: SampleTrace): String {
        val path = trace.file.absolutePath
        val arg = if (path.any { it.isWhitespace() }) "\"$path\"" else path
        return when (trace.kind) {
            SampleTraceKind.PROTOCOL -> "trace load -f $arg"
            SampleTraceKind.ANALOG -> "data load -f $arg"
        }
    }
}
