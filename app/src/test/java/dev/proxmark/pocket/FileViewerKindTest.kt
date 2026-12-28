package dev.proxmark.pocket

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [FileViewerKind.mimeType] is the one MIME-type mapping shared by every "Open With…"/Share
 * action in the app (MainActivity.shareWorkspaceFile and FileViewers.openWith both call it, in
 * place of what used to be two separately hand-written `when` blocks that had already drifted —
 * FileViewers' copy was missing eml/dic/nfc/rfid/mct, which MainActivity's had).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FileViewerKindTest {
    private fun f(name: String) = File("/tmp/$name")

    @Test fun detectMapsEachFamilyOfExtensionToItsOwnKind() {
        assertEquals(ViewerKind.JSON, FileViewerKind.detect(f("out.json")))
        assertEquals(ViewerKind.CSV, FileViewerKind.detect(f("out.csv")))
        assertEquals(ViewerKind.CSV, FileViewerKind.detect(f("out.tsv")))
        assertEquals(ViewerKind.HTML, FileViewerKind.detect(f("out.html")))
        assertEquals(ViewerKind.HTML, FileViewerKind.detect(f("out.htm")))
        assertEquals(ViewerKind.SVG, FileViewerKind.detect(f("out.svg")))
        assertEquals(ViewerKind.IMAGE, FileViewerKind.detect(f("out.png")))
        assertEquals(ViewerKind.IMAGE, FileViewerKind.detect(f("out.JPG")))
        assertEquals(ViewerKind.TEXT, FileViewerKind.detect(f("keys.dic")))
        assertEquals(ViewerKind.TEXT, FileViewerKind.detect(f("script.lua")))
        assertEquals(ViewerKind.BINARY, FileViewerKind.detect(f("dump.bin")))
        assertEquals(ViewerKind.BINARY, FileViewerKind.detect(f("no_extension_at_all")))
    }

    @Test fun mimeTypeAgreesWithDetectForEveryTextAndImageExtension() {
        assertEquals("application/json", FileViewerKind.mimeType(f("a.json")))
        assertEquals("text/html", FileViewerKind.mimeType(f("a.html")))
        assertEquals("text/html", FileViewerKind.mimeType(f("a.htm")))
        assertEquals("image/svg+xml", FileViewerKind.mimeType(f("a.svg")))
        assertEquals("text/csv", FileViewerKind.mimeType(f("a.csv")))
        assertEquals("text/tab-separated-values", FileViewerKind.mimeType(f("a.tsv")))
        assertEquals("image/png", FileViewerKind.mimeType(f("a.png")))
        assertEquals("image/jpeg", FileViewerKind.mimeType(f("a.jpg")))
        assertEquals("image/jpeg", FileViewerKind.mimeType(f("a.jpeg")))
        assertEquals("image/webp", FileViewerKind.mimeType(f("a.webp")))
        // Every extension detect() treats as TEXT must share one MIME type, with nothing dropped
        // the way FileViewers' old copy of this map silently dropped eml/dic/nfc/rfid/mct.
        for (ext in listOf("txt", "log", "md", "lua", "cmd", "py", "nfc", "rfid", "mct", "eml", "dic")) {
            assertEquals("text/plain", FileViewerKind.mimeType(f("a.$ext")))
        }
    }

    @Test fun mimeTypeFallsBackToOctetStreamForAnythingUnrecognised() {
        assertEquals("application/octet-stream", FileViewerKind.mimeType(f("dump.bin")))
        assertEquals("application/octet-stream", FileViewerKind.mimeType(f("no_extension_at_all")))
    }

    @Test fun mimeTypeIsCaseInsensitive() {
        assertEquals("image/png", FileViewerKind.mimeType(f("A.PNG")))
        assertEquals("application/json", FileViewerKind.mimeType(f("A.JSON")))
    }
}
