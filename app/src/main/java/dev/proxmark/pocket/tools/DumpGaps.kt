package dev.proxmark.pocket.tools

import dev.proxmark.pocket.terminal.AnsiParser
import java.io.File
import java.security.MessageDigest

/**
 * The blocks a MIFARE Classic read could not get. A partial `hf mf autopwn` or `hf mf dump` still saves a
 * file, with zeros and factory trailers standing in for what is missing, and only the output says which. That
 * is kept beside the file, tied to its contents, so that a later restore or clone can say so.
 */
object DumpGaps {
    private const val CUT_SHORT = "partial"
    private const val CARD_BYTES = 4096
    // cmdhfmf.c mf_print_ecfill_result, the AES sectors of autopwn, and mfc_read_tag
    private val noKey = Regex("""Sector\s+(\d+)\.\.\. (?:no working key|AES key unknown)""")
    private val listed = Regex("""Sector\s+\d+\.\.\. blocks?((?: \d+)+) (?:denied by access bits|read failed)""")
    private val aes = Regex("""Sector\s+(\d+)\.\.\. read with AES \( (\d+) / (\d+) blocks""")
    private val single = listOf(
        Regex("""Sector\.\.\.\s*(\d+) Block\.\.\.\s*(\d+) \( fail \)"""),
        Regex("""(?:prevent|Timeout) reading sector\.\.\.\s*(\d+)\s+block\.\.\.\s*(\d+)""")
    )
    private val saved = listOf(
        Regex("""Saved \d+ bytes to binary file `(.+?)`"""),
        Regex("""Saved to json file (.+)""")
    )

    private fun firstBlock(sector: Int) = if (sector < 32) sector * 4 else 128 + (sector - 32) * 16
    private fun blocksOf(sector: Int) = firstBlock(sector) until firstBlock(sector) + if (sector < 32) 4 else 16

    /** The blocks [output] says were not read. */
    fun blocks(output: String): Set<Int> {
        val out = sortedSetOf<Int>()
        for (line in AnsiParser.stripAnsi(output).lineSequence()) {
            noKey.find(line)?.let { out += blocksOf(it.groupValues[1].toInt().coerceAtMost(39)) }
            listed.find(line)?.let { match ->
                out += match.groupValues[1].trim().split(' ').mapNotNull { it.toIntOrNull() }
            }
            aes.find(line)?.let {
                val (sector, got, all) = it.destructured
                if (got != all) out += blocksOf(sector.toInt().coerceAtMost(39))
            }
            single.firstNotNullOfOrNull { it.find(line) }?.let {
                val (sector, block) = it.destructured
                out += firstBlock(sector.toInt().coerceAtMost(39)) + block.toInt()
            }
        }
        return out.filter { it < 256 }.toSet()
    }

    /** Remembers the gaps of each dump that [output] says it saved. Does file work. */
    fun record(output: String) {
        val text = AnsiParser.stripAnsi(output)
        // `hf mfu dump` saves a shorter file when pages could not be read
        val cutShort = "Partial dump created" in text
        val offsets = blocks(text).flatMapTo(HashSet()) { (it * 16 until it * 16 + 16).toList() }
        if (offsets.isEmpty() && !cutShort) return
        text.lineSequence()
            .mapNotNull { line -> saved.firstNotNullOfOrNull { it.find(line) }?.groupValues?.get(1)?.trim() }
            .map(::File)
            .filter { it.isFile && !it.name.contains("-key") }
            .forEach { mark(it, offsets, cutShort) }
    }

    /** Keeps beside [file] that the bytes at [offsets] were never read. */
    fun mark(file: File, offsets: Set<Int>, cutShort: Boolean = false) {
        runCatching {
            sidecar(file).writeText(
                listOf(digest(file), DumpInterop.formatRanges(offsets), if (cutShort) CUT_SHORT else "")
                    .joinToString("\n")
            )
        }
    }

    /** The offsets of [file] that were never read, when its read said so and it has not changed since. */
    fun unread(file: File): Set<Int> =
        entry(file)?.getOrNull(1)?.let { DumpInterop.parseRanges(it, CARD_BYTES) }.orEmpty()

    /** True when the read that saved [file] said it stopped before the end of the tag. */
    fun cutShort(file: File): Boolean = entry(file)?.getOrNull(2) == CUT_SHORT

    /** Takes the record along when [from] is renamed to [to]. */
    fun moved(from: File, to: File) {
        sidecar(from).takeIf { it.isFile }?.renameTo(sidecar(to))
    }

    fun forget(file: File) {
        sidecar(file).delete()
    }

    private fun entry(file: File): List<String>? = runCatching {
        sidecar(file).takeIf { it.isFile }?.readLines()?.takeIf { it.firstOrNull() == digest(file) }
    }.getOrNull()

    private fun sidecar(file: File) = File(file.absoluteFile.parentFile, ".${file.name}.unread")

    private fun digest(file: File) =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
}
