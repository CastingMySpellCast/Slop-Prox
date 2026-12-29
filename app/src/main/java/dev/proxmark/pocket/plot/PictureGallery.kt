package dev.proxmark.pocket.plot

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.proxmark.pocket.Pm3Picture
import dev.proxmark.pocket.nativebridge.Pm3Event
import java.io.File

/**
 * The pictures the client showed, such as an e-passport face, a tab each in the
 * desktop's picture window. It follows the client: emptied on `picture;clear`
 * and when the client stops.
 */
class PictureGallery(
    /** Where the client writes them. */
    private val directory: File,
    /** Incognito: a picture, which can be a passport's face, is gone once it has been looked at. */
    private val private: () -> Boolean = { false }
) {
    var pictures by mutableStateOf<List<Pm3Picture>>(emptyList())
        private set
    /** Whether the window is open. */
    var shown by mutableStateOf(false)
        private set
    var selected by mutableStateOf(0)
        private set

    // the client reuses file names, so each picture it shows gets a number
    private var revision = 0

    fun onEvent(event: Pm3Event.Picture) {
        when (event.action) {
            "add" -> add(event.file, event.title)
            // the files stay: the client may already have written the next pictures under these names
            "clear" -> {
                pictures = emptyList()
                selected = 0
            }
            "hide" -> shown = false
        }
    }

    fun file(picture: Pm3Picture): File = File(directory, picture.file)

    fun open() {
        if (pictures.isNotEmpty()) shown = true
    }

    fun close() {
        shown = false
        if (private()) discard()
    }

    fun select(index: Int) {
        if (index in pictures.indices) selected = index
    }

    /** The client stopped, or the demo started: the window and its pictures are gone. */
    fun reset() {
        discard()
        shown = false
    }

    /** Forgets the pictures and deletes the client's files of them. */
    private fun discard() {
        pictures = emptyList()
        selected = 0
        directory.listFiles().orEmpty().filter { CLIENT_FILE.matches(it.name) }.forEach { it.delete() }
    }

    private fun add(file: String, title: String) {
        // only the names the client writes: card data it prints could forge the event
        if (!CLIENT_FILE.matches(file)) return
        pictures = pictures.filterNot { it.file == file } + Pm3Picture(file, title, ++revision)
        selected = pictures.lastIndex
        shown = true
    }

    private companion object {
        val CLIENT_FILE = Regex("picture-[0-9]{1,9}\\.(jpg|png|gif|bmp|webp|bin)")
    }
}
