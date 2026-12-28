package dev.proxmark.pocket.docs

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class DocsImagesTest {
    @Test fun aLinkedPictureKeepsItsDestination() {
        for (source in listOf(
            "[![map](map.png)](other.md)",
            "[![map](map.png \"A map\")](other.md \"Title\")",
            "<a href=\"other.md\"><img src=\"map.png\" alt=\"map\"></a>",
            "[![map](map.png)][there]\n\n[there]: other.md"
        )) {
            val blocks = parseMarkdown(source).blocks
            assertTrue("$source gave $blocks", blocks.single() is MdBlock.Image && "other.md" in blocks.toString())
        }
    }

    @Test fun imageExamplesInCodeStayText() {
        for (code in listOf(
            "`![alt](map.png)`", "``![alt](map.png)``", "`<img src=\"map.png\">`", "`[![a](b.png)](c.md)`",
            "`<!-- kept -->`", "``a ` <br> b``", "`<a id=\"x\">`"
        )) {
            val blocks = parseMarkdown("Write $code to show it.").blocks
            assertEquals(code, 1, blocks.size)
            assertEquals("Write ${code.trim('`')} to show it.", blocks.single().plain)
        }
    }

    @Test fun textAndTargetsOfAGuideSurviveParsing() {
        val blocks = parseMarkdown(
            """
            | [Head](head.md) | [![badge](badge.svg)](status.md) |
            |---|---|
            | ![shot](shot.png) | `![literal](no.png)` <!-- gone --> |

            > See [![quoted](q.png)](quoted.md) and [more](more.md).

            - [![item](i.png)](item.md) entry

            [![a](a.png) with words](both.md)
            """.trimIndent()
        ).blocks
        assertEquals(
            listOf("Head | badge\nshot | ![literal](no.png)", "See\nquoted\nand more.", "item entry", "a with words"),
            blocks.map { it.plain }
        )
        val kept = targets(blocks) + blocks.toString()
        for (link in listOf("head.md", "status.md", "shot.png", "quoted.md", "more.md", "item.md", "both.md")) {
            assertTrue("$link lost from $blocks", kept.any { link in it })
        }
        assertEquals(listOf("head.md", "status.md", "shot.png"), targets(blocks.take(1)))
        assertEquals(listOf("item.md"), targets(blocks.subList(2, 3)))
        assertEquals(listOf("both.md"), targets(blocks.takeLast(1)))
    }

    @Test fun whatStandsForAPictureStillLeadsThere() {
        val quote = parseMarkdown("> [![quoted](q.png)](quoted.md)").blocks.single() as MdBlock.Quote
        assertEquals(listOf("quoted.md"), parseInline((quote.blocks.single() as MdBlock.Image).asText).mapNotNull { it.link })
        val html = parseMarkdown("See <a href=\"page.md\">the page</a>.").blocks
        assertEquals("See the page.", html.single().plain)
        assertEquals(listOf("page.md"), targets(html))
    }

    /** Looks for the destinations in the source itself, so that a discarded link cannot escape. */
    @Test fun noDestinationOfTheBundledDocumentsIsDiscarded() {
        val root = File(System.getProperty("pm3.host") ?: "build/pm3-host", "share")
        assumeTrue("run :app:buildPm3Host", File(root, "doc/cheatsheet.md").isFile)
        val library = DocLibrary(root)
        val destination = Regex("]\\(\\s*<?([^)\\s>]+)")
        val lost = ArrayList<String>()
        for (entry in library.entries) {
            var fenced = false
            val prose = File(root, entry.path).readText().replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
                .lines().filter { line ->
                    val fence = line.trimStart().startsWith("```") || line.trimStart().startsWith("~~~")
                    if (fence) fenced = !fenced
                    !fence && !fenced && !line.startsWith("    ")
                }.joinToString("\n").replace(Regex("`[^`\n]*`"), "")
            val kept = library.document(entry.path)!!.blocks.toString()
            for (match in destination.findAll(prose)) {
                if (match.groupValues[1] !in kept) lost.add("${entry.path}: ${match.groupValues[1]}")
            }
        }
        assertEquals(emptyList<String>(), lost)
    }
}
