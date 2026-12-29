package dev.proxmark.pocket.passport

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.core.view.drawToBitmap
import dev.proxmark.pocket.ComposeHost
import dev.proxmark.pocket.HostPm3Launcher
import dev.proxmark.pocket.screens.PassportView
import dev.proxmark.pocket.ui.PocketTheme
import dev.proxmark.pocket.nativebridge.Pm3Result
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PassportScreenTest {
    @get:Rule(order = 0) val host = ComposeHost()
    @get:Rule(order = 1) val ui = createAndroidComposeRule<ComponentActivity>()

    private val root: File = Files.createTempDirectory("passport-ui-").toFile()
    private val launcher = HostPm3Launcher(root)

    @After fun tearDown() {
        root.deleteRecursively()
    }

    private fun screen(name: String) {
        val path = System.getProperty("pocket.screens") ?: return
        ui.waitForIdle()
        val image = ui.runOnIdle { ui.activity.window.decorView.drawToBitmap() }
        File(path, "$name.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    /** A reader whose every read gets the specimen passport. */
    private fun reader(unavailable: String?) = object : PassportReaderLink {
        override fun unavailable() = unavailable
        override suspend fun execute(command: String, onChunk: (String) -> Unit): Pm3Result {
            SyntheticPassport.write(File(command.substringAfter("--dir ").trim('"')))
            return Pm3Result(0, "[=] External authentication with BAC successful\n[=] Read EF_COM, len 24\n")
        }
        override fun cancel() {}
    }

    private fun show(
        night: Boolean = false, unavailable: String? = null, link: PassportReaderLink = reader(unavailable)
    ): PassportController {
        assumeTrue(launcher.unavailableReason, launcher.unavailableReason == null)
        launcher.prepare()
        val controller = PassportController(launcher, File(root, "scratch"), link, Dispatchers.Unconfined)
        ui.setContent { PocketTheme(night) { Surface(Modifier.fillMaxSize()) { PassportView(controller) } } }
        return controller
    }

    @Test fun cancelStopsOnceAndKeepsNothing() {
        val release = CompletableDeferred<Unit>()
        var stops = 0
        val controller = show(link = object : PassportReaderLink by reader(null) {
            override suspend fun execute(command: String, onChunk: (String) -> Unit): Pm3Result {
                SyntheticPassport.write(File(command.substringAfter("--dir ").trim('"')))
                release.await()
                return Pm3Result(0, "[=] Read EF_COM, len 24\n")
            }
            override fun cancel() { stops++ }
        })
        ui.runOnIdle {
            controller.key = PassportKey(can = "123456")
            controller.read()
        }
        ui.onNodeWithText("Cancel").assertIsEnabled().performClick()
        // a second tap would end the client and disconnect the reader
        ui.onNodeWithText("Cancel").assertIsNotEnabled()
        ui.runOnIdle { release.complete(Unit) }
        ui.waitUntil(10_000) { controller.working == null }
        ui.onNodeWithText("ERIKSSON").assertDoesNotExist()
        assertNull(controller.record)
        assertEquals(1, stops)
    }

    @Test fun enterTheMrzReadAndBrowseTheDocument() {
        val controller = show()
        ui.onNodeWithText("Read passport").assertIsNotEnabled()
        ui.onNodeWithTag("passport_number").performTextInput("l898902c3")
        ui.onNodeWithTag("passport_birth").performTextInput("740812")
        ui.onNodeWithTag("passport_expiry").performTextInput("120415")
        screen("passport-entry")
        ui.onNodeWithText("Read passport").performScrollTo().assertIsEnabled().performClick()
        ui.waitForIdle()
        assertEquals(null, controller.error?.title)
        ui.onNodeWithText("ERIKSSON").assertExists()
        // the portrait is decoded in the background
        ui.waitUntil(10_000) { ui.onAllNodesWithContentDescription("Portrait").fetchSemanticsNodes().isNotEmpty() }
        screen("passport-data")
        for (tab in listOf("Personal", "Issuer", "Security", "Files", "Log")) {
            ui.onNodeWithText(tab).performScrollTo().performClick()
            screen("passport-${tab.lowercase()}")
            if (tab == "Files") {
                ui.onNodeWithText("EF_DG2").performScrollTo().performClick()
                ui.waitUntil(10_000) { ui.onAllNodesWithText("0000  ", substring = true).fetchSemanticsNodes().isNotEmpty() }
                screen("passport-file")
            }
        }
        val dir = requireNotNull(controller.record).directory
        ui.onNodeWithText("Delete dump").performScrollTo().performClick()
        ui.onNodeWithText("Delete").performClick()
        ui.waitForIdle()
        assertFalse(dir.exists())
        ui.onNodeWithTag("passport_entry").assertExists()
    }

    @Test fun withoutAReaderSavedDumpsStillOpen() {
        assumeTrue(launcher.unavailableReason, launcher.unavailableReason == null)
        SyntheticPassport.write(File(launcher.userDir, "passports/20260101T000000Z"))
        show(night = true, unavailable = "Connect a Proxmark3 to read a passport.")
        ui.onNodeWithText("Connect a Proxmark3 to read a passport.").assertExists()
        ui.onNodeWithText("read 1 Jan 2026", substring = true).performScrollTo()
        screen("passport-saved-dark")
        ui.onNodeWithText("read 1 Jan 2026", substring = true).performClick()
        ui.onNodeWithText("ERIKSSON").assertExists()
        screen("passport-data-dark")
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-xhdpi", fontScale = 1.3f)
    fun fitsANarrowPhoneWithLargeText() {
        assumeTrue(launcher.unavailableReason, launcher.unavailableReason == null)
        SyntheticPassport.write(File(launcher.userDir, "passports/20260101T000000Z"))
        show()
        screen("passport-entry-small")
        ui.onNodeWithText("read 1 Jan 2026", substring = true).performScrollTo().performClick()
        ui.onNodeWithText("ERIKSSON").assertExists()
        screen("passport-data-small")
        ui.onNodeWithText("Security").performScrollTo().performClick()
        screen("passport-security-small")
    }

    @Test
    @Config(qualifiers = "w892dp-h412dp-land-xxhdpi")
    fun fitsAPhoneHeldSideways() {
        show()
        ui.onNodeWithText("Read passport").performScrollTo()
        screen("passport-entry-wide")
    }

    /** A drawing of a data page: what the camera would see of the MRZ, in a plain monospace face. */
    private fun photo(file: File) {
        val bitmap = Bitmap.createBitmap(1600, 1100, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(232, 228, 218))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(30, 30, 35) }
        paint.textSize = 44f
        canvas.drawText("UTOPIA  PASSPORT  SPECIMEN", 80f, 120f, paint)
        canvas.drawText("ERIKSSON", 560f, 300f, paint)
        paint.typeface = Typeface.MONOSPACE
        paint.textSize = 56f
        paint.textScaleX = 1500f / paint.measureText(SyntheticPassport.LINE1)
        canvas.drawText(SyntheticPassport.LINE1, 50f, 930f, paint)
        canvas.drawText(SyntheticPassport.LINE2, 50f, 1020f, paint)
        file.parentFile?.mkdirs()
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun aPhotoOfTheMrzFillsTheFormAndIsDeleted() {
        val version = runCatching { ProcessBuilder("tesseract", "--version").start().waitFor(10, TimeUnit.SECONDS) }
        assumeTrue("tesseract is not installed here", version.getOrDefault(false))
        val controller = show()
        val image = File(root, "scratch/photo.jpg")
        photo(image)
        controller.scan {
            recognisePhoto(image, File(root, "scratch")) { strip ->
                val base = File(root, "scratch/ocr")
                ProcessBuilder(
                    "tesseract", strip.path, base.path, "--psm", "6", "-c",
                    "tessedit_char_whitelist=0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ<"
                ).redirectErrorStream(true).start().also { it.inputStream.readBytes() }.waitFor()
                File(base.path + ".txt").readText()
            }
        }
        ui.waitForIdle()
        assertEquals(controller.scanNote, "L898902C3", controller.key.documentNumber)
        assertEquals("740812" to "120415", controller.key.dateOfBirth to controller.key.dateOfExpiry)
        assertFalse(image.exists())
        assertEquals(null, controller.record)
        screen("passport-scanned")
    }
}
