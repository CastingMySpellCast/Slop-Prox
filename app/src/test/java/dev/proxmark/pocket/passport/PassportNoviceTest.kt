package dev.proxmark.pocket.passport

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.proxmark.pocket.ComposeHost
import dev.proxmark.pocket.HostPm3Launcher
import dev.proxmark.pocket.nativebridge.Pm3Result
import dev.proxmark.pocket.screens.PassportView
import dev.proxmark.pocket.ui.PocketTheme
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
class PassportNoviceTest {
    @get:Rule(order = 0) val host = ComposeHost()
    @get:Rule(order = 1) val ui = createAndroidComposeRule<ComponentActivity>()

    private val root: File = Files.createTempDirectory("passport-novice-").toFile()
    private val launcher = HostPm3Launcher(root)

    @After fun tearDown() {
        root.deleteRecursively()
    }

    private fun show(
        read: CompletableDeferred<Unit> = CompletableDeferred(Unit), io: CoroutineDispatcher = Dispatchers.Unconfined
    ): PassportController {
        assumeTrue(launcher.unavailableReason, launcher.unavailableReason == null)
        launcher.prepare()
        val link = object : PassportReaderLink {
            override fun unavailable(): String? = null
            override suspend fun execute(command: String, onChunk: (String) -> Unit): Pm3Result {
                read.await()
                return Pm3Result(0, "")
            }
            override fun cancel() {}
        }
        val controller = PassportController(launcher, File(root, "scratch"), link, io)
        ui.setContent { PocketTheme(false) { Surface(Modifier.fillMaxSize()) { PassportView(controller) } } }
        return controller
    }

    private fun saved() = SyntheticPassport.write(File(launcher.userDir, "passports/20260101T000000Z"))

    @Test fun theFormSaysWhereTheKeyIsAndWhereThePassportGoes() {
        show()
        ui.onNodeWithText("foot of the photo page", substring = true).assertExists()
        ui.onNodeWithText("HF antenna", substring = true).assertExists()
    }

    @Test fun savedReadsAreNamedAfterTheirHolder() {
        saved()
        show()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("ERIKSSON, ANNA MARIA").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription("Delete ERIKSSON", substring = true).performScrollTo().performClick()
        ui.onNodeWithText("ERIKSSON, ANNA MARIA, read", substring = true).assertExists()
    }

    @Test fun nothingCanBeDeletedWhileARead() {
        saved()
        val release = CompletableDeferred<Unit>()
        val controller = show(release)
        ui.runOnIdle {
            controller.key = PassportKey(can = "123456")
            controller.read()
        }
        ui.onNodeWithContentDescription("Delete ERIKSSON", substring = true).assertIsNotEnabled()
        ui.runOnIdle { release.complete(Unit) }
    }

    @Test fun theSecurityTabLeadsWithWhatIsNotChecked() {
        saved()
        show()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("ERIKSSON, ANNA MARIA").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("ERIKSSON, ANNA MARIA").performScrollTo().performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("Security").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Security").performClick()
        val warning = ui.onNodeWithText("does not show the passport is genuine", substring = true).fetchSemanticsNode()
        val hashes = ui.onNodeWithText("hash-matched", substring = true).fetchSemanticsNode()
        assertTrue(warning.positionInRoot.y < hashes.positionInRoot.y)
    }

    @Test fun aPhotoComesWithAdviceBeforeAndAfter() {
        val controller = show()
        ui.onNodeWithText("without glare", substring = true).assertExists()
        ui.runOnIdle { controller.fill(MrzText.Result(null, false, "No MRZ found in the photo.")) }
        ui.onNodeWithText("Take it again", substring = true).assertExists()
    }

    @Test fun domainParametersAreNotGivenAVersion() {
        fun tlv(tag: Int, vararg value: Byte) = byteArrayOf(tag.toByte(), value.size.toByte(), *value)
        // id-PACE-ECDH-GM, an algorithm identifier, parameter id 13
        val oid = tlv(0x06, 0x04, 0, 0x7F, 0, 7, 2, 2, 4, 2)
        val algorithm = tlv(0x30, *tlv(0x06, 0x2A))
        val set = tlv(0x31, *tlv(0x30, *(oid + algorithm + tlv(0x02, 13))))
        val line = SecurityInfos.describe(set).single()
        assertTrue(line, "domain parameters" in line && "v13" !in line && "BrainpoolP256r1" in line)
        val ca = tlv(0x31, *tlv(0x30, *(tlv(0x06, 0x04, 0, 0x7F, 0, 7, 2, 2, 3, 2) + algorithm + tlv(0x02, 5))))
        val chip = SecurityInfos.describe(ca).single()
        assertTrue(chip, "domain parameters" in chip && "key 5" in chip && "v5" !in chip)
    }

    @Test fun aCameraScanCanBeCancelled() {
        val controller = show(io = Dispatchers.IO)
        val photo = File(root, "photo.jpg").apply { writeText("x") }
        val started = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        ui.runOnIdle {
            controller.scanPhoto(photo) { _, _ ->
                started.countDown()
                try {
                    Thread.sleep(30_000)
                } catch (e: InterruptedException) {
                    interrupted.countDown()
                    throw e
                }
                MrzText.Result(null, false, "late")
            }
        }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        ui.onNodeWithText("Cancel").performClick()
        // the recognition itself stops, not only the screen's wait for it
        assertTrue(interrupted.await(10, TimeUnit.SECONDS))
        ui.waitUntil(10_000) { !photo.exists() }
        assertEquals(null, controller.working)
        assertEquals("", controller.scanNote)
        assertFalse(controller.importing)
    }
}
