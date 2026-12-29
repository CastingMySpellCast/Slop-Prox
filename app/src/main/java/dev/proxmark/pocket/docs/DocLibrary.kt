package dev.proxmark.pocket.docs

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Where a link of a document leads. */
internal sealed interface DocTarget {
    data class Document(val path: String, val anchor: String?) : DocTarget
    data class Web(val url: String) : DocTarget

    /** A file of the upstream repository the app does not carry. */
    data class Upstream(val path: String) : DocTarget
    data object Nothing : DocTarget
}

/** What to say when a link names a section that is not there. */
internal fun sectionMissing(target: DocTarget.Document) = "No section “${target.anchor}” in this document"

internal data class DocEntry(val path: String, val title: String, val section: String)

internal data class DocHit(val entry: DocEntry, val block: Int, val snippet: String)

private val SECTIONS = listOf(
    "doc/md/Use_of_Proxmark/" to "Using the Proxmark3",
    "doc/md/PM5_Start_Here/" to "Proxmark5",
    "doc/md/Installation_Instructions/" to "Desktop installation",
    "doc/md/Development/" to "Development",
    "doc/md/" to "More notes",
    "doc/standalone/" to "Standalone modes",
    "armsrc/" to "Standalone modes",
    "doc/" to "Guides and notes"
)

/** Shown first, in this order. */
private val FEATURED = listOf(
    "doc/cheatsheet.md", "doc/commands.md", "doc/T5577_Guide.md", "doc/magic_cards_notes.md",
    "doc/mfc_notes.md", "doc/emv_notes.md", "doc/desfire.md", "doc/loclass_notes.md"
)

/**
 * The documentation native/build.py puts next to the client's scripts, under the
 * paths it has in the upstream repository. [root] holds `doc/` and `README.md`.
 */
internal class DocLibrary(val root: File) {
    private val parsed = HashMap<String, MdDocument>()

    val entries: List<DocEntry> by lazy {
        val files = File(root, "doc").walkTopDown().filter { it.isFile && it.extension.equals("md", true) }.toList() +
            root.listFiles().orEmpty().filter { it.isFile && it.extension.equals("md", true) } +
            listOfNotNull(File(root, "armsrc/Standalone/readme.md").takeIf { it.isFile })
        files.map { file ->
            val path = file.relativeTo(root).path.replace('\\', '/')
            val section = SECTIONS.firstOrNull { path.startsWith(it.first) }?.second ?: "Project"
            val document = document(path)
            // ready before the first search
            document?.searchable
            // the changelog opens with "[unreleased]", which names no document
            val title = if (path == "CHANGELOG.md") "Changelog" else document?.title ?: file.nameWithoutExtension
            DocEntry(path, title, section)
        }.sortedWith(
            compareBy<DocEntry>(
                { if (it.path in FEATURED) FEATURED.indexOf(it.path) else FEATURED.size },
                { entry -> SECTIONS.indexOfLast { it.second == entry.section }.let { if (it < 0) SECTIONS.size else it } },
                { it.title.lowercase() }
            )
        )
    }

    val sections: List<Pair<String, List<DocEntry>>> by lazy {
        val order = listOf("Start here", "Guides and notes", "Using the Proxmark3", "Proxmark5", "Standalone modes",
            "More notes", "Desktop installation", "Development", "Project")
        entries.groupBy { if (it.path in FEATURED) "Start here" else it.section }
            .toList().sortedBy { order.indexOf(it.first) }
    }

    /** A bundled file, never one outside [root]. */
    fun file(path: String): File? {
        val base = root.canonicalFile
        val file = File(base, path).canonicalFile
        return file.takeIf { it.isFile && it.path.startsWith(base.path + File.separator) }
    }

    @Synchronized
    fun document(path: String): MdDocument? = parsed[path] ?: file(path)?.let { file ->
        val document = when (file.extension.lowercase()) {
            // a picture is a page holding itself, never its bytes as text
            in PICTURES -> MdDocument(listOf(MdBlock.Image("/" + escape(path), file.name)), emptyMap())
            "md" -> parseMarkdown(file.readText())
            else -> MdDocument(listOf(MdBlock.Code(file.readText())), emptyMap())
        }
        document.also { parsed[path] = it }
    }

    /** The block [target] leads to, or null when it names a section its document does not have. */
    fun block(target: DocTarget.Document): Int? =
        if (target.anchor == null) 0 else document(target.path)?.anchorIndex(target.anchor)

