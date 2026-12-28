package dev.proxmark.pocket.passport

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.proxmark.pocket.ComposeHost
import dev.proxmark.pocket.HostPm3Launcher
import dev.proxmark.pocket.PocketTheme
import dev.proxmark.pocket.nativebridge.Pm3Launcher
import dev.proxmark.pocket.nativebridge.Pm3Result
import dev.proxmark.pocket.screens.PassportView
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Importing a photo of the data page through the document picker. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class PassportImportTest {
    @get:Rule(order = 0) val host = ComposeHost()
    @get:Rule(order = 1) val ui = createAndroidComposeRule<ComponentActivity>()

    private val root: File = Files.createTempDirectory("passport-import-").toFile()
    private val cache: File get() = File(ui.activity.cacheDir, "passport")

    @After fun tearDown() {
        root.deleteRecursively()
    }

    /** A client that needs nothing on this computer, for tests that stop short of running it. */
    private class FakeLauncher(root: File, private val broken: Boolean = false) : Pm3Launcher by HostPm3Launcher(root) {
        override val unavailableReason: String? get() = if (broken) "No client." else null
        override fun prepare(onProgress: ((Int) -> Unit)?) {}
    }

    private class Failing : InputStream() {
        private var sent = 0
        override fun read() = if (sent++ < 1024) 7 else throw IOException("provider offline")
    }

    private fun show(launcher: Pm3Launcher = HostPm3Launcher(root)): PassportController {
        val controller = PassportController(launcher, cache, object : PassportReaderLink {
            override fun unavailable(): String? = null
            override suspend fun execute(command: String, onChunk: (String) -> Unit) = Pm3Result(0, "")
            override fun cancel() {}
        })
        ui.setContent { PocketTheme(false) { PassportView(controller) } }
        return controller
    }

    private fun pick(stream: InputStream) {
        val uri = Uri.parse("content://synthetic/photo")
        shadowOf(ui.activity.contentResolver).registerInputStream(uri, stream)
        ui.onNodeWithText("Use a photo").performScrollTo().performClick()
        ui.waitForIdle()
        val request = shadowOf(ui.activity).nextStartedActivityForResult
        ui.runOnUiThread { shadowOf(ui.activity).receiveResult(request.intent, Activity.RESULT_OK, Intent().setData(uri)) }
    }

    private fun settle(controller: PassportController) = ui.waitUntil(10_000) {
        shadowOf(Looper.getMainLooper()).idle()
        controller.working == null && controller.scanNote.isNotEmpty()
    }

    private fun leftovers() = cache.walkTopDown().filter { it.isFile }.toList()

    @Test fun aProviderThatGoesOfflineLeavesNothingBehind() {
        val controller = show()
        pick(Failing())
        settle(controller)
        assertEquals("The picture could not be opened.", controller.scanNote)
        assertEquals(emptyList<File>(), leftovers())
    }

    @Test fun theProviderIsNotReadOnTheMainThread() {
        val controller = show()
        val release = CountDownLatch(1)
        var onMain: Boolean? = null
        pick(object : InputStream() {
            override fun read(): Int {
                onMain = Looper.myLooper() == Looper.getMainLooper()
                release.await(5, TimeUnit.SECONDS)
                return -1
            }
        })
        val started = controller.working != null
        release.countDown()
        settle(controller)
        assertFalse("read on the main thread", onMain!!)
        assertTrue(started)
        assertEquals(emptyList<File>(), leftovers())
    }

    /** A drawing that decodes, so the picture gets as far as the client. */
    private fun picture(): ByteArray {
        val out = ByteArrayOutputStream()
        Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

    @Test fun aFailedImportThenASuccessfulOneReadsOnlyTheNewPicture() {
        val controller = show(FakeLauncher(root))
        val seen = ArrayList<ByteArray>()
        val recognise = { _: Pm3Launcher, file: File ->
            seen += file.readBytes()
            MrzText.read(SyntheticPassport.LINE2)
        }
        controller.importPhoto({ Failing() }, recognise)
        settle(controller)
        assertEquals(emptyList<File>(), leftovers())
        controller.importPhoto({ picture().inputStream() }, recognise)
        ui.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            controller.working == null && controller.key.documentNumber == "L898902C3"
        }
        assertEquals(1, seen.size)
        assertArrayEquals(picture(), seen.single())
        assertEquals(emptyList<File>(), leftovers())
    }

    @Test fun aFailureToPrepareTheClientLeavesNothingBehind() {
        val controller = show(FakeLauncher(root, broken = true))
        controller.importPhoto({ picture().inputStream() }) { _, _ -> error("must not run") }
        settle(controller)
        assertEquals("No client.", controller.scanNote)
        val photo = File(cache, "camera/photo.jpg").apply { parentFile!!.mkdirs(); writeText("photo") }
        controller.scanNote = ""
        controller.scanPhoto(photo) { _, _ -> error("must not run") }
        settle(controller)
        assertEquals(emptyList<File>(), leftovers())
    }

    @Test fun backCancelsAHangingImportAndLeavesNothingBehind() {
        val controller = show()
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        pick(object : InputStream() {
            private var sent = 0
            override fun read(): Int {
                if (sent++ < 16 * 1024) return 7
                reading.countDown()
                release.await(10, TimeUnit.SECONDS)
                return 7
            }

            override fun close() = closed.countDown()
        })
        assertTrue(reading.await(5, TimeUnit.SECONDS))
        ui.waitForIdle()
        assertTrue(controller.importing)
        ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.waitForIdle()
        // the provider still hangs: the screen is free again and the partial copy is gone
        assertNull(controller.working)
        assertEquals(emptyList<File>(), leftovers())
        release.countDown()
        assertTrue(closed.await(5, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("", controller.scanNote)
        assertEquals(emptyList<File>(), leftovers())
    }

    @Test fun aRestartClearsWhatADeadProcessLeft() {
        val stale = listOf("imports/photo-1.img", "mrz-ocr/a/strip.pgm", "passport-pictures/face.bmp", "camera/photo.jpg")
            .map { File(cache, it).apply { parentFile!!.mkdirs(); writeText("stale") } }
        stale.last().setLastModified(System.currentTimeMillis() - 2 * 60 * 60 * 1000L)
        show()
        assertEquals(emptyList<File>(), leftovers())
    }
}
