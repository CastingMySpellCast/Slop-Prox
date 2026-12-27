package dev.proxmark.pocket.tools

import java.io.File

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
 * Supports MIFARE Classic (12 hex chars / 6 bytes), T5577 & Ultralight PWD (8 hex chars / 4 bytes),
 * iCLASS/DES (16 hex chars / 8 bytes), and AES-128 (32 hex chars / 16 bytes) keys.
 */
object KeyDictionaryStore {
    private val validKeyLengths = setOf(8, 12, 16, 32)
    private val safeNameRegex = Regex("[^a-zA-Z0-9._-]")

    fun sanitizeDictionaryName(raw: String): String {
        val base = raw.trim()
            .removeSuffix(".dic")
            .replace(safeNameRegex, "_")
            .trim('_')
            .take(64)
        return if (base.isBlank()) "custom_keys" else base
    }

    fun normalizeKey(raw: String): String? {
        val cleaned = raw.trim()
            .removePrefix("0x")
            .removePrefix("0X")
            .replace(" ", "")
            .replace(":", "")
            .replace("-", "")
            .uppercase()
        if (cleaned.length !in validKeyLengths) return null
        if (!cleaned.all { it in '0'..'9' || it in 'A'..'F' }) return null
        return cleaned
    }

    fun listDictionaries(dictDir: File): List<KeyDictionarySummary> {
        if (!dictDir.isDirectory) return emptyList()
        return dictDir.listFiles().orEmpty()
            .filter { it.isFile && it.extension.equals("dic", ignoreCase = true) }
            .sortedBy { it.name.lowercase() }
            .map { file ->
                val parsed = read(file)
                KeyDictionarySummary(
                    name = file.nameWithoutExtension,
                    file = file,
                    keyCount = parsed.keys.size,
                    sampleKeys = parsed.keys.take(4)
                )
            }
    }

    fun read(file: File): ParsedDictionary {
        if (!file.isFile) return ParsedDictionary(emptyList(), emptyList())
        val comments = mutableListOf<String>()
        val keys = LinkedHashSet<String>()
        runCatching {
            file.useLines { seq ->
                for (rawLine in seq) {
                    val trimmed = rawLine.trim()
                    if (trimmed.isEmpty()) continue
                    if (trimmed.startsWith("#")) {
                        if (keys.isEmpty()) comments += trimmed
                        continue
                    }
                    val token = trimmed.substringBefore('#').trim()
                    normalizeKey(token)?.let { keys.add(it) }
                }
            }
        }
        return ParsedDictionary(comments, keys.toList())
    }

    fun createDictionary(dictDir: File, rawName: String, initialKeys: List<String> = emptyList()): File {
        dictDir.mkdirs()
        val safeName = sanitizeDictionaryName(rawName)
        val target = File(dictDir, "$safeName.dic")
        val normalized = LinkedHashSet<String>()
        initialKeys.forEach { normalizeKey(it)?.let(normalized::add) }
        writeAtomic(
            target,
            ParsedDictionary(
                headerComments = listOf("# Custom key dictionary created in Proxmark Pocket"),
                keys = normalized.toList()
            )
        )
        return target
    }

    fun addKeys(file: File, rawInput: String): Pair<Int, List<String>> {
        val current = read(file)
        val merged = LinkedHashSet(current.keys)
        var added = 0
        val rejected = mutableListOf<String>()
        rawInput.split('\n', '\r', ',', ';')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .forEach { entry ->
                val norm = normalizeKey(entry)
                if (norm == null) {
                    rejected += entry
                } else if (merged.add(norm)) {
                    added++
                }
            }
        if (added > 0 || !file.exists()) {
            writeAtomic(file, current.copy(keys = merged.toList()))
        }
        return added to rejected
    }

    fun removeKey(file: File, key: String): Boolean {
        val norm = normalizeKey(key) ?: return false
        val current = read(file)
        val next = current.keys.filterNot { it == norm }
        if (next.size == current.keys.size) return false
        writeAtomic(file, current.copy(keys = next))
        return true
    }

    private fun writeAtomic(file: File, parsed: ParsedDictionary) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, ".${file.name}.tmp")
        val content = buildString {
            parsed.headerComments.forEach { appendLine(it) }
            parsed.keys.forEach { appendLine(it) }
        }
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }
}
