package dev.proxmark.pocket.terminal

import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private const val E = "\u001B"

class TerminalEmulatorTest {
    private fun terminal(input: String, rows: Int = 40, maxLines: Int = 2500) =
        TerminalLineBuffer(maxLines, rows).apply { append(input) }

    private fun TerminalLineBuffer.lines() = snapshot().map { it.styled.text }

    @Test fun clearScreenKeepsScrollbackAndClearScrollbackDropsIt() {
        val buf = terminal("one\r\ntwo\r\n")
        // `clear`: ESC[2J ESC[1;1f
        buf.append("$E[2J$E[1;1fthree\r\n")
        assertEquals(listOf("one", "two", "three"), buf.lines())
        // the new screen starts at "three": home cannot reach the older lines
        buf.append("$E[Hfour$E[K\r\n")
        assertEquals(listOf("one", "two", "four"), buf.lines())
        // `clear -b` adds ESC[3J
        buf.append("$E[2J$E[1;1f$E[3Jfresh\r\n")
        assertEquals(listOf("fresh"), buf.lines())
    }

    @Test fun cursorMovesRedrawATableOfAnyHeight() {
        val buf = terminal("header\r\n" + (1..6).joinToString("") { "row $it\r\n" })
        // cmdhf15.c redraws its table with "\r" ESC[<n>A ESC[J
        buf.append("\r$E[6A$E[Jrow A\r\nrow B\r\n")
        assertEquals(listOf("header", "row A", "row B"), buf.lines())
    }

    @Test fun cursorAddressingEditsWithinTheScreen() {
        val buf = terminal("abcdefgh\r\n12345678\r\n")
        buf.append("$E[2A$E[3Gxx$E[1Bzz")
        assertEquals(listOf("abxxefgh", "1234zz78"), buf.lines())
        buf.append("$E[1;1H$E[2P$E[2;3H$E[K")
        assertEquals(listOf("xxefgh", "12"), buf.lines())
        buf.append("$E[1;3H$E[1K$E[2@")
        assertEquals("     fgh", buf.lines().first())
        buf.append("$E[2;1H$E[1Mlast")
        assertEquals(listOf("     fgh", "last"), buf.lines())
    }

    @Test fun cursorStaysOnTheScreenNotTheScrollback() {
        val buf = terminal((1..10).joinToString("\r\n") { "line$it" }, rows = 4)
        buf.append("$E[99A\rTOP")
        assertEquals("TOPe7", buf.lines()[6])
        assertEquals(10, buf.lines().size)
        buf.append("$E[99B\rEND")
        assertEquals("ENDe10", buf.lines().last())
    }

    @Test fun progressBarsOverwriteTheirLine() {
        val buf = terminal("start\r\n")
        // ui.c print_progress
        for (percent in listOf(10, 55, 100)) buf.append("\b$E[2K\r[=] $percent%")
        assertEquals(listOf("start", "[=] 100%"), buf.lines())
        // the value style ends its line with CR; a shorter value leaves the rest, as on a desktop
        buf.append("\r\n24580 mV\r998")
        assertEquals("99880 mV", buf.lines().last())
    }

    @Test fun lfElectraStyleBackspaceEraseAndTabsWork() {
        val buf = terminal("count 10" + "\b \b".repeat(2) + "9\r\na\tb")
        assertEquals(listOf("count 9 ", "a       b"), buf.lines())
    }

    @Test fun sequencesSplitAnywhereGiveTheSameResult() {
        val input = "$E[1;33mwarn$E[0m\r\n$E]8;;https://example.com/x$E\\link$E]8;;$E\\ " +
            "$E]0;title\u0007$E(B$E[38;2;1;2;3mrgb$E[0m\r\n$E[1A$E[5Cup\r\n$E[?25l$E[?2026hsync$E[?2026l"
        val whole = terminal(input)
        for (cut in 1 until input.length) {
            val split = terminal(input.substring(0, cut)).apply { append(input.substring(cut)) }
            assertEquals("cut at $cut", whole.rawText(), split.rawText())
        }
        val byChar = TerminalLineBuffer().apply { input.forEach { append(it.toString()) } }
        assertEquals(whole.rawText(), byChar.rawText())
        assertEquals(listOf("warn", "link upb", "sync"), whole.lines())
    }

