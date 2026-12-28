package dev.proxmark.pocket.tools

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** File writes that never silently replace a file, using the client's `name-001.ext` scheme. */
object SafeFiles {

    fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var number = 1
        while (candidate.exists()) {
            candidate = File(dir, "%s-%03d%s".format(stem, number, ext))
            number++
        }
        return candidate
    }

    /** Writes [bytes] to a file that did not exist before and returns it. */
    fun writeNew(dir: File, name: String, bytes: ByteArray): File {
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create ${dir.name}")
        while (true) {
            val target = uniqueFile(dir, name)
            // Reserving the name first closes the gap between the existence check and the write.
            if (target.createNewFile()) {
                try {
                    writeAtomic(target, bytes)
                } catch (e: IOException) {
                    target.delete()
                    throw e
                }
                return target
            }
        }
    }

    /** Replaces [target] in one step so a failed write cannot leave it truncated. */
    fun writeAtomic(target: File, bytes: ByteArray) {
        val tmp = File.createTempFile(".write-", ".tmp", target.absoluteFile.parentFile)
        try {
            tmp.writeBytes(bytes)
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            tmp.delete()
        }
    }
}
