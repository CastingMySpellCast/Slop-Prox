package dev.proxmark.pocket.docs

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.core.view.drawToBitmap
import dev.proxmark.pocket.ComposeHost
import dev.proxmark.pocket.screens.DocsBrowser
import dev.proxmark.pocket.ui.PocketTheme
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The share folder native/host.py assembles, which holds the documentation as the APK does. */
private fun share(): File = File(System.getProperty("pm3.host") ?: "build/pm3-host", "share").absoluteFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DocsTest {
    @get:Rule(order = 0) val host = ComposeHost()
    @get:Rule(order = 1) val ui = createAndroidComposeRule<ComponentActivity>()

    private fun library(): DocLibrary {
        assumeTrue("run :app:buildPm3Host", File(share(), "doc/cheatsheet.md").isFile)
        return DocLibrary(share())
    }

    private fun screen(name: String) {
        val path = System.getProperty("pocket.screens") ?: return
        ui.waitForIdle()
        val image = ui.runOnIdle { ui.activity.window.decorView.drawToBitmap() }
        File(path, "$name.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    /** The page body as the shell shows it, with the shell's way out when the page has nothing left to retrace. */
    private fun page(night: Boolean, onClose: () -> Unit = {}, content: @Composable () -> Unit) {
        ui.setContent {
            PocketTheme(night) {
                BackHandler { onClose() }
                Surface(Modifier.fillMaxSize()) { content() }
            }
        }
    }

    private fun back() = ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }

    @Test fun markdownBlocksAndInlineStyles() {
        val document = parseMarkdown(
            """
            <a id="top"></a>
            # Title <!-- hidden -->
            Some **bold** and `code` with a [link](other.md#part) and file_name_here.

            ## Sub `part`
            ```
            hf 14a info   # not a heading
            <!-- kept -->
            ```
            | A | B \| C |
            |---|:--:|
            | 1 | `x|y` |
            - item one
              continued
                1. nested
            > quoted
            ![picture](img/a.png)
            """.trimIndent()
        )
        val blocks = document.blocks
        assertEquals("Title", document.title)
        assertEquals("Some bold and code with a link and file_name_here.", blocks[1].plain)
        val spans = parseInline((blocks[1] as MdBlock.Paragraph).text)
        assertTrue(spans.any { it.bold && it.text == "bold" })
        assertTrue(spans.any { it.code && it.text == "code" })
        assertEquals("other.md#part", spans.single { it.link != null }.link)
        assertEquals(2, document.anchorIndex("sub-part"))
        assertEquals(0, document.anchorIndex("top"))
        assertEquals("hf 14a info   # not a heading\n<!-- kept -->", (blocks[3] as MdBlock.Code).text)
        val table = blocks[4] as MdBlock.Table
        assertEquals(listOf("A", "B | C"), table.header)
        assertEquals(listOf("1", "`x|y`"), table.rows.single())
        assertEquals("item one continued", (blocks[5] as MdBlock.Item).text)
        assertEquals(2, (blocks[6] as MdBlock.Item).depth)
        assertEquals("quoted", (blocks[7] as MdBlock.Quote).plain)
        assertEquals("img/a.png", (blocks[8] as MdBlock.Image).source)
    }

    @Test fun bundledDocumentsParseAndTheirLinksResolve() {
        val library = library()
        assertTrue(library.entries.size > 100)
        assertEquals("doc/cheatsheet.md", library.entries.first().path)
        var links = 0
        val broken = ArrayList<String>()
        for (entry in library.entries) {
            val document = requireNotNull(library.document(entry.path))
            assertTrue(entry.path, document.blocks.isNotEmpty())
            val texts = document.blocks.flatMap { block ->
                when (block) {
                    is MdBlock.Paragraph -> listOf(block.text)
                    is MdBlock.Item -> listOf(block.text)
                    is MdBlock.Heading -> listOf(block.text)
                    is MdBlock.Table -> block.rows.flatten()
                    else -> emptyList()
                }
            }
            val targets = texts.flatMap { text -> parseInline(text).mapNotNull { it.link } } +
                document.blocks.filterIsInstance<MdBlock.Image>().map { it.source }
            for (link in targets) {
                links++
                when (val target = library.resolve(entry.path, link)) {
                    is DocTarget.Document -> target.anchor?.let {
                        if (library.document(target.path)?.anchorIndex(it) == null) broken.add("${entry.path} -> $link (anchor)")
                    }
                    is DocTarget.Upstream -> broken.add("${entry.path} -> $link (not bundled)")
                    else -> {}
                }
            }
        }
        println("$links links, ${broken.size} unresolved:\n" + broken.joinToString("\n"))
        assertTrue("${broken.size} of $links unresolved", broken.size < links / 20)
    }

    @Test fun linksStayInsideTheBundle() {
        val library = library()
        assertNull(library.file("../commands.json"))
        assertNull(library.file("doc/../../commands.json"))
        assertTrue(library.resolve("doc/cheatsheet.md", "../../../etc/passwd") is DocTarget.Upstream)
        assertEquals(
            DocTarget.Document("doc/T5577_Guide.md", null),
            library.resolve("doc/md/Use_of_Proxmark/1_Validation.md", "/doc/T5577_Guide.md")
        )
        assertEquals(
            DocTarget.Document("doc/cheatsheet.md", "x"),
            library.resolve("README.md", "https://github.com/RfidResearchGroup/proxmark3/blob/master/doc/cheatsheet.md#x")
        )
    }

    @Test fun searchFindsDocumentsByAllWords() {
        val library = library()
        val hits = library.search("magic gen2")
        assertTrue(hits.isNotEmpty())
        assertEquals("doc/magic_cards_notes.md", hits.first().entry.path)
        assertTrue(library.search("zzzqqqxxx").isEmpty())
        assertNotNull(library.search("T5577").firstOrNull { it.entry.path == "doc/T5577_Guide.md" })
    }

    @Test fun browsingFromTheIndexThroughSearchAndBack() {
        val library = library()
        var closed = false
        page(night = false, onClose = { closed = true }) { DocsBrowser(library) }
        ui.onNodeWithTag("docs_index").assertExists()
        screen("docs-index")

        ui.onNodeWithTag("docs_search").performTextInput("T5577 block 0")
        ui.waitUntil(20_000) { ui.onAllNodesWithText("T5577", substring = true).fetchSemanticsNodes().size > 1 }
        screen("docs-search")
        ui.onNodeWithContentDescription("Clear").performClick()

        ui.onNodeWithTag("docs_index").performScrollToNode(hasText("doc/T5577_Guide.md"))
        ui.onNodeWithText("doc/T5577_Guide.md").performClick()
        ui.onNodeWithTag("docs_page").assertExists()
        screen("docs-t5577")
        val table = requireNotNull(library.document("doc/T5577_Guide.md")).blocks.filterIsInstance<MdBlock.Table>().first()
        ui.onNodeWithTag("docs_page").performScrollToNode(hasText(plainInline(table.header.last())))
        screen("docs-t5577-table")
        back()
        ui.onNodeWithTag("docs_index").assertExists()
        back()
        ui.runOnIdle { assertTrue(closed) }
    }

    @Test fun picturesAndCodeAreDrawn() {
        val library = library()
        val document = requireNotNull(library.document("doc/T5577_Guide.md"))
        val image = document.blocks.indexOfFirst { it is MdBlock.Image }
        assertTrue(image > 0)
        page(night = true) { DocsBrowser(library) }
        ui.onNodeWithTag("docs_index").performScrollToNode(hasText("doc/T5577_Guide.md"))
        ui.onNodeWithText("doc/T5577_Guide.md").performClick()
        ui.onNodeWithTag("docs_page").performScrollToNode(androidx.compose.ui.test.hasContentDescription((document.blocks[image] as MdBlock.Image).alt.ifEmpty { "Picture" }))
        ui.waitForIdle()
        screen("docs-picture-dark")
    }
}
