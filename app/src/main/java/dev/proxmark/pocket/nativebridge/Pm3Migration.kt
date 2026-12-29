package dev.proxmark.pocket.nativebridge

import java.util.Locale
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * Keeps the user's directory in step with the bundled share directory.
 *
 * The app reads and edits dictionaries in the user's directory, so bundled ones
 * are copied there, and a copy the user has not touched follows updates.
 *
 * It also upgrades from the app that ran a cut-down client in process. That app
 * unpacked scripts into the user's directory, where the client looks before its
 * own bundle, so old copies would shadow the current ones; it never set save
 * paths either, so the client's dumps landed in HOME. Nothing the user changed
 * is deleted: replaced scripts and libraries move to [BACKUP].
 */
internal object Pm3Migration {
    const val BACKUP = "replaced-by-update"
    private const val OLD_STAMP = ".resources-stamp"
    private const val COPIES = ".bundled-dictionaries.json"
    private val OLD_FOLDERS = listOf("lualibs", "luascripts", "cmdscripts", "resources")
    private val USER_FOLDERS = listOf("dictionaries", "luascripts", "cmdscripts", "pyscripts")
    private val SAVED_EXTENSIONS = setOf("bin", "eml", "json", "mfd", "dic", "pm3", "trace", "nfc", "mct")

    fun run(homeDir: File, userDir: File, shareDir: File) {
        pointSavePaths(homeDir, userDir)
        moveStrayFiles(homeDir, userDir)
        removeOldCopies(userDir, shareDir)
        USER_FOLDERS.forEach { File(userDir, it).mkdirs() }
        copyDictionaries(userDir, shareDir)
    }

    private fun removeOldCopies(userDir: File, shareDir: File) {
        val stamp = File(userDir, OLD_STAMP)
        if (!stamp.isFile) return
        for (folder in OLD_FOLDERS) {
            val old = File(userDir, folder)
            if (!old.isDirectory) continue
            old.walkTopDown().filter { it.isFile }.toList().forEach { file ->
                val name = file.relativeTo(userDir).path
                val bundled = File(shareDir, name)
                when {
                    !bundled.isFile -> {} // added by the user
                    sameContent(bundled, file) -> file.delete()
                    else -> move(file, File(userDir, "$BACKUP/$name"))
                }
            }
            old.walkBottomUp().filter { it.isDirectory && it.list().isNullOrEmpty() }.forEach { it.delete() }
        }
        stamp.delete()
    }

    private fun copyDictionaries(userDir: File, shareDir: File) {
        val record = File(userDir, COPIES)
        val copied = runCatching { JSONObject(record.readText()) }.getOrDefault(JSONObject())
        val target = File(userDir, "dictionaries")
        for (bundled in File(shareDir, "dictionaries").listFiles().orEmpty().filter { it.isFile }) {
            val mine = File(target, bundled.name)
            // the hash of what was copied last tells an untouched copy from an edited one
            val untouched = mine.isFile && copied.optString(bundled.name) == hash(mine)
            if (!mine.exists() || untouched) {
                if (!mine.exists() || !sameContent(bundled, mine)) {
                    replace(mine) { bundled.copyTo(it, overwrite = true) }
                }
                copied.put(bundled.name, hash(mine))
            } else if (sameContent(bundled, mine)) {
                copied.put(bundled.name, hash(mine))
            }
        }
        replace(record) { it.writeText(copied.toString()) }
    }

    // All of the new file or all of the old one, also when the app dies half way:
    // a partial dictionary would pass for the user's own edit and never be updated.
    private fun replace(target: File, write: (File) -> Unit) {
        val next = File(target.parentFile, ".${target.name}.new")
        try {
            write(next)
            Files.move(next.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } finally {
            next.delete()
        }
    }

    private fun sameContent(a: File, b: File): Boolean =
        a.length() == b.length() && a.readBytes().contentEquals(b.readBytes())

    private fun hash(file: File): String = MessageDigest.getInstance("SHA-256")
        .digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    private fun pointSavePaths(homeDir: File, userDir: File) {
        val file = File(userDir, "preferences.json")
        if (!file.isFile) return
        runCatching {
            val json = JSONObject(file.readText())
            var changed = false
            for (name in listOf("savepath", "dumppath", "tracepath")) {
                val key = "file.default.$name"
                if (json.has(key) && File(json.getString(key)) == homeDir) {
                    json.put(key, userDir.absolutePath)
                    changed = true
                }
            }
            if (changed) replace(file) { it.writeText(json.toString(2)) }
        }
    }

    private fun moveStrayFiles(homeDir: File, userDir: File) {
        homeDir.listFiles().orEmpty()
            .filter { it.isFile && it.extension.lowercase() in SAVED_EXTENSIONS }
            .forEach { move(it, File(userDir, it.name)) }
    }

    // never overwrites
    private fun move(from: File, to: File) {
        to.parentFile?.mkdirs()
        var target = to
        var n = 1
        while (target.exists()) {
            val suffix = if (to.extension.isEmpty()) "" else ".${to.extension}"
            target = File(to.parentFile, "${to.nameWithoutExtension}-${"%03d".format(Locale.US, n++)}$suffix")
        }
        if (!from.renameTo(target)) {
            from.copyTo(target)
            from.delete()
        }
    }
}
