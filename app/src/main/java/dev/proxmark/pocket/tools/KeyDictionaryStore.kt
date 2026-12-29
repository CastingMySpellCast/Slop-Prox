package dev.proxmark.pocket.tools

import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class KeyDictionarySummary(
    val name: String,
    val file: File,
    val keyCount: Int,
    val sampleKeys: List<String>
)

data class ParsedDictionary(
    val headerComments: List<String>,
    val keys: List<String>
)

/**
 * Safe reader/writer for Proxmark3 `.dic` key dictionary files inside `~/.proxmark3/dictionaries/`.
 * Accepts every key length the client's dictionary loader knows: 4, 5, 6, 8, 12, 16 and 24 bytes
 * (T55x7 passwords, MIFARE Classic, iCLASS/DES, AES-128, 3DES and so on).
 *
 * Edits keep the rest of the file, comments included, exactly as it was.
 *
 * Uses a fast mtime+size cache for [listDictionaries] so repeated refreshes never re-read
 * unchanged bundled dictionaries (~31k lines).
 */
object KeyDictionaryStore {
    private val validKeyLengths = setOf(8, 10, 12, 16, 24, 32, 48)
    /** One char per byte, so that rewriting a file never changes a comment saved in another encoding. */
    private val BYTES = Charsets.ISO_8859_1
    /** The UTF-8 byte order mark, as [BYTES] reads it. */
    private const val UTF8_BOM = "\u00EF\u00BB\u00BF"
    private val safeNameRegex = Regex("[^a-zA-Z0-9._-]")

    private data class CachedSummary(
        val lastModified: Long,
        val length: Long,
        val summary: KeyDictionarySummary
    )

    private val summaryCache = ConcurrentHashMap<String, CachedSummary>()

    // The keys harvested after a command are merged off the main thread while the editor may be saving
    // the same file: each change reads and writes it under one lock, or one of them is lost.
    private val locks = ConcurrentHashMap<String, Any>()
    private fun <T> locked(file: File, change: () -> T): T =
        synchronized(locks.getOrPut(file.canonicalPath) { Any() }, change)

    /** The file name for [raw] without `.dic`, or nothing when it has no letter A-Z or digit to make one of. */
    fun sanitizeDictionaryName(raw: String): String {
        val base = raw.trim()
            .removeSuffix(".dic")
            .replace(safeNameRegex, "_")
            .trim('_')
            .take(64)
        return if (base.any { it.isLetterOrDigit() }) base else ""
    }

    fun normalizeKey(raw: String): String? {
        var start = 0
        var end = raw.length
        while (start < end && (raw[start] <= ' ' || raw[start] == '\uFEFF')) start++
        while (end > start && raw[end - 1] <= ' ') end--
        if (end - start >= 2 && raw[start] == '0' && (raw[start + 1] == 'x' || raw[start + 1] == 'X')) {
            start += 2
        }
        val sb = StringBuilder(end - start)
        for (i in start until end) {
            val ch = raw[i]
            if (ch == ' ' || ch == ':' || ch == '-') continue
            val up = when (ch) {
                in '0'..'9', in 'A'..'F' -> ch
                in 'a'..'f' -> (ch.code - 32).toChar()
                else -> return null
            }
            sb.append(up)
        }
        if (sb.length !in validKeyLengths) return null
        return sb.toString()
    }

