package dev.proxmark.pocket.terminal

import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnsiParserTest {
    @Test fun stripsAnsiAndNormalizesCarriageReturns() {
        val raw = "\u001B[32m[+]\u001B[0m Working...\r\u001B[32m[+]\u001B[0m Done 100%\r\nNext line"
        assertEquals("[+] Done 100%\nNext line", AnsiParser.stripAnsi(raw))
    }

    @Test fun preservesTextAndAppliesColorAndBoldSpans() {
        val raw = "\u001B[1;32m[+]\u001B[0m UID: \u001B[36m04A1B2C3\u001B[0m"
        val parsed = AnsiParser.parse(raw)
        assertEquals("[+] UID: 04A1B2C3", parsed.text)
        assertTrue(parsed.spanStyles.any { it.start == 0 && it.end == 3 && it.item.fontWeight == FontWeight.Bold })
        assertTrue(parsed.spanStyles.any { it.start == 9 && it.end == 17 })
    }

    @Test fun handles256AndTrueColorCodesWithoutCrashing() {
        val raw = "\u001B[38;5;208morange\u001B[0m \u001B[38;2;10;20;30mrgb\u001B[0m\u001B]0;title\u0007!"
        val parsed = AnsiParser.parse(raw)
        assertEquals("orange rgb!", parsed.text)
        assertEquals(2, parsed.spanStyles.size)
    }

    @Test fun terminalLineBufferHandlesSplitEscapesEraseLineCursorUpOscAndBackspace() {
        val buf = TerminalLineBuffer()

        // 1. Split CSI SGR escape across chunk boundaries (`\x1b` | `[32` | `mOK\x1b[0m`)
        buf.append("\u001B")
        buf.append("[32")
        buf.append("mOK\u001B[0m\n")
        assertEquals("OK", buf.plainText())
        assertTrue(buf.snapshot().single().styled.spanStyles.isNotEmpty())

        // 2. Backspace moves the cursor back, as on a terminal, without leaving control tofu
        buf.append("abc\b\bd\n")
        assertEquals("OK\nadc", buf.plainText())

        // 3. In-place CR + CSI 0K (`\x1b[K`) progress updates and CSI 2K line clear
        buf.append("# 24100 mV\u001B[K\r# 25000 mV\u001B[K")
        assertEquals("OK\nadc\n# 25000 mV", buf.plainText())
        buf.append("\u001B[2K\r# 26000 mV\n")
        assertEquals("OK\nadc\n# 26000 mV", buf.plainText())

        // 4. Cursor-up `\x1b[1A` re-opens previous committed line for in-place progress update
        buf.append("\u001B[1A# 27500 mV\n")
        assertEquals("OK\nadc\n# 27500 mV", buf.plainText())

        // 5. Split OSC window-title sequence (`\x1b]0;pm3\x07`) is stripped cleanly
        buf.append("\u001B]0;pm3")
        buf.append(" title\u0007Done\n")
        assertEquals("OK\nadc\n# 27500 mV\nDone", buf.plainText())
    }
}