    @Test fun hyperlinksAreKeptAndOnlyWebLinksAreClickable() {
        val buf = terminal("[ $E]8;;https://github.com/RfidResearchGroup/proxmark3$E\\Proxmark3$E]8;;$E\\ ]\r\n")
        buf.append("$E]8;;intent://evil$E\\bad$E]8;;$E\\\r\n")
        val (link, other) = buf.snapshot()
        val annotation = link.styled.getLinkAnnotations(0, link.styled.length).single()
        assertEquals("https://github.com/RfidResearchGroup/proxmark3", (annotation.item as LinkAnnotation.Url).url)
        assertEquals("Proxmark3", link.styled.substring(annotation.start, annotation.end))
        assertEquals("[ Proxmark3 ]", AnsiParser.stripAnsi(link.raw))
        assertTrue(link.raw.contains("$E]8;;https://github.com/"))
        assertTrue(other.styled.getLinkAnnotations(0, other.styled.length).isEmpty())
        assertEquals("bad", other.styled.text)
    }

    @Test fun coloursCarryAcrossLinesUntilReset() {
        val buf = terminal("$E[33;1mbright\r\nstill$E[0m plain")
        val (first, second) = buf.snapshot()
        val bright = first.styled.spanStyles.single().item
        assertEquals(FontWeight.Bold, bright.fontWeight)
        // "33;1" is the client's bright yellow, whichever order the codes come in
        assertEquals(AnsiParser.parse("$E[93mx").spanStyles.single().item.color, bright.color)
        assertEquals("still".length, second.styled.spanStyles.single().end)
        assertEquals(first.raw.substringBefore("bright"), second.raw.substringBefore("still"))
    }

    @Test fun unterminatedStringsCannotSwallowTheOutput() {
        val buf = terminal("a$E]8;;http://x\r\nb\r\n$E]0;title\r\nc")
        assertEquals(listOf("a", "b", "", "c"), buf.lines())
    }

    @Test fun insertAndScrollStayWithinTheScreen() {
        val buf = terminal("1\r\n2\r\n3\r\n4", rows = 4)
        buf.append("$E[2;1H$E[Lnew")
        assertEquals(listOf("1", "new", "2", "3"), buf.lines())
        buf.append("$E[S")
        assertEquals(listOf("1", "new", "2", "3"), buf.lines())
        buf.append("$E[4;1Hbottom")
        assertEquals(listOf("1", "new", "2", "3", "bottom"), buf.lines())
        buf.append("$E[T")
        assertEquals(listOf("1", "", "new", "2", "3"), buf.lines())
    }

    @Test fun moveToEndPutsAppTextBelowARedrawnScreen() {
        val buf = terminal("a\r\nb\r\n$E[H")
        buf.moveToEnd()
        buf.append("> next\n")
        assertEquals(listOf("a", "b", "> next"), buf.lines())
        buf.append("progress\r")
        buf.moveToEnd()
        buf.append("header\n")
        assertEquals(listOf("a", "b", "> next", "progress", "header"), buf.lines())
        buf.moveToEnd()
        assertEquals(0, buf.cursorColumn)
        assertTrue(buf.isCursorLineBlank)
    }

    @Test fun scrollbackCapAndRunawayLinesStayBounded() {
        val buf = terminal((1..100).joinToString("") { "n$it\r\n" }, rows = 40, maxLines = 10)
        assertEquals((91..100).map { "n$it" }, buf.lines())
        buf.append("$E[99A\rX")
        assertEquals("X91", buf.lines().first())
        val long = terminal("x".repeat(TerminalScreen.MAX_COLUMNS * 2 + 5))
        assertEquals(3, long.lineCount)
    }
}
