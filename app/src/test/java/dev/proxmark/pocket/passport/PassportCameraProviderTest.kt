package dev.proxmark.pocket.passport

import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import dev.proxmark.pocket.ComposeHost
import dev.proxmark.pocket.HostPm3Launcher
import dev.proxmark.pocket.PocketTheme
import dev.proxmark.pocket.nativebridge.Pm3Result
import dev.proxmark.pocket.screens.PassportView
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class PassportCameraProviderTest {
    @get:Rule(order = 0) val host = ComposeHost()
    @get:Rule(order = 1) val ui = createAndroidComposeRule<ComponentActivity>()

    /** The camera app needs a shareable file to write to, and only that folder of the cache is. */
    @Test
    fun scanWithCameraHandsTheCameraAFileToWriteTo() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        // AndroidX caches the roots per authority; reattach so they match this test's directories
        FileProvider().attachInfo(app, app.packageManager.resolveContentProvider("${app.packageName}.fileprovider", 0)!!)
        val root = Files.createTempDirectory("passport-camera-").toFile()
        val controller = PassportController(HostPm3Launcher(root), File(root, "scratch"), object : PassportReaderLink {
            override fun unavailable(): String? = null
            override suspend fun execute(command: String, onChunk: (String) -> Unit) = Pm3Result(0, "")
            override fun cancel() {}
        })
        ui.setContent { PocketTheme(false) { PassportView(controller) } }
        ui.onNodeWithText("Scan MRZ with camera").performScrollTo().performClick()
        ui.waitForIdle()
        assertEquals("", controller.scanNote)
        assertEquals(MediaStore.ACTION_IMAGE_CAPTURE, shadowOf(ui.activity).nextStartedActivityForResult.intent.action)
        root.deleteRecursively()
    }
}
