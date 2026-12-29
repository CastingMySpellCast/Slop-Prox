package dev.proxmark.pocket.nativebridge

import android.content.Context
import dev.proxmark.pocket.tools.DumpType
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream

data class WorkspaceEntry(
    val name: String,
    val relativePath: String,
    val file: File,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModified: Long
)

/**
 * The user's Proxmark3 files in `$HOME/.proxmark3/`, where upstream fileutils.c
 * looks first, and the bundled share directory it looks in next.
 */
object Pm3Resources {
    fun homeDir(context: Context): File = File(context.filesDir, "pm3-home")
    fun pm3Dir(context: Context): File = File(homeDir(context), ".proxmark3")
    fun shareDir(context: Context): File = File(context.filesDir, "pm3/share")

    @Throws(java.io.IOException::class)
    fun extractZipToDir(
        raw: java.io.InputStream,
        pm3: File,
        onEntryExtracted: ((Int) -> Unit)? = null
    ) {
        pm3.mkdirs()
        val canonicalRoot = pm3.canonicalFile
        var extracted = 0
        ZipInputStream(raw.buffered()).use { zip ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val entry = zip.nextEntry ?: break
                val target = File(pm3, entry.name)
                val canonicalTarget = target.canonicalFile
                if (!canonicalTarget.path.startsWith(canonicalRoot.path + File.separator) &&
                    canonicalTarget.path != canonicalRoot.path
                ) {
                    zip.closeEntry()
                    continue
                }
                if (entry.isDirectory) {
                    canonicalTarget.mkdirs()
                } else {
                    canonicalTarget.parentFile?.mkdirs()
                    FileOutputStream(canonicalTarget).use { out ->
                        while (true) {
                            val n = zip.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                    }
                    extracted++
                    if (onEntryExtracted != null && (extracted == 1 || extracted % 25 == 0)) {
                        onEntryExtracted(extracted)
                    }
                }
                zip.closeEntry()
            }
        }
        if (onEntryExtracted != null && extracted > 0) {
            onEntryExtracted(extracted)
        }
    }

    fun listLuaScripts(context: Context): List<String> = listScripts(context, "luascripts", "lua")

    fun listCmdScripts(context: Context): List<String> = listScripts(context, "cmdscripts", "cmd")

    fun listPyScripts(context: Context): List<String> = listScripts(context, "pyscripts", "py")

    /** Whether `-h` only prints help. The client runs a .cmd script whatever its arguments are. */
    fun scriptHasHelp(name: String, source: String): Boolean = when (name.substringAfterLast('.').lowercase()) {
        "lua" -> Regex("""==\s*['"](-h|--help|h)['"]\s*(then|or)\b""").containsMatchIn(source)
        "py" -> "ArgumentParser(" in source && "add_help=False" !in source
        else -> false
    }

    // the user's scripts and the bundled ones, as `script list` shows them
    private fun listScripts(context: Context, folder: String, extension: String): List<String> =
        listOf(pm3Dir(context), shareDir(context)).flatMap { base ->
            val root = File(base, folder)
            if (!root.isDirectory) emptyList() else root.walkTopDown()
                .filter { it.isFile && it.extension.equals(extension, ignoreCase = true) }
                .map { it.relativeTo(root).path.replace('\\', '/') }
                .toList()
        }.distinct().sorted()

    fun listDictionaries(context: Context): List<String> {
        val priority = listOf("mfc_default_keys", "t55xx_default_pwds", "iclass_default_keys", "mfulaes_default_keys")
        val all = listOf(pm3Dir(context), shareDir(context)).flatMap { base ->
            File(base, "dictionaries").listFiles().orEmpty()
                .filter { it.isFile && it.extension.equals("dic", ignoreCase = true) }
                .map { it.nameWithoutExtension }
        }.distinct().sorted()
        if (all.isEmpty()) return priority
        val head = priority.filter { it in all }
        return head + all.filterNot { it in head }
    }

    // "key" in a name is not enough: only a .bin the size of a key table, or of a single key, holds keys
    private fun holdsKeys(file: File): Boolean = file.name.contains("key", ignoreCase = true) &&
        file.extension.equals("bin", ignoreCase = true) &&
        (file.length() <= 32 || DumpType.isKeyTableSize(file.length()))

