package dev.proxmark.pocket.plot

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.proxmark.pocket.nativebridge.Pm3Event
import dev.proxmark.pocket.nativebridge.Pm3Resources
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Date
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The picture window's state and files, with Android's real image decoder. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PictureTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val directory = File(context.cacheDir, "pm3-gui").apply { mkdirs() }

    private fun add(gallery: PictureGallery, file: String, title: String = "") =
        gallery.onEvent(Pm3Event.Picture("add", file, title))

    @Test
    fun theGalleryFollowsTheClient() {
        val gallery = PictureGallery(directory)
        gallery.open()
        assertFalse(gallery.shown)

        add(gallery, "picture-1.jpg", "DG2 - Encoded Face")
        add(gallery, "picture-2.png", "DG7")
        assertTrue(gallery.shown)
        assertEquals(1, gallery.selected)
        assertEquals(File(directory, "picture-2.png"), gallery.file(gallery.pictures[1]))
        gallery.select(0)
        gallery.select(5)
        assertEquals(0, gallery.selected)

        // the client clears before reusing names, a picture shown again replaces its tab
        val first = gallery.pictures[0]
        add(gallery, "picture-1.jpg", "DG2 again")
        assertEquals(listOf("picture-2.png", "picture-1.jpg"), gallery.pictures.map { it.file })
        assertTrue(gallery.pictures[1].revision > first.revision)

        gallery.onEvent(Pm3Event.Picture("hide"))
        assertFalse(gallery.shown)
        gallery.open()
        assertTrue(gallery.shown)
        gallery.onEvent(Pm3Event.Picture("clear"))
        assertEquals(emptyList<Any>(), gallery.pictures)

        add(gallery, "picture-1.bmp")
        gallery.reset()
        assertFalse(gallery.shown)
        assertEquals(emptyList<Any>(), gallery.pictures)
    }

    @Test
    fun picturesLeaveThePhoneWhenTheyLeaveTheGallery() {
        var incognito = false
        val gallery = PictureGallery(directory) { incognito }
        fun face() = File(directory, "picture-1.jpg").apply { writeText("face") }
        fun shown() = face().also { add(gallery, it.name) }

        var file = shown()
        gallery.close()
        assertTrue("closing keeps them to look at again", file.exists())
        gallery.reset()
        assertFalse("a disconnect", file.exists())

        file = shown()
        // what a clear left behind goes with the next reset
        gallery.onEvent(Pm3Event.Picture("clear"))
        gallery.reset()
        assertFalse(file.exists())

        incognito = true
        file = shown()
        gallery.close()
        assertFalse(file.exists())
        assertEquals(emptyList<Any>(), gallery.pictures)
    }

    @Test
    fun onlyTheClientsOwnFileNamesAreShown() {
        val gallery = PictureGallery(directory)
        listOf(
            "../../files/secret.jpg", "/etc/hosts", "picture-1.jpg/../x", "graph.bin", "picture-.png",
            "picture-1.exe", ""
        ).forEach { add(gallery, it) }
        assertEquals(emptyList<Any>(), gallery.pictures)
        assertFalse(gallery.shown)
    }

    private fun encoded(format: Bitmap.CompressFormat): ByteArray {
        val bitmap = Bitmap.createBitmap(5, 3, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(200, 40, 10)) }
        return ByteArrayOutputStream().also { bitmap.compress(format, 100, it) }.toByteArray()
    }

    /** A 24 bit bottom-up BMP like the one the client writes for JPEG 2000. */
    private fun bmp(width: Int, height: Int): ByteArray {
        val stride = (width * 3 + 3) and 3.inv()
        val out = ByteArray(54 + stride * height)
        fun le(at: Int, value: Int) = repeat(4) { out[at + it] = (value shr (8 * it)).toByte() }
        out[0] = 'B'.code.toByte()
        out[1] = 'M'.code.toByte()
        le(2, out.size)
        le(10, 54)
        le(14, 40)
        le(18, width)
        le(22, height)
        out[26] = 1
        out[28] = 24
        return out
    }

    private val gif = "47494638396101000100800000000000ffffff21f90401000000002c000000000100010000020244" +
        "01003b"

    private fun file(name: String, content: ByteArray) = File(directory, name).apply { writeBytes(content) }

    @Test
    fun everyFormatTheClientWritesIsRecognisedAndDecoded() {
        val pictures = mapOf(
            PictureFormat.JPEG to file("picture-1.jpg", encoded(Bitmap.CompressFormat.JPEG)),
            PictureFormat.PNG to file("picture-2.png", encoded(Bitmap.CompressFormat.PNG)),
            PictureFormat.WEBP to file("picture-3.webp", encoded(Bitmap.CompressFormat.WEBP_LOSSLESS)),
            PictureFormat.BMP to file("picture-4.bmp", bmp(5, 3)),
            PictureFormat.GIF to file(
                "picture-5.gif", gif.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            )
        )
        pictures.forEach { (format, picture) ->
            assertEquals(picture.name, format, PictureFormat.of(picture))
            val decoded = decodePicture(picture)
            assertNotNull(picture.name, decoded)
            val size = if (format == PictureFormat.GIF) 1 to 1 else 5 to 3
            assertEquals(picture.name, size, decoded!!.width to decoded.height)
        }
    }

    @Test
    fun otherImageTypesAreNamedByContent() {
        fun format(text: String) = PictureFormat.of(text.toByteArray(Charsets.ISO_8859_1))
        assertEquals(PictureFormat.SVG, format("<?xml version=\"1.0\"?>\n<svg xmlns=\"x\"/>"))
        assertEquals(PictureFormat.SVG, format("  <svg width=\"1\"/>"))
        assertEquals(PictureFormat.TIFF, format("II*\u0000rest"))
        assertEquals(PictureFormat.TIFF, format("MM\u0000*rest"))
        assertEquals(PictureFormat.ICO, format("\u0000\u0000\u0001\u0000"))
        assertEquals(PictureFormat.HEIF, format("\u0000\u0000\u0000\u0018ftypheic"))
        assertEquals(PictureFormat.UNKNOWN, format("<html><body>"))
        assertEquals(PictureFormat.UNKNOWN, format(""))
        assertEquals(PictureFormat.UNKNOWN, PictureFormat.of(File(directory, "missing")))
        assertNull(decodePicture(file("picture-9.bin", "<svg/>".toByteArray())))
    }

    @Test
    fun largePicturesAreScaledDownButKeepTheirSize() {
        val decoded = decodePicture(file("picture-1.bmp", bmp(40, 20)), maxSide = 16)!!
        assertEquals(40 to 20, decoded.width to decoded.height)
        assertTrue(decoded.bitmap.width <= 16)
    }

    @Test
    fun namesOfCopies() {
        val name = pictureCopyName("DG2 - Encoded Face; rm -rf /", PictureFormat.BMP, Date(0))
        assertTrue(name, name.matches(Regex("DG2_-_Encoded_Face_rm_-rf_1970\\d{4}_\\d{6}\\.bmp")))
        assertTrue(pictureCopyName("///", PictureFormat.JPEG, Date(0)).startsWith("picture_"))
        assertEquals("Image 3", pictureTitle("  ", 2))
        assertEquals("Face", pictureTitle(" Face ", 2))
    }

    @Test
    fun savedCopiesGoToTheWorkspaceAndSharedOnesThroughTheFileProvider() {
        val source = file("picture-1.bin", encoded(Bitmap.CompressFormat.PNG))
        val saved = savePicture(context, source, "NDEF image")
        val second = savePicture(context, source, "NDEF image")
        assertEquals(Pm3Resources.pm3Dir(context), saved.parentFile)
        // the content decides the name, not the client's .bin
        assertTrue(saved.name, saved.name.startsWith("NDEF_image_") && saved.name.endsWith(".png"))
        assertFalse(saved.name == second.name)
        assertEquals(source.readBytes().toList(), second.readBytes().toList())

        val send = sharePictureIntent(context, source, "NDEF image")
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("image/png", send.type)
        val uri = send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)!!
        assertEquals("content", uri.scheme)
        assertEquals("${context.packageName}.fileprovider", uri.authority)
        assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }
}
