package dev.proxmark.pocket.tools

import android.content.Context
import dev.proxmark.pocket.nativebridge.Pm3Resources
import java.io.File

/**
 * The three script families `script list`/`script run` know about, each with its own
 * search folder under the user's workspace and the bundled share directory.
 */
enum class ScriptKind(val folder: String, val extension: String, val label: String) {
    LUA("luascripts", "lua", "Lua"),
    PY("pyscripts", "py", "Python"),
    CMD("cmdscripts", "cmd", "Cmd");

    /**
     * Whether `-h`/`--help` as a script argument is a safe way to ask this kind of script for
     * usage instead of running it for real. `.cmd` scripts have no such convention: cmdscript.c's
     * CMD branch runs the file's commands unconditionally and ignores any arguments entirely, so
     * "help" for a `.cmd` script must never be sent through `script run` — see [ScriptEntry.isCmd].
     */
    val supportsHelpArgument: Boolean get() = this != CMD
}

/**
 * One script as `script run <name>` would resolve it: bundled (from the share directory, never
 * deletable) or imported by the user (under `~/.proxmark3/<folder>/`, safe to delete).
 */
data class ScriptEntry(
    val kind: ScriptKind,
    val relativePath: String,
    val file: File,
    val isUserScript: Boolean
) {
    val isCmd: Boolean get() = kind == ScriptKind.CMD
    /** The token `script run` expects: the relative path without its extension. */
    val runName: String get() = relativePath.removeSuffix(".${kind.extension}")
}

/**
 * Lists, imports and reads the Lua/Python/Cmd scripts `script run` can see: the user's own
 * files under `~/.proxmark3/{luascripts,pyscripts,cmdscripts}/` plus the read-only ones bundled
 * in the share directory, exactly the two search roots cmdscript.c itself walks.
 */
object ScriptLibrary {
    /** Script run names (`script run` tokens) cannot contain whitespace: `CmdScriptRun` parses
     *  `<name> [args]` with `sscanf("%999s%n ...")`, splitting on the first space it finds in the
     *  whole command line. A space in the file name would make the script unreachable. */
    private val UNSAFE = Regex("[^A-Za-z0-9._-]+")

    fun list(context: Context, kind: ScriptKind): List<ScriptEntry> {
        val user = walk(File(Pm3Resources.pm3Dir(context), kind.folder), kind, isUserScript = true)
        val bundled = walk(File(Pm3Resources.shareDir(context), kind.folder), kind, isUserScript = false)
        val userPaths = user.mapTo(HashSet()) { it.relativePath.lowercase() }
        return (user + bundled.filterNot { it.relativePath.lowercase() in userPaths })
            .sortedBy { it.relativePath.lowercase() }
    }

    fun listAll(context: Context): List<ScriptEntry> = ScriptKind.entries.flatMap { list(context, it) }

    /** Finds a script the same way `script run <name>` would resolve it, user copy preferred. */
    fun resolve(context: Context, kind: ScriptKind, relativePath: String): ScriptEntry? =
        list(context, kind).firstOrNull { it.relativePath.equals(relativePath, ignoreCase = true) }

    private fun walk(root: File, kind: ScriptKind, isUserScript: Boolean): List<ScriptEntry> {
        if (!root.isDirectory) return emptyList()
        return root.walkTopDown()
            .filter { it.isFile && it.extension.equals(kind.extension, ignoreCase = true) }
            .map { ScriptEntry(kind, it.relativeTo(root).path.replace('\\', '/'), it, isUserScript) }
            .toList()
    }

    /** Guesses the kind from a picked file's own name; null when it is not a script extension. */
    fun kindForFileName(name: String): ScriptKind? {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ScriptKind.entries.firstOrNull { it.extension == ext }
    }

    /**
     * A file name `script run` can always reach: no path separators, no whitespace or shell/
     * glob-special characters, and the right extension for [kind]. Unsafe characters (including
     * every kind of whitespace) collapse to a single underscore rather than being rejected, so a
     * file like "my scan.lua" still imports, just as "my_scan.lua".
     */
    fun sanitizedScriptName(rawName: String, kind: ScriptKind): String {
        val base = rawName.substringAfterLast('/').substringAfterLast('\\')
            .let { if (it.endsWith(".${kind.extension}", ignoreCase = true)) it.dropLast(kind.extension.length + 1) else it }
            .let { UNSAFE.replace(it, "_") }
            .take(120)
            .trim('_', '.', '-')
        val safeBase = base.ifBlank { "script" }
        return "$safeBase.${kind.extension}"
    }

