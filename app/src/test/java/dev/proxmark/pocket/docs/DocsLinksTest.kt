package dev.proxmark.pocket.docs

import org.junit.Assert.assertEquals
import org.junit.Test

class DocsLinksTest {
    private val guide = "# Guide\n\ntext\n\n## Café\n\ntext\n\n## ⚠️ Very important ⚠️\n\n[map](map.png)\n"

    private fun library() = fixture("doc/guide.md" to guide, "doc/map.png" to "\u0089PNG\r\n\u001a\n\u0000binary")

    @Test fun anImageLinkOpensTheImage() {
        val library = library()
        val target = library.resolve("doc/guide.md", "map.png") as DocTarget.Document
        val image = library.document(target.path)!!.blocks.single() as MdBlock.Image
        assertEquals(target, library.resolve(target.path, image.source))
    }

    @Test fun equivalentFragmentsLandOnTheSameHeading() {
        val library = library()
        fun land(link: String): Int? {
            val target = library.resolve("doc/guide.md", link) as DocTarget.Document
            return library.document(target.path)!!.anchorIndex(target.anchor!!)
        }
        val web = "https://github.com/RfidResearchGroup/proxmark3/blob/master/doc/guide.md"
        for (link in listOf("#café", "#caf%C3%A9", "guide.md#caf%C3%A9", "$web#caf%C3%A9")) assertEquals(link, 2, land(link))
        // GitHub keeps the variation selector of an emoji, hand written links follow it
        for (link in listOf("#️-very-important-️", "#%EF%B8%8F-very-important-%EF%B8%8F", "#very-important")) {
            assertEquals(link, 4, land(link))
        }
        // decoded once only
        assertEquals("a%20b", (library.resolve("doc/guide.md", "#a%2520b") as DocTarget.Document).anchor)
    }

    @Test fun sentencePunctuationStaysOutOfBareUrls() {
        fun urls(text: String) = parseInline(text).mapNotNull { it.link }
        for (end in listOf(".", ",", ";", ":", "!", "?", ").", "\".", "...")) {
            assertEquals(end, listOf("https://example.com/a.b/c"), urls("see https://example.com/a.b/c$end"))
        }
        assertEquals(listOf("https://en.wikipedia.org/wiki/A_(b)"), urls("(https://en.wikipedia.org/wiki/A_(b))."))
        assertEquals(listOf("https://example.com/?q=1&r=2#s"), urls("https://example.com/?q=1&r=2#s. Then"))
    }
}
