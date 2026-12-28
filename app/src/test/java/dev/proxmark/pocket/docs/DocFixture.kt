package dev.proxmark.pocket.docs

import java.io.File
import java.nio.file.Files

/** A small documentation tree holding [files], given as path to text. */
internal fun fixture(vararg files: Pair<String, String>): DocLibrary {
    val root = Files.createTempDirectory("docs").toFile().apply { deleteOnExit() }
    for ((path, text) in files) File(root, path).apply { parentFile!!.mkdirs() }.writeText(text)
    File(root, "doc").mkdirs()
    return DocLibrary(root)
}

/** Every link target a reader of [blocks] can still follow. */
internal fun targets(blocks: List<MdBlock>): List<String> = blocks.flatMap { block ->
    fun inline(text: String) = parseInline(text).mapNotNull { it.link }.distinct()
    when (block) {
        is MdBlock.Paragraph -> inline(block.text)
        is MdBlock.Item -> inline(block.text)
        is MdBlock.Heading -> inline(block.text)
        is MdBlock.Table -> (block.header + block.rows.flatten()).flatMap(::inline)
        is MdBlock.Quote -> targets(block.blocks)
        else -> emptyList()
    }
}