    /**
     * Copies a user-picked file into the right user script folder, sanitizing its name so
     * `script run` can always reach it. Returns null when the name's extension is not a
     * recognised script type, or the file could not be written.
     */
    fun importIntoUserDir(context: Context, rawName: String, bytes: ByteArray): ScriptEntry? {
        val kind = kindForFileName(rawName) ?: return null
        val dir = File(Pm3Resources.pm3Dir(context), kind.folder).apply { mkdirs() }
        var safeName = sanitizedScriptName(rawName, kind)
        var target = File(dir, safeName)
        if (target.exists()) {
            val stem = safeName.removeSuffix(".${kind.extension}")
            var n = 2
            while (target.exists()) {
                safeName = "${stem}_$n.${kind.extension}"
                target = File(dir, safeName)
                n++
            }
        }
        return runCatching {
            target.writeBytes(bytes)
            ScriptEntry(kind, safeName, target, isUserScript = true)
        }.getOrNull()
    }

    /** The first line of what the script says about itself, or "" when it says nothing. */
    fun describe(context: Context, fileName: String): String {
        val kind = kindForFileName(fileName) ?: return ""
        val source = resolve(context, kind, fileName)?.let { runCatching { readSource(it) }.getOrNull() }
        return description(kind, source.orEmpty())
    }

    internal fun description(kind: ScriptKind, source: String): String {
        val block = when (kind) {
            ScriptKind.LUA -> Regex("""(?m)^\s*(?:local\s+)?desc\s*=\s*(?:\[\[([\s\S]*?)]]|["']([^"'\n]*)["'])""")
            ScriptKind.PY -> Regex("""^(?:\s*#[^\n]*\n|\s*\n)*\s*(?:\""\"([\s\S]*?)\""\"|'''([\s\S]*?)''')""")
            ScriptKind.CMD -> null
        }?.find(source)?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }
        val comments = source.lineSequence().map { it.trim() }.filterNot { it.startsWith("#!") || it.isEmpty() }
            .takeWhile { it.startsWith("#") || kind == ScriptKind.CMD && it.startsWith("rem ") }
            .map { it.removePrefix("rem ").trimStart('#', ' ') }
        val lines = block?.lineSequence() ?: comments
        // licence headers and rules of dashes say nothing about what it does
        return lines.map { it.trim() }.firstOrNull { line ->
            line.length > 8 && line.any { it.isLetter() } && !line.startsWith("-*-") &&
                listOf("copyright", "(c)", "license", "licence", "author", "coding", "===", "---").none { it in line.lowercase() }
        }.orEmpty()
    }

    /** Deletes a script the user imported. Refuses anything outside the user's own script folder,
     *  so a bundled share-dir script can never be removed this way. */
    fun deleteUserScript(context: Context, entry: ScriptEntry): Boolean {
        if (!entry.isUserScript) return false
        val base = File(Pm3Resources.pm3Dir(context), entry.kind.folder).canonicalFile
        val target = entry.file.canonicalFile
        val inside = target.path == base.path || target.path.startsWith(base.path + File.separator)
        return inside && target.isFile && target.delete()
    }

    /**
     * Builds a safe `script run` command line for [entry] with optional [args]. Always resolves
     * to the script's absolute path rather than its bare relative name: fileutils.c's
     * `searchFinalFile` tries the client's current directory (the workspace root) before
     * `luascripts`/`pyscripts`/`cmdscripts`, so a same-named file dropped in the workspace root
     * would otherwise run instead of the one the user picked. Drops any character from [args]
     * that could end the line early or smuggle a second command onto it: the client splits
     * whatever it reads on `;` even inside quotes, and a newline ends the line there.
     */
    fun buildRunCommand(entry: ScriptEntry, args: String): String {
        val safeArgs = args.filterNot { it == ';' || it == '\n' || it == '\r' }.trim()
        val path = entry.file.absolutePath
        // The name token itself stops at the first whitespace (CmdScriptRun reads it with
        // "%999s%n"); this app's own paths never contain one in practice (imported names are
        // sanitized, bundled share-dir names have none either), but fall back to the plain run
        // name rather than emit a command that can't possibly resolve if that ever changes.
        val name = if (path.any { it.isWhitespace() }) entry.runName else path
        return if (safeArgs.isEmpty()) "script run $name" else "script run $name $safeArgs"
    }

    /**
     * Reads a script's own source, safe to show without ever running it. Reads at most
     * `maxBytes + 1` bytes from disk regardless of the file's real size, so an oversized file
     * (not actually a script, or a user mistake) cannot be read fully into memory just to render
     * a truncated preview. Call off the main thread: this still does blocking file I/O.
     */
    fun readSource(entry: ScriptEntry, maxBytes: Int = 200_000): String {
        if (!entry.file.isFile) return ""
        val length = entry.file.length()
        val capped = minOf(length, maxBytes.toLong() + 1).toInt()
        val buffer = ByteArray(capped)
        var read = 0
        entry.file.inputStream().use { input ->
            while (read < capped) {
                val n = input.read(buffer, read, capped - read)
                if (n <= 0) break
                read += n
            }
        }
        val text = String(buffer, 0, read, Charsets.UTF_8)
        return if (length > maxBytes) text.take(maxBytes) + "\n\n… truncated (${length} bytes total)" else text
    }
}
