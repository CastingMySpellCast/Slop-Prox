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
}
