package dev.proxmark.pocket

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

class ShareSheetTest {
    /** A chooser started any other way would let Recents show the screen behind it. */
    @Test
    fun everyChooserIsStartedInItsOwnTask() {
        val sources = File(System.getProperty("pm3.repository") ?: "..", "app/src/main/java")
        val elsewhere = sources.walk()
            .filter { it.extension == "kt" && it.name != "ShareSheet.kt" && "createChooser(" in it.readText() }
            .map { it.name }.toList()
        assertEquals("use Context.startChooser", emptyList<String>(), elsewhere)
    }
}