    /** Resolves [link] as written in the document at [from]. */
    fun resolve(from: String, link: String): DocTarget {
        val target = link.trim()
        if (target.isEmpty()) return DocTarget.Nothing
        if (target.startsWith("http://") || target.startsWith("https://")) {
            // links to the repository itself open the bundled copy
            val local = UPSTREAM.matchEntire(target) ?: return DocTarget.Web(target)
            val path = decode(local.groupValues[1])
            val anchor = decode(local.groupValues[2]).ifEmpty { null }
            return if (file(path) != null) DocTarget.Document(path, anchor) else DocTarget.Web(target)
        }
        if (target.startsWith("mailto:")) return DocTarget.Web(target)
        val anchor = decode(target.substringAfter('#', "")).ifEmpty { null }
        var path = decode(target.substringBefore('#').substringBefore('?'))
        if (path.isEmpty()) return DocTarget.Document(from, anchor)
        val base = if (path.startsWith("/")) emptyList() else from.split('/').dropLast(1)
        val parts = ArrayList(base)
        for (part in path.split('/')) {
            when (part) {
                "", "." -> {}
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                else -> parts.add(part)
            }
        }
        path = parts.joinToString("/")
        // a folder link shows its readme, and some links climb one level too far
        val written = decode(target.substringBefore('#')).replace(Regex("^(\\.{0,2}/)+"), "")
        val candidates = listOf(path, "$path/readme.md", "$path/README.md", written)
        val found = candidates.firstOrNull { file(it) != null }
        return if (found != null) DocTarget.Document(found, anchor) else DocTarget.Upstream(path)
    }

    /**
     * [search] for a query still being typed: cancel it when the query changes.
     * Nothing is scanned until typing pauses, and a scan under way then stops.
     */
    suspend fun find(query: String): List<DocHit> {
        delay(TYPING_PAUSE_MS)
        return withContext(Dispatchers.Default) { search(query) { ensureActive() } }
    }

    /**
     * Blocks holding every word of [query], best documents first. [check] is
     * called as the scan goes and may throw to end it.
     */
    fun search(query: String, perDocument: Int = 3, limit: Int = 100, check: () -> Unit = {}): List<DocHit> {
        val words = query.lowercase().split(SPACES).filter { it.isNotEmpty() }
        if (words.isEmpty() || tooShort(query)) return emptyList()
        val found = entries.mapNotNull { entry ->
            val blocks = document(entry.path)?.searchable ?: return@mapNotNull null
            val hits = ArrayList<IndexedValue<Searchable>>()
            blocks.forEachIndexed { index, block ->
                check()
                if (words.all { it in block.lower }) hits.add(IndexedValue(index, block))
            }
            val named = words.count { it in entry.title.lowercase() || it in entry.path.lowercase() }
            if (hits.isEmpty() && named < words.size) return@mapNotNull null
            val headings = hits.count { it.value.heading }
            // a document about one of the words beats a long one that mentions them often
            val score = if (entry.path == "CHANGELOG.md") 0 else named * 1000 + headings * 50 + hits.size
            val shown = hits.sortedBy { if (it.value.heading) 0 else 1 }.take(perDocument)
                .map { DocHit(entry, it.index, snippet(it.value.plain, words)) }
            score to shown.ifEmpty { listOf(DocHit(entry, 0, entry.path)) }
        }
        return found.sortedByDescending { it.first }.flatMap { it.second }.take(limit)
    }

    /** Whether [query] has too little in it to look for. */
    fun tooShort(query: String) = query.split(SPACES).sumOf { it.length } < 2

    private fun snippet(plain: String, words: List<String>): String {
        val at = plain.indexOf(words.first(), ignoreCase = true).coerceAtLeast(0)
        // the line of the match, a window of it when long
        val start = maxOf(plain.lastIndexOf('\n', at) + 1, at - 40)
        val end = plain.indexOf('\n', at).let { if (it < 0) plain.length else it }
        val line = plain.substring(start, minOf(end, start + 140)).trim()
        return (if (start > 0 && plain[start - 1] != '\n') "…" else "") + line + (if (start + 140 < end) "…" else "")
    }

    private fun decode(text: String) = runCatching {
        java.net.URLDecoder.decode(text.replace("+", "%2B"), "UTF-8")
    }.getOrDefault(text)

    /** What [decode] and the split at a fragment or query would otherwise take from a file name. */
    private fun escape(path: String) = path.replace("%", "%25").replace("#", "%23").replace("?", "%3F")

    private companion object {
        const val TYPING_PAUSE_MS = 150L
        /** Spaces of every kind, the unbreakable ones too. */
        val SPACES = Regex("[\\s\\p{Z}]+")

        val PICTURES = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")

        val UPSTREAM = Regex("https://github\\.com/(?:RfidResearchGroup|Proxmark)/proxmark3/(?:blob|tree)/(?:master|main)/([^#?]+)(?:#(.*))?")
    }
}