    fun listDumps(context: Context): List<String> {
        val base = pm3Dir(context)
        if (!base.isDirectory) return emptyList()
        val exts = setOf("bin", "eml", "json", "mfd", "nfc", "mct", "rfid")
        return base.listFiles().orEmpty()
            // hidden files are the app's and the client's own, such as .bundled-dictionaries.json
            .filter { it.isFile && !it.name.startsWith(".") && it.extension.lowercase() in exts }
            .filter { !holdsKeys(it) && !it.name.startsWith("preferences") }
            .sortedByDescending { it.lastModified() }
            .map { it.name }
            .take(20)
    }

    fun listKeyFiles(context: Context): List<String> {
        val base = pm3Dir(context)
        if (!base.isDirectory) return emptyList()
        return base.listFiles().orEmpty()
            .filter { it.isFile && (holdsKeys(it) || it.extension.equals("dic", ignoreCase = true)) }
            .sortedByDescending { it.lastModified() }
            .map { it.name }
            .take(20)
    }

    fun listTraces(context: Context): List<String> {
        val base = pm3Dir(context)
        if (!base.isDirectory) return emptyList()
        return base.listFiles().orEmpty()
            .filter { it.isFile && it.extension.equals("trace", ignoreCase = true) }
            .sortedByDescending { it.lastModified() }
            .map { it.name }
            .take(20)
    }

    fun listWorkspace(context: Context, subPath: String = ""): List<WorkspaceEntry> {
        val base = pm3Dir(context).canonicalFile
        val dir = if (subPath.isBlank()) base else File(base, subPath).canonicalFile
        val insideBase = dir.path == base.path || dir.path.startsWith(base.path + File.separator)
        if (!insideBase || !dir.isDirectory) return emptyList()
        val children = dir.listFiles().orEmpty()
            .filterNot { it.name.startsWith(".") }
            .sortedWith(compareBy<File>({ !it.isDirectory }, { if (it.isDirectory) 0L else -it.lastModified() }, { it.name.lowercase() }))
        return children.map { f ->
            WorkspaceEntry(
                name = f.name,
                relativePath = f.relativeTo(base).path.replace('\\', '/'),
                file = f,
                isDirectory = f.isDirectory,
                sizeBytes = if (f.isFile) f.length() else 0L,
                lastModified = f.lastModified()
            )
        }
    }

    fun formatPreview(file: File, maxBytes: Int = 8192): String {
        if (!file.isFile) return ""
        val bytes = file.inputStream().use { input ->
            val out = ByteArray(minOf(file.length(), maxBytes.toLong()).toInt())
            var offset = 0
            while (offset < out.size) {
                val n = input.read(out, offset, out.size - offset)
                if (n <= 0) break
                offset += n
            }
            if (offset == out.size) out else out.copyOf(offset)
        }
        val textExtensions = setOf("txt", "json", "dic", "lua", "cmd", "eml", "log", "xml", "csv", "md", "nfc", "rfid", "mct")
        val mostlyPrintable = file.extension.lowercase() in textExtensions ||
            bytes.none { b -> val v = b.toInt() and 0xff; v == 0 || (v < 9) || (v in 14..31) }
        val suffix = if (file.length() > maxBytes) "\n\n… truncated (${file.length()} bytes total)" else ""
        return if (mostlyPrintable) {
            String(bytes, Charsets.UTF_8) + suffix
        } else {
            buildString {
                for (row in bytes.indices step 16) {
                    append("%04X  ".format(row))
                    val end = minOf(row + 16, bytes.size)
                    for (i in row until row + 16) {
                        if (i < end) append("%02X ".format(bytes[i].toInt() and 0xff)) else append("   ")
                        if (i == row + 7) append(' ')
                    }
                    append(" |")
                    for (i in row until end) {
                        val c = bytes[i].toInt() and 0xff
                        append(if (c in 32..126) c.toChar() else '.')
                    }
                    appendLine('|')
                }
                append(suffix)
            }.trimEnd()
        }
    }
}
