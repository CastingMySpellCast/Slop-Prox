package dev.proxmark.pocket.docs

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue

/** An opened document and where it was last scrolled to. */
internal data class Visit(val path: String, val block: Int, val offset: Int)

/**
 * The documents opened, the newest last, and the list that shows that one.
 * Keep it with `rememberSaveable(saver = DocsHistory.Saver)`: the place being
 * read is taken from [list] at the moment of saving.
 */
internal class DocsHistory(initial: List<Visit> = emptyList()) {
    private var visits by mutableStateOf(initial)

    /** The list state of [current]. */
    var list by mutableStateOf(listAt(initial.lastOrNull()))
        private set

    /** The document being read, or null on the index. */
    val current: Visit? get() = visits.lastOrNull()
    val depth: Int get() = visits.size

    /** Opens [path] from the index. */
    fun start(path: String, block: Int = 0) = show(listOf(Visit(path, block, 0)))

    /** Returns to the place read before; false when already on the index. */
    fun back(): Boolean {
        if (visits.isEmpty()) return false
        show(visits.dropLast(1))
        return true
    }

    fun index() = show(emptyList())

    /**
     * Follows [link] of the current document. A document or section becomes a new
     * visit; anything else is returned for the screen to act on, as is a
     * [DocTarget.Document] whose section is missing (see [DocLibrary.block]).
     */
    fun follow(library: DocLibrary, link: String): DocTarget {
        val here = current ?: return DocTarget.Nothing
        val target = library.resolve(here.path, link)
        if (target is DocTarget.Document) {
            val block = library.block(target)
            // a missing section opens another document at its start, and moves nothing within this one
            if (target.path != here.path || block != null) {
                val there = Visit(target.path, block ?: 0, 0)
                if (there != read()) show(visits.dropLast(1) + listOfNotNull(read()) + there)
            }
        }
        return target
    }

    /** [current] with the place the list is at now. */
    private fun read() = current?.copy(block = list.firstVisibleItemIndex, offset = list.firstVisibleItemScrollOffset)

    private fun show(next: List<Visit>) {
        list = listAt(next.lastOrNull())
        visits = next
    }

    private fun saved() = visits.dropLast(1) + listOfNotNull(read())

    companion object {
        private fun listAt(visit: Visit?) = LazyListState(visit?.block ?: 0, visit?.offset ?: 0)

        val Saver = listSaver<DocsHistory, Any>(
            save = { history -> history.saved().flatMap { listOf(it.path, it.block, it.offset) } },
            restore = { values -> DocsHistory(values.chunked(3).map { Visit(it[0] as String, it[1] as Int, it[2] as Int) }) }
        )
    }
}