    /** Fast single-pass summary reader (no full LinkedHashSet allocation across 30k+ lines). */
    private fun summarizeFile(file: File): KeyDictionarySummary {
        val mtime = file.lastModified()
        val len = file.length()
        val key = file.absolutePath
        summaryCache[key]?.let { cached ->
            if (cached.lastModified == mtime && cached.length == len) {
                return cached.summary
            }
        }
        var count = 0
        val samples = ArrayList<String>(4)
        runCatching {
            file.bufferedReader(Charsets.UTF_8).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    val hash = line.indexOf('#')
                    val slice = if (hash >= 0) line.substring(0, hash) else line
                    val norm = normalizeKey(slice) ?: continue
                    count++
                    if (samples.size < 4 && norm !in samples) {
                        samples.add(norm)
                    }
                }
            }
        }
        val summary = KeyDictionarySummary(
            name = file.nameWithoutExtension,
            file = file,
            keyCount = count,
            sampleKeys = samples
        )
        summaryCache[key] = CachedSummary(mtime, len, summary)
        return summary
    }

    fun listDictionaries(dictDir: File): List<KeyDictionarySummary> {
        if (!dictDir.isDirectory) return emptyList()
        return dictDir.listFiles().orEmpty()
            .filter { it.isFile && it.extension.equals("dic", ignoreCase = true) }
            .sortedBy { it.name.lowercase() }
            .map { summarizeFile(it) }
    }

    fun read(file: File): ParsedDictionary {
        if (!file.isFile) return ParsedDictionary(emptyList(), emptyList())
        val comments = mutableListOf<String>()
        val keys = LinkedHashSet<String>()
        runCatching {
            file.bufferedReader(Charsets.UTF_8).use { reader ->
                while (true) {
                    val rawLine = reader.readLine() ?: break
                    val trimmed = rawLine.removePrefix("\uFEFF").trim()
                    if (trimmed.isEmpty()) continue
                    if (trimmed.startsWith("#")) {
                        if (keys.isEmpty()) comments += trimmed
                        continue
                    }
                    val token = trimmed.substringBefore('#')
                    normalizeKey(token)?.let { keys.add(it) }
                }
            }
        }
        return ParsedDictionary(comments, keys.toList())
    }

    /** Creates the dictionary. One that already exists keeps its keys and only gains the new ones. */
    fun createDictionary(dictDir: File, rawName: String, initialKeys: List<String> = emptyList()): File {
        dictDir.mkdirs()
        val safeName = sanitizeDictionaryName(rawName)
        require(safeName.isNotEmpty()) { "Use letters A-Z or digits in the name." }
        val target = File(dictDir, "$safeName.dic")
        return locked(target) {
            if (target.exists()) {
                addKeys(target, initialKeys.joinToString("\n"))
            } else {
                val normalized = LinkedHashSet<String>()
                initialKeys.forEach { normalizeKey(it)?.let(normalized::add) }
                write(
                    target,
                    buildString {
                        appendLine("# Custom key dictionary created in Proxmark Pocket")
                        normalized.forEach { appendLine(it) }
                    }
                )
            }
            target
        }
    }

    /** Appends the keys [file] does not have yet, leaving its existing lines untouched. */
    fun addKeys(file: File, rawInput: String): Pair<Int, List<String>> = locked(file) {
        val merged = LinkedHashSet(read(file).keys)
        val lengths = merged.mapTo(HashSet()) { it.length }
        val additions = ArrayList<String>()
        val rejected = mutableListOf<String>()
        // a comment runs to the end of its line, commas and all
        rawInput.lineSequence()
            .flatMap { it.substringBefore('#').splitToSequence(',', ';') }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            // several whole keys on one line are several keys; spaced bytes or groups are one
            .flatMap { entry ->
                val words = entry.split(Regex("\\s+"))
                val keys = words.map { normalizeKey(it) }
                // 'AABBCCDD EEFF0011' is one iCLASS key in groups unless this list holds 8 digit keys;
                // 12 digit words are whole MIFARE keys unless it holds the long ones
                val separate = words.size > 1 && keys.all { it != null } && (
                    keys.all { it!!.length in lengths } ||
                        keys.all { it!!.length == 12 } && lengths.none { it >= 24 }
                    )
                if (separate) words.asSequence() else sequenceOf(entry)
            }
            .forEach { entry ->
                val norm = normalizeKey(entry)
                if (norm == null) {
                    rejected += entry
                } else if (merged.add(norm)) {
                    additions += norm
                }
            }
        if (additions.isNotEmpty() || !file.exists()) {
            val current = if (file.exists()) file.readText(BYTES) else ""
            val separator = if (current.isEmpty() || current.endsWith("\n")) "" else "\n"
            write(file, current + separator + additions.joinToString("") { "$it\n" })
        }
        additions.size to rejected
    }

    /** Drops the lines holding [key] and nothing else. */
    fun removeKey(file: File, key: String): Boolean = locked(file) { removeLocked(file, key) }

    private fun removeLocked(file: File, key: String): Boolean {
        val norm = normalizeKey(key) ?: return false
        if (!file.isFile) return false
        val current = file.readText(BYTES)
        // Split after each line end, a lone CR too as [read] does, so every kept line keeps its own.
        val lines = current.split(Regex("(?<=\n)|(?<=\r)(?!\n)"))
        val next = lines.filterNot { line ->
            val trimmed = line.removePrefix(UTF8_BOM).trim()
            !trimmed.startsWith("#") && normalizeKey(trimmed.substringBefore('#')) == norm
        }
        if (next.size == lines.size) return false
        write(file, next.joinToString(""))
        return true
    }

    private fun write(file: File, content: String) {
        file.parentFile?.mkdirs()
        SafeFiles.writeAtomic(file, content.toByteArray(BYTES))
        summaryCache.remove(file.absolutePath)
    }
}
