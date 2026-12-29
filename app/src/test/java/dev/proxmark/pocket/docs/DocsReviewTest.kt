package dev.proxmark.pocket.docs

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import dev.proxmark.pocket.ComposeHost
import dev.proxmark.pocket.screens.DocsBrowser
import dev.proxmark.pocket.ui.PocketTheme
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DocsReviewTest {
    @get:Rule(order = 0) val host = ComposeHost()
    @get:Rule(order = 1) val ui = createAndroidComposeRule<ComponentActivity>()

    private fun show(library: DocLibrary) = ui.setContent { PocketTheme(false) { DocsBrowser(library) } }

    @Test fun footnotesStayReadable() {
        val document = parseMarkdown("Holds 28 [^1] files, not `[^1]`.\n\n[^1]: Depends on the version.\n")
        val text = document.blocks.joinToString("\n") { it.plain }
        assertTrue(text, "Depends on the version." in text)
        assertEquals(emptyList<String>(), targets(document.blocks))
        assertTrue(text, "28 [note 1]" in text && "not [^1]" in text)
    }

    @Test fun theChangelogHasAName() {
        val library = fixture("CHANGELOG.md" to "Change Log\n\n## [unreleased][unreleased]\n- x\n")
        assertEquals("Changelog", library.entries.single().title)
    }

    @Test fun oneLetterAsksForMoreInsteadOfSayingNothingExists() {
        show(fixture("doc/a.md" to "# A\n\nalpha"))
        ui.onNode(hasSetTextAction()).performTextInput("a")
        ui.waitForIdle()
        ui.onNodeWithText("Type at least two letters", substring = true).assertExists()
        ui.onNodeWithText("Nothing found", substring = true).assertDoesNotExist()
    }

    @Test fun backFromASearchResultKeepsThePlaceInTheResults() {
        show(fixture(*(1..40).map { "doc/note%02d.md".format(it) to "# Note %02d\n\nneedle %02d".format(it, it) }
            .toTypedArray()))
        ui.onNode(hasSetTextAction()).performTextInput("needle")
        ui.waitUntil(20_000) { ui.onAllNodes(hasText("needle 01")).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("docs_index").performScrollToNode(hasText("needle 30"))
        val before = ui.onNodeWithText("needle 30").fetchSemanticsNode().positionInRoot.y
        ui.onNodeWithText("needle 30").performClick()
        ui.onNodeWithText("Back").performClick()
        ui.waitForIdle()
        ui.onNodeWithText("needle 30").assertIsDisplayed()
        assertEquals(before, ui.onNodeWithText("needle 30").fetchSemanticsNode().positionInRoot.y, 1f)
    }

    @Test fun aPictureHasItsHeightBeforeItIsDecoded() {
        val library = fixture("doc/pic.md" to "![shape](shape.png)\n\nBelow the picture")
        val png = java.io.ByteArrayOutputStream().also {
            Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        // cut short in the pixel data: the size is there, the pixels never come
        File(library.root, "doc/shape.png").writeBytes(png.copyOf(String(png, Charsets.ISO_8859_1).indexOf("IDAT") + 8))
        show(library)
        ui.onNodeWithText("doc/pic.md").performClick()
        ui.waitForIdle()
        // the space is there without the pixels, so the text below does not jump
        val below = ui.onNodeWithText("Below the picture").fetchSemanticsNode().positionInRoot.y
        assertTrue("the text starts at $below", below > 900f)
    }
}
