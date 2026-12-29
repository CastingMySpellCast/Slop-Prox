package dev.proxmark.pocket.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class FlipperUltralightGapTest {
    /** Flipper's mf_ultralight_load reads every page as hex, so a `??` fails the whole file. */
    @Test fun aPartlyReadUltralightExportsOnlyHexAndSaysHowFarItWasRead() {
        val bytes = ByteArray(180) { 0x11 }
        byteArrayOf(0x04, 0x11, 0x22, 0xBF.toByte(), 0x33, 0x44, 0x55, 0x66, 0x44).copyInto(bytes)
        val unread = (160 until 180).toSet()
        val text = DumpInterop.toFlipperNfc(bytes, unread)!!
        val pages = text.lines().filter { it.startsWith("Page ") }

        assertEquals(45, pages.size)
        assertTrue(pages.all { it.matches(Regex("""Page \d+:( [0-9A-F]{2}){4}""")) })
        assertTrue("Pages read: 40" in text.lines())
        assertEquals(unread, DumpInterop.parseFlipperNfcDetailed(text)!!.unknown)
    }
}
