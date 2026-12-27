package dev.proxmark.pocket.nativebridge

import android.content.Context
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
 * Extracts bundled RRG/Iceman resources (dictionaries, Lua libraries, Lua scripts,
 * cmdscripts, and JSON/hardnested resource tables) into private app storage at
 * `$HOME/.proxmark3/`, where upstream fileutils.c looks for them automatically.
 */
object Pm3Resources {
    private const val ASSET_ARCHIVE = "pm3-resources.zip"
    private const val ASSET_STAMP = "pm3-resources.stamp"
    private const val LOCAL_STAMP = ".resources-stamp"

    fun homeDir(context: Context): File = File(context.filesDir, "pm3-home")
    fun pm3Dir(context: Context): File = File(homeDir(context), ".proxmark3")

    fun ensureExtracted(context: Context): File {
        val home = homeDir(context)
        val pm3 = pm3Dir(context)
        pm3.mkdirs()

        val expectedStamp = runCatching {
            context.assets.open(ASSET_STAMP).bufferedReader().use { it.readText().trim() }
        }.getOrNull() ?: return home

        val stampFile = File(pm3, LOCAL_STAMP)
        val installedStamp = runCatching {
            if (stampFile.isFile) stampFile.readText().trim() else null
        }.getOrNull()

        if (installedStamp == expectedStamp && File(pm3, "dictionaries").isDirectory) {
            return home
        }

        val canonicalRoot = pm3.canonicalFile
        runCatching {
            context.assets.open(ASSET_ARCHIVE).use { raw ->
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
                        }
                        zip.closeEntry()
                    }
                }
            }
            stampFile.writeText(expectedStamp)
        }
        return home
    }

    fun listLuaScripts(context: Context): List<String> {
        val root = File(pm3Dir(context), "luascripts")
        if (!root.isDirectory) return emptyList()
        return root.walkTopDown()
            .filter { it.isFile && it.extension.equals("lua", ignoreCase = true) }
            .map { it.relativeTo(root).path.replace('\\', '/') }
            .sorted()
            .toList()
    }

    fun listCmdScripts(context: Context): List<String> {
        val root = File(pm3Dir(context), "cmdscripts")
        if (!root.isDirectory) return emptyList()
        return root.walkTopDown()
            .filter { it.isFile && it.extension.equals("cmd", ignoreCase = true) }
            .map { it.relativeTo(root).path.replace('\\', '/') }
            .sorted()
            .toList()
    }

    fun listWorkspace(context: Context, subPath: String = ""): List<WorkspaceEntry> {
        val base = pm3Dir(context).canonicalFile
        val dir = if (subPath.isBlank()) base else File(base, subPath).canonicalFile
        if (!dir.path.startsWith(base.path) || !dir.isDirectory) return emptyList()
        val children = dir.listFiles().orEmpty()
            .filterNot { it.name.startsWith(".") }
            .sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))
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
        val textExtensions = setOf("txt", "json", "dic", "lua", "cmd", "eml", "log", "xml", "csv", "md")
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
