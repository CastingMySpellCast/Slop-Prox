package dev.proxmark.pocket.passport

import android.graphics.Bitmap
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PassportPreviewTest {
    @Test fun theHexPreviewReadsOnlyWhatItShows() {
        val input = ByteArrayInputStream(ByteArray(1_000_000) { 'A'.code.toByte() })
        val text = hexPreview(input, 1_000_000)
        assertEquals(1_000_000 - HEX_PREVIEW_BYTES, input.available())
        assertEquals(HEX_PREVIEW_BYTES / 8 + 1, text.lines().size)
        assertEquals("0000  41 41 41 41 41 41 41 41  AAAAAAAA", text.lines().first())
        assertEquals("… 1000000 bytes in all", text.lines().last())
        assertEquals("0000  41 42                    AB", hexPreview(ByteArrayInputStream("AB".toByteArray()), 2))
        assertEquals("", hexPreview(ByteArrayInputStream(ByteArray(0)), 0))
    }

    @Test fun aLargePictureIsSampledForTheSizeItIsShownAt() {
        val file = Files.createTempFile("passport-large-", ".png").toFile()
        try {
            file.outputStream().use { Bitmap.createBitmap(4000, 3000, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }
            val shown = sampledPicture(file, 336, 432)!!
            // no smaller than it is shown, and no more than twice that
            assertTrue("${shown.width}x${shown.height}", shown.width in 336..671)
            file.writeText("not a picture")
            assertNull(sampledPicture(file, 336, 432))
            assertNull(sampledPicture(File(file.path + ".missing"), 336, 432))
        } finally {
            file.delete()
        }
    }
}
